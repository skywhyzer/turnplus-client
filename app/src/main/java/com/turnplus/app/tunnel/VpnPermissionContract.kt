// TURNPLUS Client — контракт VPN-разрешения (VpnService.prepare).
package com.turnplus.app.tunnel

import android.content.Context
import android.content.Intent
import android.net.VpnService

/**
 * Единая точка проверки/запроса VPN-разрешения для UI (MainActivity) и
 * ConnectionManager (аналог qWDTT prepareVpnThen, но без коллбэка:
 * результат диалога приходит в Activity.onActivityResult, после чего
 * вызывающая сторона повторяет запуск подключения).
 */
object VpnPermissionContract {

    /** Код запроса для onActivityResult в MainActivity. */
    const val REQUEST_CODE = 100

    /**
     * Intent системного диалога согласия VPN или null, если разрешение уже
     * выдано. Проверка — штатный android.net.VpnService.prepare (НЕ GoBackend:
     * универсальный контракт для обоих движков).
     *
     * Паттерн использования из Activity:
     * ```
     * val intent = VpnPermissionContract.prepareIntent(this)
     * if (intent == null) {
     *     // разрешение есть — можно подключаться
     * } else {
     *     startActivityForResult(intent, VpnPermissionContract.REQUEST_CODE)
     *     // в onActivityResult(RESULT_OK) — повторить подключение
     * }
     * ```
     */
    fun prepareIntent(context: Context): Intent? = VpnService.prepare(context)

    /** true — VPN-разрешение уже выдано, системный диалог не нужен. */
    fun vpnPermissionGranted(context: Context): Boolean = prepareIntent(context) == null
}
