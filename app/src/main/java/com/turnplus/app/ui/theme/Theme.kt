// TURNPLUS Client — UI: тема приложения (Material 3, dark-first).
// Адаптация референса WDTT (wdtt-src Theme.kt): терминальная палитра
// (тёмно-синий фон #0B1020, зелёный/синий/красный акценты) и шрифты Inter.
// Светлой темы нет по ТЗ: TurnplusTheme всегда применяет тёмную схему,
// системная тема игнорируется. Никаких градиентов и лишних украшательств.
package com.turnplus.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.turnplus.app.R

// ═══ Шрифтовое семейство Inter (res/font) ═══
val InterFontFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

// ═══ Типография на Inter (перенесена из референса WDTT) ═══
val TurnplusTypography = Typography(
    displayLarge = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 57.sp, lineHeight = 64.sp),
    displayMedium = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 45.sp, lineHeight = 52.sp),
    displaySmall = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 36.sp, lineHeight = 44.sp),
    headlineLarge = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 32.sp, lineHeight = 40.sp),
    headlineMedium = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 36.sp),
    headlineSmall = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 32.sp),
    titleLarge = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.15.sp),
    titleSmall = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    bodyLarge = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.5.sp),
    bodyMedium = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.25.sp),
    bodySmall = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.4.sp),
    labelLarge = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    labelMedium = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.5.sp),
    labelSmall = TextStyle(fontFamily = InterFontFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.5.sp),
)

/**
 * Терминальные акценты и статусные цвета вне ColorScheme
 * (адаптация WDTTColors из референса WDTT).
 */
object TurnplusColors {
    /** Фон приложения (тёмно-синий, ТЗ). */
    val background = Color(0xFF0B1020)

    /** Статус «подключено». */
    val connected = Color(0xFF4CAF50)

    /** Предупреждение (таймауты и т.п.). */
    val warning = Color(0xFFFFA726)

    /** Неактивен / нет данных. */
    val idle = Color(0xFF8A93A8)

    /** Терминальные акценты. */
    val terminalGreen = Color(0xFF4CAF50)
    val terminalBlue = Color(0xFF42A5F5)
    val terminalRed = Color(0xFFEF5350)

    /** Подложка «терминала» (экран логов) и текст на ней. */
    val terminalBg = Color(0xFF11182B)
    val terminalText = Color(0xFFE0E6F0)
}

/** Единственная (тёмная) схема приложения: dark-first. */
private val TurnplusDarkColorScheme = darkColorScheme(
    primary = Color(0xFF42A5F5),
    onPrimary = Color(0xFF0B2540),
    primaryContainer = Color(0xFF1B3A5C),
    onPrimaryContainer = Color(0xFFBBDDFB),
    secondary = Color(0xFF8FA3C0),
    onSecondary = Color(0xFF152238),
    secondaryContainer = Color(0xFF1E2842),
    onSecondaryContainer = Color(0xFFCDD6E8),
    tertiary = Color(0xFF4CAF50),
    onTertiary = Color(0xFF06230B),
    tertiaryContainer = Color(0xFF14361A),
    onTertiaryContainer = Color(0xFF9BE6A5),
    background = Color(0xFF0B1020),
    onBackground = Color(0xFFE6EAF2),
    surface = Color(0xFF10162B),
    onSurface = Color(0xFFE6EAF2),
    surfaceVariant = Color(0xFF1A2138),
    onSurfaceVariant = Color(0xFFAAB4C8),
    outline = Color(0xFF3A4560),
    outlineVariant = Color(0xFF232C44),
    error = Color(0xFFEF5350),
    onError = Color(0xFF2B0505),
    errorContainer = Color(0xFF5C1010),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFE6EAF2),
    inverseOnSurface = Color(0xFF141A2E),
    inversePrimary = Color(0xFF1B3A5C),
    surfaceTint = Color(0xFF42A5F5),
)

/**
 * Тема TURNPLUS. Тёмная всегда: системная настройка светлой/тёмной темы
 * игнорируется (dark-first по ТЗ). Иконки системных баров задаёт MainActivity
 * через enableEdgeToEdge (тёмный стиль), здесь — только ColorScheme+Typography.
 */
@Composable
fun TurnplusTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TurnplusDarkColorScheme,
        typography = TurnplusTypography,
        content = content,
    )
}
