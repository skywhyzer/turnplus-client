package com.turnplus.app

import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.app.vk.VkCallStatus
import com.turnplus.app.vk.VkOAuthClient
import com.turnplus.app.vk.VkPoolCall
import com.turnplus.app.vk.VkPoolHealthChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VkCallPoolTest {

    @Test
    fun normalizeInviteHashHandlesUrlsRawAndInvalid() {
        assertEquals(
            "AbCdEf_12345-xy",
            VkCallPoolLogic.normalizeInviteHash("https://vk.com/call/join/AbCdEf_12345-xy?foo=1#bar"),
        )
        assertEquals(
            "ValidHash9876",
            VkCallPoolLogic.normalizeInviteHash("ValidHash9876"),
        )
        assertNull(VkCallPoolLogic.normalizeInviteHash("https://example.com/not-a-call"))
        assertNull(VkCallPoolLogic.normalizeInviteHash("bad"))
        assertNull(VkCallPoolLogic.normalizeInviteHash("   "))
    }

    @Test
    fun normalizeInviteHashCanonicalizesOkJoinLinks() {
        assertEquals(
            "https://ok.ru/joincall/AbCdEf_12345-xy",
            VkCallPoolLogic.normalizeInviteHash("https://ok.ru/joincall/AbCdEf_12345-xy?foo=1#bar"),
        )
        assertEquals(
            "https://ok.ru/joincall/tok",
            VkCallPoolLogic.normalizeInviteHash("HTTP://OK.RU/JOINCALL/tok"),
        )
        assertEquals(
            "https://ok.ru/joincall/tok",
            VkCallPoolLogic.normalizeInviteHash("https://m.ok.ru/joincall/tok/"),
        )
        // Прочие хосты и неполные ОК-ссылки — по-прежнему null.
        assertNull(VkCallPoolLogic.normalizeInviteHash("https://example.com/not-a-call"))
        assertNull(VkCallPoolLogic.normalizeInviteHash("https://ok.ru/joincall/"))
    }

    @Test
    fun selectHashesForSessionKeepsFullOkJoinLinks() {
        val okLink = "https://ok.ru/joincall/AbCdEf_12345-xy"
        val calls = listOf(
            VkPoolCall(
                id = "1",
                label = "ОК-звонок",
                hash = okLink,
                status = VkCallStatus.WORKING,
                connectLatencyMs = 120L,
            ),
        )
        assertEquals(listOf(okLink), VkCallPoolLogic.selectHashesForSession(calls))
    }

    @Test
    fun selectHashesForSessionPrioritizesFastestWorkingAndExcludesBroken() {
        val calls = listOf(
            VkPoolCall(
                id = "1",
                label = "Звонок #1",
                hash = "hashDead123",
                status = VkCallStatus.UNREACHABLE,
                connectLatencyMs = 50L,
                excludedUntilCheck = true,
            ),
            VkPoolCall(
                id = "2",
                label = "Звонок #2",
                hash = "hashSlow123",
                status = VkCallStatus.WORKING,
                connectLatencyMs = 420L,
                excludedUntilCheck = false,
            ),
            VkPoolCall(
                id = "3",
                label = "Звонок #3",
                hash = "hashFast123",
                status = VkCallStatus.WORKING,
                connectLatencyMs = 140L,
                excludedUntilCheck = false,
            ),
            VkPoolCall(
                id = "4",
                label = "Звонок #4",
                hash = "hashExcludedWorking",
                status = VkCallStatus.WORKING,
                connectLatencyMs = 80L,
                excludedUntilCheck = true,
            ),
            VkPoolCall(
                id = "5",
                label = "Звонок #5",
                hash = "hashUnknown123",
                status = VkCallStatus.UNKNOWN,
                excludedUntilCheck = false,
            ),
        )

        val selected = VkCallPoolLogic.selectHashesForSession(calls)
        assertEquals(listOf("hashFast123", "hashSlow123"), selected)
    }

    @Test
    fun selectHashesForSessionFallsBackToUnknownWhenNoWorkingYet() {
        val calls = listOf(
            VkPoolCall(
                id = "1",
                label = "Звонок #1",
                hash = "hashDead123",
                status = VkCallStatus.UNREACHABLE,
                excludedUntilCheck = true,
            ),
            VkPoolCall(
                id = "2",
                label = "Звонок #2",
                hash = "hashUnknown123",
                status = VkCallStatus.UNKNOWN,
                excludedUntilCheck = false,
            ),
        )
        assertEquals(listOf("hashUnknown123"), VkCallPoolLogic.selectHashesForSession(calls))
        assertEquals(emptyList<String>(), VkCallPoolLogic.selectHashesForSession(calls, includeUncheckedFallback = false))
    }

    @Test
    fun extractTokenDataParsesFragmentRedirect() {
        val url = "https://oauth.vk.com/blank.html#access_token=tok_abc123&expires_in=0&user_id=424242"
        assertEquals("tok_abc123" to "424242", VkOAuthClient.extractTokenData(url))
        assertNull(VkOAuthClient.extractTokenData("https://oauth.vk.com/blank.html#error=access_denied"))
    }

    @Test
    fun parseV2OutcomeExtractsTimingsAndStatuses() {
        val json = """
            {"index":1,"input":"https://vk.com/call/join/testHash12","hash":"testHash12","status":"ok","message":"Соединение установлено (255 мс, TURN urls=2)","api_ms":165,"turn_ms":90,"total_ms":255,"turn_urls":2}
        """.trimIndent()
        val parsed = VkPoolHealthChecker.parseV2Outcome(json)
        assertEquals("testHash12", parsed?.hash)
        assertEquals(VkCallStatus.WORKING, parsed?.status)
        assertEquals(255L, parsed?.totalMs)
        assertEquals(165L, parsed?.apiMs)
        assertEquals(90L, parsed?.turnMs)

        assertEquals(VkCallStatus.UNREACHABLE, VkPoolHealthChecker.mapStatus("turn_error"))
        assertEquals(VkCallStatus.UNREACHABLE, VkPoolHealthChecker.mapStatus("dead"))
        assertEquals(VkCallStatus.CAPTCHA, VkPoolHealthChecker.mapStatus("captcha"))
        assertEquals(VkCallStatus.RATE_LIMITED, VkPoolHealthChecker.mapStatus("limited"))
    }
}
