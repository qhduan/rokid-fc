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
    -webkit-touch-callout:none; }
  html,body { margin:0; height:100%; background:#111; color:#eee; font-family:sans-serif;
    overflow:hidden; touch-action:none; }
  body { position:relative; height:100vh; overflow:hidden; }
  #bar { position:absolute; top:0; left:0; right:0; padding:1.5vh 3vw; font-size:2.2vh;
    color:#888; display:flex; justify-content:space-between; z-index:2; }
  #bar button { background:#2c2c2e; border:none; color:#ccc; border-radius:1.2vh;
    padding:1.2vh 2.5vw; font-size:2.2vh; }

  /* ===== 十字键：屏幕左侧边缘，vw/vh 相对定位 ===== */
  .dpad { position:absolute; left:1.5vw; top:50%; transform:translateY(-50%);
    width:32vw; height:32vw; }
  .dpad .k { position:absolute; width:10.5vw; height:10.5vw; background:#2c2c2e;
    border-radius:2vh; display:flex; align-items:center; justify-content:center;
    font-size:4.5vh; color:#ccc; }
  .dpad .k.on { background:#4af; color:#fff; }
  #kU { left:10.75vw; top:0; }
  #kD { left:10.75vw; top:21.5vw; }
  #kL { left:0; top:10.75vw; }
  #kR { left:21.5vw; top:10.75vw; }

  /* ===== A/B 键：屏幕右侧斜排（B 在 A 左下） ===== */
  .ab .k { position:absolute; width:15vw; height:15vw; border-radius:50%;
    background:#2c2c2e; display:flex; align-items:center; justify-content:center;
    font-size:6vh; font-weight:bold; color:#ccc; }
  .ab .k.on { background:#e74c3c; color:#fff; }
  #kA { right:1.5vw; top:32vh; }    /* A 右上（靠右边缘） */
  #kB { right:16.5vw; top:56vh; }   /* B 左下（相对 A 斜下） */

  /* ===== START/SELECT：底部中央（上移避开手机浏览器地址栏挤压） ===== */
  .ms { position:absolute; bottom:12vh; left:50%; transform:translateX(-50%);
    display:flex; gap:3vw; z-index:2; }
  .ms .k { padding:1.6vh 4vw; background:#2c2c2e; border-radius:3vh;
    font-size:2.8vh; color:#ccc; }
  .ms .k.on { background:#4af; color:#fff; }
</style>
</head>
<body>
  <div id="bar">
    <span id="status">已连接</span>
    <span>
      <button onclick="showRoms()">游戏库</button>
    </span>
  </div>
  <div class="dpad">
    <div class="k" id="kU" data-key="UP">▲</div>
    <div class="k" id="kD" data-key="DOWN">▼</div>
    <div class="k" id="kL" data-key="LEFT">◀</div>
    <div class="k" id="kR" data-key="RIGHT">▶</div>
  </div>
  <div class="ab">
    <div class="k" id="kB" data-key="B">B</div>
    <div class="k" id="kA" data-key="A">A</div>
  </div>
  <div class="ms">
    <div class="k" data-key="SELECT">SELECT</div>
    <div class="k" data-key="START">START</div>
  </div>

<script>
// 禁用文本选中和长按菜单（防止按键文字被选中）
document.addEventListener('selectstart', e => e.preventDefault());
document.addEventListener('contextmenu', e => e.preventDefault());
document.addEventListener('gesturestart', e => e.preventDefault());

// 按键按下/抬起都实时推给眼镜（touchstart/touchend，支持多指）
const keys = document.querySelectorAll('.k[data-key]');
function send(key, action) {
  fetch('/key', { method:'POST', body: JSON.stringify({key, action}) }).catch(()=>{});
}
keys.forEach(k => {
  const key = k.dataset.key;
  k.addEventListener('touchstart', e => { e.preventDefault(); k.classList.add('on'); send(key,'down'); });
  k.addEventListener('touchend',   e => { e.preventDefault(); k.classList.remove('on'); send(key,'up'); });
  k.addEventListener('touchcancel',e => { k.classList.remove('on'); send(key,'up'); });
  // 鼠标调试
  k.addEventListener('mousedown', () => { k.classList.add('on'); send(key,'down'); });
  k.addEventListener('mouseup',   () => { k.classList.remove('on'); send(key,'up'); });
});

// 游戏库弹层：上传/删除 ROM
async function showRoms() {
  const list = await (await fetch('/api/roms')).json();
  let html = '<b>游戏库 (' + list.length + ')</b><br><br>';
  list.forEach(r => {
    html += r.title + ' <button onclick="delRom(\'' + encodeURIComponent(r.file) + '\')">删除</button><br>';
  });
  html += '<br><input type="file" id="romFile" accept=".nes">';
  html += '<button onclick="uploadRom()">上传</button>';
  const w = window.open('', '_blank', 'width=360,height=480');
  w.document.write('<meta charset="utf-8"><body style="background:#111;color:#eee;font-family:sans-serif;padding:16px">' + html + '</body>');
  w.delRom = async f => { await fetch('/delete/' + f, {method:'POST'}); w.close(); showRoms(); };
  w.uploadRom = async () => {
    const f = w.document.getElementById('romFile').files[0];
    if (!f) return;
    const fd = new FormData(); fd.append('file', f, f.name);
    await fetch('/upload', {method:'POST', body: fd});
    w.close(); showRoms();
  };
}
</script>
</body>
</html>
""".trimIndent()
}
