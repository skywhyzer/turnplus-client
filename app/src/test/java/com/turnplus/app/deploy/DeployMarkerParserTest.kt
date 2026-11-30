package com.turnplus.app.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор строк-маркеров установщика `turnplus-deploy.sh`
 * ([parseDeployMarkerLine]) — чистая функция без Android-зависимостей.
 */
class DeployMarkerParserTest {

    @Test
    fun progressMarkerCarriesFractionAndLabel() {
        val marker = parseDeployMarkerLine("TURNPLUS_PROGRESS|0.55|Установка...")
        assertTrue(marker is DeployMarker.Progress)
        marker as DeployMarker.Progress
        assertEquals(0.55f, marker.frac, 0.0001f)
        assertEquals("Установка...", marker.label)
    }

    @Test
    fun progressWithoutFractionDefaultsToHalf() {
        val marker = parseDeployMarkerLine("TURNPLUS_PROGRESS|не число|Шаг") as DeployMarker.Progress
        assertEquals(0.5f, marker.frac, 0.0001f)
        assertEquals("Шаг", marker.label)
    }

    @Test
    fun adminPinMarkerParsed() {
        val marker = parseDeployMarkerLine("TURNPLUS_ADMIN_PIN|sha256/abc")
        assertEquals(DeployMarker.AdminPin("sha256/abc"), marker)
    }

    @Test
    fun agentPortMarkerParsedAsInt() {
        assertEquals(DeployMarker.AgentPort(45123), parseDeployMarkerLine("TURNPLUS_AGENT_PORT|45123"))
    }

    @Test
    fun agentPortWithGarbageIsIgnored() {
        assertNull(parseDeployMarkerLine("TURNPLUS_AGENT_PORT|not-a-port"))
    }

    @Test
    fun agentPinAndDiagKeyAndVersionParsed() {
        assertEquals(DeployMarker.AgentPin("sha256/pin"), parseDeployMarkerLine("TURNPLUS_AGENT_PIN|sha256/pin"))
        assertEquals(DeployMarker.DiagKey("dk-1"), parseDeployMarkerLine("TURNPLUS_DIAG_KEY|dk-1"))
        assertEquals(DeployMarker.Version("0.3.0"), parseDeployMarkerLine("TURNPLUS_VERSION|0.3.0"))
    }

    @Test
    fun modeMarkerNormalizedToLowercase() {
        assertEquals(DeployMarker.Mode("reality"), parseDeployMarkerLine("TURNPLUS_MODE|reality"))
        assertEquals(DeployMarker.Mode("combo"), parseDeployMarkerLine("TURNPLUS_MODE|COMBO"))
        assertEquals(DeployMarker.Mode("turnplus"), parseDeployMarkerLine("TURNPLUS_MODE|  Turnplus  "))
    }

    @Test
    fun realityMarkersParsed() {
        assertEquals(DeployMarker.RealitySni("dl.google.com"), parseDeployMarkerLine("TURNPLUS_REALITY_SNI|dl.google.com"))
        assertEquals(DeployMarker.RealityPubKey("xYz"), parseDeployMarkerLine("TURNPLUS_REALITY_PUBKEY|xYz"))
        assertEquals(DeployMarker.RealityShortId("ab12"), parseDeployMarkerLine("TURNPLUS_REALITY_SHORTID|ab12"))
    }

    @Test
    fun deployAndUninstallOkMarkersParsed() {
        assertEquals(DeployMarker.DeployOk, parseDeployMarkerLine("TURNPLUS_DEPLOY_OK"))
        assertEquals(DeployMarker.UninstallOk, parseDeployMarkerLine("TURNPLUS_UNINSTALL_OK"))
    }

    @Test
    fun scriptErrorMarkerParsed() {
        assertEquals(DeployMarker.ScriptError("boom"), parseDeployMarkerLine("TURNPLUS_ERROR|boom"))
    }

    @Test
    fun garbageAndEmptyLinesReturnNull() {
        assertNull(parseDeployMarkerLine("обычная строка лога установщика"))
        assertNull(parseDeployMarkerLine(""))
        assertNull(parseDeployMarkerLine("   "))
        assertNull(parseDeployMarkerLine("TURNPLUS_UNKNOWN_MARKER|x"))
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals(DeployMarker.DeployOk, parseDeployMarkerLine("  TURNPLUS_DEPLOY_OK  "))
        assertEquals(DeployMarker.ScriptError("boom"), parseDeployMarkerLine("  TURNPLUS_ERROR|boom  "))
    }
}
