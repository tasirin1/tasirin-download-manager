package com.tasirin.httpdownloadmanager.receiver

import com.tasirin.httpdownloadmanager.SourceLocator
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
}
