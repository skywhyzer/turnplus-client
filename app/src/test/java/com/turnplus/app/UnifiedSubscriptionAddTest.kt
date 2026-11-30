package com.turnplus.app

import com.turnplus.app.subscription.detectAndParseDetailed
import com.turnplus.app.subscription.enrichSubscriptionWithGeo
import com.turnplus.app.subscription.formatCountriesTitle
import com.turnplus.app.subscription.isRemoteSubscriptionUrl
import com.turnplus.app.subscription.resolveAutoSubscriptionName
import com.turnplus.app.ui.subscriptions.formatSubscriptionSourcePreview
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.countryCodeToDisplayName
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class UnifiedSubscriptionAddTest {

    @Test
    fun countryCodeConvertsToRussianDisplayName() {
        assertEquals("Германия", countryCodeToDisplayName("de", Locale("ru")))
        assertEquals("Нидерланды", countryCodeToDisplayName("NL", Locale("ru")))
        assertEquals("", countryCodeToDisplayName("XX", Locale("ru")))
    }

    @Test
    fun formatCountriesTitleHandlesOneTwoAndManyCountries() {
        assertEquals("Германия", formatCountriesTitle(listOf("DE", "de")))
        assertEquals("Германия, Нидерланды", formatCountriesTitle(listOf("DE", "NL")))
        assertEquals("Германия, Нидерланды (+1)", formatCountriesTitle(listOf("DE", "NL", "FI")))
    }

    @Test
    fun detectAndParseAcceptsWdttQwdttVlessAndBase64List() {
        val wdtt = detectAndParseDetailed("wdtt://185.10.10.1:56000:56001:9000:pass123:hashABC", "")
        assertEquals("qwdtt-link", wdtt.formatKey)
        assertTrue(wdtt.parsed.servers.single() is ServerEntry.Wdtt)

        val qwdtt = detectAndParseDetailed("qwdtt://config?peer=185.10.10.3:56000&pass=secret&hashes=h1", "")
        assertEquals("qwdtt-link", qwdtt.formatKey)
        assertTrue(qwdtt.parsed.servers.single() is ServerEntry.Wdtt)

        val vless = detectAndParseDetailed("vless://1111-2222@185.10.10.2:443?security=reality", "")
        assertEquals("uri-list", vless.formatKey)
        assertTrue(vless.parsed.servers.single() is ServerEntry.Universal)

        val rawList = "vless://1111-2222@185.10.10.2:443?security=reality#DE\n" +
            "wdtt://185.10.10.1:56000:56001:9000:pass123:hashABC"
        val b64 = java.util.Base64.getEncoder().encodeToString(rawList.toByteArray(Charsets.UTF_8))
        val parsedList = detectAndParseDetailed(b64, "")
        assertEquals("uri-list", parsedList.formatKey)
        assertEquals(2, parsedList.parsed.servers.size)

        assertTrue(isRemoteSubscriptionUrl("https://turnplus.xyz/sub/123"))
        assertFalse(isRemoteSubscriptionUrl("wdtt://1.2.3.4:56000:56001:9000:p:h"))
    }

    @Test
    fun emptyNameAutoResolvesToCountryName() = runBlocking {
        val detected = detectAndParseDetailed("wdtt://185.10.10.1:56000:56001:9000:superpass:vkhash", "")
        val enriched = enrichSubscriptionWithGeo(
            parsed = detected.parsed,
            userProvidedName = "",
            isSingleDirectImport = true,
            geoLookup = { "DE" },
        )
        assertEquals("Германия", resolveAutoSubscriptionName(enriched))
        val server = enriched.servers.single() as ServerEntry.Wdtt
        assertEquals("DE", server.server.countryCode)
        assertEquals("Германия", server.server.name)
    }

    @Test
    fun customNameOverridesSingleDirectImportName() = runBlocking {
        val detected = detectAndParseDetailed("wdtt://185.10.10.1:56000:56001:9000:superpass:vkhash", "")
        val enriched = enrichSubscriptionWithGeo(
            parsed = detected.parsed,
            userProvidedName = "Мой сервер",
            isSingleDirectImport = true,
            geoLookup = { "NL" },
        )
        val server = enriched.servers.single() as ServerEntry.Wdtt
        assertEquals("NL", server.server.countryCode)
        assertEquals("Мой сервер", server.server.name)
    }

    @Test
    fun sourcePreviewMasksDirectSecrets() {
        val wdttPreview = formatSubscriptionSourcePreview("wdtt://185.10.10.1:56000:56001:9000:SECRET_PASS:SECRET_HASH")
        assertFalse(wdttPreview.contains("SECRET_PASS"))
        assertFalse(wdttPreview.contains("SECRET_HASH"))
        assertTrue(wdttPreview.contains("185.10.10.1"))

        val vlessPreview = formatSubscriptionSourcePreview("vless://SECRET-UUID-123@example.com:443?pbk=SECRET#NL")
        assertFalse(vlessPreview.contains("SECRET-UUID"))
        assertFalse(vlessPreview.contains("pbk="))
        assertTrue(vlessPreview.contains("example.com:443"))
    }
}
