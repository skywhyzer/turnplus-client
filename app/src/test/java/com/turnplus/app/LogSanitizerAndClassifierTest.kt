package com.turnplus.app

import com.turnplus.app.logging.AppLogger
import com.turnplus.app.logging.FlowDirection
import com.turnplus.app.logging.Level
import com.turnplus.app.logging.LogCategory
import com.turnplus.app.logging.LogClassifier
import com.turnplus.app.logging.LogEngine
import com.turnplus.app.logging.LogSanitizer
import com.turnplus.core.engine.EngineLogEvent
import com.turnplus.core.engine.EngineLogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogSanitizerAndClassifierTest {

    @Test
    fun sanitizerMasksAllSensitiveCredentialsAndTokens() {
        val raw = """
            vless://11111111-2222-3333-4444-555555555555@example.com:443?pbk=MyPubKey123&sid=ab12#Node
            hy2://superSecretAuth@example.net:8443?obfs-password=obfsSecret
            qwdtt://config?name=VPS&peer=1.2.3.4:56000&pass=myVpsPass&dk=diagSecret32&hashes=hashOne,hashTwo
            wdtt://1.2.3.4:56000:56001:9000:legacyPass:hashLegacy
            https://vk.com/call/join/AbCdEf123456
            https://ok.ru/joincall/OkJoinTok_987?from=test
            https://panel.example.org/sub/secretSubToken999?format=json
            cmd: libwdtt.so -peer 1.2.3.4:56000 -password superSecretPass -vk vkHash1,vkHash2 -diag-key diagKeyVal -device-id androidId12345
            Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.secret
            TURN_CREDS|hash|base64SecretPayload
            q_AbCdEf987654
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmU=
            -----END OPENSSH PRIVATE KEY-----
        """.trimIndent()

        val clean = LogSanitizer.sanitize(raw)

        listOf(
            "11111111-2222-3333-4444-555555555555",
            "MyPubKey123",
            "ab12",
            "superSecretAuth",
            "obfsSecret",
            "myVpsPass",
            "diagSecret32",
            "hashOne",
            "legacyPass",
            "AbCdEf123456",
            "OkJoinTok_987",
            "secretSubToken999",
            "superSecretPass",
            "vkHash1",
            "diagKeyVal",
            "androidId12345",
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
            "base64SecretPayload",
            "q_AbCdEf987654",
            "b3BlbnNzaC1rZXktdjEAAAAABG5vbmU=",
        ).forEach { secret ->
            assertFalse("Secret leaked: $secret\n$clean", clean.contains(secret))
        }
        assertTrue(clean.contains("vless://***@example.com"))
        assertTrue(clean.contains("hy2://***@example.net"))
        assertTrue(clean.contains("vk.com/call/join/***"))
        assertTrue(clean.contains("ok.ru/joincall/***"))
        assertTrue(clean.contains("[PRIVATE_KEY_REDACTED]"))
    }

    @Test
    fun maskHostPreservesShapeWithoutFullHost() {
        assertEquals("203.0.*.*", LogSanitizer.maskHost("203.0.113.42"))
        assertEquals("vp***.com", LogSanitizer.maskHost("vps01.sub.example.com"))
        assertEquals("2001::***", LogSanitizer.maskHost("[2001:db8::1]"))
    }

    @Test
    fun classifierSeparatesWdttAndSingBoxAndDirections() {
        val wdttCreds = LogClassifier.classify("WDTT", Level.SUCCESS, "[ВК] Учетные данные проверены ✓")
        assertEquals(LogEngine.WDTT, wdttCreds.engine)
        assertEquals(LogCategory.VK_AUTH, wdttCreds.category)
        assertEquals(FlowDirection.VK_TO_CLIENT, wdttCreds.direction)

        val wdttDtls = LogClassifier.classify("WDTT", Level.INFO, "[DTLS] Рукопожатие (Handshake)...")
        assertEquals(LogEngine.WDTT, wdttDtls.engine)
        assertEquals(LogCategory.HANDSHAKE, wdttDtls.category)
        assertEquals(FlowDirection.CLIENT_TO_SERVER, wdttDtls.direction)

        val wdttStats = LogClassifier.classify("WDTT", Level.DEBUG, "[СТАТИСТИКА] Активных: 9")
        assertEquals(LogCategory.TRAFFIC, wdttStats.category)
        assertNull(wdttStats.direction)

        val singBoxTls = LogClassifier.classify("sing-box", Level.INFO, "outbound/vless[proxy]: TLS handshake completed")
        assertEquals(LogEngine.SING_BOX, singBoxTls.engine)
        assertEquals(LogCategory.HANDSHAKE, singBoxTls.category)
        assertEquals(FlowDirection.CLIENT_TO_SERVER, singBoxTls.direction)

        val wdttDisp = LogClassifier.classify("WDTT", Level.DEBUG, "[Go] [ДИСП] Воркер #1 зарегистрирован")
        assertEquals(LogEngine.WDTT, wdttDisp.engine)
        assertEquals(LogCategory.WORKERS, wdttDisp.category)
    }

    @Test
    fun appLoggerPreservesSanitizedRawMessageAndLevel() {
        AppLogger.clear()
        AppLogger.logEngineEvent(
            "WDTT",
            EngineLogEvent(
                key = "err_worker",
                message = "[ВОРКЕР #1] таймаут DTLS handshake",
                weight = 99,
                isError = true,
                level = EngineLogLevel.ERROR,
                rawMessage = "[ВОРКЕР #1] DTLS timeout with -password Secret123",
            ),
        )
        val last = AppLogger.entries().last()
        assertEquals(Level.ERROR, last.level)
        assertEquals(LogEngine.WDTT, last.engine)
        assertFalse(last.rawMessage.contains("Secret123"))
        assertTrue(last.rawMessage.contains("-password ***"))
    }
}
