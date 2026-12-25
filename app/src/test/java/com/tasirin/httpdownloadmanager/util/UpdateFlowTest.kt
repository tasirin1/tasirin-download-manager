package com.tasirin.httpdownloadmanager.util

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Alur UI unduh update langsung (keputusan owner 2026-12-25). */
class UpdateFlowTest {

    @Test
    fun `keputusan tempel ulang sesi sesudah rotasi`() {
        // Ekspektasi port Python 1:1 port-2630.py (9 kasus OK).
        val downloading = UpdateFlow.SessionPhase.DOWNLOADING
        val ready = UpdateFlow.SessionPhase.READY
        val failed = UpdateFlow.SessionPhase.FAILED
        assertEquals(
            UpdateFlow.AttachAction.SHOW_PROGRESS,
            UpdateFlow.attachAction(downloading, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.IGNORE,
            UpdateFlow.attachAction(downloading, true, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_OFFER,
            UpdateFlow.attachAction(ready, false, true, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, true, 11, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, true, 12, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_OFFER,
            UpdateFlow.attachAction(ready, true, true, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_FAILURE,
            UpdateFlow.attachAction(failed, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_FAILURE,
            UpdateFlow.attachAction(failed, true, false, 10, 11)
        )
    }

    @Test
    fun `apk cache dibuat terbaca installer android enam`() {
        val dir = Files.createTempDirectory("update-flow").toFile()
        try {
            val apk = File(dir, "update-1.apk").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setReadable(false, false)
            }
            assertTrue(UpdateFlow.makeInstallerReadable(apk))
            val perms = Files.getPosixFilePermissions(apk.toPath())
            assertTrue(PosixFilePermission.OTHERS_READ in perms)
            val dirPerms = Files.getPosixFilePermissions(dir.toPath())
            assertTrue(PosixFilePermission.OTHERS_EXECUTE in dirPerms)
        } finally {
            dir.deleteRecursively()
        }
    }
}
