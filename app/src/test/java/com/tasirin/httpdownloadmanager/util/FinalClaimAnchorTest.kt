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
    fun `entri ter-encode utuh walau path dan induk ber-newline`() {
        // Issue #2540; ekspektasi port Python 1:1 (/tmp/port_2540.py).
        val entry = StoragePrefs.makeFinalClaimEntry(
            "/a/b\nc/film.mp4", "/a/b\nc", 99L
        )
        assertEquals(false, entry.contains('\n'))
        assertEquals("/a/b\nc/film.mp4", StoragePrefs.finalClaimPathOf(entry))
        assertEquals("/a/b\nc", StoragePrefs.finalClaimParentCanonOf(entry))
        val space = StoragePrefs.makeFinalClaimEntry(
            "/a/ spasi/f.mp4", "/a/ spasi", 99L
        )
        assertEquals("/a/ spasi/f.mp4", StoragePrefs.finalClaimPathOf(space))
        assertEquals("/a/ spasi", StoragePrefs.finalClaimParentCanonOf(space))
    }

    @Test
    fun `panjang induk korup tidak melempar (issue 3064)`() {
        // Overflow Int dan panjang negatif dari entri rusak
        // jatuh ke bentuk tanpa jangkar, bukan indeks negatif.
        assertEquals(
            "u:2147483647:x|y",
            StoragePrefs.finalClaimPathOf("u:2147483647:x|y|123")
        )
        assertNull(
            StoragePrefs.finalClaimParentCanonOf("u:2147483647:x|y|123")
        )
        assertEquals(
            "u:-5:x|y",
            StoragePrefs.finalClaimPathOf("u:-5:x|y|123")
        )
        assertNull(StoragePrefs.finalClaimParentCanonOf("u:-5:x|y|123"))
    }

    @Test
    fun `entri warisan tanpa jangkar terurai path saja`() {
        assertEquals("/a/f|b.mp4", StoragePrefs.finalClaimPathOf("/a/f|b.mp4|99"))
        assertNull(StoragePrefs.finalClaimParentCanonOf("/a/f|b.mp4|99"))
    }
}
