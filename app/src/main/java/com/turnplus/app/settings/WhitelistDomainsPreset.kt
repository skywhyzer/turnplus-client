package com.turnplus.app.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class WhitelistBypassMode(val key: String, val label: String) {
    OFF("off", "Выкл"),
    BASIC("basic", "Базовый"),
    FULL("full", "Полный");

    companion object {
        fun fromKey(raw: String?): WhitelistBypassMode = when (raw?.trim()?.lowercase(Locale.US)) {
            "basic" -> BASIC
            "full" -> FULL
            else -> OFF
        }
    }
}

/**
 * Пресеты доменов «белых списков» РФ (БС) — сервисов, которые операторы связи
 * пропускают при ограничениях мобильного интернета.
 *
 * Источники:
 * - hxehex/russia-mobile-internet-whitelist (whitelist.txt)
 * - kort0881/russia-whitelist (whitelist.txt)
 * - kirilllavrov/RU-domain-list-for-whitelist (domains/ru/whitelist-ru)
 *
 * В формате `*.domain` поддерживаются обоими движками:
 * - sing-box (Universal): `domain_suffix` покрывает все поддомены и apex;
 * - WDTT (`BypassRoutes`): резолвит apex + `www` в обход TUN.
 */
object WhitelistDomainsPreset {

    private const val HXEHEX_WHITELIST_URL =
        "https://raw.githubusercontent.com/hxehex/russia-mobile-internet-whitelist/main/whitelist.txt"
    private const val KORT_WHITELIST_URL =
        "https://raw.githubusercontent.com/kort0881/russia-whitelist/main/whitelist.txt"

    /**
     * Базовый список (~47 корневых доменов): пересечение ключевых ресурсов из
     * перечней Минцифры и всех крупных операторов РФ.
     */
    val BASIC_DOMAINS: List<String> = listOf(
        // Госуслуги и госструктуры
        "*.gosuslugi.ru",
        "*.gu-st.ru",
        "*.nalog.gov.ru",
        "*.mos.ru",
        "*.gov.ru",
        "*.kremlin.ru",
        "*.government.ru",
        // VK, Mail.ru, Одноклассники, MAX
        "*.vk.com",
        "*.vk.ru",
        "*.userapi.com",
        "*.vk-portal.net",
        "*.cdn-vk.ru",
        "*.ok.ru",
        "*.okcdn.ru",
        "*.mail.ru",
        "*.imgsmail.ru",
        "*.max.ru",
        "*.oneme.ru",
        // Яндекс и сервисы
        "*.ya.ru",
        "*.yandex.ru",
        "*.yandex.net",
        "*.yandex.com",
        "*.yastatic.net",
        "*.kinopoisk.ru",
        "*.dzen.ru",
        "*.auto.ru",
        // Банки и финансы
        "*.sberbank.ru",
        "*.sber.ru",
        "*.tbank.ru",
        "*.tinkoff.ru",
        "*.cdn-tinkoff.ru",
        "*.alfabank.ru",
        "*.vtb.ru",
        "*.gazprombank.ru",
        // Маркетплейсы, доставка, карты, транспорт
        "*.ozon.ru",
        "*.ozone.ru",
        "*.wildberries.ru",
        "*.wb.ru",
        "*.avito.ru",
        "*.avito.st",
        "*.2gis.ru",
        "*.2gis.com",
        "*.pochta.ru",
        "*.russianpost.ru",
        "*.rzd.ru",
        "*.tutu.ru",
    )

