// TURNPLUS Client — core: слушатель обновлений подписки.
// SubscriptionRepository эмитит разобранные подписки; ServerRegistry
// (в :app) применяет их к списку серверов (замена записей подписки).
package com.turnplus.core.subscription

/**
 * Получатель успешного разбора подписки. Реализация обязана применить
 * [parsed] атомарно к своим записям (удалить старые записи подписки и
 * вставить новые). Ошибка сети/разбора сюда НЕ попадает — репозиторий
 * пишет её в своё поле lastSyncError и не вызывает этот метод.
 */
interface SubscriptionUpdateListener {
    suspend fun onSubscriptionUpdated(subscriptionId: String, parsed: ParsedSubscription)
}
