package com.turnplus.app

import com.turnplus.app.settings.AppSettings
import com.turnplus.app.settings.WdttOverrideParams
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.model.WdttServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDefaultsTest {

    @Test
    fun connectionModeDefaultsToRawTunnel() {
        assertEquals(WdttConnectionMode.RAW_TUNNEL, AppSettings.parseWdttConnectionMode(null))
        assertEquals(WdttConnectionMode.RAW_TUNNEL, AppSettings.parseWdttConnectionMode(""))
        assertEquals(WdttConnectionMode.RAW_TUNNEL, AppSettings.parseWdttConnectionMode("unknown"))
        assertEquals("rawtun", AppSettings.normalizeConnectionMode(null))
    }

    @Test
    fun wdttServerAndOverridesDefaultToNineWorkersRawTunAndNoDtls() {
        val override = WdttOverrideParams(
            connectionMode = AppSettings.parseWdttConnectionMode(null),
            obfsMode = AppSettings.normalizeObfsMode(null),
            noDtls = true,
            turnTransport = AppSettings.normalizeTurnTransport(null),
            turnHosts = "",
            goDns = AppSettings.normalizeGoDnsPreset(null),
            vkAnonPath = AppSettings.normalizeVkAnonPath(null),
            captchaMode = AppSettings.normalizeCaptchaMode(null),
        )
        assertEquals(9, override.workersOverride)
        assertEquals(WdttConnectionMode.RAW_TUNNEL, override.connectionMode)
        assertTrue(override.noDtls)

        val server = WdttServer(
            id = "srv-1",
            name = "Test",
            peer = "1.2.3.4:56000",
            vkHashes = "hash1",
            password = "secret",
        )
        assertEquals(9, server.workersPerHash)

        val rawParams = server.toParams(
            deviceId = "dev-1",
            mode = override.connectionMode,
            obfsMode = override.obfsMode,
            noDtls = override.noDtls,
            turnTransport = override.turnTransport,
            turnHosts = override.turnHosts,
            goDns = override.goDns,
            vkAuthMode = override.vkAuthMode,
            vkAnonPath = override.vkAnonPath,
            captchaMode = override.captchaMode,
        )
        assertEquals(WdttConnectionMode.RAW_TUNNEL, rawParams.connectionMode)
        assertEquals(9, rawParams.workersPerHash)
        // В Raw TUN DTLS уже не используется, поэтому effectiveNoDtls=false
        assertFalse(rawParams.noDtls)

        val vpnParams = server.toParams(
            deviceId = "dev-1",
            mode = WdttConnectionMode.VPN,
            obfsMode = override.obfsMode,
            noDtls = override.noDtls,
            turnTransport = override.turnTransport,
            turnHosts = override.turnHosts,
            goDns = override.goDns,
            vkAuthMode = override.vkAuthMode,
            vkAnonPath = override.vkAnonPath,
            captchaMode = override.captchaMode,
        )
        assertEquals(WdttConnectionMode.VPN, vpnParams.connectionMode)
        assertTrue(vpnParams.noDtls)
    }
}
