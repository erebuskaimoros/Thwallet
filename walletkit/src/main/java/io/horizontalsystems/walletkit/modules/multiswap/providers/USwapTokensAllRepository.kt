package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.isEvm
import kotlinx.coroutines.CompletableDeferred
import retrofit2.HttpException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class USwapTokenScope(val queryValue: String) {
    Catalog("catalog"),
    All("all"),
}

enum class USwapUnifiedTokenSource(val raw: String) {
    Catalog("catalog"),
    Lifi("lifi"),
    Coingecko("coingecko"),
    Unknown("unknown");

    companion object {
        fun fromRaw(raw: String?): USwapUnifiedTokenSource = when (raw?.trim()?.lowercase(Locale.US)) {
            "catalog" -> Catalog
            "lifi" -> Lifi
            "coingecko" -> Coingecko
            else -> Unknown
        }
    }
}

/**
 * Fetches and caches `GET /v3/tokens/all` with per-`(scope, chain)` `ETag` / `If-None-Match` (`304`)
 * support and in-flight request deduplication.
 *
 * Per THORChain Swap API v3 guidance:
 * - Default `scope=catalog` returns the combined provider catalog (< 1 MB).
 * - `scope=all` adds non-catalog tokens tradable via DEXes and LI.FI (~38k tokens whole; ~0.7 MB
 *   gzipped for Ethereum alone). Prefer passing a single `chain` filter lazily when a user opens
 *   a chain rather than blocking startup on the full list.
 * - Match outside tokens strictly by contract/mint **address** (never by ticker), and still
 *   apply `/v3/providers` suspension checks separately.
 */
