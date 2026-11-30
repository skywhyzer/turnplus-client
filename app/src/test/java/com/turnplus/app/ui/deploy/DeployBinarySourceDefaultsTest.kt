package com.turnplus.app.ui.deploy

import com.turnplus.app.deploy.BinarySourceMode
import com.turnplus.app.deploy.ManagedVpsServer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Начальный источник бинарника в редакторе сервера ([initialBinarySource]).
 *
 * Контракт: новый сервер при наличии встроенного ассета стартует с «Встроенный бинарник»,
 * явный выбор пользователя для существующей записи не затирается, а BUNDLED_ASSET без ассета
 * понижается до URL. Тесты JVM-ные — функция чистая, Android-зависимостей не требует.
 */
class DeployBinarySourceDefaultsTest {

    private fun newServer() = ManagedVpsServer()

    private fun existingServer(source: BinarySourceMode) = ManagedVpsServer(
        id = "srv-1",
        host = "203.0.113.10",
        binarySource = source,
    )

    @Test
    fun newServerWithBundledAssetStartsFromBundled() {
        assertEquals(BinarySourceMode.BUNDLED_ASSET, initialBinarySource(newServer(), hasBundled = true))
    }

    @Test
    fun newServerWithoutBundledAssetStartsFromReleaseUrl() {
        assertEquals(BinarySourceMode.RELEASE_URL, initialBinarySource(newServer(), hasBundled = false))
    }

    @Test
    fun explicitUserChoiceOfExistingRecordIsPreserved() {
        assertEquals(
            BinarySourceMode.RELEASE_URL,
            initialBinarySource(existingServer(BinarySourceMode.RELEASE_URL), hasBundled = true),
        )
        assertEquals(
            BinarySourceMode.LOCAL_FILE,
            initialBinarySource(existingServer(BinarySourceMode.LOCAL_FILE), hasBundled = true),
        )
        assertEquals(
            BinarySourceMode.BUNDLED_ASSET,
            initialBinarySource(existingServer(BinarySourceMode.BUNDLED_ASSET), hasBundled = true),
        )
    }

    @Test
    fun bundledAssetIsDowngradedWhenAssetIsMissing() {
        assertEquals(
            BinarySourceMode.RELEASE_URL,
            initialBinarySource(existingServer(BinarySourceMode.BUNDLED_ASSET), hasBundled = false),
        )
        // Прочие источники при отсутствии ассета не трогаем.
        assertEquals(
            BinarySourceMode.LOCAL_FILE,
            initialBinarySource(existingServer(BinarySourceMode.LOCAL_FILE), hasBundled = false),
        )
    }
}
