package com.turnplus.app.deploy

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Дефолт источника бинарника turnplus-server: встроенный в APK asset (0.3.0+, поддерживает
 * `--agent` и печатает маркеры установщика), а не GitHub `releases/latest`, который может
 * отдавать старую версию без агента — деплой умирал бы на шаге агента, пины/agentPort
 * не сохранялись бы.
 *
 * Чистые тесты модели ([BinarySourceMode.fromId] / [ManagedVpsServer]) — JVM, без Android.
 */
class BinarySourceModeDefaultsTest {

    @Test
    fun nullUnknownAndEmptyIdFallBackToBundledAsset() {
        assertEquals(BinarySourceMode.BUNDLED_ASSET, BinarySourceMode.fromId(null))
        assertEquals(BinarySourceMode.BUNDLED_ASSET, BinarySourceMode.fromId(""))
        assertEquals(BinarySourceMode.BUNDLED_ASSET, BinarySourceMode.fromId("unknown"))
    }

    @Test
    fun explicitStoredIdsAreStillRespected() {
        assertEquals(BinarySourceMode.BUNDLED_ASSET, BinarySourceMode.fromId("asset"))
        assertEquals(BinarySourceMode.RELEASE_URL, BinarySourceMode.fromId("url"))
        assertEquals(BinarySourceMode.LOCAL_FILE, BinarySourceMode.fromId("file"))
    }

    @Test
    fun newServerModelDefaultsToBundledAsset() {
        assertEquals(BinarySourceMode.BUNDLED_ASSET, ManagedVpsServer().binarySource)
    }

    @Test
    fun bundledAssetIdMatchesStoredPreferenceValue() {
        // putFields/fromPrefs используют BinarySourceMode.id — контракт round-trip без миграции данных.
        assertEquals("asset", BinarySourceMode.BUNDLED_ASSET.id)
        assertEquals(BinarySourceMode.BUNDLED_ASSET, BinarySourceMode.fromId(BinarySourceMode.BUNDLED_ASSET.id))
    }
}