class USwapTokensAllRepository(
    private val api: UnstoppableAPI,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    data class CacheKey(
        val scope: USwapTokenScope,
        val chain: String?,
    )

    private data class CacheEntry(
        val tokens: List<UnstoppableAPI.Response.UnifiedToken>,
        val etag: String?,
        val fetchedAtMs: Long,
    )

    private val cache = ConcurrentHashMap<CacheKey, CacheEntry>()
    private val inFlight = ConcurrentHashMap<CacheKey, CompletableDeferred<List<UnstoppableAPI.Response.UnifiedToken>>>()

    fun cachedTokens(scope: USwapTokenScope = USwapTokenScope.Catalog, chain: String? = null): List<UnstoppableAPI.Response.UnifiedToken>? {
        val key = CacheKey(scope, cacheChainKey(chain))
        return cache[key]?.tokens
    }

    fun cachedEtag(scope: USwapTokenScope = USwapTokenScope.Catalog, chain: String? = null): String? {
        val key = CacheKey(scope, cacheChainKey(chain))
        return cache[key]?.etag
    }

    fun clearCache() {
        cache.clear()
    }

    /**
     * Loads the unified token list for [scope] and optional single [chain] (code like `"ETH"`, `"SOL"`,
     * or chainId like `"1"`). Sends `If-None-Match` when a cached `ETag` exists and returns the cached
     * list on HTTP `304 Not Modified`.
     *
     * Throws [IllegalArgumentException] if [chain] contains multiple comma-separated chains (which
     * the server rejects with HTTP 400).
     */
    suspend fun loadTokens(
        scope: USwapTokenScope = USwapTokenScope.Catalog,
        chain: String? = null,
        forceRefresh: Boolean = false,
        maxAgeMs: Long = DEFAULT_CACHE_TTL_MS,
    ): List<UnstoppableAPI.Response.UnifiedToken> {
        val normalizedChain = normalizeChainFilter(chain)
        val key = CacheKey(scope, normalizedChain?.lowercase(Locale.US))

        val existing = cache[key]
        if (!forceRefresh && existing != null && (nowMs() - existing.fetchedAtMs) < maxAgeMs) {
            return existing.tokens
        }

        val deferred = CompletableDeferred<List<UnstoppableAPI.Response.UnifiedToken>>()
        val running = inFlight.putIfAbsent(key, deferred)
        if (running != null) {
            return running.await()
        }

        try {
            val scopeParam = if (scope == USwapTokenScope.All) USwapTokenScope.All.queryValue else null
            val ifNoneMatch = existing?.etag

            val response = USwapApiClient.executeWithRetry(
                operation = "tokens_all:${scope.queryValue}:${normalizedChain ?: "all"}",
                maxAttempts = 3,
            ) {
                val res = api.tokensAll(
                    scope = scopeParam,
                    chain = normalizedChain,
                    ifNoneMatch = ifNoneMatch,
                )
                if (!res.isSuccessful && res.code() != HTTP_NOT_MODIFIED) {
                    throw HttpException(res)
                }
                res
            }

            val resolvedTokens = if (response.code() == HTTP_NOT_MODIFIED) {
                val cached = existing?.tokens
                    ?: throw IllegalStateException("Received HTTP 304 for /v3/tokens/all without cached body")
                val refreshedEtag = response.headers()["ETag"]?.takeIf { it.isNotBlank() } ?: existing.etag
                cache[key] = CacheEntry(tokens = cached, etag = refreshedEtag, fetchedAtMs = nowMs())
                cached
            } else {
                val body = response.body().orEmpty()
                val newEtag = response.headers()["ETag"]?.takeIf { it.isNotBlank() }
                cache[key] = CacheEntry(tokens = body, etag = newEtag, fetchedAtMs = nowMs())
                body
            }

            deferred.complete(resolvedTokens)
            return resolvedTokens
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    /** Convenience per-chain loader (`GET /v3/tokens/all?scope=all&chain=<CODE>`). */
    suspend fun loadForBlockchain(
        blockchainType: BlockchainType,
        scope: USwapTokenScope = USwapTokenScope.All,
        forceRefresh: Boolean = false,
        maxAgeMs: Long = DEFAULT_CACHE_TTL_MS,
    ): List<UnstoppableAPI.Response.UnifiedToken> {
        val chainFilter = chainFilterFor(blockchainType) ?: return emptyList()
        return loadTokens(
            scope = scope,
            chain = chainFilter,
            forceRefresh = forceRefresh,
            maxAgeMs = maxAgeMs,
        )
    }

    companion object {
        const val HTTP_NOT_MODIFIED = 304
        const val DEFAULT_CACHE_TTL_MS = 60 * 60 * 1_000L // 1 hour

        /**
         * Validates and normalizes the optional `chain` query parameter.
         * Single chain per request only: comma-separated values (e.g. `"ETH,BSC"`) are rejected
         * up front because `/v3/tokens/all` refuses them with HTTP 400.
         */
        fun normalizeChainFilter(chain: String?): String? {
            val trimmed = chain?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            require(!trimmed.contains(',') && !trimmed.any { it.isWhitespace() }) {
                "GET /v3/tokens/all accepts a single chain code or chainId per request (got \"$trimmed\")"
            }
            return trimmed
        }

        private fun cacheChainKey(chain: String?): String? =
            normalizeChainFilter(chain)?.lowercase(Locale.US)

        private val chainIdByBlockchainType: Map<BlockchainType, String> by lazy {
            USwapProvider.chainIdBlockchainTypes.entries.associate { (k, v) -> v to k }
        }

        private val nativeIdentifierByBlockchainType: Map<BlockchainType, String> = mapOf(
            BlockchainType.Thorchain to "THOR.RUNE",
            BlockchainType.Mayachain to "MAYA.CACAO",
            BlockchainType.Cosmos to "GAIA.ATOM",
        )

        fun chainFilterFor(blockchainType: BlockchainType): String? =
            chainIdByBlockchainType[blockchainType]

        /**
         * Matches a token strictly by contract/mint **address** (never by ticker, per v3
         * outside-token safety guidance). Case-insensitive for EVM hex addresses; exact-case
         * for Base58 chains (Solana SPL, Tron TRC-20) and Stellar issuers.
         */
        fun findByAddress(
            tokens: List<UnstoppableAPI.Response.UnifiedToken>,
            blockchainType: BlockchainType,
            address: String,
        ): UnstoppableAPI.Response.UnifiedToken? {
            val targetChainId = chainIdByBlockchainType[blockchainType] ?: return null
            val trimmedAddress = address.trim()
            if (trimmedAddress.isEmpty()) return null

            return tokens.firstOrNull { entry ->
                if (!entry.chainId.equals(targetChainId, ignoreCase = true)) return@firstOrNull false
                val candidate = entry.address?.trim().orEmpty()
                if (candidate.isEmpty()) return@firstOrNull false
                if (blockchainType.isEvm) {
                    candidate.equals(trimmedAddress, ignoreCase = true)
                } else {
                    candidate == trimmedAddress
                }
            }
        }

        fun findNative(
            tokens: List<UnstoppableAPI.Response.UnifiedToken>,
            blockchainType: BlockchainType,
        ): UnstoppableAPI.Response.UnifiedToken? {
            val targetChainId = chainIdByBlockchainType[blockchainType] ?: return null
            val requiredIdentifier = nativeIdentifierByBlockchainType[blockchainType]
            return tokens.firstOrNull { entry ->
                if (!entry.chainId.equals(targetChainId, ignoreCase = true)) return@firstOrNull false
                if (!entry.address.isNullOrBlank()) return@firstOrNull false
                requiredIdentifier == null || entry.identifier.equals(requiredIdentifier, ignoreCase = true)
            }
        }

        /** Resolves a wallet [Token] to its matching [UnstoppableAPI.Response.UnifiedToken] entry by address/native type. */
        fun matchToken(
            tokens: List<UnstoppableAPI.Response.UnifiedToken>,
            token: Token,
        ): UnstoppableAPI.Response.UnifiedToken? = when (val type = token.type) {
            TokenType.Native,
            is TokenType.Derived,
            is TokenType.AddressTyped -> findNative(tokens, token.blockchainType)
            is TokenType.Eip20 -> findByAddress(tokens, token.blockchainType, type.address)
            is TokenType.Spl -> findByAddress(tokens, token.blockchainType, type.address)
            is TokenType.Jetton -> findByAddress(tokens, token.blockchainType, type.address)
            is TokenType.Nep141 -> findByAddress(tokens, token.blockchainType, type.contractId)
            is TokenType.ZanoAsset -> findByAddress(tokens, token.blockchainType, type.reference)
            is TokenType.Asset -> tokens.firstOrNull { entry ->
                entry.chainId.equals("stellar", ignoreCase = true) &&
                    entry.address == type.issuer &&
                    entry.ticker == type.code
            }
            else -> null
        }
    }
}