    /**
     * Расширенный список (~95 корневых доменов): включает Базовый + операторов связи,
     * ритейл, доставку, ТВ/СМИ, онлайн-кинотеатры и сервисы из публичных БС-баз.
     */
    val FULL_DOMAINS: List<String> = (
        BASIC_DOMAINS + listOf(
            // Операторы связи и инфраструктура
            "*.mts.ru",
            "*.megafon.ru",
            "*.beeline.ru",
            "*.t2.ru",
            "*.motivtelecom.ru",
            "*.rt.ru",
            "*.auth-nsdi.ru",
            "*.res-nsdi.ru",
            // Государственные и общественные ресурсы
            "*.mvd.ru",
            "*.cikrf.ru",
            "*.izbirkom.ru",
            "*.dobro.ru",
            "*.onf.ru",
            "*.lizaalert.org",
            "*.sirius.online",
            "*.sochisirius.ru",
            "*.spb.ru",
            // Ритейл, доставка, транспорт, работа, недвижимость
            "*.cdek.ru",
            "*.dellin.ru",
            "*.dns-shop.ru",
            "*.lemanapro.ru",
            "*.lmru.tech",
            "*.magnit.ru",
            "*.x5.ru",
            "*.lenta.com",
            "*.dixy.ru",
            "*.fix-price.com",
            "*.samokat.ru",
            "*.kuper.ru",
            "*.vkusvill.ru",
            "*.dodopizza.ru",
            "*.aeroflot.ru",
            "*.taximaxim.ru",
            "*.whoosh-bike.ru",
            "*.citydrive.ru",
            "*.cian.ru",
            "*.drom.ru",
            "*.domclick.ru",
            "*.hh.ru",
            // Медиа, видео, погода, финансы, IT
            "*.rutube.ru",
            "*.rutubelist.ru",
            "*.rambler.ru",
            "*.rbc.ru",
            "*.kp.ru",
            "*.lenta.ru",
            "*.gazeta.ru",
            "*.tass.ru",
            "*.kommersant.ru",
            "*.iz.ru",
            "*.1tv.ru",
            "*.ntv.ru",
            "*.smotrim.ru",
            "*.okko.tv",
            "*.wink.ru",
            "*.gismeteo.ru",
            "*.kaspersky.ru",
            "*.drweb.ru",
            "*.1c.ru",
            "*.ofd.ru",
            "*.evotor.ru",
            "*.hrlink.ru",
            "*.sportmail.ru",
            "*.mradx.net",
            "*.47news.ru",
            "*.moex.com",
            "*.psbank.ru",
        )
        ).distinct()

    fun domainsForMode(
        mode: WhitelistBypassMode,
        customSyncedRaw: String = "",
    ): List<String> = when (mode) {
        WhitelistBypassMode.OFF -> emptyList()
        WhitelistBypassMode.BASIC -> BASIC_DOMAINS
        WhitelistBypassMode.FULL -> {
            val synced = parseLines(customSyncedRaw)
            if (synced.isNotEmpty()) synced else FULL_DOMAINS
        }
    }

    /**
     * Объединяет пользовательские bypass-правила и активный БС-пресет без дубликатов.
     */
    fun mergeBypassRules(
        manualRulesRaw: String,
        mode: WhitelistBypassMode,
        customSyncedRaw: String = "",
    ): String {
        val manual = parseLines(manualRulesRaw)
        val preset = domainsForMode(mode, customSyncedRaw)
        if (preset.isEmpty()) return manualRulesRaw
        val combined = LinkedHashSet<String>(manual.size + preset.size)
        combined.addAll(manual)
        combined.addAll(preset)
        return combined.joinToString("\n")
    }

    internal fun parseLines(raw: String): List<String> =
        raw.lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    /**
     * Извлекает уникальные корневые домены 2-го уровня в виде `*.domain` из сырых
     * списков вида `sub.domain.ru` или `domain.ru:443`.
     */
    internal fun extractWildcardRootDomains(rawText: String): List<String> {
        val roots = LinkedHashSet<String>()
        for (rawLine in rawText.lineSequence()) {
            val clean = rawLine.substringBefore('#').trim()
                .substringBefore(':')
                .removePrefix("*.")
                .trim('.')
                .lowercase(Locale.US)
            if (clean.isEmpty() || !clean.contains('.')) continue
            if (clean.any { it.isWhitespace() || it == '/' }) continue
            val parts = clean.split('.')
            if (parts.size < 2 || parts.any { it.isEmpty() }) continue
            val tld = parts.last()
            if (!tld.any { it.isLetter() }) continue
            val root = "${parts[parts.size - 2]}.$tld"
            roots.add("*.$root")
        }
        return roots.sorted()
    }

    /**
     * Загружает актуальные БС-домены из публичных репозиториев GitHub
     * (hxehex + kort0881) и объединяет их с базовыми правилами.
     */
    suspend fun fetchLatestFromGitHub(): Result<List<String>> = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val combinedText = StringBuilder()
        var successCount = 0
        for (url in listOf(HXEHEX_WHITELIST_URL, KORT_WHITELIST_URL)) {
            runCatching {
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            combinedText.appendLine(body)
                            successCount++
                        }
                    }
                }
            }
        }
        if (successCount == 0) {
            return@withContext Result.failure(IllegalStateException("Не удалось загрузить БС-список с GitHub"))
        }
        val parsed = (extractWildcardRootDomains(combinedText.toString()) + BASIC_DOMAINS)
            .distinct()
            .sorted()
        if (parsed.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Получен пустой список доменов"))
        }
        Result.success(parsed)
    }
}
