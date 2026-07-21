package com.risenav.rokid.fc

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * 极简 WebSocket 服务端通道（RFC6455 子集，零依赖手写）。
 *
 * 手柄页通过 ws:// 建立持久连接后，按键以文本帧 "down:UP" / "up:A" 实时推送。
 * 单一连接、无 HTTP 请求头开销、天然有序、无浏览器并发连接数限制——
 * 解决连续按键时 HTTP 排队/乱序/阻塞问题，延迟降至 <2ms。
 *
 * 只实现手柄场景所需的最小子集：
 *   - 握手（Sec-WebSocket-Accept）
 *   - 解析客户端文本帧（带掩码）
 *   - 不发送任何帧给客户端（单向：手机 → 眼镜）
 */
object WsKeyChannel {

    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /**
     * 判断一个 HTTP 请求头是否是 WebSocket 升级请求。
     */
    fun isWebSocketRequest(headerText: String): Boolean {
        val l = headerText.lowercase()
        return l.contains("upgrade: websocket") && l.contains("sec-websocket-key")
    }

    /**
     * 完成 WebSocket 握手，然后循环读帧直到连接关闭。
     * 每个文本帧回调 onFrame(payload)。
     */
    fun handle(headerText: String, input: InputStream, output: OutputStream, onFrame: (String) -> Unit) {
        try {
            val key = Regex("(?i)sec-websocket-key:\\s*(\\S+)")
                .find(headerText)?.groupValues?.get(1) ?: return
            val accept = sha1Base64(key + WS_GUID)
            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
            output.write(resp.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            Log.d("WsKey", "websocket established")

            // 循环读帧
            while (true) {
                val payload = readFrame(input) ?: break
                if (payload.isNotEmpty()) onFrame(payload)
            }
        } catch (e: Exception) {
            Log.d("WsKey", "ws closed: ${e.message}")
        }
    }

    /**
     * 读一个 WebSocket 帧，返回文本 payload；连接关闭/出错返回 null。
     * 客户端帧必带掩码（RFC6455）。只处理 text(0x1)/close(0x8)/ping(0x9)/pong(0xA)。
     */
    private fun readFrame(input: InputStream): String? {
        // 前两字节：FIN+opcode, MASK+len
        val b0 = input.read()
        val b1 = input.read()
        if (b0 < 0 || b1 < 0) return null
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()

        // 扩展长度
        if (len == 126L) {
            len = ((input.read() shl 8) or input.read()).toLong()
        } else if (len == 127L) {
            len = 0
            for (i in 0 until 8) len = (len shl 8) or input.read().toLong()
        }
        if (len > 1_000_000) return null   // 异常长度防 OOM

        // 掩码 key（客户端帧必有）
        val mask = if (masked) ByteArray(4).also { readFully(input, it) } else null

        // payload
        val payload = ByteArray(len.toInt())
        readFully(input, payload)
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }

        return when (opcode) {
            0x1 -> String(payload, Charsets.UTF_8)   // text
            0x8 -> null                              // close → 结束
            0x9 -> ""                                // ping（不回 pong，单向场景可忽略）
            0xA -> ""                                // pong
            else -> ""                               // 其他忽略
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
    }

    private fun sha1Base64(s: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.ISO_8859_1))
        return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }
}
