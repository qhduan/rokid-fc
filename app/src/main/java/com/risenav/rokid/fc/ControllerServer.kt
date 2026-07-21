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

    /**
     * 处理客户端连接（支持 HTTP keep-alive）。
     * 同一 TCP 连接循环处理多个请求，浏览器复用连接，
     * 按键事件无需每次重新握手，显著降低手柄延迟。
     */
    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 60_000   // keep-alive 空闲 60s 后断开
            socket.tcpNoDelay = true    // 禁 Nagle，按键小数据包立即发送不等待
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            // keep-alive 循环：同连接处理多请求直到客户端断开/超时
            while (running) {
                val raw = readRequest(input) ?: break   // 读不到/连接关闭则退出
                val headerEnd = indexOf(raw, "\r\n\r\n".toByteArray())
                if (headerEnd < 0) break

                val headerText = String(raw, 0, headerEnd, Charsets.ISO_8859_1)

                // WebSocket 升级请求：手柄按键走持久连接，最低延迟
                if (WsKeyChannel.isWebSocketRequest(headerText)) {
                    socket.soTimeout = 0   // WS 长连接，无读超时
                    WsKeyChannel.handle(headerText, input, output) { payload ->
                        handleWsKey(payload)
                    }
                    return   // WS 关闭后结束此连接
                }

                val lines = headerText.split("\r\n")
                val parts = lines.firstOrNull()?.split(" ") ?: break
                if (parts.size < 2) break
                val method = parts[0]
                val path = java.net.URLDecoder.decode(parts[1], "UTF-8")
                val body = raw.copyOfRange(headerEnd + 4, raw.size)

                // 客户端要求 close 则处理完断开
                val wantClose = lines.any { it.lowercase() == "connection: close" }

                routeRequest(method, path, body, output)
                output.flush()

                if (wantClose) break
            }
        } catch (e: Exception) {
            // 客户端断开/超时属正常，不报错
        } finally {
            try { socket.close() } catch (e: Exception) { }
        }
    }

    /** 路由单个请求到对应处理器 */
    private fun routeRequest(method: String, path: String, body: ByteArray, output: java.io.OutputStream) {
        when {
            method == "GET" && path == "/" ->
                sendResponse(output, 200, "text/html; charset=utf-8", libraryPage().toByteArray(Charsets.UTF_8))
            method == "GET" && path == "/gamepad" ->
                sendResponse(output, 200, "text/html; charset=utf-8", gamepadPage().toByteArray(Charsets.UTF_8))
            method == "GET" && path == "/library" ->
                sendResponse(output, 200, "text/html; charset=utf-8", libraryPage().toByteArray(Charsets.UTF_8))
            method == "GET" && path == "/api/roms" -> sendJson(output, romsJson())
            method == "POST" && path == "/key" -> handleKey(body, output)
            method == "POST" && path.startsWith("/volume/") ->
                handleVolume(path.removePrefix("/volume/"), output)
            method == "POST" && path.startsWith("/state/") ->
                handleState(path.removePrefix("/state/"), output)
            method == "POST" && path == "/upload" -> handleUpload(body, output)
            method == "POST" && path.startsWith("/delete/") ->
                handleDelete(path.removePrefix("/delete/"), output)
            else -> sendResponse(output, 404, "text/plain", "not found".toByteArray())
        }
    }

    private fun readRequest(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var headerEnd = -1
        var contentLength = 0
        while (true) {
            val n = try { input.read(chunk) } catch (e: Exception) { -1 }
            if (n <= 0) break
            buffer.write(chunk, 0, n)
            val data = buffer.toByteArray()

            if (headerEnd < 0) {
                headerEnd = indexOf(data, "\r\n\r\n".toByteArray())
                if (headerEnd >= 0) {
                    // 解析 Content-Length（GET 无 body 时为 0）
                    val ht = String(data, 0, headerEnd, Charsets.ISO_8859_1)
                    contentLength = ht.split("\r\n")
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    // GET/无 body：读到 headers 结束即可返回，不必等更多数据
                    if (contentLength == 0) return data
                }
            }
            // 有 body：读满 headers + contentLength 才返回
            if (headerEnd >= 0 && data.size >= headerEnd + 4 + contentLength) return data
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

    /** 音量键回调（由 MainActivity 提供，调系统音量） */
    var onVolume: ((direction: String) -> Unit)? = null

    /** 即时存档/读档回调（由 MainActivity 提供，操作模拟器），返回是否成功 */
    var onState: ((action: String) -> Boolean)? = null

    private fun handleVolume(direction: String, output: java.io.OutputStream) {
        when (direction) {
            "up", "down" -> {
                onVolume?.invoke(direction)
                sendJson(output, "{\"ok\":true}")
            }
            else -> sendJson(output, "{\"ok\":false}")
        }
    }

    private fun handleState(action: String, output: java.io.OutputStream) {
        when (action) {
            "save", "load" -> {
                val ok = onState?.invoke(action) ?: false
                sendJson(output, "{\"ok\":$ok,\"action\":\"$action\"}")
            }
            else -> sendJson(output, "{\"ok\":false}")
        }
    }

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

    /** WebSocket 按键帧处理："down:UP" / "up:A" 格式，直接注入不等响应 */
    private fun handleWsKey(payload: String) {
        val idx = payload.indexOf(':')
        if (idx <= 0) return
        val action = payload.substring(0, idx)
        val key = payload.substring(idx + 1)
        onKeyEvent(key, action)
    }

    private fun handleKey(body: ByteArray, output: java.io.OutputStream) {
        // 先注入按键（不等响应写出），最小化延迟
        val json = String(body, Charsets.UTF_8)
        val key = Regex("\"key\"\\s*:\\s*\"(\\w+)\"").find(json)?.groupValues?.get(1)
        val action = Regex("\"action\"\\s*:\\s*\"(\\w+)\"").find(json)?.groupValues?.get(1)
        if (key != null && action != null) {
            onKeyEvent(key, action)
        }
        // 极简响应（204 无 body，最少字节数最快返回）
        sendNoContent(output)
    }

    /** 204 No Content：按键确认的极简响应（无响应体，减少传输与解析） */
    private fun sendNoContent(output: java.io.OutputStream) {
        val head = "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.flush()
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
        // 禁缓存（页面改动即生效）+ keep-alive（复用连接降低按键延迟）
        val head = "HTTP/1.1 $code $status\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nCache-Control: no-cache, no-store, must-revalidate\r\nPragma: no-cache\r\nExpires: 0\r\nConnection: keep-alive\r\n\r\n"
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
<meta name="viewport" content="width=device-width, initial-scale=1, user-scalable=no, viewport-fit=cover">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<title>FC 手柄</title>
<style>
  * { box-sizing:border-box; -webkit-tap-highlight-color:transparent;
    -webkit-user-select:none; -moz-user-select:none; -ms-user-select:none; user-select:none;
    -webkit-touch-callout:none; margin:0; padding:0; }
  html,body { height:100%; background:#0a0a0c; color:#eee; font-family:sans-serif;
    overflow:hidden; touch-action:none; }
  body { position:relative; height:100vh; }
  svg { display:block; }

  /* 全屏手柄：仅左上角一个小返回入口，无顶栏 */
  #exit { position:absolute; top:2vh; left:3vw; z-index:2;
    background:rgba(28,28,32,.6); border:1px solid #333; color:#999;
    border-radius:50%; width:5vh; height:5vh; display:flex;
    align-items:center; justify-content:center; text-decoration:none;
    font-size:2.4vh; }
  #exit:active { background:#3a6df0; color:#fff; }

  /* ===== 音量键 + 存档键：顶部正中央（两行） ===== */
  .vol { position:absolute; top:2vh; left:50%; transform:translateX(-50%);
    display:flex; flex-direction:column; align-items:center; gap:1.4vh; z-index:2; }
  .vol .row { display:flex; gap:3vw; }
  .vol .k { width:16vw; height:12vh; background:#1c1c20; border:1px solid #333;
    border-radius:1.6vh; display:flex; align-items:center; justify-content:center;
    transition:background .1s; font-size:3.4vh; color:#bbb; }
  .vol .k svg { width:4.5vh; height:4.5vh; fill:#bbb; }
  .vol .k:active { background:#3a6df0; border-color:#3a6df0; color:#fff; }
  .vol .k:active svg { fill:#fff; }

  /* ===== 十字键：统一圆角方块 + 白色箭头 icon（贴左边缘 2vw） ===== */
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
  #kA { right:2vw; top:30vh; }    /* A 贴右边缘 2vw */
  #kB { right:10vw; top:56vh; }   /* B 在 A 左下，保持斜排（右移） */

  /* ===== START/SELECT：胶囊（加高） ===== */
  .ms { position:absolute; bottom:12vh; left:50%; transform:translateX(-50%);
    display:flex; gap:3vw; z-index:2; }
  .ms .k { padding:3.2vh 4.5vw; background:#1c1c20; border:1px solid #333;
    border-radius:4vh; font-size:3vh; color:#bbb; letter-spacing:1px;
    transition:background .1s; }
  .ms .k.on { background:#3a6df0; border-color:#3a6df0; color:#fff; }
</style>
</head>
<body>
  <a id="exit" href="/" title="返回游戏库">✕</a>

  <!-- 音量键 + 存档键：顶部正中央（两行） -->
  <div class="vol">
    <div class="row">
      <div class="k" id="volDown" title="音量减">
        <svg viewBox="0 0 24 24"><path d="M3 9v6h4l5 5V4L7 9H3zm13.5 3h5v-1.5h-5V12z" transform="translate(0,-1)"/></svg>
      </div>
      <div class="k" id="volUp" title="音量加">
        <svg viewBox="0 0 24 24"><path d="M3 9v6h4l5 5V4L7 9H3zm13.5 3A4.5 4.5 0 0 0 14 8v8a4.5 4.5 0 0 0 2.5-4zM14 3.2v2.1c2.9.9 5 3.5 5 6.7s-2.1 5.8-5 6.7v2.1c4-.9 7-4.5 7-8.8s-3-7.9-7-8.8z" transform="translate(0,-1)"/></svg>
      </div>
    </div>
    <div class="row">
      <div class="k" id="stateSave" title="即时存档">存档</div>
      <div class="k" id="stateLoad" title="即时读档">读档</div>
    </div>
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

// 尝试进入全屏（隐藏地址栏）。浏览器要求用户手势触发，
// 首次点击页面任意处时请求全屏；失败静默忽略（部分浏览器不支持）。
let fullscreenTried = false;
function tryFullscreen() {
  if (fullscreenTried) return;
  fullscreenTried = true;
  const el = document.documentElement;
  const req = el.requestFullscreen || el.webkitRequestFullscreen || el.msRequestFullscreen;
  if (req) { try { req.call(el).catch(()=>{}); } catch(e) {} }
}
document.addEventListener('touchstart', tryFullscreen, { once: true });
document.addEventListener('mousedown', tryFullscreen, { once: true });

// 音量键：点击调系统音量（不经 /key，走 /volume）
function vol(dir) {
  fetch('/volume/' + dir, { method:'POST' }).catch(()=>{});
}
document.getElementById('volUp').addEventListener('touchstart', e => { e.preventDefault(); vol('up'); });
document.getElementById('volDown').addEventListener('touchstart', e => { e.preventDefault(); vol('down'); });
document.getElementById('volUp').addEventListener('mousedown', () => vol('up'));
document.getElementById('volDown').addEventListener('mousedown', () => vol('down'));

// 即时存档/读档（带视觉反馈：成功绿闪，失败红闪）
async function state(action, el) {
  try {
    const r = await fetch('/state/' + action, { method:'POST' });
    const d = await r.json();
    flash(el, d.ok);
  } catch(e) { flash(el, false); }
}
function flash(el, ok) {
  const color = ok ? '#4caf50' : '#e04a3a';
  el.style.background = color;
  el.style.borderColor = color;
  setTimeout(() => { el.style.background = ''; el.style.borderColor = ''; }, 400);
}
document.getElementById('stateSave').addEventListener('touchstart', e => { e.preventDefault(); state('save', e.target); });
document.getElementById('stateLoad').addEventListener('touchstart', e => { e.preventDefault(); state('load', e.target); });
document.getElementById('stateSave').addEventListener('mousedown', e => state('save', e.target));
document.getElementById('stateLoad').addEventListener('mousedown', e => state('load', e.target));

// ===== WebSocket 按键通道：单一持久连接，零等待、有序、无并发限制 =====
let ws = null;
let wsQueue = [];   // 连接建立前暂存的按键
function connectWs() {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  ws = new WebSocket(proto + '//' + location.host + '/ws');
  ws.onopen = () => {
    // 发出连接前排队的按键
    wsQueue.forEach(m => ws.send(m));
    wsQueue = [];
    setStatus(true);
  };
  ws.onclose = () => {
    setStatus(false);
    // 断线自动重连（1.5s 后）
    setTimeout(connectWs, 1500);
  };
  ws.onerror = () => { try { ws.close(); } catch(e) {} };
}
function setStatus(ok) {
  // 连接状态指示（左上角 exit 按钮变色）
  const exit = document.getElementById('exit');
  if (exit) exit.style.borderColor = ok ? '#4caf50' : '#e04a3a';
}
function send(key, action) {
  const msg = action + ':' + key;
  if (ws && ws.readyState === 1) {
    ws.send(msg);           // 已连接：立即发，无延迟
  } else {
    wsQueue.push(msg);      // 未连接：排队等 onopen
  }
}
connectWs();

const keys = document.querySelectorAll('.k[data-key]');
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

  /* 进入手柄模式：大按钮，醒目 */
  .gamepad-btn { display:block; background:#3a6df0; color:#fff; text-align:center;
    padding:18px; border-radius:14px; font-size:19px; font-weight:bold;
    text-decoration:none; margin-bottom:20px; letter-spacing:1px; }
  .gamepad-btn:active { background:#2a5df0; }
</style>
</head>
<body>
  <h1>🎮 游戏库管理</h1>
  <div class="sub">上传的 .nes 游戏会同步到眼镜</div>

  <a class="gamepad-btn" href="/gamepad">🕹 进入手柄模式</a>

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
