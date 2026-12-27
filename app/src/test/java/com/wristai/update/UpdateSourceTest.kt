package com.wristai.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class UpdateSourceTest {
    @Test fun githubComesFirst() {
        for (source in listOf(UpdateSource.APP, UpdateSource.ENGINE)) {
            val all = listOf(source.manifestUrls(), source.apkUrls("1.3", "a.apk"))
            for (urls in all) {
                assertEquals(2, urls.size)
                assertTrue(urls[0].startsWith("https://github.com/lanmuv/"))
                assertTrue(urls[1].startsWith("https://mumu."))
            }
        }
        assertEquals(
            "https://github.com/lanmuv/watch-web/releases/download/v1.3/a.apk",
            UpdateSource.ENGINE.apkUrls("1.3", "a.apk")[0],
        )
        assertEquals("https://github.com/lanmuv/wristai/releases/latest/download/latest.json", UpdateSource.APP.manifestUrls()[0])
    }

    /** 出错、内容解析不了都换下一个；取消时不能再去下一个 */
    @Test fun fallsBackOnlyOnFailure() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setBody("<html>请登录网络</html>"))
            server.enqueue(MockResponse().setBody("42"))
            val urls = listOf("/a", "/b").map { server.url(it).toString() }
            val value = runBlocking {
                firstWorking(urls) { url -> okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.body!!.string().toInt() } }
            }
            assertEquals(42, value)
        } finally {
            server.shutdown()
        }
        val tried = mutableListOf<String>()
        assertThrows(CancellationException::class.java) {
            runBlocking { firstWorking(listOf("a", "b")) { tried += it; throw CancellationException() } }
        }
        assertEquals(listOf("a"), tried)
        assertThrows(IOException::class.java) { runBlocking { firstWorking(listOf("a", "b")) { throw IOException(it) } } }
    }
}
