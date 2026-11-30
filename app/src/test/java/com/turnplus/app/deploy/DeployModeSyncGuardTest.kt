package com.turnplus.app.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C4: в режиме [DeployMode.REALITY] на VPS нет WDTT-движка (только Reality + агент), поэтому
 * [SshDeployer.syncToClientRegistry] не должен создавать WDTT-сервер и переключать режим/
 * активный сервер клиента. Решение принимает чистая модель [DeployMode.hasWdttEngine] —
 * тестируется на JVM без Android/Context.
 *
 * Полный сценарий syncToClientRegistry (ServerRegistry + AppSettings + DataStore) на JVM
 * недоступен: конструкторы требуют Context, Robolectric в проекте нет.
 */
class DeployModeSyncGuardTest {

    @Test
    fun realityModeHasNoWdttEngineSoServerIsNotMirroredToClient() {
        assertFalse(DeployMode.REALITY.hasWdttEngine)
    }

    @Test
    fun comboAndTurnplusModesStillMirrorServerToWdttRegistry() {
        assertTrue(DeployMode.COMBO.hasWdttEngine)
        assertTrue(DeployMode.TURNPLUS.hasWdttEngine)
    }

    @Test
    fun realityModeIsParsedFromStoredPreferenceValue() {
        assertEquals(DeployMode.REALITY, DeployMode.fromId("reality"))
        assertEquals(DeployMode.REALITY, DeployMode.fromId("  REALITY "))
        assertEquals(DeployMode.REALITY, DeployMode.fromId(DeployMode.REALITY.id))
        // Пока деплой доступен только в TURNPLUS, неизвестное/пустое значение падает в него,
        // а не в недоступный COMBO.
        assertEquals(DeployMode.TURNPLUS, DeployMode.fromId(null))
        assertEquals(DeployMode.TURNPLUS, DeployMode.fromId("unknown"))
    }
}
