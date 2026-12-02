package com.turnplus.app

import com.turnplus.app.subscription.normalizeVkHashes
import com.turnplus.app.subscription.parseJsonProfile
import com.turnplus.app.subscription.parseQwdttUri
import com.turnplus.core.model.ServerEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class UriParsersVkHashesTest {

    @Test
    fun normalizeVkHashesKeepsOkJoinLinkWholeAndCanonical() {
        assertEquals(
            "https://ok.ru/joincall/AbCdEf_12345-xy",
            normalizeVkHashes("https://ok.ru/joincall/AbCdEf_12345-xy?foo=1#bar"),
        )
        assertEquals(
            "https://ok.ru/joincall/tok,hashOne",
            normalizeVkHashes("HTTP://OK.RU/JOINCALL/tok/ hashOne"),
        )
        // VK-ссылки и голые хеши нормализуются как раньше.
        assertEquals(
            "AbCdEf_12345-xy,hashOne",
            normalizeVkHashes("https://vk.com/call/join/AbCdEf_12345-xy?foo=1#bar,hashOne"),
        )
    }

    @Test
    fun jsonProfileWithOkJoinLinkKeepsItInHashes() {
        val server = parseJsonProfile(
            """{"peer":"192.0.2.3:56000","hashes":"https://ok.ru/joincall/AbCdEf_12345-xy"}""",
        ) as? ServerEntry.Wdtt
        assertEquals("https://ok.ru/joincall/AbCdEf_12345-xy", server?.server?.vkHashes)
    }

    @Test
    fun qwdttConfigAndLegacyLinksAcceptOkJoinLink() {
        val config = parseQwdttUri(
            "qwdtt://config?peer=192.0.2.3:56000&pass=secret" +
                "&hashes=https%3A%2F%2Fok.ru%2Fjoincall%2FAbCdEf_12345-xy",
        )
        assertEquals("https://ok.ru/joincall/AbCdEf_12345-xy", config.vkHashes)

        // Legacy wdtt://...: OK-ссылка содержит ':', но хеш — всё после 5-го поля.
        val legacy = parseQwdttUri("wdtt://192.0.2.1:56000:56001:9000:pass123:https://ok.ru/joincall/tok")
        assertEquals("https://ok.ru/joincall/tok", legacy.vkHashes)
    }
}
