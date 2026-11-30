package com.turnplus.app.deploy

import java.io.ByteArrayInputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Проверка совместимости бинарника turnplus-server с агентским контрактом.
 *
 * Регресс, который тест закрывает: GitHub latest v0.2.0 не содержит флаг
 * `-agent-listen`, установщик всё равно ставил юнит turnplus-agent, и systemd
 * держал его в activating (auto-restart) — деплой падал с
 * «Service turnplus-agent failed to start (status=activating».
 */
class BinaryProbeTest {

    @Test
    fun agentContractIsDetectedByFlagName() {
        val binary = "\u0000\u0001ELF-not-really\u0000-agent-listen\u0000-version\u0000".toByteArray(Charsets.US_ASCII)
        assertTrue(BinaryProbe.supportsAgentMode(ByteArrayInputStream(binary)))
    }

    @Test
    fun legacyBinaryWithoutAgentFlagIsRejected() {
        val legacy = "\u0000\u0001ELF-not-really\u0000-agent\u0000-admin-listen\u0000".toByteArray(Charsets.US_ASCII)
        assertFalse(BinaryProbe.supportsAgentMode(ByteArrayInputStream(legacy)))
    }

    @Test
    fun flagSplitAcrossChunksIsStillDetected() {
        // 64 КиБ — размер чанка в BinaryProbe; маркер разрезан между чанками.
        val prefix = ByteArray(64 * 1024 - 5) { 0x41 }
        val marker = "-agent-listen".toByteArray(Charsets.US_ASCII)
        val binary = prefix + marker + ByteArray(1024) { 0x42 }
        assertTrue(BinaryProbe.supportsAgentMode(ByteArrayInputStream(binary)))
    }

    @Test
    fun emptyStreamHasNoAgentContract() {
        assertFalse(BinaryProbe.supportsAgentMode(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun versionComparisonDetectsOlderLatestRelease() {
        assertTrue(BinaryProbe.isOlderThan("0.2.0", "0.4.0"))
        assertTrue(BinaryProbe.isOlderThan("v0.3.9", "0.4.0"))
        assertFalse(BinaryProbe.isOlderThan("0.4.0", "0.4.0"))
        assertFalse(BinaryProbe.isOlderThan("0.5.1", "0.4.0"))
        // Префикс 'v' и суффикс сборки не должны ломать сравнение.
        assertFalse(BinaryProbe.isOlderThan("v0.4.0-rc1", "0.4.0"))
    }
}
