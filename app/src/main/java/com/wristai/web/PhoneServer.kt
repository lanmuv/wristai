package com.wristai.web

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * 给手机用的临时网页，开着二维码时才有。网址里带随机串，只有扫到码的人能打开；[close] 以后立即失效。
 * 只有一个页面和一个提交口，手表上已有的密钥和内容都不会发出去。局域网里是明文，所以界面上要说明在自己家的 Wi-Fi 里用。
 */
class PhoneServer(
    private val host: InetAddress,
    private val page: () -> String,
    /** 在后台线程调用，返回给手机看的一句话。抛出异常时把原因告诉手机 */
    private val onPost: (name: String, body: InputStream) -> String,
) : Closeable {
    private val key = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val server = ServerSocket(0, 8, host)
    private val slots = Semaphore(4)

    val url = "http://${host.hostAddress}:${server.localPort}/$key"

    fun open() = apply {
        thread(isDaemon = true, name = "phone-page") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                // 关闭的那一刻还可能接到一个连接，不能再答复
                if (server.isClosed || !slots.tryAcquire()) { socket.close(); continue }
                thread(isDaemon = true, name = "phone-page-request") {
                    try {
                        socket.use(::serve)
                    } catch (_: IOException) {
                        // 手机走开了
                    } finally {
                        slots.release()
                    }
                }
            }
        }
    }

    override fun close() = server.close()

    private fun serve(socket: Socket) {
        socket.soTimeout = 20_000
        val input = BufferedInputStream(socket.getInputStream())
        val lines = readHead(input) ?: return
        if (server.isClosed) return
        val request = lines.first().split(' ')
        if (request.size < 3) return
        val (method, target) = request
        val path = target.substringBefore('?')
        fun reply(code: String, type: String, body: String) {
            val bytes = body.toByteArray()
            socket.getOutputStream().run {
                write(
                    ("HTTP/1.1 $code\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\n" +
                        "Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray(),
                )
                write(bytes)
                flush()
            }
        }
        if (path != "/$key") {
            return reply("404 Not Found", "text/html", "<meta name=viewport content='width=device-width'><h3>页面已失效</h3><p>请在手表上重新打开，再扫一次码。</p>")
        }
        when (method) {
            "GET" -> reply("200 OK", "text/html", page())
            "POST" -> {
                val length = lines.firstOrNull { it.startsWith("content-length:", true) }?.substringAfter(':')?.trim()?.toLongOrNull()
                if (length == null || length !in 0..MAX_BODY) return reply("413 Payload Too Large", "application/json", answer(false, "文件太大，最多 ${MAX_BODY / 1024 / 1024} MB"))
                val name = URLDecoder.decode(target.substringAfter("?name=", ""), "UTF-8")
                val body = Limited(input, length)
                val (ok, text) = try {
                    true to onPost(name, body)
                } catch (e: Exception) {
                    false to (e.message ?: "没有成功")
                }
                // 没读完就关连接，手机收不到答复
                val rest = ByteArray(8192)
                while (body.read(rest) >= 0) Unit
                reply("200 OK", "application/json", answer(ok, text))
            }
            else -> reply("405 Method Not Allowed", "text/plain", "")
        }
    }

    private fun answer(ok: Boolean, text: String) = buildJsonObject { put("ok", JsonPrimitive(ok)); put("text", JsonPrimitive(text)) }.toString()

    private fun readHead(input: InputStream): List<String>? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0 || head.length > 16_384) return null
            head.append(c.toChar())
        }
        return head.trim().split("\r\n")
    }

    /** 只能读到这次请求的内容为止 */
    private class Limited(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            return super.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }

        override fun close() = Unit
    }

    companion object {
        private const val MAX_BODY = 30L * 1024 * 1024

        /** 手机连得到的地址。手表没连 Wi-Fi（只走手机蓝牙或流量）时是 null */
        fun address(context: Context): InetAddress? {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val networks = runCatching { @Suppress("DEPRECATION") manager.allNetworks.toList() }.getOrDefault(emptyList())
            val wifi = networks.firstOrNull { n ->
                manager.getNetworkCapabilities(n)?.let {
                    (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                } == true
            }
            manager.getLinkProperties(wifi ?: return hotspot())?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }?.let { return it }
            return hotspot()
        }

        private fun hotspot(): InetAddress? = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && (it.name.startsWith("wlan") || it.name.startsWith("ap")) }
                .flatMap { it.inetAddresses.asSequence() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }.getOrNull()
    }
}
