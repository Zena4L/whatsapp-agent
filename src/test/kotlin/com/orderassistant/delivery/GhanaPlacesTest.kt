package com.orderassistant.delivery

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.api.Test

/** P D.6: the bundled Ghana places list read the way customers write places. */
class GhanaPlacesTest {
    private val places = GhanaPlaces.default

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "Takoradi|Western",
            "takoradi|Western",
            "Takradi|Western",          // spelling slip
            "Kumasi|Ashanti",           // not the Kumasi villages in Volta or Central
            "Kumase|Ashanti",
            "Madina|Greater Accra",     // alternate name of Medina Estates, not Madina in Upper West
            "East Legon|Greater Accra", // hand-made neighbourhood list
            "Spintex road|Greater Accra",
            "Kumasi Adum|Ashanti",
            "Adum, Kumasi|Ashanti",
            "near Accra Mall|Greater Accra",
            "Osu|Greater Accra",
            "Sunyani|Bono",             // 2019 regions
            "Tamale|Northern",
            "Cape Coast|Central",
            "Ho|Volta",
            "Kumasi, Volta|Volta",      // a region named in the text decides between same-name places
            "Volta region|Volta",
            "somewhere in Ashanti|Ashanti",
        ],
    )
    fun `finds the region customers mean`(said: String, region: String) {
        assertEquals(region, places.lookup(said)?.region, said)
    }

    @Test
    fun `unknown text is not a place`() {
        assertNull(places.lookup("qwxzv plkjh"))
        assertNull(places.lookup(""))
    }

    @Test
    fun `exact mode ignores spelling slips`() {
        assertNull(places.lookup("Takradi", allowSpellingSlips = false))
        assertEquals("Western", places.lookup("Takoradi", allowSpellingSlips = false)?.region)
    }

    @Test
    fun `a pin becomes the nearest town, and its label reads back to the same region`() {
        val takoradi = places.nearest(4.8982, -1.7603)!!
        assertEquals("Western", takoradi.region)
        val kumasi = places.nearest(6.6885, -1.6244)!!
        assertEquals("Ashanti", kumasi.region)
        assertEquals(kumasi.region, places.lookup(kumasi.label)?.region)
    }

    @Test
    fun `labels show the region`() {
        assertEquals("Takoradi, Western", places.lookup("Takoradi")!!.label)
        assertEquals("Adum, Ashanti", places.lookup("Adum, Kumasi")!!.label)
        assertEquals("Adum, Ashanti", places.lookup("Kumasi Adum")!!.label)
        assertTrue(places.lookup("Volta region")!!.isRegion)
        assertEquals("Volta Region", places.lookup("Volta region")!!.label)
    }
}
