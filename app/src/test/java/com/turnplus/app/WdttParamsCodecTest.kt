package com.turnplus.app

import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.model.WdttServer
import com.turnplus.engine.wdtt.WdttParamsCodec
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WdttParamsCodecTest {
    private fun baseServer(rawPort: Int = 56003, directPort: Int = 56002) = WdttServer(
        id = "srv1",
        name = "TestVPS",
        peer = "203.0.113.10:56000",
        vkHashes = "exampleVkHash123",
        password = "secret",
        rawPort = rawPort,
        directPort = directPort,
    )

    private fun flagValue(cmd: List<String>, flag: String): String? {
        val idx = cmd.indexOf(flag)
        return if (idx >= 0 && idx + 1 < cmd.size) cmd[idx + 1] else null
    }

    @Test
    fun rawTunnelUsesRawPortAndOmitsNoTls() {
        val params = baseServer(rawPort = 57003).toParams(
            deviceId = "dev1",
            mode = WdttConnectionMode.RAW_TUNNEL,
            obfsMode = "audio",
            noDtls = true,
            turnTransport = "udp",
            turnHosts = "",
            goDns = "yandex",
            vkAuthMode = "anonymous",
            vkAnonPath = "vkcalls",
            captchaMode = "auto",
        )
        val cmd = WdttParamsCodec.buildCommandLine("/data/libwdtt.so", params, File("."))
        assertEquals("203.0.113.10:57003", flagValue(cmd, "-peer"))
        assertEquals("rawtun", flagValue(cmd, "-mode"))
        assertFalse(cmd.contains("-notls"))
        assertEquals("dtls=56000,direct=56002,raw=57003", flagValue(cmd, "-diag-ports"))
    }

    @Test
    fun directVpnUsesDirectPortAndSetsNoTls() {
        val params = baseServer(rawPort = 0, directPort = 0).toParams(
            deviceId = "dev1",
            mode = WdttConnectionMode.VPN,
            obfsMode = "audio",
            noDtls = true,
            turnTransport = "udp",
            turnHosts = "",
            goDns = "yandex",
            vkAuthMode = "anonymous",
            vkAnonPath = "vkcalls",
            captchaMode = "auto",
        )
        val cmd = WdttParamsCodec.buildCommandLine("/data/libwdtt.so", params, File("."))
        assertEquals("203.0.113.10:56002", flagValue(cmd, "-peer"))
        assertEquals("vpn", flagValue(cmd, "-mode"))
        assertTrue(cmd.contains("-notls"))
        assertEquals("dtls=56000,direct=56002,raw=56003", flagValue(cmd, "-diag-ports"))
    }

    @Test
    fun standardVpnKeepsOrDefaultsDtlsPort() {
        val params = baseServer().copy(peer = "203.0.113.10").toParams(
            deviceId = "dev1",
            mode = WdttConnectionMode.VPN,
            obfsMode = "audio",
            noDtls = false,
            turnTransport = "udp",
            turnHosts = "",
            goDns = "yandex",
            vkAuthMode = "anonymous",
            vkAnonPath = "vkcalls",
            captchaMode = "auto",
        )
        val cmd = WdttParamsCodec.buildCommandLine("/data/libwdtt.so", params, File("."))
        assertEquals("203.0.113.10:56000", flagValue(cmd, "-peer"))
        assertFalse(cmd.contains("-notls"))
    }
}
