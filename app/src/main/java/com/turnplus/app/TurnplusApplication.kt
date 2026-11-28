// TURNPLUS Client — точка сборки приложения.
package com.turnplus.app

import android.app.Application
import android.content.Context
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.SubscriptionRepository
import com.turnplus.app.subscription.SubscriptionsAutoUpdater
import com.turnplus.app.tunnel.ConnectionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Application: сшивает слои, которые не должны зависеть друг от друга:
 * - [SubscriptionRepository] → [ServerRegistry] (обновление серверов подписки
 *   через адаптер локального слушателя репозитория к core-интерфейсу);
 * - [SubscriptionsAutoUpdater] с интервалом из настроек;
 * - лимит буфера [AppLogger] из настроек.
 */
class TurnplusApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settings: AppSettings
        private set
    lateinit var registry: ServerRegistry
        private set
    lateinit var subscriptions: SubscriptionRepository
        private set

    override fun onCreate() {
        // Отключаем асинхронную преемпцию по SIGURG в Go-рантаймах (libbox + libwg-go),
        // чтобы два Go c-shared рантайма в одном процессе не мешали друг другу сигналами.
        runCatching { android.system.Os.setenv("GODEBUG", "asyncpreemptoff=1", false) }
        super.onCreate()
        settings = AppSettings(this)
        registry = ServerRegistry(this)
        subscriptions = SubscriptionRepository(this)

        // Подписка обновлена (сеть+разбор успешны) → применяем серверы; удалена → чистим.
        subscriptions.addListener(object :
            com.turnplus.app.subscription.SubscriptionUpdateListener {
            override suspend fun onSubscriptionUpdated(
                subscriptionId: String,
                parsed: com.turnplus.core.subscription.ParsedSubscription,
            ) {
                registry.onSubscriptionUpdated(subscriptionId, parsed)
                AppLogger.info(
                    "subs",
                    "Подписка «${parsed.name}» обновлена: серверов ${parsed.servers.size}",
                )
            }

            override suspend fun onSubscriptionRemoved(subscriptionId: String) {
                registry.removeBySubscription(subscriptionId)
                AppLogger.info("subs", "Серверы удалённой подписки $subscriptionId очищены")
            }
        })

        // Синхронизация UiState (режим + выбранный сервер) с DataStore при старте.
        ConnectionManager.observeSettings(this)

        // Автообновление подписок: интервал из настроек (0 — выключено).
        appScope.launch {
            settings.subscriptionsAutoRefreshHours().collect { hours ->
                if (hours <= 0) {
                    SubscriptionsAutoUpdater.stop()
                } else {
                    SubscriptionsAutoUpdater.start(appScope, subscriptions, hours)
                }
            }
        }

        // Лимит буфера логов из настроек.
        appScope.launch {
            settings.logMaxEntries().collect { max ->
                AppLogger.setMaxEntries(max)
            }
        }

        AppLogger.info("app", "TURNPLUS запущен")
    }

    override fun onTerminate() {
        SubscriptionsAutoUpdater.stop()
        appScope.cancel()
        super.onTerminate()
    }

    companion object {
        fun from(context: Context): TurnplusApplication =
            context.applicationContext as TurnplusApplication
    }
}
