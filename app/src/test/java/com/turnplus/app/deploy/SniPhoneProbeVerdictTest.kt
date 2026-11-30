package com.turnplus.app.deploy

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Классификация телефонного зонда SNI ([classifySniProbe]) — чистая функция,
 * JVM-тесты без сети и без Android.
 */
class SniPhoneProbeVerdictTest {

    @Test
    fun passWhenEnoughBytesDownloaded() {
        assertEquals(
            SniPhoneVerdict.PASS,
            classifySniProbe(SNI_PHONE_PASS_BYTES, stalled = false, contentLength = -1L, gotResponse = true),
        )
        assertEquals(
            SniPhoneVerdict.PASS,
            classifySniProbe(SNI_PHONE_PASS_BYTES + 1, stalled = false, contentLength = 64 * 1024L, gotResponse = true),
        )
    }

    @Test
    fun unreachableWhenNoHttpsResponse() {
        assertEquals(
            SniPhoneVerdict.UNREACHABLE,
            classifySniProbe(0, stalled = true, contentLength = -1L, gotResponse = false),
        )
        assertEquals(
            SniPhoneVerdict.UNREACHABLE,
            classifySniProbe(0, stalled = false, contentLength = -1L, gotResponse = false),
        )
    }

    @Test
    fun throttledWhenStalledWithPendingBody() {
        // Живая сигнатура отсечки ТСПУ: handshake прошёл, обрыв после ~16–20 КБ.
        assertEquals(
            SniPhoneVerdict.THROTTLED,
            classifySniProbe(17 * 1024, stalled = true, contentLength = -1L, gotResponse = true),
        )
        assertEquals(
            SniPhoneVerdict.THROTTLED,
            classifySniProbe(17 * 1024, stalled = true, contentLength = 64 * 1024L, gotResponse = true),
        )
        // Полная заморозка тела без единого байта — тоже сигнатура глушения.
        assertEquals(
            SniPhoneVerdict.THROTTLED,
            classifySniProbe(0, stalled = true, contentLength = -1L, gotResponse = true),
        )
    }

    @Test
    fun inconclusiveWhenBodyEndedEarly() {
        // Ответ корректно закончился раньше порога.
        assertEquals(
            SniPhoneVerdict.INCONCLUSIVE_SMALL,
            classifySniProbe(4 * 1024, stalled = false, contentLength = 4 * 1024L, gotResponse = true),
        )
        assertEquals(
            SniPhoneVerdict.INCONCLUSIVE_SMALL,
            classifySniProbe(4 * 1024, stalled = false, contentLength = -1L, gotResponse = true),
        )
        // Обрыв, но сервер сам заявил, что всё отправил.
        assertEquals(
            SniPhoneVerdict.INCONCLUSIVE_SMALL,
            classifySniProbe(4 * 1024, stalled = true, contentLength = 4 * 1024L, gotResponse = true),
        )
    }
}
