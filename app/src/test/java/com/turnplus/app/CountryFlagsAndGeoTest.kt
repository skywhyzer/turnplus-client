package com.turnplus.app

import com.turnplus.app.servers.GeoIpResolver
import com.turnplus.core.model.countryCodeToFlagEmoji
import com.turnplus.core.model.formatServerTitle
import com.turnplus.core.model.hasLeadingFlagEmoji
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CountryFlagsAndGeoTest {

    @Test
    fun countryCodeConvertsToFlagEmoji() {
        assertEquals("🇩🇪", countryCodeToFlagEmoji("de"))
        assertEquals("🇳🇱", countryCodeToFlagEmoji(" NL "))
        assertEquals("", countryCodeToFlagEmoji(""))
        assertEquals("", countryCodeToFlagEmoji("12"))
        assertEquals("", countryCodeToFlagEmoji("DEU"))
    }

    @Test
    fun formatServerTitlePrependsFlagWithoutDuplication() {
        assertEquals("🇩🇪 Frankfurt", formatServerTitle("Frankfurt", "DE"))
        assertEquals("🇩🇪 Frankfurt", formatServerTitle("🇩🇪 Frankfurt", "DE"))
        assertEquals("🇳🇱 191.44.109.217", formatServerTitle("", "nl", "191.44.109.217"))
        assertEquals("191.44.109.217", formatServerTitle("", "", "191.44.109.217"))
        assertTrue(hasLeadingFlagEmoji("🇩🇪 Server"))
        assertFalse(hasLeadingFlagEmoji("Frankfurt"))
    }

    @Test
    fun extractHostHandlesPortAndIpv6() {
        assertEquals("191.44.109.217", GeoIpResolver.extractHost("191.44.109.217:56000"))
        assertEquals("2001:db8::1", GeoIpResolver.extractHost("[2001:db8::1]:56000"))
        assertEquals("vpn.example.com", GeoIpResolver.extractHost("vpn.example.com"))
    }
}
