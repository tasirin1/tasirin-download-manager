package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Jangkar kanonikal induk klaim final (issue #2290). */
class FinalClaimAnchorTest {

    @Test
    fun `entri berjangkar terurai persis walau path dan induk memuat pemisah`() {
        val entry = StoragePrefs.makeFinalClaimEntry(
            "/a/b|film.mp4", "/a/b", 123L
        )
        assertEquals("/a/b|film.mp4", StoragePrefs.finalClaimPathOf(entry))
        assertEquals("/a/b", StoragePrefs.finalClaimParentCanonOf(entry))
        val colon = StoragePrefs.makeFinalClaimEntry("/x:y/f.mp4", "/x:y", 5L)
        assertEquals("/x:y/f.mp4", StoragePrefs.finalClaimPathOf(colon))
        assertEquals("/x:y", StoragePrefs.finalClaimParentCanonOf(colon))
    }

    @Test
    fun `entri warisan tanpa jangkar terurai path saja`() {
        assertEquals("/a/f|b.mp4", StoragePrefs.finalClaimPathOf("/a/f|b.mp4|99"))
        assertNull(StoragePrefs.finalClaimParentCanonOf("/a/f|b.mp4|99"))
    }
}
