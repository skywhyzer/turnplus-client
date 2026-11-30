// TURNPLUS Client — app: зонд «SNI не режется ТСПУ с телефона».
//
// Проверяет ПРЯМОЕ соединение телефона к https://<sni>/ по физической сети
// (мобильной/Wi-Fi, не через VPN-туннель): TLS 1.3 + ALPN h2, чтение до 32 КБ.
// Вердикт по сигнатуре отсечки ТСПУ (живой тест R58R305YFRB / 5.18.130.113):
// handshake проходит, затем обрыв/зависание после ~16–20 КБ downstream на
// зарубежном IP с временным блоком IP:port.
//
// enum/result/classify — чистые (JVM-тестируемые); сетевая часть — в object SniPhoneProbe.
package com.turnplus.app.deploy

import android.content.Context
import android.net.Network
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.turnplus.core.net.NetworkDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Вердикт телефонного зонда SNI. */
enum class SniPhoneVerdict {
    /** Прочитано ≥ [SNI_PHONE_PASS_BYTES]: прямое соединение не режется. */
    PASS,

    /** Обрыв/зависание при недокачанном теле — сигнатура отсечки ТСПУ. */
    THROTTLED,

    /** Ответ корректно закончился раньше порога: ни доказал, ни опроверг. */
    INCONCLUSIVE_SMALL,

    /** TLS/HTTP не поднялся вовсе (reset/timeout на handshake). */
    UNREACHABLE,

    /** Нет физической сети либо глушится весь канал (контрольный домен тоже не прошёл). */
    NO_NETWORK,
}

/** Результат телефонного зонда SNI. */
data class SniPhoneProbeResult(
    val host: String,
    val verdict: SniPhoneVerdict,
    val bytes: Int,
    val elapsedMs: Long,
    val httpStatus: Int,
    /** Заявленный размер тела; -1 = неизвестен. */
    val contentLength: Long,
    val error: String,
    /** "wifi" | "cell" | "other" | "unknown" — вердикт привязан к текущей сети. */
    val networkType: String,
)

/** Порог «не режется»: столько байт должно пройти по прямому соединению. */
const val SNI_PHONE_PASS_BYTES: Int = 32 * 1024

/**
 * Чистая (JVM-тестируемая) классификация телефонного зонда.
 *
 * @param bytes прочитано байт тела ответа
 * @param stalled чтение упало (таймаут/reset/обрыв), не дойдя до порога
 * @param contentLength заявленный размер тела; -1 = неизвестен
 * @param gotResponse HTTPS-ответ вообще получен (TLS поднят, статус есть)
 */
fun classifySniProbe(bytes: Int, stalled: Boolean, contentLength: Long, gotResponse: Boolean): SniPhoneVerdict = when {
    bytes >= SNI_PHONE_PASS_BYTES -> SniPhoneVerdict.PASS
    !gotResponse -> SniPhoneVerdict.UNREACHABLE
    stalled && (contentLength <= 0L || contentLength > bytes) -> SniPhoneVerdict.THROTTLED
    else -> SniPhoneVerdict.INCONCLUSIVE_SMALL
}

/**
 * Зонд SNI с телефона. Привязывает сокет и DNS к физической сети (пакет
 * приложения исключён из VPN, привязка — дополнительная гарантия), требует
 * TLS 1.3 + h2 (как Reality-клиент) и читает до [SNI_PHONE_PASS_BYTES] байт.
 * При неудаче сверяется с контрольным доменом, чтобы отличить «режется
 * конкретный SNI» от «нет сети/DPI глушит всё».
 */
object SniPhoneProbe {

    // Контрольный домен: российский, заведомо не под отсечкой.
    private const val CONTROL_HOST = "ya.ru"
    // OkHttp 4/5: connectTimeout/readTimeout принимают Long — константы держим Long.
    private const val CONNECT_TIMEOUT_MS = 4_000L
    private const val READ_TIMEOUT_MS = 6_000L
    private const val RANGE_BYTES = 65_535

    suspend fun probe(context: Context, host: String): SniPhoneProbeResult = withContext(Dispatchers.IO) {
        val network = NetworkDns.currentUnderlyingNetwork(context)
        if (network == null) {
            SniPhoneProbeResult(host, SniPhoneVerdict.NO_NETWORK, 0, 0, 0, -1L, "нет физической сети", "unknown")
        } else {
            val netType = networkType(context, network)
            val target = probeOnce(network, host, netType)
            if (target.verdict == SniPhoneVerdict.PASS || host.equals(CONTROL_HOST, ignoreCase = true)) {
                target
            } else {
                val control = probeOnce(network, CONTROL_HOST, netType)
                if (control.verdict != SniPhoneVerdict.PASS) {
                    // Сама сеть/DPI глушит всё: вердикт про конкретный SNI невозможен.
                    target.copy(
                        verdict = SniPhoneVerdict.NO_NETWORK,
                        error = "контрольный $CONTROL_HOST тоже не прошёл: " +
                            control.error.ifBlank { control.verdict.name },
                    )
                } else {
                    target
                }
            }
        }
    }

    private fun probeOnce(network: Network, host: String, networkType: String): SniPhoneProbeResult {
        val startedAt = System.currentTimeMillis()
        var bytes = 0
        var gotResponse = false
        var stalled = false
        var httpStatus = 0
        var contentLength = -1L
        var error = ""
        try {
            val spec = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
                .tlsVersions(TlsVersion.TLS_1_3)
                .build()
            val client = OkHttpClient.Builder()
                .socketFactory(network.socketFactory)
                // okhttp3.Dns — Kotlin-интерфейс (без SAM-конструктора): явный object.
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        network.getAllByName(hostname).toList()
                })
                .connectionSpecs(listOf(spec))
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
            val request = Request.Builder()
                .url("https://$host/")
                .header("Range", "bytes=0-$RANGE_BYTES")
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(request).execute().use { resp ->
                gotResponse = true
                httpStatus = resp.code
                contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val input = resp.body?.byteStream()
                if (input == null) {
                    error = "пустое тело ответа"
                } else {
                    val buffer = ByteArray(8 * 1024)
                    while (bytes < SNI_PHONE_PASS_BYTES) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                    }
                }
            }
        } catch (e: Exception) {
            stalled = true
            error = e.message ?: e.javaClass.simpleName
        }
        return SniPhoneProbeResult(
            host = host,
            verdict = classifySniProbe(bytes, stalled, contentLength, gotResponse),
            bytes = bytes,
            elapsedMs = System.currentTimeMillis() - startedAt,
            httpStatus = httpStatus,
            contentLength = contentLength,
            error = error,
            networkType = networkType,
        )
    }

    private fun networkType(context: Context, network: Network): String {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = cm.getNetworkCapabilities(network) ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            else -> "other"
        }
    }
}
