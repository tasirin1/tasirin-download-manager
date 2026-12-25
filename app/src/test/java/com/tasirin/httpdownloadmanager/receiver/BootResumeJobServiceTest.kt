package com.tasirin.httpdownloadmanager.receiver

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plafon reschedule job autostart boot (issue #2549). */
class BootResumeJobServiceTest {

    @Test
    fun `kegagalan di bawah plafon dijadwal ulang, di plafon menyerah`() {
        assertTrue(bootResumeShouldReschedule(1))
        assertTrue(bootResumeShouldReschedule(BOOT_RESUME_MAX_ATTEMPTS - 1))
        assertFalse(bootResumeShouldReschedule(BOOT_RESUME_MAX_ATTEMPTS))
        assertFalse(bootResumeShouldReschedule(BOOT_RESUME_MAX_ATTEMPTS + 1))
    }

    @Test
    fun `wiring penghitung persisten dan backoff eksplisit`() {
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/receiver/BootResumeJobService.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("BootResumeJobService.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(src.contains("recordFailedAttempt(context)"))
        assertTrue(src.contains("bootResumeShouldReschedule(attempts)"))
        assertTrue(src.contains("setBackoffCriteria"))
        // Tak ada lagi reschedule tanpa syarat dari kegagalan start.
        assertFalse(src.contains("jobFinished(params, started.isFailure)"))
    }

    @Test
    fun `commit penghitung gagal memaksa plafon (issue 2565)`() {
        // Ekspektasi dibuktikan port Python 1:1 (port_2565_boot.py):
        // commit sukses mencatat nilai apa adanya, commit gagal
        // memaksa plafon agar pemanggil menyerah (fail-closed).
        assertEquals(1, bootResumeRecordedAttempt(1, true))
        assertEquals(4, bootResumeRecordedAttempt(4, true))
        assertEquals(
            BOOT_RESUME_MAX_ATTEMPTS, bootResumeRecordedAttempt(1, false)
        )
        assertTrue(bootResumeShouldReschedule(bootResumeRecordedAttempt(4, true)))
        assertFalse(bootResumeShouldReschedule(bootResumeRecordedAttempt(1, false)))
    }

    @Test
    fun `onStopJob ikut menagih plafon percobaan (issue 2565)`() {
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/receiver/BootResumeJobService.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("BootResumeJobService.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        // Tak ada lagi onStopJob yang selalu minta reschedule
        // tanpa menagih penghitung persisten.
        assertFalse(
            src.contains(
                "override fun onStopJob(params: JobParameters?): Boolean = true"
            )
        )
        assertTrue(src.contains("recordFailedAttempt(applicationContext)"))
        assertTrue(src.contains("bootResumeRecordedAttempt(next, committed)"))
    }
}
