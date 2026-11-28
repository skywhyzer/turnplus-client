// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt

/**
 * Мост решения VK Smart Captcha для WBV-режима — перенос captcha-оркестрации
 * TunnelManager: Go-клиент шлёт `CAPTCHA_SOLVE|mode|redirectUri|token`,
 * движок отдаёт строку-результат в stdin как `CAPTCHA_RESULT|<token>` (или
 * `CAPTCHA_RESULT|error:<причина>`).
 *
 * В qWDTT решали CaptchaWebViewManager (скрытая авто-попытка) и
 * ManlCaptchaWebViewManager (видимый WebView с фолбэком по слайдеру).
 * В TURNPLUS первой версии WebView-решатель не переносится: это точка
 * подключения — реализуйте [WdttCaptchaBridge] и поставьте её в
 * [WdttEngine.captchaBridge]. Сейчас авто-режим капчи решает сам Go-клиент
 * (captchaMode=auto), поэтому заглушка [NoOpCaptchaBridge] достаточна:
 * движок ответит Go-клиенту "error:no captcha solver", и тот пойдёт дальше
 * по своему внутреннему оркестратору.
 */
interface WdttCaptchaBridge {
    /**
     * Решить капчу и вернуть токен (в том виде, в котором Go-клиент ждёт его
     * в CAPTCHA_RESULT), либо null/исключение — тогда в Go уйдёт ошибка.
     *
     * @param mode запрошенный Go-клиентом режим:
     *   "auto" — одна короткая скрытая попытка для Go-оркестратора;
     *   "manual" — сразу видимый WebView;
     *   "selected" — режим, выбранный пользователем в UI.
     * @param redirectUri URI, на который решатель должен перейти.
     * @param sessionToken токен сессии капчи от Go-клиента.
     */
    suspend fun solveCaptcha(mode: String, redirectUri: String, sessionToken: String): String?
}

/**
 * Решатель по умолчанию: решателя нет. Движок запишет в Go-клиент
 * "error:no captcha solver" (см. WdttEngine.handleCaptchaSolve).
 */
object NoOpCaptchaBridge : WdttCaptchaBridge {
    override suspend fun solveCaptcha(mode: String, redirectUri: String, sessionToken: String): String? = null
}
