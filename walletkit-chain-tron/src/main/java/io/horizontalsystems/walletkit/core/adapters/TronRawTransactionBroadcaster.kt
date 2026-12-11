package io.horizontalsystems.walletkit.core.adapters

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Broadcasts a signed TRON `CreatedTransaction` JSON directly to `wallet/broadcasttransaction`
 * while preserving every field in `raw_data` — specifically `raw_data.data` (the hex-encoded
 * THORChain swap memo).
 *
 * `tron-kit-android`'s `RawData` DTO omits `data: String?`, so calling `TronKit.send(createdTx,
 * signer)` strips `raw_data.data` when serializing `SignedTransaction` while `Signer.sign` signs
 * `raw_data_hex` (which contains protobuf field 10 `data`), causing Java-Tron nodes to reject the
 * signature or lose the memo.
 */
object TronRawTransactionBroadcaster {
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    internal val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** Returns true when the server-built `CreatedTransaction` JSON carries a non-empty `raw_data.data` memo. */
    fun hasRawDataMemo(rawTransactionJson: String): Boolean {
        val root = runCatching { JsonParser.parseString(rawTransactionJson) }.getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return false
        val rawData = root.get("raw_data")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return false
        val data = rawData.get("data")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
        return !data.isNullOrBlank()
    }

    /**
     * Attaches `"signature": [signatureHex]` to the original server-built transaction JSON object,
     * preserving `raw_data` (including `raw_data.data`), `raw_data_hex`, `txID`, and `visible`
     * verbatim.
     */
    fun buildSignedBroadcastJson(rawTransactionJson: String, signatureHex: String): String {
        require(signatureHex.isNotBlank()) { "Signature hex must not be blank" }
        val root = JsonParser.parseString(rawTransactionJson)
            .takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw IllegalStateException("TRON raw transaction must be a JSON object")
        val copy = root.deepCopy()
        copy.remove("Error")
        val signatures = JsonArray().apply { add(signatureHex) }
        copy.add("signature", signatures)
        return gson.toJson(copy)
    }

    internal fun broadcastUrl(baseUrl: URL): String {
        val parsed = baseUrl.toString().toHttpUrl()
        val builder = parsed.newBuilder()
        val segments = parsed.pathSegments
        if (segments.isNotEmpty() && segments.last().isEmpty()) {
            builder.removePathSegment(segments.lastIndex)
        }
        return builder.addPathSegments("wallet/broadcasttransaction").build().toString()
    }

    suspend fun broadcastSignedTransaction(
        baseUrl: URL,
        apiKeys: List<String>,
        auth: String?,
        signedJson: String,
        fallbackTxId: String,
        client: OkHttpClient = defaultClient,
    ): String = withContext(Dispatchers.IO) {
        val targetUrl = broadcastUrl(baseUrl)
        val authHeader = auth?.let {
            "Basic " + Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8))
        }
        val keyAttempts = if (apiKeys.isEmpty()) listOf<String?>(null) else apiKeys

        var lastResponseCode = -1
        var lastResponseBody = ""
        for ((index, apiKey) in keyAttempts.withIndex()) {
            val requestBuilder = Request.Builder()
                .url(targetUrl)
                .post(signedJson.toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
            if (authHeader != null) {
                requestBuilder.header("Authorization", authHeader)
            }
            if (!apiKey.isNullOrBlank()) {
                requestBuilder.header("TRON-PRO-API-KEY", apiKey)
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                lastResponseCode = response.code
                lastResponseBody = response.body.string()
                if (response.code == 429 && index < keyAttempts.lastIndex) {
                    return@use
                }
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "TRON broadcast failed: HTTP ${response.code} ${lastResponseBody.take(256)}"
                    )
                }
                val parsed = runCatching { JsonParser.parseString(lastResponseBody) }.getOrNull()
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?: throw IllegalStateException("Empty TRON broadcast response")
                val result = parsed.get("result")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                    ?.asBoolean
                    ?: false
                if (!result) {
                    val code = parsed.get("code")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString
                        ?: "UNKNOWN"
                    val rawMessage = parsed.get("message")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString
                        .orEmpty()
                    val decodedMessage = hexStringToUtf8OrRaw(rawMessage)
                    throw IllegalStateException("$code: $decodedMessage")
                }
                val txId = parsed.get("txid")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString
                    ?.takeIf { it.isNotBlank() }
                return@withContext txId ?: fallbackTxId
            }
        }
        throw IllegalStateException("TRON broadcast failed: HTTP $lastResponseCode ${lastResponseBody.take(256)}")
    }

    internal fun hexStringToUtf8OrRaw(value: String): String {
        if (value.isEmpty() || value.length % 2 != 0) return value
        val bytes = ByteArray(value.length / 2)
        for (i in bytes.indices) {
            val hi = value[i * 2].digitToIntOrNull(16) ?: return value
            val lo = value[i * 2 + 1].digitToIntOrNull(16) ?: return value
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }
}
