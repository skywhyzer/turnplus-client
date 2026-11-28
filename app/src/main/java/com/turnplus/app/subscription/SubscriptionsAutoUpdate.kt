// TURNPLUS Client — app: фоновое автообновление подписок.
// Простая корутина-цикл с delay, без WorkManager (простота важнее живучести).
package com.turnplus.app.subscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Периодическое автообновление подписок: цикл проверяет раз в 15 минут,
 * какие подписки устарели (lastSyncAt старше intervalHours), и обновляет их
 * через [SubscriptionRepository.autoRefreshIfDue].
 */
object SubscriptionsAutoUpdater {

    /** Период обновления одной подписки по умолчанию, часы. */
    const val DEFAULT_INTERVAL_HOURS = 4

    /** Период проверки устаревших подписок. */
    private const val CHECK_PERIOD_MS = 15 * 60 * 1000L

    private val lock = Any()
    private var job: Job? = null

    /**
     * Запускает цикл обновления в [scope]. Повторный вызов перезапускает цикл.
     * [intervalHours] — период обновления одной подписки (по умолчанию 4 часа).
     */
    fun start(
        scope: CoroutineScope,
        repo: SubscriptionRepository,
        intervalHours: Int = DEFAULT_INTERVAL_HOURS,
    ) {
        synchronized(lock) {
            stopLocked()
            val intervalMs = intervalHours.coerceAtLeast(1) * 3_600_000L
            job = scope.launch {
                while (isActive) {
                    try {
                        repo.autoRefreshIfDue(System.currentTimeMillis(), intervalMs)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Ошибки одиночных обновлений уже записаны в lastSyncError
                        // каждой подписки — цикл продолжает работать.
                    }
                    delay(CHECK_PERIOD_MS)
                }
            }
        }
    }

    /** Останавливает цикл; идущее обновление прерывается отменой корутины. */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        job?.cancel()
        job = null
    }
}
