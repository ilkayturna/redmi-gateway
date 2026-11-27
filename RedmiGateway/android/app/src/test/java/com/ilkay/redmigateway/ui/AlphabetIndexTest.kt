package com.ilkay.redmigateway.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlphabetIndexTest {

    @Test
    fun turkishLettersMapToExactBuckets() {
        assertEquals("İ", AlphabetIndex.bucketFor("ilkay"))
        assertEquals("İ", AlphabetIndex.bucketFor("İlkay"))
        assertEquals("I", AlphabetIndex.bucketFor("ırmak"))
        assertEquals("I", AlphabetIndex.bucketFor("Irmak"))
        assertEquals("Ç", AlphabetIndex.bucketFor("çağla"))
        assertEquals("Ç", AlphabetIndex.bucketFor("Çağla"))
        assertEquals("G", AlphabetIndex.bucketFor("ğurur"))
        assertEquals("G", AlphabetIndex.bucketFor("Ğurur"))
        assertEquals("Ö", AlphabetIndex.bucketFor("ömer"))
        assertEquals("Ö", AlphabetIndex.bucketFor("Ömer"))
        assertEquals("Ş", AlphabetIndex.bucketFor("şule"))
        assertEquals("Ş", AlphabetIndex.bucketFor("Şule"))
        assertEquals("Ü", AlphabetIndex.bucketFor("ümit"))
        assertEquals("Ü", AlphabetIndex.bucketFor("Ümit"))
        assertEquals("A", AlphabetIndex.bucketFor("  ahmet"))
        assertEquals("Z", AlphabetIndex.bucketFor("Zeynep"))
    }

    @Test
    fun numericSymbolsAndBlankMapToHashBucket() {
        assertEquals("#", AlphabetIndex.bucketFor("05321234567"))
        assertEquals("#", AlphabetIndex.bucketFor("+90 532 123 4567"))
        assertEquals("#", AlphabetIndex.bucketFor("*123#"))
        assertEquals("#", AlphabetIndex.bucketFor(""))
        assertEquals("#", AlphabetIndex.bucketFor("   "))
    }

    @Test
    fun turkishOrderingSortsSpecialCharactersAndTrailingHashCorrectly() {
        val names = listOf(
            "05321234567",
            "Ümit",
            "Umut",
            "Şule",
            "Selin",
            "Ömer",
            "Okan",
            "İlkay",
            "Irmak",
            "Çağla",
            "Cem",
            "Ahmet",
        )
        val sorted = names.sortedWith { a, b -> AlphabetIndex.compareNames(a, b) }
        assertEquals(
            listOf(
                "Ahmet",
                "Cem",
                "Çağla",
                "Irmak",
                "İlkay",
                "Okan",
                "Ömer",
                "Selin",
                "Şule",
                "Umut",
                "Ümit",
                "05321234567",
            ),
            sorted,
        )
    }

    @Test
    fun targetPositionFallsBackToNearestAvailableLetter() {
        val sections = mapOf(
            "A" to 0,
            "Ç" to 4,
            "İ" to 9,
            "S" to 15,
        )

        // Exact matches
        assertEquals(0, AlphabetIndex.targetPosition("A", sections))
        assertEquals(4, AlphabetIndex.targetPosition("Ç", sections))
        assertEquals(9, AlphabetIndex.targetPosition("İ", sections))

        // Missing letter -> nearest following populated letter
        assertEquals(4, AlphabetIndex.targetPosition("B", sections))
        assertEquals(4, AlphabetIndex.targetPosition("C", sections))
        assertEquals(9, AlphabetIndex.targetPosition("I", sections))
        assertEquals(15, AlphabetIndex.targetPosition("K", sections))

        // Past last populated letter -> falls back to nearest preceding letter
        assertEquals(15, AlphabetIndex.targetPosition("Z", sections))
        assertEquals(15, AlphabetIndex.targetPosition("#", sections))

        // Empty map
        assertNull(AlphabetIndex.targetPosition("A", emptyMap()))
    }

    @Test
    fun avatarPaletteHandlesTurkishInitialsAndNumericFallback() {
        assertEquals("İ", AvatarPalette.initialLetter("ilkay"))
        assertEquals("I", AvatarPalette.initialLetter("ırmak"))
        assertEquals("Ş", AvatarPalette.initialLetter("şule"))
        assertNull(AvatarPalette.initialLetter("+90 532 123 4567"))
        assertNull(AvatarPalette.initialLetter("   "))
        assertNull(AvatarPalette.initialLetter(null))
        val idx = AvatarPalette.colorIndexFor("İlkay")
        assertTrue(idx in 0 until AvatarPalette.PALETTE_SIZE)
        assertEquals(idx, AvatarPalette.colorIndexFor("İlkay"))
        assertTrue(AlphabetIndex.LETTERS.size == 29)
    }
}
