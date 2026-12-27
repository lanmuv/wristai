package com.wristai.web

import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.web.EngineInstaller.ApkFile
import com.wristai.web.EngineInstaller.Manifest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class EngineInstallerTest {
    private val server = MockWebServer().apply { start() }
    private val part = File.createTempFile("engine", ".part")
    private val data = ByteArray(200_000) { (it * 31).toByte() }
    private val client = OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build()

    @After fun tearDown() {
        server.shutdown()
        part.delete()
    }

    private fun fetch(vararg paths: String = arrayOf("/a.apk")) = runBlocking {
        EngineInstaller.fetchAll(paths.map { server.url(it).toString() }, part, data.size.toLong(), {}, retryDelay = 1, client = client)
    }

    private fun body(from: Int = 0) = Buffer().write(data, from, data.size - from)

    /** 下到一半断开、又一次连上却没有数据：接着已有的部分下完 */
    @Test fun resumesAfterDisconnectAndStall() {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            var n = 0
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val from = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                val r = MockResponse().setResponseCode(if (from > 0) 206 else 200).setBody(body(from))
                return when (n++) {
                    0 -> r.setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    1 -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    else -> r
                }
            }
        }
        fetch()
        assertArrayEquals(data, part.readBytes())
        assertEquals(3, server.requestCount)
    }

    /** GitHub 下到一半连不上了：换备用地址，从断开的地方接着下 */
    @Test fun continuesFromBackup() {
        val ranges = mutableListOf<String?>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            var n = 0
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.path == "/backup.apk") {
                    val range = request.getHeader("Range").also(ranges::add)
                    val from = range!!.removePrefix("bytes=").removeSuffix("-").toInt()
                    return MockResponse().setResponseCode(206).setBody(body(from))
                }
                return if (n++ == 0) MockResponse().setBody(body()).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                else MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        fetch("/github.apk", "/backup.apk")
        assertArrayEquals(data, part.readBytes())
        assertEquals(1, ranges.size)
    }

    /** GitHub 正常时不能去碰备用地址 */
    @Test fun leavesBackupAloneWhenFirstWorks() {
        server.enqueue(MockResponse().setBody(body()))
        fetch("/github.apk", "/backup.apk")
        assertEquals(1, server.requestCount)
        assertEquals("/github.apk", server.takeRequest().path)
    }

    /** 服务器不支持续传、从头给时不能接在后面 */
    @Test fun restartsWhenRangeIsIgnored() {
        part.writeBytes(ByteArray(1000) { 7 })
        server.enqueue(MockResponse().setBody(body()))
        fetch()
        assertArrayEquals(data, part.readBytes())
    }

    @Test fun oversizedBodyIsRejected() {
        server.enqueue(MockResponse().setBody(Buffer().write(data).write(data)))
        assertThrows(LlmException::class.java) { fetch() }
        assertEquals(0L, part.length())
    }

    @Test fun picksPreferredAbiAndRejectsBadManifest() {
        val sha = "a".repeat(64)
        val json = """{"versionCode":1,"versionName":"1.0","files":{"armeabi-v7a":{"apk":"a32.apk","sha256":"$sha","size":10},
            "arm64-v8a":{"apk":"a64.apk","sha256":"$sha","size":20}},"notes":"n"}"""
        val m = Http.json.decodeFromString(Manifest.serializer(), json)
        assertEquals("a64.apk", EngineInstaller.pick(m, listOf("arm64-v8a", "armeabi-v7a")).file.apk)
        assertEquals("a32.apk", EngineInstaller.pick(m, listOf("armeabi-v7a")).file.apk)
        assertThrows(LlmException::class.java) { EngineInstaller.pick(m, listOf("x86")) }
        for (bad in listOf(ApkFile("../a.apk", sha, 1), ApkFile("a.apk", "", 1), ApkFile("a.apk", sha, 0), ApkFile("a.apk", sha, 1L shl 40)))
            assertThrows(LlmException::class.java) { EngineInstaller.pick(m.copy(files = mapOf("x86" to bad)), listOf("x86")) }
    }
}
