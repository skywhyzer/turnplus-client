package com.turnplus.app

import com.turnplus.app.settings.WhitelistBypassMode
import com.turnplus.app.settings.WhitelistDomainsPreset
import com.turnplus.core.tun.BypassRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhitelistDomainsPresetTest {

    @Test
    fun presetsFitWithinBypassRoutesMaxRules() {
        assertTrue(WhitelistDomainsPreset.BASIC_DOMAINS.isNotEmpty())
        assertTrue(WhitelistDomainsPreset.FULL_DOMAINS.size > WhitelistDomainsPreset.BASIC_DOMAINS.size)
        assertTrue(
            "FULL_DOMAINS (${WhitelistDomainsPreset.FULL_DOMAINS.size}) exceeds BypassRoutes.MAX_RULES (${BypassRoutes.MAX_RULES})",
            WhitelistDomainsPreset.FULL_DOMAINS.size <= BypassRoutes.MAX_RULES,
        )
        val parsed = BypassRoutes.parseRules(WhitelistDomainsPreset.FULL_DOMAINS.joinToString("\n"))
        assertEquals(WhitelistDomainsPreset.FULL_DOMAINS.size, parsed.size)
    }

    @Test
    fun mergeBypassRulesCombinesManualAndPresetWithoutDuplicates() {
        val manual = "example.com\n*.vk.com\n1.2.3.4/24"
        val mergedOff = WhitelistDomainsPreset.mergeBypassRules(manual, WhitelistBypassMode.OFF)
        assertEquals(manual, mergedOff)

        val mergedBasic = WhitelistDomainsPreset.mergeBypassRules(manual, WhitelistBypassMode.BASIC)
        val lines = mergedBasic.lines()
        assertTrue(lines.contains("example.com"))
        assertTrue(lines.contains("1.2.3.4/24"))
        assertTrue(lines.contains("*.gosuslugi.ru"))
        assertEquals(1, lines.count { it == "*.vk.com" })
    }

    @Test
    fun extractWildcardRootDomainsNormalizesSubdomainsAndPorts() {
        val raw = """
            # comment
            00.img.avito.st
            sub.api.ozon.ru:443
            https://invalid/url
            gosuslugi.ru
            www.gosuslugi.ru
            invalid_token
        """.trimIndent()

        val roots = WhitelistDomainsPreset.extractWildcardRootDomains(raw)
        assertEquals(listOf("*.avito.st", "*.gosuslugi.ru", "*.ozon.ru"), roots)
        assertFalse(roots.any { it.contains("invalid") })
    }
}
