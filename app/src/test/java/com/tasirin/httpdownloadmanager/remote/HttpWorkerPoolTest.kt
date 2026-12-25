package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #2807: pool worker HTTP tak pernah di-shutdown (stop/start
 *  instance yang sama harus tetap aman), jadi satu-satunya jalan
 *  thread instance lama yang diganti saat ganti port bisa mati
 *  adalah kedaluwarsa thread inti saat menganggur. */
class HttpWorkerPoolTest {

    @Test
    fun `thread inti pool HTTP boleh kedaluwarsa saat menganggur`() {
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val start = src.indexOf("private val httpWorkerPool = ThreadPoolExecutor(")
        assertTrue("httpWorkerPool tidak ditemukan", start >= 0)
        val body = src.substring(start, src.indexOf("\n    /** AsyncRunner", start))
        assertTrue(body.contains("HTTP_WORKER_KEEP_ALIVE_MS, TimeUnit.MILLISECONDS"))
        assertTrue(body.contains("allowCoreThreadTimeOut(true)"))
        assertTrue(src.contains("HTTP_WORKER_KEEP_ALIVE_MS = 60_000L"))
    }
}
