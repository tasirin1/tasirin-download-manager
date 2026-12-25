package com.tasirin.httpdownloadmanager.util

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertTrue
import org.junit.Test

/** Alur UI unduh update langsung (keputusan owner 2026-12-25). */
class UpdateFlowTest {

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
