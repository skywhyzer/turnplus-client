// TURNPLUS Client — UI: начальный источник бинарника в редакторе сервера.
// Чистая функция без Android-зависимостей: используется DeployScreen и покрыта JVM-юнит-тестами.
package com.turnplus.app.ui.deploy

import com.turnplus.app.deploy.BinarySourceMode
import com.turnplus.app.deploy.ManagedVpsServer

/**
 * Источник бинарника, с которым открывается редактор сервера:
 * - НОВЫЙ сервер (`id` ещё не выдан) при наличии встроенного ассета стартует с [BinarySourceMode.BUNDLED_ASSET];
 * - существующая запись сохраняет явный выбор пользователя (URL / файл / ассет);
 * - если встроенного ассета нет, [BinarySourceMode.BUNDLED_ASSET] понижается до [BinarySourceMode.RELEASE_URL].
 */
internal fun initialBinarySource(server: ManagedVpsServer, hasBundled: Boolean): BinarySourceMode =
    when {
        server.id.isBlank() && hasBundled -> BinarySourceMode.BUNDLED_ASSET
        !hasBundled && server.binarySource == BinarySourceMode.BUNDLED_ASSET -> BinarySourceMode.RELEASE_URL
        else -> server.binarySource
    }
