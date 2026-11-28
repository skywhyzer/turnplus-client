// TURNPLUS Client — core: контракты подписок и парсеров.
// Система парсеров расширяемая: новый формат = новый SubscriptionParser.
package com.turnplus.core.subscription

import com.turnplus.core.model.ServerEntry

/** Хранимая подписка. */
data class Subscription(
    val id: String,
    val name: String,
    /** URL обновления (http/https). Для ручной вставки — пусто. */
    val url: String,
    /** Метка источника для UI. */
    val kindLabel: String = "",
    /** Число серверов после последнего успешного импорта. */
    val serverCount: Int = 0,
    val lastSyncAt: Long = 0,
    /** Последняя ошибка обновления (пусто = успех); старые записи не удаляются. */
    val lastSyncError: String = "",
)

/** Результат разбора содержимого подписки. */
data class ParsedSubscription(
    /** Имя подписки/группы (из метаданных или заголовка). */
    val name: String,
    /** Человекочитаемое описание/версия, если источник передал. */
    val description: String = "",
    /** Лимит/использованный трафик из метаданных (только для показа). */
    val trafficLimitMb: Double? = null,
    val trafficUsedMb: Double? = null,
    val updatedAt: Long? = null,
    val servers: List<ServerEntry>,
)

/** Ошибка разбора с человекочитаемой причиной. */
class SubscriptionParseException(message: String) : Exception(message)

/**
 * Парсер одного формата подписки/ссылки.
 * Реализации должны быть чистыми функциями без побочных эффектов
 * (сетевые запросы выполняет вызывающий слой и передаёт [content]).
 */
interface SubscriptionParser {
    /** Уникальный ключ формата (для логов и отладки). */
    val formatKey: String

    /**
     * Быстрая проверка, что парсер берётся за этот ввод
     * (без исключений; тяжёлый разбор — в [parse]).
     */
    fun canParse(content: String, sourceUrl: String): Boolean

    /** Полный разбор. Бросает [SubscriptionParseException] при ошибке. */
    fun parse(content: String, sourceUrl: String): ParsedSubscription
}

/** Разобранная одиночная ссылка (не подписка): сервер для прямого добавления. */
data class ParsedServerEntry(
    val server: ServerEntry,
    /** Протокольная метка для UI. */
    val formatLabel: String,
)
