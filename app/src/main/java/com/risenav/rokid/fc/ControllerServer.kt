package com.risenav.rokid.fc

import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 手机手柄 + ROM 管理服务器（零依赖手写 HTTP，沿用字节流解析方案）。
 *
 *   GET  /            —— 手机手柄页面（方向键 + A/B/Start/Select）
 *   GET  /api/roms    —— 游戏列表 JSON
 *   POST /key         —— 按键事件 body: {key:"UP",action:"down"|"up"}
 *   POST /upload      —— 上传 .nes ROM
 *   POST /delete/xx   —— 删除 ROM
 *
 * 手机浏览器打开手柄页，按键通过 /key 实时推给眼镜模拟器。
 */
class ControllerServer(
    private val filesDir: File,
    private val romStore: RomStore,
    private val port: Int = 8000,
    private val onKeyEvent: (key: String, action: String) -> Unit,
    private val onRomChanged: () -> Unit
) {
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    private val romsDir = File(filesDir, "roms").apply { mkdirs() }

    fun start() {
        running = true
        thread(isDaemon = true) {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                while (running) {
                    val client = try { ss.accept() } catch (e: Exception) { break }
                    thread(isDaemon = true) { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.e("ControllerServer", "server error", e)
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: Exception) { }
        serverSocket = null
    }

    fun localAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return "http://${addr.hostAddress}:$port"
                    }
                }
            }
            "http://<未知IP>:$port"
        } catch (e: Exception) {
            "http://<未知IP>:$port"
        }
    }

    // ---------- 请求处理 ----------

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val raw = readRequest(input) ?: return
            val headerEnd = indexOf(raw, "\r\n\r\n".toByteArray())
            if (headerEnd < 0) return

            val headerText = String(raw, 0, headerEnd, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val parts = lines.firstOrNull()?.split(" ") ?: return
            if (parts.size < 2) return
            val method = parts[0]
            val path = java.net.URLDecoder.decode(parts[1], "UTF-8")
            val body = raw.copyOfRange(headerEnd + 4, raw.size)

            when {
                method == "GET" && path == "/" ->
                    sendResponse(output, 200, "text/html; charset=utf-8", gamepadPage().toByteArray(Charsets.UTF_8))
                method == "GET" && path == "/library" ->
                    sendResponse(output, 200, "text/html; charset=utf-8", libraryPage().toByteArray(Charsets.UTF_8))
                method == "GET" && path == "/api/roms" -> sendJson(output, romsJson())
                method == "POST" && path == "/key" -> handleKey(body, output)
                method == "POST" && path == "/upload" -> handleUpload(body, output)
                method == "POST" && path.startsWith("/delete/") ->
                    handleDelete(path.removePrefix("/delete/"), output)
                else -> sendResponse(output, 404, "text/plain", "not found".toByteArray())
            }
        } catch (e: Exception) {
            Log.e("ControllerServer", "client error", e)
        } finally {
            try { socket.close() } catch (e: Exception) { }
        }
    }

    private fun readRequest(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var headerEnd = -1
        var contentLength = -1
        while (true) {
            val n = try { input.read(chunk) } catch (e: Exception) { -1 }
            if (n < 0) break
            buffer.write(chunk, 0, n)
            val data = buffer.toByteArray()
            if (headerEnd < 0) {
                headerEnd = indexOf(data, "\r\n\r\n".toByteArray())
                if (headerEnd >= 0) {
                    val ht = String(data, 0, headerEnd, Charsets.ISO_8859_1)
                    contentLength = ht.split("\r\n")
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                }
            }
            if (headerEnd >= 0 && data.size >= headerEnd + 4 + contentLength) return data
            if (n == 0) break
        }
        val data = buffer.toByteArray()
        return if (data.isNotEmpty()) data else null
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    // ---------- API ----------

    private fun romsJson(): String {
        val sb = StringBuilder("[")
        romStore.load().forEachIndexed { i, r ->
            if (i > 0) sb.append(",")
            val fileName = Uri.parse(r.uri).lastPathSegment ?: ""
            sb.append("{\"title\":").append(jsonString(r.title))
                .append(",\"file\":").append(jsonString(fileName)).append("}")
        }
        return sb.append("]").toString()
    }

    private fun handleKey(body: ByteArray, output: java.io.OutputStream) {
        val json = String(body, Charsets.UTF_8)
        val key = Regex("\"key\"\\s*:\\s*\"(\\w+)\"").find(json)?.groupValues?.get(1)
        val action = Regex("\"action\"\\s*:\\s*\"(\\w+)\"").find(json)?.groupValues?.get(1)
        if (key != null && action != null) {
            onKeyEvent(key, action)
        }
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleUpload(body: ByteArray, output: java.io.OutputStream) {
        val text = String(body, Charsets.ISO_8859_1)
        val boundary = text.substringAfter("--", "").substringBefore("\r\n")
        if (boundary.isEmpty()) return sendText(output, 400, "bad multipart")

        val nameMarker = "filename=\""
        val nameStart = text.indexOf(nameMarker)
        if (nameStart < 0) return sendText(output, 400, "no file field")
        val nameEnd = text.indexOf('"', nameStart + nameMarker.length)
        val rawName = decodeFileName(text.substring(nameStart + nameMarker.length, nameEnd))

        val contentStart = text.indexOf("\r\n\r\n", nameEnd)
        val dataStart = contentStart + 4
        val dataEnd = text.indexOf("\r\n--$boundary", dataStart)
        if (contentStart < 0 || dataEnd < 0) return sendText(output, 400, "bad body")
        val fileBytes = text.substring(dataStart, dataEnd).toByteArray(Charsets.ISO_8859_1)

        val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { "game_${System.currentTimeMillis()}.nes" }
            .let { if (it.endsWith(".nes", true)) it else "$it.nes" }
        val dest = uniqueFile(safeName)
        FileOutputStream(dest).use { it.write(fileBytes) }

        romStore.add(Uri.fromFile(dest).toString(), safeName.removeSuffix(".nes"))
        onRomChanged()
        sendText(output, 200, "ok: $safeName")
    }

    private fun handleDelete(fileName: String, output: java.io.OutputStream) {
        val name = File(fileName).name
        val file = File(romsDir, name)
        if (file.exists()) {
            file.delete()
            romStore.remove(Uri.fromFile(file).toString())
            onRomChanged()
        }
        sendJson(output, "{\"ok\":true}")
    }

    private fun decodeFileName(raw: String): String {
        val pd = try { java.net.URLDecoder.decode(raw, "UTF-8") } catch (e: Exception) { raw }
        return try {
            val bytes = pd.toByteArray(Charsets.ISO_8859_1)
            val utf8 = String(bytes, Charsets.UTF_8)
            if (!utf8.contains('�')) utf8 else pd
        } catch (e: Exception) { pd }
    }

    private fun uniqueFile(name: String): File {
        var f = File(romsDir, name)
        var i = 1
        while (f.exists()) {
            val base = name.removeSuffix(".nes")
            f = File(romsDir, "${base}_$i.nes")
            i++
        }
        return f
    }

    // ---------- 响应 ----------

    private fun sendResponse(output: java.io.OutputStream, code: Int, contentType: String, body: ByteArray) {
        val status = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; else -> "Error" }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun sendText(output: java.io.OutputStream, code: Int, msg: String) {
        sendResponse(output, code, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))
    }

    private fun sendJson(output: java.io.OutputStream, json: String) {
        sendResponse(output, 200, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        s.forEach { c ->
            when (c) {
                '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        return sb.append("\"").toString()
    }

    // ---------- 手机手柄页 ----------

    private fun gamepadPage(): String = """
<!DOCTYPE html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, user-scalable=no">
<title>FC 手柄</title>
<style>
  * { box-sizing:border-box; -webkit-tap-highlight-color:transparent;
    -webkit-user-select:none; -moz-user-select:none; -ms-user-select:none; user-select:none;
    -webkit-touch-callout:none; margin:0; padding:0; }
  html,body { height:100%; background:#0a0a0c; color:#eee; font-family:sans-serif;
    overflow:hidden; touch-action:none; }
  body { position:relative; height:100vh; }
  svg { display:block; }

  #bar { position:absolute; top:0; left:0; right:0; padding:1.5vh 3vw;
    display:flex; justify-content:space-between; align-items:center; z-index:2; }
  #bar .dot { width:1.2vh; height:1.2vh; border-radius:50%; background:#4c4;
    display:inline-block; margin-right:1vw; vertical-align:middle; }
  #bar .lbl { font-size:2vh; color:#888; }
  #bar a { background:#1c1c20; border:1px solid #333; color:#ccc; border-radius:1.4vh;
    padding:1vh 2.5vw; font-size:2vh; text-decoration:none; }

  /* ===== 十字键：统一圆角方块 + 白色箭头 icon ===== */
  .dpad { position:absolute; left:2vw; top:50%; transform:translateY(-50%);
    width:34vw; height:34vw; }
  .dpad .k { position:absolute; width:11vw; height:11vw; background:#1c1c20;
    border:1px solid #333; border-radius:2.2vh; display:flex;
    align-items:center; justify-content:center; transition:background .1s; }
  .dpad .k.on { background:#3a6df0; border-color:#3a6df0; }
  .dpad .k svg { width:55%; height:55%; fill:#bbb; }
  .dpad .k.on svg { fill:#fff; }
  #kU { left:11.5vw; top:0; }
  #kD { left:11.5vw; top:23vw; }
  #kL { left:0; top:11.5vw; }
  #kR { left:23vw; top:11.5vw; }

  /* ===== A/B 键：圆形，斜排 ===== */
  .ab .k { position:absolute; width:16vw; height:16vw; border-radius:50%;
    background:#1c1c20; border:1px solid #333; display:flex;
    align-items:center; justify-content:center; transition:background .1s; }
  .ab .k span { font-size:6vh; font-weight:bold; color:#bbb; }
  .ab .k.on { background:#e04a3a; border-color:#e04a3a; }
  .ab .k.on span { color:#fff; }
  #kA { right:2vw; top:30vh; }
  #kB { right:18vw; top:56vh; }

  /* ===== START/SELECT：胶囊 ===== */
  .ms { position:absolute; bottom:12vh; left:50%; transform:translateX(-50%);
    display:flex; gap:3vw; z-index:2; }
  .ms .k { padding:1.6vh 4.5vw; background:#1c1c20; border:1px solid #333;
    border-radius:3.5vh; font-size:2.6vh; color:#bbb; letter-spacing:1px;
    transition:background .1s; }
  .ms .k.on { background:#3a6df0; border-color:#3a6df0; color:#fff; }
</style>
</head>
<body>
  <div id="bar">
    <span class="lbl"><span class="dot"></span>已连接眼镜</span>
    <a href="/library">游戏库</a>
  </div>

  <div class="dpad">
    <div class="k" id="kU" data-key="UP"><svg viewBox="0 0 24 24"><path d="M12 4l8 10H4z"/></svg></div>
    <div class="k" id="kD" data-key="DOWN"><svg viewBox="0 0 24 24"><path d="M12 20L4 10h16z"/></svg></div>
    <div class="k" id="kL" data-key="LEFT"><svg viewBox="0 0 24 24"><path d="M4 12l10-8v16z"/></svg></div>
    <div class="k" id="kR" data-key="RIGHT"><svg viewBox="0 0 24 24"><path d="M20 12L10 4v16z"/></svg></div>
  </div>
  <div class="ab">
    <div class="k" id="kB" data-key="B"><span>B</span></div>
    <div class="k" id="kA" data-key="A"><span>A</span></div>
  </div>
  <div class="ms">
    <div class="k" data-key="SELECT">SELECT</div>
    <div class="k" data-key="START">START</div>
  </div>

<script>
document.addEventListener('selectstart', e => e.preventDefault());
document.addEventListener('contextmenu', e => e.preventDefault());
document.addEventListener('gesturestart', e => e.preventDefault());

const keys = document.querySelectorAll('.k[data-key]');
function send(key, action) {
  fetch('/key', { method:'POST', body: JSON.stringify({key, action}) }).catch(()=>{});
}
keys.forEach(k => {
  const key = k.dataset.key;
  k.addEventListener('touchstart', e => { e.preventDefault(); k.classList.add('on'); send(key,'down'); });
  k.addEventListener('touchend',   e => { e.preventDefault(); k.classList.remove('on'); send(key,'up'); });
  k.addEventListener('touchcancel',e => { k.classList.remove('on'); send(key,'up'); });
  k.addEventListener('mousedown', () => { k.classList.add('on'); send(key,'down'); });
  k.addEventListener('mouseup',   () => { k.classList.remove('on'); send(key,'up'); });
});
</script>
</body>
</html>
""".trimIndent()

    // ---------- 游戏库管理页 ----------

    private fun libraryPage(): String = """
<!DOCTYPE html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>游戏库管理</title>
<style>
  * { box-sizing:border-box; margin:0; padding:0; }
  body { font-family:sans-serif; background:#0a0a0c; color:#eee; max-width:600px;
    margin:0 auto; padding:20px 18px 40px; }
  h1 { font-size:22px; margin-bottom:4px; }
  .sub { color:#777; font-size:13px; margin-bottom:20px; }

  .card { background:#141418; border:1px solid #26262c; border-radius:16px;
    padding:18px; margin-bottom:16px; }

  /* 上传区 */
  .drop { border:2px dashed #3a3a44; border-radius:12px; padding:36px 16px;
    text-align:center; color:#888; cursor:pointer; transition:.15s; font-size:15px; }
  .drop.over { border-color:#3a6df0; color:#3a6df0; background:#10131c; }
  .drop .big { font-size:32px; margin-bottom:8px; }
  input[type=file] { display:none; }

  /* 游戏列表 */
  .rom { display:flex; align-items:center; padding:13px 2px;
    border-bottom:1px solid #222228; }
  .rom:last-child { border-bottom:none; }
  .rom .icon { width:38px; height:38px; border-radius:10px; background:#1c1c22;
    display:flex; align-items:center; justify-content:center; font-size:18px;
    margin-right:12px; flex-shrink:0; }
  .rom .name { flex:1; min-width:0; font-size:16px; overflow:hidden;
    text-overflow:ellipsis; white-space:nowrap; }
  .rom button { background:none; border:1px solid #3a3a44; color:#999;
    border-radius:8px; padding:6px 14px; margin-left:8px; font-size:13px;
    cursor:pointer; flex-shrink:0; }
  .rom button.del:hover { border-color:#e04a3a; color:#e04a3a; }

  .empty { text-align:center; color:#555; padding:30px 0; font-size:14px; }
  .status { text-align:center; font-size:13px; color:#4c4; min-height:20px;
    margin-top:10px; }
  .back { display:inline-block; margin-bottom:16px; color:#888; font-size:14px;
    text-decoration:none; }
</style>
</head>
<body>
  <a class="back" href="/">← 返回手柄</a>
  <h1>🎮 游戏库管理</h1>
  <div class="sub">上传的 .nes 游戏会同步到眼镜</div>

  <div class="card">
    <div class="drop" id="drop">
      <div class="big">⬆</div>
      拖拽 .nes 到这里，或点击选择文件
    </div>
    <input type="file" id="file" accept=".nes" multiple>
    <div class="status" id="status"></div>
  </div>

  <div class="card">
    <div id="list"><div class="empty">加载中…</div></div>
  </div>

<script>
const ${'$'} = id => document.getElementById(id);
function esc(s){const d=document.createElement('div');d.textContent=s;return d.innerHTML;}

async function load() {
  const list = await (await fetch('/api/roms')).json();
  const el = ${'$'}('list');
  if (!list.length) { el.innerHTML = '<div class="empty">游戏库为空，先上传几个吧</div>'; return; }
  el.innerHTML = list.map(r =>
    '<div class="rom">' +
      '<div class="icon">🕹</div>' +
      '<div class="name">' + esc(r.title) + '</div>' +
      '<button class="del" onclick="del(\'' + encodeURIComponent(r.file) + '\', \'' + esc(r.title) + '\')">删除</button>' +
    '</div>').join('');
}

async function del(f, title) {
  if (!confirm('删除「' + title + '」？')) return;
  await fetch('/delete/' + f, {method:'POST'});
  load();
}

async function upload(files) {
  if (!files.length) return;
  for (let i = 0; i < files.length; i++) {
    const f = files[i];
    const fd = new FormData();
    fd.append('file', f, f.name);
    ${'$'}('status').textContent = '上传中 (' + (i+1) + '/' + files.length + '): ' + f.name;
    try {
      await fetch('/upload', {method:'POST', body: fd});
      ${'$'}('status').textContent = '✓ 完成: ' + f.name;
    } catch(e) { ${'$'}('status').textContent = '✗ 失败: ' + f.name; }
  }
  load();
}

const drop = ${'$'}('drop'), fi = ${'$'}('file');
drop.onclick = () => fi.click();
fi.onchange = () => upload(fi.files);
drop.ondragover = e => { e.preventDefault(); drop.classList.add('over'); };
drop.ondragleave = () => drop.classList.remove('over');
drop.ondrop = e => { e.preventDefault(); drop.classList.remove('over'); upload(e.dataTransfer.files); };

load();
</script>
</body>
</html>
""".trimIndent()
}
