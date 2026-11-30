// TURNPLUS Client — core: утилиты флагов и названий стран по ISO-3166 alpha-2 коду.
package com.turnplus.core.model

import java.util.Locale

/**
 * Преобразует двухбуквенный код страны (например "DE", "NL", "US") в эмодзи-флаг.
 * Возвращает пустую строку для некорректного кода.
 */
fun countryCodeToFlagEmoji(countryCode: String): String {
    val clean = countryCode.trim().uppercase()
    if (clean.length != 2) return ""
    val a = clean[0]
    val b = clean[1]
    if (a !in 'A'..'Z' || b !in 'A'..'Z') return ""
    val base = 0x1F1E6
    return buildString {
        append(Character.toChars(base + (a - 'A')))
        append(Character.toChars(base + (b - 'A')))
    }
}

/**
 * Преобразует двухбуквенный ISO-код страны ("DE") в локализованное название страны
 * (по умолчанию на русском: "Германия", "Нидерланды", ...).
 * Возвращает пустую строку, если код некорректен или название не определено.
 */
fun countryCodeToDisplayName(
    countryCode: String,
    displayLocale: Locale = Locale("ru"),
): String {
    val clean = countryCode.trim().uppercase()
    if (clean.length != 2 || clean[0] !in 'A'..'Z' || clean[1] !in 'A'..'Z') return ""
    val name = Locale("", clean).getDisplayCountry(displayLocale).trim()
    if (name.isEmpty() || name.equals(clean, ignoreCase = true)) return ""
    return name.replaceFirstChar {
        if (it.isLowerCase()) it.titlecase(displayLocale) else it.toString()
    }
}

/** Проверяет, начинается ли строка с эмодзи-флага (Regional Indicator Symbols). */
fun hasLeadingFlagEmoji(text: String): Boolean {
    val trimmed = text.trimStart()
    if (trimmed.isEmpty()) return false
    val cp = Character.codePointAt(trimmed, 0)
    return cp in 0x1F1E6..0x1F1FF
}

/** Форматирует отображаемое имя сервера с эмодзи-флагом страны без дублирования. */
fun formatServerTitle(name: String, countryCode: String, fallback: String = ""): String {
    val base = name.ifBlank { fallback }
    if (base.isBlank()) return ""
    if (hasLeadingFlagEmoji(base)) return base
    val flag = countryCodeToFlagEmoji(countryCode)
    return if (flag.isNotEmpty()) "$flag $base" else base
}
