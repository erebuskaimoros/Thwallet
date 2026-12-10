package io.horizontalsystems.walletkit.modules.multiswap.providers

import android.util.Log
import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import io.horizontalsystems.walletkit.core.providers.IAppConfigProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP client and retry policy for the THORChain Swap Aggregator v3 API
 * (`https://api.thorchain.org/v3/`).
 *
 * All aggregator callers (multi-swap providers, provider metadata sync, swap tracking,
 * PrivateSend, CrossPay) share one Retrofit + OkHttpClient instance per config tuple instead
 * of allocating a separate client per provider.
 */
object USwapApiClient {
    private const val TAG = "USwapApiClient"
    const val HEADER_API_KEY = "X-API-Key"
    const val HEADER_SESSION_ID = "X-Session-Id"
    const val HEADER_REQUEST_ID = "X-Request-Id"
    const val HEADER_RETRY_AFTER = "Retry-After"
    const val HEADER_USER_AGENT = "User-Agent"

    private data class CacheKey(
        val baseUrl: String,
        val apiKey: String,
        val userAgent: String,
    )

    private val apiCache = ConcurrentHashMap<CacheKey, UnstoppableAPI>()

    private val logger = HttpLoggingInterceptor { Timber.d(it) }.apply {
        level = HttpLoggingInterceptor.Level.BASIC
    }

    private val gson = GsonBuilder()
        .setStrictness(Strictness.LENIENT)
        .create()

    fun userAgent(appVersion: String?): String =
        if (!appVersion.isNullOrBlank()) "Thwallet/$appVersion (Android)" else "Thwallet (Android)"

    fun get(appConfigProvider: IAppConfigProvider): UnstoppableAPI = get(
        baseUrl = appConfigProvider.uswapApiBaseUrl,
        apiKey = appConfigProvider.uswapApiKey,
        userAgent = userAgent(appConfigProvider.appVersion),
    )

    fun get(
        baseUrl: String,
        apiKey: String,
        userAgent: String = userAgent(null),
    ): UnstoppableAPI {
        val normalizedUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        val key = CacheKey(normalizedUrl, apiKey, userAgent)
        return apiCache.computeIfAbsent(key) { create(it.baseUrl, it.apiKey, it.userAgent) }
    }

    fun create(
        baseUrl: String,
        apiKey: String,
        userAgent: String = userAgent(null),
    ): UnstoppableAPI {
        val headersInterceptor = Interceptor { chain ->
            val requestBuilder = chain.request().newBuilder()
                .header(HEADER_USER_AGENT, userAgent)
            if (apiKey.isNotBlank()) {
                requestBuilder.header(HEADER_API_KEY, apiKey)
            }
            chain.proceed(requestBuilder.build())
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(logger)
            .addInterceptor(headersInterceptor)
            .build()

        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build()
            .create(UnstoppableAPI::class.java)
    }

    /** Extracts the server's `X-Request-Id` response header from an [HttpException], if present. */
    fun requestId(error: Throwable): String? =
        (error as? HttpException)?.response()?.headers()?.get(HEADER_REQUEST_ID)

    /**
     * Parses the `Retry-After` header as delay milliseconds. Supports integer seconds per
     * THORChain Aggregator v3 `429 Too Many Requests`; clamps to `[minDelayMs, maxDelayMs]`.
     */
    internal fun parseRetryAfterMs(
        headerValue: String?,
        defaultDelayMs: Long,
        minDelayMs: Long = 500L,
        maxDelayMs: Long = 30_000L,
    ): Long {
        val seconds = headerValue?.trim()?.toLongOrNull() ?: return defaultDelayMs.coerceIn(minDelayMs, maxDelayMs)
        val rawMs = if (seconds > Long.MAX_VALUE / 1000L) maxDelayMs else seconds * 1000L
        return rawMs.coerceIn(minDelayMs, maxDelayMs)
    }

    /**
     * Executes [block] with retry on:
     * - HTTP `429` honoring `Retry-After`
     * - HTTP `502`, `503`, `504` with exponential backoff (`1s`, `2s`, `4s`, ...)
     *
     * Logs `X-Request-Id` on retryable and terminal HTTP failures for support diagnostics.
     */
    suspend fun <T> executeWithRetry(
        operation: String,
        maxAttempts: Int = 5,
        baseDelayMs: Long = 1_000L,
        maxRetryAfterMs: Long = 30_000L,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        block: suspend () -> T,
    ): T {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                val httpCode = e.code()
                val reqId = requestId(e)
                val retryable = httpCode == 429 || httpCode == 502 || httpCode == 503 || httpCode == 504
                if (!retryable || attempt >= maxAttempts) {
                    if (reqId != null) {
                        runCatching { Log.w(TAG, "$operation failed HTTP $httpCode (X-Request-Id=$reqId)") }
                    }
                    throw e
                }
                val waitMs = if (httpCode == 429) {
                    parseRetryAfterMs(
                        headerValue = e.response()?.headers()?.get(HEADER_RETRY_AFTER),
                        defaultDelayMs = backoffDelayMs(baseDelayMs, attempt),
                        maxDelayMs = maxRetryAfterMs,
                    )
                } else {
                    backoffDelayMs(baseDelayMs, attempt)
                }
                runCatching {
                    Log.w(TAG, "$operation HTTP $httpCode (attempt $attempt/$maxAttempts, wait=${waitMs}ms, X-Request-Id=$reqId)")
                }
                delayFn(waitMs)
                attempt++
            }
        }
    }

    internal fun backoffDelayMs(baseDelayMs: Long, attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 10)
        return (baseDelayMs shl shift).coerceAtMost(16_000L)
    }
}
