package io.horizontalsystems.walletkit.modules.multiswap.providers

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.chain.ChainRegistry
import io.horizontalsystems.walletkit.core.derivation
import io.horizontalsystems.walletkit.core.ethereum.EvmNetworkCatalog
import io.horizontalsystems.walletkit.core.hexStringToByteArray
import io.horizontalsystems.walletkit.core.isEvm
import io.horizontalsystems.walletkit.core.nativeTokenQueries
import io.horizontalsystems.walletkit.core.stripHexPrefix
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitFailedException
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitFailure
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitment
import io.horizontalsystems.walletkit.modules.multiswap.SwapFinalQuote
import io.horizontalsystems.walletkit.modules.multiswap.SwapMevProtection
import io.horizontalsystems.walletkit.modules.multiswap.SwapProviderQuote
import io.horizontalsystems.walletkit.modules.multiswap.SwapQuote
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.EvmTransactionData
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionSettings
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SwapNetworkFee
import io.horizontalsystems.walletkit.modules.multiswap.ui.DataFieldRecipient
import io.horizontalsystems.walletkit.modules.multiswap.ui.DataFieldSlippage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Base64
import java.util.Collections
import java.util.UUID

internal fun uSwapBlockchainType(chainId: String): BlockchainType? =
    USwapProvider.chainIdBlockchainTypes[chainId]

private val simpleUtxoBlockchainTypes = setOf(
    BlockchainType.Bitcoin,
    BlockchainType.BitcoinCash,
    BlockchainType.Litecoin,
    BlockchainType.Dogecoin,
    BlockchainType.Dash,
    BlockchainType.ECash,
)

internal fun buildUSwapSimpleUtxoSendData(
    blockchainType: BlockchainType,
    address: String,
    memo: String?,
    amount: BigDecimal,
    changeToFirstInput: Boolean = false,
    utxoFilters: UtxoFilters = UtxoFilters(),
): SendTransactionData.Btc {
    require(blockchainType in simpleUtxoBlockchainTypes) {
        "Not a simple UTXO chain: $blockchainType"
    }

    return SendTransactionData.Btc(
        address = address,
        memo = memo,
        amount = amount,
        recommendedGasRate = null,
        minimumSendAmount = null,
        changeToFirstInput = changeToFirstInput,
        utxoFilters = utxoFilters,
    )
}

internal fun vaultDepositUtxoFilters(blockchainType: BlockchainType): UtxoFilters =
    if (blockchainType == BlockchainType.Dogecoin) {
        UtxoFilters(
            scriptTypes = listOf(ScriptType.P2PKH),
            maxOutputsCountForInputs = 10,
        )
    } else {
        UtxoFilters(
            scriptTypes = listOf(ScriptType.P2PKH, ScriptType.P2WPKHSH, ScriptType.P2WPKH),
            maxOutputsCountForInputs = 10,
        )
    }

class USwapProvider(
    private val provider: UProvider,
    // Narrows the sell side to sources the host app can actually execute (e.g. a
    // route-calldata provider offered only where contract calls are possible).
    private val supportsSourceToken: (Token) -> Boolean = { true },
    // Whether /preview gets `sourceAddress` for this sell token — the server-built-tx
    // signal. An app that builds the source leg itself turns it off so the server returns
    // the plain deposit route instead of building and gas-estimating a transaction.
    private val shouldIncludeSourceAddress: (Token) -> Boolean = { provider.consumesServerBuiltTx(it) },
    // Builds the EVM source leg of a transfer route: the deposit calldata the app's own
    // signer executes. Defaults to the EVM chain plugin's plain transfer; an app whose
    // signer flow needs another shape supplies its own.
    private val buildEvmDepositTransfer: ((tokenIn: Token, amountIn: BigDecimal, depositAddress: String) -> SendTransactionData.Evm)? = null,
    // Optional API override for offline unit testing; defaults to the shared USwapApiClient.
    private val api: UnstoppableAPI? = null,
) : IMultiSwapProvider {
    override val id = "u_${provider.id}"
    override val title = provider.title
    override val type = provider.type
    override val amlPrecheck = provider.amlPrecheck
    override val isEvm = provider.isEvm
    override val requireTerms = provider.requireTerms

    override fun isSingleTransactionSwap(tokenInBlockchainTypeUid: String, tokenOutBlockchainTypeUid: String) = when (provider) {
        // LI.FI spans both: a same-chain pair is a plain single-tx DEX swap, a cross-chain
        // pair is deposit → bridge → delivery, so the flag depends on the pair, not the provider.
        UProvider.Lifi -> tokenInBlockchainTypeUid == tokenOutBlockchainTypeUid
        else -> provider.isSingleTransactionSwap
    }

    private val unstoppableAPI: UnstoppableAPI by lazy {
        api ?: USwapApiClient.get(App.appConfigProvider)
    }

    private val cacheKey = "$CACHE_VERSION_PREFIX$id"

    private val blockchainTypes = chainIdBlockchainTypes

    private val chainIdByBlockchainType = blockchainTypes.entries.associate { (k, v) -> v to k }

    private var assetsMap = mapOf<Token, String>()
    private var supportedBlockchainTypes = setOf<BlockchainType>()

    private sealed class ProviderData {
        data class TokenMap(val map: Map<Token, String>) : ProviderData()
        data class ChainIds(val ids: List<String>) : ProviderData()
    }

    internal fun seedForTesting(
        assets: Map<Token, String> = emptyMap(),
        chains: Set<BlockchainType> = emptySet(),
    ) {
        assetsMap = assets
        supportedBlockchainTypes = chains
    }

    override suspend fun start() {
        // STELLAR_DEX publishes no token list and serves Stellar only, so offer it immediately
        // without blocking on /v3/tokens.
        if (provider == UProvider.StellarDex) {
            supportedBlockchainTypes = setOf(BlockchainType.Stellar)
            return
        }

        SwapProviderCacheHelper.getCachedChainIds(cacheKey)?.let { chainIds ->
            supportedBlockchainTypes = chainIds.mapNotNull { blockchainTypes[it] }.toSet()
            return
        }

        SwapProviderCacheHelper.getCachedTokenMap(cacheKey) { it }?.let { map ->
            assetsMap = map
            return
        }

        when (val data = fetchProviderData()) {
            is ProviderData.TokenMap -> {
                assetsMap = data.map
                SwapProviderCacheHelper.saveTokenMap(cacheKey, data.map) { it }
            }
            is ProviderData.ChainIds -> {
                supportedBlockchainTypes = data.ids.mapNotNull { blockchainTypes[it] }.toSet()
                SwapProviderCacheHelper.saveChainIds(cacheKey, data.ids)
            }
        }
    }

    private suspend fun fetchProviderData(): ProviderData {
        val response = USwapApiClient.executeWithRetry(
            operation = "tokens:${provider.id}",
            maxAttempts = 3,
        ) {
            unstoppableAPI.tokens(provider.id)
        }
        val tokens = response.tokens

        if (tokens.isEmpty()) {
            return ProviderData.ChainIds(response.supportedChainIds)
        }

        val assetsMap = mutableMapOf<Token, String>()
        for (token in tokens) {
            val blockchainType = blockchainTypes[token.chainId] ?: continue

            // Catalog EVM chains are BlockchainType.Unsupported values, so handle the whole
            // EVM family before the exhaustive when instead of silently discarding them in its
            // Unsupported branch. Contract addresses are normalized to lowercase so checksummed
            // server responses always match the lowercase coin database.
            if (blockchainType.isEvm) {
                val tokenType = if (!token.address.isNullOrBlank()) {
                    TokenType.Eip20(token.address.lowercase())
                } else {
                    TokenType.Native
                }

                App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                    assetsMap[it] = token.identifier
                }
                continue
            }

            when (blockchainType) {
                BlockchainType.ArbitrumOne,
                BlockchainType.Avalanche,
                BlockchainType.Base,
                BlockchainType.BinanceSmartChain,
                BlockchainType.Ethereum,
                BlockchainType.Optimism,
                BlockchainType.Polygon,
                BlockchainType.Tron,
                BlockchainType.Fantom,
                BlockchainType.Gnosis,
                BlockchainType.ZkSync,
                BlockchainType.RobinhoodChain,
                BlockchainType.Arc,
                    -> {
                    val tokenType = if (!token.address.isNullOrBlank()) {
                        TokenType.Eip20(token.address)
                    } else {
                        TokenType.Native
                    }

                    App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Bitcoin,
                BlockchainType.BitcoinCash,
                BlockchainType.Litecoin,
                BlockchainType.Dogecoin,
                BlockchainType.Zcash,
                BlockchainType.Dash,
                BlockchainType.ECash,
                    -> {
                    var nativeTokenQueries = blockchainType.nativeTokenQueries

                    // filter out taproot for ltc
                    if (blockchainType == BlockchainType.Litecoin) {
                        nativeTokenQueries = nativeTokenQueries.filterNot {
                            it.tokenType.derivation == TokenType.Derivation.Bip86
                        }
                    }

                    val tokens = App.marketKit.tokens(nativeTokenQueries)
                    tokens.forEach {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Solana -> {
                    val tokenType = if (!token.address.isNullOrBlank()) {
                        TokenType.Spl(token.address)
                    } else {
                        TokenType.Native
                    }

                    App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Stellar -> {
                    val issuer = token.address
                    val tokenType = if (!issuer.isNullOrBlank()) {
                        // Classic asset: the server sends the issuer in `address` and the
                        // asset code in `ticker` (the Axelar ITS SHX case).
                        token.ticker?.let { TokenType.Asset(it, issuer) }
                    } else {
                        TokenType.Native
                    }

                    tokenType?.let {
                        App.marketKit.token(TokenQuery(blockchainType, it))
                    }?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Ton -> {
                    val tokenType = if (!token.address.isNullOrBlank()) {
                        TokenType.Jetton(token.address)
                    } else {
                        TokenType.Native
                    }

                    App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Monero -> {
                    App.marketKit.token(TokenQuery(blockchainType, TokenType.Native))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Thorchain,
                BlockchainType.Mayachain,
                BlockchainType.Cosmos -> {
                    // No address on these chains: the identifier is the asset notation itself
                    // (THOR.RUNE, THOR.RUJI, BTC-BTC, MAYA.CACAO, GAIA.ATOM), which the chain's plugin
                    // resolves to the bank denom the token is keyed on.
                    ChainRegistry[blockchainType]?.swapAssetTokenType(token.identifier)?.let { tokenType ->
                        App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                            assetsMap[it] = token.identifier
                        }
                    }
                }

                BlockchainType.Zano -> {
                    val tokenType = if (!token.address.isNullOrBlank()) {
                        TokenType.ZanoAsset(token.address)
                    } else {
                        TokenType.Native
                    }

                    App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                BlockchainType.Xrp -> {
                    // Native XRP only: the server lists no XRPL issued token (`address` is
                    // always null), and CanonicalAssetId maps TokenType.XrpAsset to no id, so
                    // a trust-line asset would be unsuspendable even if one appeared.
                    if (token.address.isNullOrBlank()) {
                        App.marketKit.token(TokenQuery(blockchainType, TokenType.Native))?.let {
                            assetsMap[it] = token.identifier
                        }
                    }
                }

                BlockchainType.Near -> {
                    // `address` is the NEP-141 contract; native NEAR has none (the server
                    // routes it through wrap.near itself, which is not the user's wNEAR token)
                    val tokenType = if (!token.address.isNullOrBlank()) {
                        TokenType.Nep141(token.address)
                    } else {
                        TokenType.Native
                    }

                    App.marketKit.token(TokenQuery(blockchainType, tokenType))?.let {
                        assetsMap[it] = token.identifier
                    }
                }

                is BlockchainType.Unsupported -> Unit
            }
        }

        return ProviderData.TokenMap(assetsMap)
    }

    override fun supports(blockchainType: BlockchainType): Boolean {
        // overriding fun supports(tokenFrom: Token, tokenTo: Token) makes this method redundant
        return true
    }

    override fun supports(tokenFrom: Token, tokenTo: Token): Boolean {
        if (!supportsSourceToken(tokenFrom)) return false
        return if (assetsMap.isNotEmpty()) {
            assetsMap.contains(tokenFrom) && assetsMap.contains(tokenTo)
        } else {
            // A raw-address identifier names no chain: the request carries the sell token's
            // chainId for both sides, so such a pair is only expressible on one chain.
            (!usesRawAddressIdentifiers || tokenFrom.blockchainType == tokenTo.blockchainType) &&
                tokenFrom.blockchainType in supportedBlockchainTypes &&
                tokenTo.blockchainType in supportedBlockchainTypes &&
                deriveIdentifier(tokenFrom) != null &&
                deriveIdentifier(tokenTo) != null
        }
    }

    private val usesRawAddressIdentifiers: Boolean
        get() = when (provider) {
            UProvider.Jupiter, UProvider.Lifi, UProvider.StellarDex -> false
            else -> true
        }

    // Raw asset encoding for providers that sync no token list from the server (the
    // /tokens response carries only supportedChainIds), so assets are encoded as raw
    // chain addresses instead of resolved through the asset map.
    internal fun deriveIdentifier(token: Token): String? = when (provider) {
        // Solana-only: raw SPL mint encoding, case-sensitive base58 — pass verbatim, never
        // re-cased. The wSOL mint means native SOL server-side. The Solana check also makes
        // `supports()` reject non-Solana pairs (`Native` alone would match any chain).
        UProvider.Jupiter -> if (token.blockchainType != BlockchainType.Solana) {
            null
        } else when (val type = token.type) {
            TokenType.Native -> WSOL_MINT
            // The wSOL TOKEN is not swappable here: the server reads the wSOL mint as native
            // SOL, so SOL→wSOL degenerates to "same asset" (wrapping is not a swap) and
            // X→wSOL would deliver native SOL while the user watches the wSOL token balance.
            is TokenType.Spl -> type.address.takeIf { it != WSOL_MINT }
            else -> null
        }
        // No token list, cross-chain: each side must be self-describing so the server resolves
        // a cross-chain pair without a shared `chainId` hint. EVM token → `<CHAIN>.<contract>`,
        // EVM native → `<CHAIN>.<0xeee…>`, Solana → `SOL.<mint>`, Tron → `TRON.TRX` / `TRON.<addr>`.
        UProvider.Lifi -> when (token.blockchainType) {
            BlockchainType.Solana -> when (val type = token.type) {
                TokenType.Native -> "SOL.$WSOL_MINT"
                is TokenType.Spl -> type.address.takeIf { it != WSOL_MINT }?.let { "SOL.$it" }
                else -> null
            }
            // Tron is TVM (base58 addresses, not `0x`): pass verbatim (case-sensitive).
            BlockchainType.Tron -> when (val type = token.type) {
                TokenType.Native -> "TRON.TRX"
                is TokenType.Eip20 -> "TRON.${type.address}"
                else -> null
            }
            else -> lifiChainCodes[token.blockchainType]?.let { code ->
                when (val type = token.type) {
                    is TokenType.Eip20 -> "$code.${type.address}"
                    TokenType.Native -> "$code.0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
                    else -> null
                }
            }
        }
        // Self-describing Stellar identifiers: native → `XLM.XLM`, classic asset →
        // `XLM.<CODE>-<ISSUER>` with the code verbatim (case-sensitive). The issuer is a `G…`
        // account; a Soroban contract token (`C…`) is not a classic asset and is not served.
        UProvider.StellarDex -> if (token.blockchainType != BlockchainType.Stellar) {
            null
        } else when (val type = token.type) {
            TokenType.Native -> "XLM.XLM"
            is TokenType.Asset -> type.issuer.takeIf { it.startsWith("G") }?.let { "XLM.${type.code}-$it" }
            else -> null
        }
        // Raw EVM address encoding (BARTER / ONEINCH / UNISWAP / PANCAKESWAP_API).
        else -> when (val type = token.type) {
            is TokenType.Eip20 -> type.address
            TokenType.Native if token.blockchainType.isEvm -> "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
            else -> null
        }
    }

    internal fun rateBatchKey(tokenIn: Token, tokenOut: Token): RateBatchKey? {
        val usingDerivedIdentifiers = assetsMap.isEmpty()
        val assetIn = assetsMap[tokenIn] ?: deriveIdentifier(tokenIn) ?: return null
        val assetOut = assetsMap[tokenOut] ?: deriveIdentifier(tokenOut) ?: return null
        val chainId = if (usingDerivedIdentifiers && provider != UProvider.Lifi && provider != UProvider.StellarDex) {
            chainIdByBlockchainType[tokenIn.blockchainType]
        } else {
            null
        }
        return RateBatchKey(sellAsset = assetIn, buyAsset = assetOut, chainId = chainId)
    }

    override suspend fun fetchQuote(
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
    ): SwapQuote {
        val sessionId = UUID.randomUUID().toString()
        val bestRoute = rateBestRoute(tokenIn, tokenOut, amountIn, BigDecimal("1"), sessionId)
        return buildSwapQuote(tokenIn, tokenOut, amountIn, bestRoute, sessionId)
    }

    internal suspend fun buildSwapQuote(
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
        bestRoute: UnstoppableAPI.Response.Route,
        sessionId: String?,
    ): SwapQuote {
        val approvalAddress = bestRoute.approvalSpenderOrExecution
        val actionRequired = approvalAddress?.let { spender ->
            val plugin = ChainRegistry[tokenIn.blockchainType]
            val allowance = plugin?.eip20Allowance(tokenIn, spender)
            plugin?.eip20ApproveAction(allowance, amountIn, spender, tokenIn)
        } ?: ChainRegistry[tokenOut.blockchainType]?.swapActivationAction(tokenOut)

        return SwapQuote(
            amountOut = bestRoute.expectedBuyAmountOrZero,
            tokenIn = tokenIn,
            tokenOut = tokenOut,
            amountIn = amountIn,
            actionRequired = actionRequired,
            estimationTime = bestRoute.estimatedTime?.total,
            extraData = SwapQuoteExtraData(bestRoute, sessionId),
        )
    }

    // /v3/rate — read-only price/route comparison narrowed to this provider.
    private suspend fun rateBestRoute(
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
        slippage: BigDecimal,
        sessionId: String?,
    ): UnstoppableAPI.Response.Route {
        val key = rateBatchKey(tokenIn, tokenOut) ?: throw IllegalStateException("No identifier for pair")

        val request = UnstoppableAPI.Request.Rate(
            sellAsset = key.sellAsset,
            buyAsset = key.buyAsset,
            sellAmount = amountIn.toPlainString(),
            slippage = slippage,
            providers = setOf(provider.id),
            chainId = key.chainId,
        )
        val response = executeRate(unstoppableAPI, request, sessionId)
        return selectBestRoute(response.routes.orEmpty())
            ?: throw NoSuchElementException("No routes")
    }

    // /v3/preview — the committed route shape for this single provider, without creating an order.
    private suspend fun previewSwap(
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
        slippage: BigDecimal,
        destinationAddress: String,
        sourceAddress: String?,
        refundAddress: String?,
        sellAsset: String?,
        buyAsset: String?,
        sendTransactionSettings: SendTransactionSettings?,
        sessionId: String?,
        destinationMemo: String? = null,
    ): UnstoppableAPI.Response.Route {
        val key = rateBatchKey(tokenIn, tokenOut)
        val assetIn = sellAsset ?: key?.sellAsset ?: throw IllegalStateException("No identifier for tokenIn")
        val assetOut = buyAsset ?: key?.buyAsset ?: throw IllegalStateException("No identifier for tokenOut")
        val chainId = key?.chainId

        val request = UnstoppableAPI.Request.Preview(
            sellAsset = assetIn,
            buyAsset = assetOut,
            sellAmount = amountIn.toPlainString(),
            slippage = slippage,
            provider = provider.id,
            destinationAddress = destinationAddress,
            refundAddress = refundAddress,
            sourceAddress = sourceAddress,
            chainId = chainId,
            networkFee = UnstoppableAPI.Request.NetworkFee.of(tokenIn, sendTransactionSettings),
            destinationMemo = destinationMemo.takeIf { provider == UProvider.HoudiniPrivate },
        )
        val route = try {
            USwapApiClient.executeWithRetry(
                operation = "preview:${provider.id}",
                maxAttempts = 3,
                maxRetryAfterMs = 5_000L,
            ) {
                unstoppableAPI.preview(request, sessionId)
            }
        } catch (e: HttpException) {
            parsePreviewHttpError(e)?.let { throw it }
            throw e
        }

        if (route.previewToken.isNullOrEmpty()) {
            throw IllegalStateException("Preview carries no token")
        }

        return route
    }

    // ----- Exact-output / Private send / CrossPay -----

    // The server-side id ("NEAR", "HOUDINI_PRIVATE", ...), matched against GET /v3/providers.
    val serverProviderId: String get() = provider.id

    fun supportsPrivateSend(token: Token) = supports(token, token)

    suspend fun privateSendRate(
        token: Token,
        amountOut: BigDecimal,
        slippage: BigDecimal,
        sessionId: String? = null,
    ): UnstoppableAPI.Response.Rate = exactOutputRate(token, token, amountOut, slippage, sessionId)

    suspend fun exactOutputRate(
        tokenIn: Token,
        tokenOut: Token,
        amountOut: BigDecimal,
        slippage: BigDecimal,
        sessionId: String? = null,
    ): UnstoppableAPI.Response.Rate {
        val key = rateBatchKey(tokenIn, tokenOut) ?: throw IllegalStateException("No identifier for pair")

        return executeRate(
            api = unstoppableAPI,
            request = UnstoppableAPI.Request.Rate(
                sellAsset = key.sellAsset,
                buyAsset = key.buyAsset,
                slippage = slippage,
                providers = setOf(provider.id),
                chainId = key.chainId,
                buyAmount = amountOut.toPlainString(),
            ),
            sessionId = sessionId,
        )
    }

    suspend fun privateSendPreview(
        token: Token,
        amountOut: BigDecimal,
        destinationAddress: String,
        refundAddress: String,
        slippage: BigDecimal,
        sessionId: String? = null,
    ): UnstoppableAPI.Response.Route =
        exactOutputPreview(token, token, amountOut, destinationAddress, refundAddress, slippage, includeSourceAddress = false, sessionId = sessionId)

    suspend fun exactOutputPreview(
        tokenIn: Token,
        tokenOut: Token,
        amountOut: BigDecimal,
        destinationAddress: String,
        refundAddress: String,
        slippage: BigDecimal,
        includeSourceAddress: Boolean = false,
        sessionId: String? = null,
    ): UnstoppableAPI.Response.Route {
        val key = rateBatchKey(tokenIn, tokenOut) ?: throw IllegalStateException("No identifier for pair")

        val sourceAddress = if (includeSourceAddress && shouldIncludeSourceAddress(tokenIn)) {
            SwapHelper.getSendingAddressForToken(tokenIn)
        } else {
            null
        }

        val route = USwapApiClient.executeWithRetry(
            operation = "exactOutputPreview:${provider.id}",
            maxAttempts = 3,
            maxRetryAfterMs = 5_000L,
        ) {
            unstoppableAPI.preview(
                UnstoppableAPI.Request.Preview(
                    sellAsset = key.sellAsset,
                    buyAsset = key.buyAsset,
                    slippage = slippage,
                    provider = provider.id,
                    destinationAddress = destinationAddress,
                    refundAddress = refundAddress,
                    sourceAddress = sourceAddress,
                    chainId = key.chainId,
                    buyAmount = amountOut.toPlainString(),
                ),
                sessionId = sessionId,
            )
        }

        if (route.previewToken.isNullOrEmpty()) {
            throw IllegalStateException("Preview carries no token")
        }

        return route
    }

    // /v3/commit for a route previewed here. Retries `409 in_progress` and `502`/`503`/`504`/`429`
    // idempotently with the SAME `previewToken` before throwing [UnstoppableAPI.CommitException].
    suspend fun commitPreview(
        previewToken: String,
        sessionId: String? = null,
        inboundTxHash: String? = null,
    ): UnstoppableAPI.Response.Commit = commitWithRetry(
        api = unstoppableAPI,
        previewToken = previewToken,
        sessionId = sessionId,
        inboundTxHash = inboundTxHash,
        consumedTokens = consumedPreviewTokens,
        inFlightTokens = inFlightPreviewTokens,
    )

    fun depositTransactionData(
        tokenIn: Token,
        depositAmount: BigDecimal,
        route: UnstoppableAPI.Response.Route,
    ): SendTransactionData = getSendTransactionData(tokenIn, depositAmount, route)

    fun depositTransactionData(
        tokenIn: Token,
        depositAmount: BigDecimal,
        depositAddress: String,
        attachment: UnstoppableAPI.Response.Attachment?,
    ): SendTransactionData {
        val route = UnstoppableAPI.Response.Route(
            sellAsset = null,
            buyAsset = null,
            expectedBuyAmount = null,
            minBuyAmount = null,
            estimatedTime = null,
            approvalSpender = null,
            execution = transferExecution(depositAddress, attachment),
            uuid = null,
        )
        return getSendTransactionData(tokenIn, depositAmount, route)
    }

    suspend fun refundAddress(
        tokenIn: Token,
        addressRules: UnstoppableAPI.Response.AddressRules? = null,
    ): String =
        if (tokenIn.blockchainType == BlockchainType.Zcash) {
            zcashSellAddresses(tokenIn, addressRules).refund
        } else {
            SwapHelper.getReceiveAddressForToken(tokenIn)
        }

    private suspend fun zcashSellAddresses(
        tokenIn: Token,
        addressRules: UnstoppableAPI.Response.AddressRules?,
    ): ZcashSellAddresses =
        ZcashSellAddresses.resolve(
            provider = provider,
            transparentAddress = { SwapHelper.getReceiveAddressForToken(tokenIn) },
            shieldedOnlyAddress = {
                ChainRegistry[BlockchainType.Zcash]?.swapShieldedRefundAddress(tokenIn)
                    ?: throw IllegalStateException("Zcash support is not available")
            },
            addressRules = addressRules,
        )

    private suspend fun resolveOwnZcashDestination(
        tokenOut: Token,
        tokenIn: Token,
        addressRules: UnstoppableAPI.Response.AddressRules?,
    ): String {
        val fallbackAllowsUnified = provider != UProvider.ThorChain &&
            provider != UProvider.ThorChainMemoless &&
            App.swapProviderInfoManager.deliversShieldedZcash(id, tokenIn)
        val effectiveRule = ZcashSellAddresses.effectiveDestinationRule(
            provider = provider,
            serverRule = addressRules?.destination,
            fallbackAllowsUnified = fallbackAllowsUnified,
        )
        val allowsUnified = effectiveRule?.allowsUnified ?: true
        return if (allowsUnified) {
            ChainRegistry[BlockchainType.Zcash]?.swapUnifiedReceiveAddress(tokenOut)
                ?: throw IllegalStateException("Zcash support is not available")
        } else {
            SwapHelper.getReceiveAddressForToken(tokenOut)
        }
    }

    override suspend fun fetchFinalQuote(
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
        sendTransactionSettings: SendTransactionSettings?,
        swapQuote: SwapQuote,
        recipient: io.horizontalsystems.walletkit.entities.Address?,
        slippage: BigDecimal,
    ): SwapFinalQuote {
        val extraData = swapQuote.extraData as? SwapQuoteExtraData
        val selectedRoute = extraData?.route
        val sessionId = extraData?.sessionId ?: UUID.randomUUID().toString()
        val initialRules = selectedRoute?.addressRules

        // Only wait for /v3/providers when route-level `addressRules` is absent and the provider
        // could potentially deliver shielded ZEC (THORChain always requires transparent/TEX).
        if (tokenOut.blockchainType == BlockchainType.Zcash &&
            provider != UProvider.ThorChain &&
            provider != UProvider.ThorChainMemoless &&
            initialRules?.destination == null &&
            !App.swapProviderInfoManager.hasExecutionTypes
        ) {
            App.swapProviderInfoManager.sync()
        }

        val zcashFallbackAllowsUnified = tokenOut.blockchainType == BlockchainType.Zcash &&
            provider != UProvider.ThorChain &&
            provider != UProvider.ThorChainMemoless &&
            App.swapProviderInfoManager.deliversShieldedZcash(id, tokenIn)

        suspend fun resolveAddresses(rules: UnstoppableAPI.Response.AddressRules?): Triple<String, String?, String> {
            val destination = when {
                recipient != null -> {
                    if (tokenOut.blockchainType == BlockchainType.Zcash) {
                        val effectiveRule = ZcashSellAddresses.effectiveDestinationRule(
                            provider = provider,
                            serverRule = rules?.destination,
                            fallbackAllowsUnified = zcashFallbackAllowsUnified,
                        )
                        ZcashSellAddresses.validateDestination(recipient.hex, effectiveRule)
                    }
                    recipient.hex
                }

                tokenOut.blockchainType == BlockchainType.Zcash ->
                    resolveOwnZcashDestination(tokenOut, tokenIn, rules)

                else -> SwapHelper.getReceiveAddressForToken(tokenOut)
            }

            val sourceAddress: String?
            val refundAddress: String
            if (tokenIn.blockchainType == BlockchainType.Zcash) {
                val addresses = zcashSellAddresses(tokenIn, rules)
                sourceAddress = addresses.source
                refundAddress = addresses.refund
            } else {
                sourceAddress = if (shouldIncludeSourceAddress(tokenIn)) {
                    SwapHelper.getSendingAddressForToken(tokenIn)
                } else {
                    null
                }
                refundAddress = SwapHelper.getReceiveAddressForToken(tokenIn)
            }

            return Triple(destination, sourceAddress, refundAddress)
        }

        var (destination, sourceAddress, refundAddress) = resolveAddresses(initialRules)

        val initialPreview = try {
            previewSwap(
                tokenIn = tokenIn,
                tokenOut = tokenOut,
                amountIn = amountIn,
                slippage = slippage,
                destinationAddress = destination,
                sourceAddress = sourceAddress,
                refundAddress = refundAddress,
                sellAsset = selectedRoute?.sellAsset,
                buyAsset = selectedRoute?.buyAsset,
                sendTransactionSettings = sendTransactionSettings,
                sessionId = sessionId,
            )
        } catch (e: UnstoppableAPI.PreviewAddressException) {
            // Handle future server enforcement of ZEC addressRules:
            // `400 { message, field, addressRules }`.
            val returnedRules = e.addressRules
            if (returnedRules != null &&
                (tokenOut.blockchainType == BlockchainType.Zcash || tokenIn.blockchainType == BlockchainType.Zcash)
            ) {
                if (e.field == "destinationAddress" &&
                    recipient != null &&
                    returnedRules.destination?.allowsUnified == false
                ) {
                    throw SwapError.TransparentZcashRequired()
                }
                val retried = resolveAddresses(returnedRules)
                destination = retried.first
                sourceAddress = retried.second
                refundAddress = retried.third
                previewSwap(
                    tokenIn = tokenIn,
                    tokenOut = tokenOut,
                    amountIn = amountIn,
                    slippage = slippage,
                    destinationAddress = destination,
                    sourceAddress = sourceAddress,
                    refundAddress = refundAddress,
                    sellAsset = selectedRoute?.sellAsset,
                    buyAsset = selectedRoute?.buyAsset,
                    sendTransactionSettings = sendTransactionSettings,
                    sessionId = sessionId,
                )
            } else {
                throw e
            }
        }

        // Enforce `addressRules.destination` returned on a `200 /v3/preview` response — and
        // enforce the provider's transparent-ZEC invariant even when `/v3/preview` omits
        // `addressRules` (e.g. THORChain never delivers shielded/unified ZEC).
        val (enforcedRoute, enforcedDestination) = enforcePreviewZcashDestinationRules(
            provider = provider,
            tokenOutBlockchainType = tokenOut.blockchainType,
            hasCustomRecipient = recipient != null,
            destination = destination,
            previewRoute = initialPreview,
            fallbackAllowsUnified = zcashFallbackAllowsUnified,
            resolveOwnDestination = { rules -> resolveOwnZcashDestination(tokenOut, tokenIn, rules) },
            repreview = { updatedDestination ->
                previewSwap(
                    tokenIn = tokenIn,
                    tokenOut = tokenOut,
                    amountIn = amountIn,
                    slippage = slippage,
                    destinationAddress = updatedDestination,
                    sourceAddress = sourceAddress,
                    refundAddress = refundAddress,
                    sellAsset = selectedRoute?.sellAsset,
                    buyAsset = selectedRoute?.buyAsset,
                    sendTransactionSettings = sendTransactionSettings,
                    sessionId = sessionId,
                )
            },
        )
        val bestRoute = enforcedRoute
        destination = enforcedDestination

        // Vault-settled providers (THORCHAIN, MAYACHAIN) MUST settle via `thorchain_deposit`;
        // refuse any missing or downgraded execution method that would bypass memo/calldata checks.
        ThorChainDepositRoute.requireVaultDeposit(provider, bestRoute.execution)

        // A THORChain-style deposit memo is what routes the outbound leg: a route without one
        // cannot be delivered, and one whose destination is not the recipient shown to the user
        // must not be signed.
        bestRoute.execution?.let { execution ->
            ThorChainDepositRoute.requireMemoDestination(execution, destination, tokenOut.blockchainType)
        }

        val amountOut = bestRoute.expectedBuyAmountOrZero

        // The server's `minBuyAmount` is the enforced floor the route can deliver — show it
        // directly as the "Guaranteed" amount instead of deriving one from slippage. `null`
        // means the route is a floating P2P estimate — nothing guarantees the amount (or applies
        // our slippage), so the confirm page must not show the "Guaranteed" or slippage rows.
        val amountOutMin = bestRoute.minBuyAmount
        val effectiveSlippage = if (bestRoute.minBuyAmount != null) slippage else null

        val fields = buildList {
            recipient?.let {
                add(DataFieldRecipient(it))
            }
            DataFieldSlippage.getField(effectiveSlippage)?.let {
                add(it)
            }
        }

        val execution = bestRoute.execution
        val sendTransactionData = if (execution != null) {
            getSendTransactionData(tokenIn, amountIn, bestRoute, sourceAddress)
        } else {
            // A transfer provider's deposit address exists only once the order does, so the
            // confirmation screen estimates the transfer against the server's stand-in account,
            // and [commit] rebuilds it for the real address. The screen shows no deposit address
            // meanwhile: the stand-in must never be mistaken for one.
            bestRoute.stubDepositAddress?.takeIf { it.isNotBlank() }?.let { stub ->
                getSendTransactionData(tokenIn, amountIn, bestRoute.copy(execution = transferExecution(stub, estimationAttachment(tokenIn))))
            }
        }

        return SwapFinalQuote(
            tokenIn = tokenIn,
            tokenOut = tokenOut,
            amountIn = amountIn,
            amountOut = amountOut,
            amountOutMin = amountOutMin,
            sendTransactionData = sendTransactionData,
            priceImpact = null,
            fields = fields,
            estimatedTime = bestRoute.estimatedTime?.total,
            slippage = effectiveSlippage,
            providerSwapId = null,
            fromAsset = assetsMap[tokenIn] ?: deriveIdentifier(tokenIn) ?: throw IllegalStateException("No identifier for tokenIn"),
            toAsset = assetsMap[tokenOut] ?: deriveIdentifier(tokenOut) ?: throw IllegalStateException("No identifier for tokenOut"),
            depositAddress = execution?.resolvedDepositAddress(),
            // On XRP transfer routes the identifier is a destination tag (rendered separately by
            // SendTransactionServiceXrp); on XRP thorchain_deposit routes the swap memo rides in
            // XRPL Memos and is shown here.
            depositMemo = resolveDisplayDepositMemo(execution, tokenIn.blockchainType),
            approvalSpender = bestRoute.approvalSpenderOrExecution,
            providerContext = PreviewContext(
                previewToken = bestRoute.previewToken ?: throw IllegalStateException("Preview carries no token"),
                route = bestRoute,
                tokenIn = tokenIn,
                amountIn = amountIn,
                sessionId = sessionId,
            ),
            mevProtectionAllowed = SwapMevProtection.allowedForRoute(execution, tokenIn, tokenOut),
        )
    }

    // A plain-transfer execution known from its parts, so the per-chain builders serve a deposit
    // whether it came in a route or is being priced against the preview's stand-in address.
    private fun transferExecution(depositAddress: String, attachment: UnstoppableAPI.Response.Attachment?) =
        UnstoppableAPI.Response.Execution(
            method = "transfer",
            chain = null,
            transactions = null,
            approval = null,
            depositAddress = depositAddress,
            amount = null,
            asset = null,
            attachment = attachment,
            unsignedTx = null,
            protocol = null,
            inboundAddress = null,
            memo = null,
            delivery = null,
        )

    // The attachment a stand-in estimate carries: Stellar payments to a provider name a memo, so a
    // placeholder stands in for its size and for the builder's requirement that one is present.
    private fun estimationAttachment(tokenIn: Token): UnstoppableAPI.Response.Attachment? =
        if (tokenIn.blockchainType == BlockchainType.Stellar) UnstoppableAPI.Response.Attachment("text", "0") else null

    override suspend fun commit(finalQuote: SwapFinalQuote): SwapCommitment {
        // Every quote this provider returns carries a context; a missing one can only mean the
        // quote came from elsewhere, and executing it as-is would skip creating the order.
        val context = finalQuote.providerContext as? PreviewContext
            ?: throw SwapCommitFailedException(SwapCommitFailure.Failed, IllegalStateException("Quote was not previewed"))

        // commit has side effects: never create an order from a cancelled task
        currentCoroutineContext().ensureActive()

        val commit = try {
            commitWithRetry(
                api = unstoppableAPI,
                previewToken = context.previewToken,
                sessionId = context.sessionId,
                consumedTokens = consumedPreviewTokens,
                inFlightTokens = inFlightPreviewTokens,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val commitException = UnstoppableAPI.CommitException.from(e)
            throw SwapCommitFailedException(commitException.toSwapCommitFailure(), commitException)
        }

        val uuid = commit.uuid
        if (commit.status != "ok" || uuid.isNullOrEmpty()) {
            throw SwapCommitFailedException(SwapCommitFailure.Failed, IllegalStateException("Commit answered ${commit.status} without a uuid"))
        }

        val execution = commit.execution
            ?: run {
                // Nothing to rebuild: only a preview that carried its own execution can be sent as
                // previewed. A transfer preview was built against the stand-in and has nowhere to go.
                if (context.route.execution == null || provider == UProvider.ThorChainMemoless) {
                    throw SwapCommitFailedException(SwapCommitFailure.Failed, IllegalStateException("Commit returned no deposit"))
                }
                return SwapCommitment(
                    quote = finalQuote.copy(providerSwapId = uuid, providerContext = null),
                    providerSwapId = uuid,
                    sessionId = context.sessionId,
                )
            }

        try {
            // A signed / thorchain preview already carries its final transaction; a different one
            // at commit would mean signing something the user never reviewed. Only a plain transfer
            // is ever rebuilt here, from its deposit address, amount, and attachment.
            val previewedExecution = context.route.execution
            if (previewedExecution != null && previewedExecution.method != "transfer") {
                throw IllegalStateException("Commit replaced a ${previewedExecution.method} execution")
            }
            if (execution.method != "transfer") {
                throw IllegalStateException("Commit returned a ${execution.method} execution")
            }
            // The order's floor can only hold or improve on what the user confirmed.
            val previewedMin = context.route.minBuyAmount
            val committedMin = commit.minBuyAmount
            if (previewedMin != null && committedMin != null && committedMin < previewedMin) {
                throw IllegalStateException("Commit lowered the guaranteed amount")
            }

            val isMemoless = provider == UProvider.ThorChainMemoless
            if (isMemoless) {
                if (execution.attachment != null) {
                    throw IllegalStateException("THORCHAIN_MEMOLESS commit must not carry an attachment")
                }
                val chain = execution.chain?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("THORCHAIN_MEMOLESS commit missing execution.chain")
                if (executionChainBlockchainType(chain) != context.tokenIn.blockchainType) {
                    throw IllegalStateException("Commit execution chain $chain does not match ${context.tokenIn.blockchainType}")
                }
            }

            // Honor `execution.amount` / `commit.sellAmount` (critical for transfer providers that
            // encode an order reference into the deposit amount, such as THORCHAIN_MEMOLESS).
            val committedAmount = resolveCommittedTransferAmount(
                previewedAmountIn = context.amountIn,
                executionAmountRaw = execution.amount,
                commitSellAmount = commit.sellAmount,
                requireExecutionAmount = isMemoless,
                maxDecimals = if (isMemoless) {
                    if (context.tokenIn.blockchainType == BlockchainType.Zcash) 8 else context.tokenIn.decimals
                } else {
                    null
                },
            )

            val route = context.route.merging(commit)
            val quote = finalQuote.copy(
                amountIn = committedAmount,
                amountOut = route.expectedBuyAmountOrZero,
                amountOutMin = route.minBuyAmount,
                sendTransactionData = getSendTransactionData(context.tokenIn, committedAmount, route),
                providerSwapId = uuid,
                depositAddress = execution.resolvedDepositAddress(),
                depositMemo = resolveDisplayDepositMemo(execution, context.tokenIn.blockchainType),
                providerContext = null,
            )
            return SwapCommitment(quote, uuid, context.sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SwapCommitFailedException) {
            throw e
        } catch (e: Throwable) {
            // The order exists server-side and lapses unfunded; the user gets a fresh quote.
            throw SwapCommitFailedException(SwapCommitFailure.Failed, e)
        }
    }

    override suspend fun reportInboundTxHash(providerSwapId: String, txHash: String, sessionId: String?) {
        USwapApiClient.executeWithRetry(
            operation = "signed:${provider.id}",
            maxAttempts = 5,
        ) {
            unstoppableAPI.signed(UnstoppableAPI.Request.Signed(providerSwapId, txHash), sessionId)
        }
    }

    // What [commit] needs from the preview: the token to commit, session id, and the route to
    // rebuild a transfer provider's deposit once the real address arrives.
    internal class PreviewContext(
        val previewToken: String,
        val route: UnstoppableAPI.Response.Route,
        val tokenIn: Token,
        val amountIn: BigDecimal,
        val sessionId: String?,
    )

    // Tokens that have reached a terminal commit outcome, plus tokens currently in flight.
    // Tokens returning retryable `409 in_progress` or `502` are NOT added to consumedPreviewTokens
    // so idempotent retries can reuse the exact same `previewToken`.
    private val consumedPreviewTokens: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val inFlightPreviewTokens: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    // A deposit attachment the chain cannot deliver readably must fail the route rather than
    // be silently kept local (Monero user note) or sent encrypted (Zano comment, shielded
    // Zcash memo): the provider matches the incoming deposit to its order by this identifier,
    // and a deposit it cannot match is typically unrecoverable.
    private fun resolvedDeliverableMemo(
        execution: UnstoppableAPI.Response.Execution,
        blockchainType: BlockchainType,
    ): String? {
        val memo = execution.resolvedMemo() ?: return null
        if (!blockchainType.memoDelivery.deliversAttachment) {
            throw IllegalStateException("Deposit attachment cannot be delivered on $blockchainType")
        }
        return memo
    }

    internal fun getSendTransactionData(
        tokenIn: Token,
        amountIn: BigDecimal,
        bestRoute: UnstoppableAPI.Response.Route,
        sourceAddress: String? = null,
    ): SendTransactionData {
        val blockchainType = tokenIn.blockchainType
        val execution = bestRoute.execution ?: throw IllegalStateException("No execution found")

        if (blockchainType.isEvm) {
            if (execution.method == "transfer") {
                // A plain transfer the app builds itself, so the same code prices the stand-in at
                // preview and the real deposit at commit; the server's unsignedTx is not consumed.
                // EVM carries no memo: an attachment would never reach the provider.
                resolvedDeliverableMemo(execution, blockchainType)
                val depositAddress = execution.depositAddress ?: throw IllegalStateException("No deposit address")

                return buildEvmDepositTransfer?.invoke(tokenIn, amountIn, depositAddress)
                    ?: ChainRegistry[blockchainType]?.depositTransferData(tokenIn, amountIn, depositAddress)
                    ?: throw IllegalStateException("No evm transfer builder for $blockchainType")
            }

            val signable = execution.primarySignable?.takeIf { it.kind == "evm" }
                ?: throw IllegalStateException("No evm tx found")
            val to = signable.to ?: throw IllegalStateException("No tx `to`")
            ThorChainDepositRoute.requireEvmTarget(to, execution)

            val transactionData = EvmTransactionData(
                to = to,
                value = BigInteger((signable.value ?: "0x0").stripHexPrefix(), 16),
                input = (signable.data ?: "0x").hexStringToByteArray()
            )
            ThorChainDepositRoute.requireEvmCalldata(transactionData.input, transactionData.value, execution, tokenIn, amountIn)

            return SendTransactionData.Evm(
                transactionData = transactionData,
                gasLimit = signable.gas?.let { BigInteger(it.stripHexPrefix(), 16).toLong() },
            )
        }

        when (blockchainType) {
            BlockchainType.Bitcoin,
            BlockchainType.BitcoinCash,
            BlockchainType.Litecoin,
            BlockchainType.Dogecoin,
            BlockchainType.Dash,
            BlockchainType.ECash,
                -> {
                // A vault deposit (thorchain_deposit) refunds to the transaction's first input and
                // cannot pay a taproot address, so it spends only non-taproot UTXOs (and P2PKH-only
                // on Dogecoin) and returns change to the first input. Every other route is a plain
                // send, which only the providers flagged for it accept.
                val vaultDeposit = ThorChainDepositRoute.isVaultDeposit(execution)
                if (!vaultDeposit && !provider.supportsSimpleUtxoTransactions) {
                    throw IllegalStateException("Only simple BTC tx providers are supported")
                }

                return buildUSwapSimpleUtxoSendData(
                    blockchainType = blockchainType,
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    // Deliverable here: the memo becomes an OP_RETURN output the provider can read.
                    memo = resolvedDeliverableMemo(execution, blockchainType),
                    amount = amountIn,
                    changeToFirstInput = vaultDeposit,
                    utxoFilters = if (vaultDeposit) vaultDepositUtxoFilters(blockchainType) else UtxoFilters(),
                )
            }

            BlockchainType.Thorchain,
            BlockchainType.Mayachain,
            BlockchainType.Cosmos -> {
                val expectedAddressPrefix = when (blockchainType) {
                    BlockchainType.Cosmos -> "cosmos"
                    BlockchainType.Thorchain -> "thor"
                    BlockchainType.Mayachain -> "maya"
                    else -> null
                }

                try {
                    amountIn.movePointRight(tokenIn.decimals).stripTrailingZeros().toBigIntegerExact()
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException(
                        "Deposit amount $amountIn exceeds ${tokenIn.decimals} decimal places for ${tokenIn.coin.code}",
                        e,
                    )
                }

                if (execution.method == "transfer") {
                    val executionChain = execution.chain?.takeIf { it.isNotBlank() }
                    if (executionChain != null && executionChainBlockchainType(executionChain) != blockchainType) {
                        throw IllegalStateException("Transfer execution chain $executionChain does not match $blockchainType")
                    }

                    // A deposit to a provider's own address, as every other chain builds it.
                    // Deliverable here: the bank memo is a plain, publicly readable field.
                    val depositAddress = execution.depositAddress
                        ?: throw IllegalStateException("No deposit address")
                    if (expectedAddressPrefix != null) {
                        ThorChainDepositRoute.requireBech32Prefix(
                            rawAddress = depositAddress,
                            expectedPrefix = expectedAddressPrefix,
                            label = "Deposit address",
                        )
                    }
                    execution.attachment?.let { attachment ->
                        if (attachment.type != "text" && attachment.type != "memo") {
                            throw IllegalStateException("$blockchainType cannot deliver a `${attachment.type}` attachment")
                        }
                    }
                    return SendTransactionData.Thorchain.Send(
                        address = depositAddress,
                        amount = amountIn,
                        memo = resolvedDeliverableMemo(execution, blockchainType).orEmpty(),
                    )
                }

                // Cosmos Hub only supports bank MsgSend to a THORChain inbound vault with memo,
                // never MsgDeposit without an inboundAddress.
                val allowMsgDeposit = blockchainType != BlockchainType.Cosmos
                return when (
                    val transfer = ThorChainDepositRoute.settlementTransfer(
                        execution = execution,
                        allowMsgDeposit = allowMsgDeposit,
                        expectedAddressPrefix = expectedAddressPrefix,
                    )
                ) {
                    is ThorChainDepositRoute.SettlementTransfer.Send -> SendTransactionData.Thorchain.Send(
                        address = transfer.inboundAddress,
                        amount = amountIn,
                        memo = transfer.memo,
                    )

                    is ThorChainDepositRoute.SettlementTransfer.Deposit -> {
                        check(blockchainType != BlockchainType.Cosmos) {
                            "MsgDeposit is not supported on Cosmos Hub"
                        }
                        SendTransactionData.Thorchain.Deposit(
                            asset = assetsMap[tokenIn] ?: throw IllegalStateException("No identifier for tokenIn"),
                            amount = amountIn,
                            memo = transfer.memo,
                        )
                    }
                }
            }

            BlockchainType.Solana -> {
                if (execution.method == "transfer") {
                    // Built locally like the EVM transfer; a plain SOL / SPL send carries no memo.
                    resolvedDeliverableMemo(execution, blockchainType)
                    return SendTransactionData.Solana.Simple(
                        address = execution.depositAddress ?: throw IllegalStateException("No deposit address"),
                        amount = amountIn,
                    )
                }

                if (ThorChainDepositRoute.isVaultDeposit(execution)) {
                    val resolvedSource = sourceAddress
                        ?: SwapHelper.getSendingAddressForToken(tokenIn)
                        ?: throw IllegalStateException("No Solana source address")
                    val serverMessage = execution.primarySignable
                        ?.takeIf { it.kind == "solana" }
                        ?.message
                        ?.takeIf { it.isNotBlank() }
                    val txBytes = if (serverMessage != null) {
                        Base64.getDecoder().decode(serverMessage.trim())
                    } else {
                        ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(
                            sourceAddress = resolvedSource,
                            execution = execution,
                            tokenIn = tokenIn,
                            amountIn = amountIn,
                        )
                    }
                    ThorChainSolanaDeposit.validateSolanaVaultDeposit(
                        rawTransaction = txBytes,
                        sourceAddress = resolvedSource,
                        execution = execution,
                        tokenIn = tokenIn,
                        amountIn = amountIn,
                    )
                    return SendTransactionData.Solana.WithRawTransaction(
                        rawTransaction = txBytes,
                        amount = amountIn,
                    )
                }

                val message = execution.primarySignable?.takeIf { it.kind == "solana" }?.message
                    ?: throw IllegalStateException("No solana tx found")

                return SendTransactionData.Solana.WithRawTransaction(
                    rawTransaction = Base64.getDecoder().decode(message.trim()),
                    amount = amountIn,
                )
            }

            BlockchainType.Tron -> {
                if (execution.method == "transfer") {
                    // Built locally like the EVM transfer; a simple send cannot carry the
                    // provider's crediting identifier.
                    resolvedDeliverableMemo(execution, blockchainType)
                    return SendTransactionData.Tron.Simple(
                        address = execution.depositAddress ?: throw IllegalStateException("No deposit address"),
                        amount = amountIn,
                    )
                }

                if (ThorChainDepositRoute.isVaultDeposit(execution)) {
                    val resolvedSource = sourceAddress
                        ?: SwapHelper.getSendingAddressForToken(tokenIn)
                        ?: throw IllegalStateException("No TRON source address")
                    ThorChainTronDeposit.validateTronVaultDeposit(
                        execution = execution,
                        tokenIn = tokenIn,
                        amountIn = amountIn,
                        sourceAddress = resolvedSource,
                    )
                }

                val tx = execution.primarySignable?.takeIf { it.kind == "tron" }?.tx
                    ?: throw IllegalStateException("No tron tx found")

                return SendTransactionData.Tron.WithCreateTransaction(
                    rawTransaction = tx.toString(),
                    tokenAmount = amountIn.takeIf { tokenIn.type is TokenType.Eip20 },
                )
            }

            BlockchainType.Stellar -> {
                // Server-built XDR envelope (signed_transaction — STELLAR_DEX and Axelar ITS):
                // sign and submit it. Otherwise a deposit-address transfer with the binding memo.
                execution.primarySignable?.takeIf { it.kind == "stellar" }?.xdr?.let { xdr ->
                    return SendTransactionData.Stellar.WithTransactionEnvelope(xdr)
                }

                // Deliverable here: a Stellar text memo is a plain, publicly readable field of
                // the payment transaction.
                val memo = resolvedDeliverableMemo(execution, blockchainType)
                    ?: throw IllegalStateException("No memo found")

                return SendTransactionData.Stellar.Regular(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    memo = memo,
                    amount = amountIn
                )
            }

            BlockchainType.Ton -> {
                if (execution.method == "transfer") {
                    // Built locally like the EVM transfer. Deliverable here: a TON comment is a
                    // plain, publicly readable field of the message.
                    return SendTransactionData.Ton.Regular(
                        address = execution.depositAddress ?: throw IllegalStateException("No deposit address"),
                        amount = amountIn,
                        memo = resolvedDeliverableMemo(execution, blockchainType),
                    )
                }

                val tx = execution.primarySignable?.takeIf { it.kind == "ton" }?.tx
                    ?: throw IllegalStateException("No ton tx found")

                return SendTransactionData.Ton.SendRequest(JSONObject(tx.toString()))
            }

            BlockchainType.Xrp -> {
                if (ThorChainDepositRoute.isVaultDeposit(execution)) {
                    val deposit = ThorChainDepositRoute.xrpVaultDeposit(execution, tokenIn)
                    return SendTransactionData.Xrp(
                        address = deposit.inboundAddress,
                        amount = amountIn,
                        destinationTag = null,
                        memo = deposit.memo,
                    )
                }

                // The identifier travels in the Payment's DestinationTag field rather than a
                // memo, so this builds the transfer from the tag — see [resolvedDestinationTag],
                // which refuses any attachment XRP cannot carry there.
                return SendTransactionData.Xrp(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    amount = amountIn,
                    destinationTag = execution.resolvedDestinationTag(),
                )
            }

            BlockchainType.Near -> {
                // A deposit-address transfer: NEAR, or `ft_transfer` for a NEP-141 token. A
                // native NEAR transfer has no memo field, so a route that needs one fails in
                // resolvedDeliverableMemo rather than sending a deposit the provider cannot match.
                return SendTransactionData.Near(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    amount = amountIn,
                    memo = resolvedDeliverableMemo(execution, blockchainType),
                )
            }

            BlockchainType.Zcash -> {
                if (ThorChainDepositRoute.isVaultDeposit(execution)) {
                    val deposit = ThorChainDepositRoute.shieldedMemoDeposit(execution)
                    return SendTransactionData.Zcash.ShieldedMemo(
                        address = deposit.inboundAddress,
                        amount = amountIn,
                        memo = deposit.memo,
                        memoShieldedAddress = deposit.memoShieldedAddress,
                    )
                }

                if (!provider.supportsSimpleUtxoTransactions) {
                    throw IllegalStateException("Only simple ZEC tx providers are supported")
                }

                // Throws on any attachment: the memo would ride shielded (encrypted, unverifiable
                // that the provider reads it) or not at all on a transparent address. Neither
                // delivers the crediting identifier, and a deposit the provider cannot match is
                // unrecoverable.
                return SendTransactionData.Zcash.Regular(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    amount = amountIn,
                    memo = resolvedDeliverableMemo(execution, blockchainType) ?: ""
                )
            }

            BlockchainType.Monero -> {
                if (!provider.supportsSimpleUtxoTransactions) {
                    throw IllegalStateException("Only simple XMR tx providers are supported")
                }

                // Throws on any attachment: a Monero memo never leaves this device — the adapter
                // stores it as a wallet user note against the tx id, so the provider can never
                // read the identifier it needs to match this deposit.
                return SendTransactionData.Monero(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    amount = amountIn,
                    memo = resolvedDeliverableMemo(execution, blockchainType)
                )
            }

            BlockchainType.Zano -> {
                if (!provider.supportsSimpleUtxoTransactions) {
                    throw IllegalStateException("Only simple ZANO tx providers are supported")
                }

                // Throws on any attachment: the adapter passes a Zano memo as the transfer's
                // "comment", which travels encrypted on-chain — whether the provider decrypts
                // and reads it is unverifiable from here, and the failure mode is lost funds.
                return SendTransactionData.Zano(
                    address = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address"),
                    amount = amountIn,
                    memo = resolvedDeliverableMemo(execution, blockchainType)
                )
            }

            else -> Unit
        }

        throw IllegalArgumentException("Not supported blockchainType: $blockchainType")
    }

    data class RateBatchKey(
        val sellAsset: String,
        val buyAsset: String,
        val chainId: String?,
    )

    companion object {
        private const val TAG = "USwapProvider"
        private const val CACHE_VERSION_PREFIX = "tcv3:"
        private val gson = Gson()

        /**
         * Resolves the user-facing `depositMemo` field for [SwapFinalQuote]. XRP `transfer` routes
         * carry a destination tag rendered by `SendTransactionServiceXrp`, so `depositMemo` stays
         * null there; XRP `thorchain_deposit` routes carry the THORChain swap memo in XRPL `Memos`
         * and display it under `depositMemo`.
         */
        internal fun resolveDisplayDepositMemo(
            execution: UnstoppableAPI.Response.Execution?,
            blockchainType: BlockchainType,
        ): String? {
            if (execution == null) return null
            if (blockchainType == BlockchainType.Xrp && !ThorChainDepositRoute.isVaultDeposit(execution)) {
                return null
            }
            return execution.resolvedMemo()
        }

        /**
         * Groups eligible [USwapProvider]s sharing the same `(sellAsset, buyAsset, chainId)` so
         * [SwapQuoteService] sends one batched `POST /v3/rate` per distinct asset encoding
         * instead of N separate requests.
         */
        fun groupRateBatches(
            providers: List<USwapProvider>,
            tokenIn: Token,
            tokenOut: Token,
        ): Map<RateBatchKey, List<USwapProvider>> {
            val grouped = linkedMapOf<RateBatchKey, MutableList<USwapProvider>>()
            for (provider in providers) {
                val key = provider.rateBatchKey(tokenIn, tokenOut) ?: continue
                grouped.getOrPut(key) { mutableListOf() }.add(provider)
            }
            return grouped
        }

        /**
         * Executes `POST /v3/rate` with `429 Retry-After` and `502`/`503`/`504` backoff, and
         * parses HTTP `404 { "providerErrors": [...] }` (TC Aggregator v3 zero-route response)
         * into a normal [UnstoppableAPI.Response.Rate] instead of throwing.
         */
        suspend fun executeRate(
            api: UnstoppableAPI,
            request: UnstoppableAPI.Request.Rate,
            sessionId: String? = null,
            delayFn: suspend (Long) -> Unit = { delay(it) },
        ): UnstoppableAPI.Response.Rate = try {
            USwapApiClient.executeWithRetry(
                operation = "rate",
                maxAttempts = 3,
                maxRetryAfterMs = 5_000L,
                delayFn = delayFn,
            ) {
                api.rate(request, sessionId)
            }
        } catch (e: HttpException) {
            if (e.code() == 404) {
                parseRateErrorBody(e) ?: UnstoppableAPI.Response.Rate(routes = emptyList(), providerErrors = emptyList())
            } else {
                throw e
            }
        }

        internal fun parseRateErrorBody(error: HttpException): UnstoppableAPI.Response.Rate? {
            val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull() ?: return null
            return runCatching {
                gson.fromJson(body, UnstoppableAPI.Response.Rate::class.java)
            }.getOrNull()?.let { parsed ->
                UnstoppableAPI.Response.Rate(
                    routes = parsed.routes ?: emptyList(),
                    providerErrors = parsed.providerErrors ?: emptyList(),
                )
            }
        }

        /**
         * Enforces ZEC destination rules on a `200 /v3/preview` response — honoring both server
         * `addressRules.destination` and the provider's transparent-ZEC invariant when `/v3/preview`
         * omits `addressRules` (notably [UProvider.ThorChain], which never delivers unified ZEC):
         * - Custom recipient violating the effective rule -> throws [SwapError.TransparentZcashRequired].
         * - Own wallet violating the effective rule -> resolves a compliant own address and
         *   re-previews once, then verifies the re-previewed route as well.
         */
        internal suspend fun enforcePreviewZcashDestinationRules(
            provider: UProvider = UProvider.Maya,
            tokenOutBlockchainType: BlockchainType,
            hasCustomRecipient: Boolean,
            destination: String,
            previewRoute: UnstoppableAPI.Response.Route,
            fallbackAllowsUnified: Boolean = provider != UProvider.ThorChain && provider != UProvider.ThorChainMemoless,
            resolveOwnDestination: suspend (UnstoppableAPI.Response.AddressRules) -> String,
            repreview: suspend (String) -> UnstoppableAPI.Response.Route,
        ): Pair<UnstoppableAPI.Response.Route, String> {
            if (tokenOutBlockchainType != BlockchainType.Zcash) {
                return previewRoute to destination
            }
            val rules = previewRoute.addressRules
            val destinationRule = ZcashSellAddresses.effectiveDestinationRule(
                provider = provider,
                serverRule = rules?.destination,
                fallbackAllowsUnified = fallbackAllowsUnified,
            ) ?: return previewRoute to destination

            if (ZcashSellAddresses.isAllowedDestination(destination, destinationRule)) {
                return previewRoute to destination
            }
            if (hasCustomRecipient) {
                throw SwapError.TransparentZcashRequired()
            }
            val effectiveRules = rules?.copy(destination = destinationRule)
                ?: UnstoppableAPI.Response.AddressRules(destination = destinationRule)
            val updatedDestination = resolveOwnDestination(effectiveRules)
            if (updatedDestination == destination || !ZcashSellAddresses.isAllowedDestination(updatedDestination, destinationRule)) {
                throw SwapError.TransparentZcashRequired()
            }
            val updatedRoute = repreview(updatedDestination)
            val updatedRule = ZcashSellAddresses.effectiveDestinationRule(
                provider = provider,
                serverRule = updatedRoute.addressRules?.destination,
                fallbackAllowsUnified = fallbackAllowsUnified,
            )
            ZcashSellAddresses.validateDestination(updatedDestination, updatedRule)
            return updatedRoute to updatedDestination
        }

        /**
         * Ranks and picks the best route from `/v3/rate` per THORChain Swap API v3 rules:
         * - Standard exact-input: `/v3/rate` does NOT sort routes — pick highest `expectedBuyAmount`.
         * - `guaranteedOnly`: require a positive `minBuyAmount` floor and pick highest `minBuyAmount`
         *   (breaking ties by `expectedBuyAmount`).
         * - `exactOutput`: pick lowest positive `expectedSellAmount` (falling back to positive `sellAmount`).
         */
        fun selectBestRoute(
            routes: List<UnstoppableAPI.Response.Route>,
            exactOutput: Boolean = false,
            guaranteedOnly: Boolean = false,
        ): UnstoppableAPI.Response.Route? {
            if (routes.isEmpty()) return null
            val candidates = if (guaranteedOnly) {
                routes.filter { (it.minBuyAmount ?: BigDecimal.ZERO) > BigDecimal.ZERO }
            } else {
                routes
            }
            if (candidates.isEmpty()) return null
            if (exactOutput) {
                return candidates
                    .mapNotNull { route ->
                        val cost = route.expectedSellAmount?.takeIf { it > BigDecimal.ZERO }
                            ?: route.sellAmount?.takeIf { it > BigDecimal.ZERO }
                            ?: return@mapNotNull null
                        route to cost
                    }
                    .minWithOrNull(
                        compareBy<Pair<UnstoppableAPI.Response.Route, BigDecimal>> { it.second }
                            .thenBy(nullsLast()) { (route, _) -> route.sellAmount?.takeIf { it > BigDecimal.ZERO } }
                    )
                    ?.first
            }
            if (guaranteedOnly) {
                return candidates.maxWithOrNull(
                    compareBy<UnstoppableAPI.Response.Route> { it.minBuyAmount ?: BigDecimal.ZERO }
                        .thenBy { it.expectedBuyAmountOrZero }
                )
            }
            return candidates.maxByOrNull { it.expectedBuyAmountOrZero }
        }

        /**
         * Sends ONE batched `POST /v3/rate` for [providers] sharing [batchKey] and concurrently
         * builds the winning route per provider into [SwapProviderQuote]s carrying [sessionId].
         * Per-provider failures (e.g. an allowance RPC error on one provider) are isolated so
         * the remaining providers in the batch still return quotes.
         */
        suspend fun fetchBatchQuotes(
            providers: List<USwapProvider>,
            batchKey: RateBatchKey,
            tokenIn: Token,
            tokenOut: Token,
            amountIn: BigDecimal,
            sessionId: String?,
            slippage: BigDecimal = IMultiSwapProvider.DEFAULT_SLIPPAGE,
            delayFn: suspend (Long) -> Unit = { delay(it) },
            quoteBuilder: suspend (USwapProvider, UnstoppableAPI.Response.Route) -> SwapQuote = { provider, route ->
                provider.buildSwapQuote(tokenIn, tokenOut, amountIn, route, sessionId)
            },
        ): List<SwapProviderQuote> {
            if (providers.isEmpty()) return emptyList()
            val api = providers.first().unstoppableAPI
            val request = UnstoppableAPI.Request.Rate(
                sellAsset = batchKey.sellAsset,
                buyAsset = batchKey.buyAsset,
                sellAmount = amountIn.toPlainString(),
                slippage = slippage,
                providers = providers.map { it.serverProviderId }.toSet(),
                chainId = batchKey.chainId,
            )
            val response = executeRate(api, request, sessionId, delayFn)
            val routesByProvider = response.routes.orEmpty()
                .mapNotNull { route -> route.providerId?.uppercase()?.let { it to route } }
                .groupBy({ it.first }, { it.second })

            return coroutineScope {
                providers.mapNotNull { provider ->
                    val bestRoute = selectBestRoute(
                        routesByProvider[provider.serverProviderId.uppercase()].orEmpty()
                    ) ?: return@mapNotNull null
                    async {
                        try {
                            val swapQuote = quoteBuilder(provider, bestRoute)
                            SwapProviderQuote(provider = provider, swapQuote = swapQuote)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            runCatching { Log.e(TAG, "buildSwapQuote failed for ${provider.id}: ${e.message}", e) }
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        }

        /**
         * Resolves the exact deposit amount for a committed `transfer` execution:
         * prefers `execution.amount`, then `commit.sellAmount`, then [previewedAmountIn].
         *
         * When [requireExecutionAmount] is true (e.g. `THORCHAIN_MEMOLESS`, where the last 5
         * `1e-8` digits encode the swap reference), `execution.amount` MUST be present and valid
         * (no fallback to `commit.sellAmount` or [previewedAmountIn]). When [maxDecimals] is set,
         * any value with genuine sub-unit dust (`stripTrailingZeros().scale() > maxDecimals`) is
         * refused while harmless trailing zeros (e.g. `"5.000000000"`, `"4.999123450"`) are
         * accepted and normalized to `scale() <= maxDecimals`. Always refuses non-positive amounts
         * or any commit asking for MORE than [previewedAmountIn].
         */
        internal fun resolveCommittedTransferAmount(
            previewedAmountIn: BigDecimal,
            executionAmountRaw: String?,
            commitSellAmount: BigDecimal?,
            requireExecutionAmount: Boolean = false,
            maxDecimals: Int? = null,
        ): BigDecimal {
            val trimmedExecutionAmount = executionAmountRaw?.trim()?.takeIf { it.isNotEmpty() }
            if (requireExecutionAmount && trimmedExecutionAmount == null) {
                throw IllegalStateException("Commit missing required execution.amount")
            }
            val executionAmount = executionAmountRaw?.let {
                trimmedExecutionAmount?.toBigDecimalOrNull()
                    ?: throw IllegalStateException("Commit returned invalid execution.amount: $it")
            }
            val resolved = executionAmount ?: commitSellAmount ?: previewedAmountIn
            if (resolved <= BigDecimal.ZERO) {
                throw IllegalStateException("Commit returned non-positive deposit amount")
            }
            val normalized = if (maxDecimals != null) {
                val stripped = resolved.stripTrailingZeros()
                if (stripped.scale() > maxDecimals) {
                    throw IllegalStateException("Commit deposit amount exceeds $maxDecimals decimals: ${resolved.toPlainString()}")
                }
                if (resolved.scale() > maxDecimals) {
                    if (stripped.scale() < 0) stripped.setScale(0) else stripped
                } else {
                    resolved
                }
            } else {
                resolved
            }
            if (normalized > previewedAmountIn) {
                throw SwapCommitFailedException(
                    SwapCommitFailure.RateChanged,
                    IllegalStateException("Commit raised deposit amount above previewed amount"),
                )
            }
            return normalized
        }

        /**
         * Idempotently commits [previewToken] against `POST /v3/commit`, retrying `409 in_progress`,
         * `429 Retry-After`, and `502`/`503`/`504` with the EXACT SAME `previewToken` without
         * burning [consumedTokens] until a terminal outcome is reached.
         */
        internal suspend fun commitWithRetry(
            api: UnstoppableAPI,
            previewToken: String,
            sessionId: String? = null,
            inboundTxHash: String? = null,
            consumedTokens: MutableSet<String> = Collections.synchronizedSet(mutableSetOf()),
            inFlightTokens: MutableSet<String> = Collections.synchronizedSet(mutableSetOf()),
            maxAttempts: Int = 5,
            baseDelayMs: Long = 500L,
            delayFn: suspend (Long) -> Unit = { delay(it) },
        ): UnstoppableAPI.Response.Commit {
            if (previewToken in consumedTokens) {
                throw UnstoppableAPI.CommitException(null, "refresh_required", "Preview already committed", null)
            }
            if (!inFlightTokens.add(previewToken)) {
                throw UnstoppableAPI.CommitException(409, "in_progress", "Preview commit already in progress", null)
            }

            try {
                var attempt = 1
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        val commit = api.commit(
                            UnstoppableAPI.Request.Commit(previewToken, inboundTxHash),
                            sessionId,
                        )
                        if (commit.status != "ok" || commit.uuid.isNullOrEmpty()) {
                            consumedTokens.add(previewToken)
                            throw UnstoppableAPI.CommitException(null, commit.status, null, null)
                        }
                        consumedTokens.add(previewToken)
                        return commit
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val commitException = UnstoppableAPI.CommitException.from(e)
                        val isInProgress = commitException.httpStatus == 409 && commitException.status == "in_progress"
                        val isTransientHttp = commitException.httpStatus in setOf(429, 502, 503, 504) &&
                            commitException.status != "provider_error"
                        val isRetryable = isInProgress || isTransientHttp || e is java.io.IOException

                        if (isRetryable && attempt < maxAttempts) {
                            val waitMs = if (commitException.httpStatus == 429) {
                                USwapApiClient.parseRetryAfterMs(
                                    headerValue = (e as? HttpException)?.response()?.headers()?.get(USwapApiClient.HEADER_RETRY_AFTER),
                                    defaultDelayMs = USwapApiClient.backoffDelayMs(1_000L, attempt),
                                )
                            } else if (isInProgress) {
                                USwapApiClient.backoffDelayMs(baseDelayMs, attempt)
                            } else {
                                USwapApiClient.backoffDelayMs(1_000L, attempt)
                            }
                            delayFn(waitMs)
                            attempt++
                            continue
                        }

                        if (!isRetryable) {
                            consumedTokens.add(previewToken)
                        }
                        throw commitException
                    }
                }
            } finally {
                inFlightTokens.remove(previewToken)
            }
        }

        /**
         * Normalizes a [TokenQuery] so EVM contract addresses always use lowercase (matching
         * the coin database) while case-sensitive chains (Tron, Solana, Stellar, ...) stay verbatim.
         */
        fun normalizeTokenQuery(query: TokenQuery): TokenQuery {
            val type = query.tokenType
            if (!query.blockchainType.isEvm || type !is TokenType.Eip20) return query
            val lower = type.address.lowercase()
            return if (lower == type.address) query else TokenQuery(query.blockchainType, TokenType.Eip20(lower))
        }

        /**
         * The key a catalog entry is stored and looked up under. An EVM contract address is spelled
         * two ways, checksummed by the server and lowercase by the coin database, so it is keyed in
         * one case; every other token query is keyed by its id as is.
         */
        fun catalogKey(query: TokenQuery): String = normalizeTokenQuery(query).id

        internal fun parsePreviewHttpError(error: HttpException): Exception? {
            if (error.code() != 400 && error.code() != 403) return null
            val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull() ?: return null
            val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return null

            if (error.code() == 403) {
                val errorCode = json.get("errorCode")?.takeIf { it.isJsonPrimitive }?.asString
                if (errorCode != "addressBlacklisted") return null
                val serverMessage = listOf("message", "error")
                    .firstNotNullOfOrNull { key -> json.get(key)?.takeIf { it.isJsonPrimitive }?.asString }
                return SwapError.AddressBlacklisted(serverMessage)
            }

            // HTTP 400 address / addressRules refusal.
            val field = json.get("field")?.takeIf { it.isJsonPrimitive }?.asString
            val message = json.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            val addressRules = json.get("addressRules")?.takeIf { it.isJsonObject }?.let {
                runCatching { gson.fromJson(it, UnstoppableAPI.Response.AddressRules::class.java) }.getOrNull()
            }
            if ((field != null && message != null) || addressRules != null) {
                return UnstoppableAPI.PreviewAddressException(
                    message = message.orEmpty(),
                    field = field.orEmpty(),
                    addressRules = addressRules,
                    cause = error,
                )
            }
            return null
        }

        internal fun isAddressBlacklisted(error: HttpException): Boolean {
            if (error.code() != 403) return false
            val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull() ?: return false
            val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return false
            val errorCode = json.get("errorCode")?.takeIf { it.isJsonPrimitive }?.asString
            return errorCode == "addressBlacklisted"
        }

        internal fun parseAddressRulesError(error: HttpException): UnstoppableAPI.Response.AddressRulesError? {
            if (error.code() != 400) return null
            val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull() ?: return null
            return runCatching {
                gson.fromJson(body, UnstoppableAPI.Response.AddressRulesError::class.java)
            }.getOrNull()?.takeIf { it.addressRules != null }
        }

        /**
         * Returns whether a quoted route's server-published `addressRules.destination` allows a
         * unified ZEC address, or `null` when the route carries no `addressRules.destination`.
         */
        fun routeZcashDestinationAllowsUnified(swapQuote: SwapQuote): Boolean? =
            (swapQuote.extraData as? SwapQuoteExtraData)?.route?.addressRules?.destination?.allowsUnified

        /**
         * Resolves `execution.chain` from `/v3/preview` or `/v3/commit` to a [BlockchainType].
         *
         * THORChain Aggregator v3 sends chain CODEs (`"ETH"`, `"BTC"`, `"BSC"`, `"SOL"`, `"XLM"`,
         * `"MAYA"`, `"THOR"`, etc.) in `execution.chain`, NOT numeric/slug request `chainId`s;
         * checking both maps catches real chain mismatches cleanly.
         */
        fun executionChainBlockchainType(chain: String): BlockchainType? {
            val trimmed = chain.trim()
            if (trimmed.isEmpty()) return null
            return chainCodeBlockchainTypes[trimmed.uppercase()] ?: chainIdBlockchainTypes[trimmed]
        }

        val chainCodeBlockchainTypes: Map<String, BlockchainType> = mapOf(
            "ETH" to BlockchainType.Ethereum,
            "BSC" to BlockchainType.BinanceSmartChain,
            "BNB" to BlockchainType.BinanceSmartChain,
            "POL" to BlockchainType.Polygon,
            "MATIC" to BlockchainType.Polygon,
            "AVAX" to BlockchainType.Avalanche,
            "OP" to BlockchainType.Optimism,
            "ARB" to BlockchainType.ArbitrumOne,
            "BASE" to BlockchainType.Base,
            "GNO" to BlockchainType.Gnosis,
            "ROBINHOOD" to BlockchainType.RobinhoodChain,
            "ARC" to BlockchainType.Arc,
            "CRO" to EvmNetworkCatalog.cronos,
            "BLAST" to EvmNetworkCatalog.blast,
            "MANTLE" to EvmNetworkCatalog.mantle,
            "SEI" to EvmNetworkCatalog.sei,
            "HYPEREVM" to EvmNetworkCatalog.hyperEvm,
            "BTC" to BlockchainType.Bitcoin,
            "BCH" to BlockchainType.BitcoinCash,
            "XEC" to BlockchainType.ECash,
            "LTC" to BlockchainType.Litecoin,
            "DOGE" to BlockchainType.Dogecoin,
            "DASH" to BlockchainType.Dash,
            "ZEC" to BlockchainType.Zcash,
            "XMR" to BlockchainType.Monero,
            "ZANO" to BlockchainType.Zano,
            "SOL" to BlockchainType.Solana,
            "TRON" to BlockchainType.Tron,
            "TRX" to BlockchainType.Tron,
            "TON" to BlockchainType.Ton,
            "XLM" to BlockchainType.Stellar,
            "XRP" to BlockchainType.Xrp,
            "NEAR" to BlockchainType.Near,
            "THOR" to BlockchainType.Thorchain,
            "MAYA" to BlockchainType.Mayachain,
            "GAIA" to BlockchainType.Cosmos,
        )

        // The server's chain identifiers (used in /v3/tokens `chainId` and /v3/providers `supportedChainIds`).
        val chainIdBlockchainTypes = mapOf(
            "43114" to BlockchainType.Avalanche,
            "10" to BlockchainType.Optimism,
            "8453" to BlockchainType.Base,
            "728126428" to BlockchainType.Tron,
            "42161" to BlockchainType.ArbitrumOne,
            "56" to BlockchainType.BinanceSmartChain,
            "solana" to BlockchainType.Solana,
            "137" to BlockchainType.Polygon,
            "bitcoin" to BlockchainType.Bitcoin,
            "1" to BlockchainType.Ethereum,
            "zcash" to BlockchainType.Zcash,
            "bitcoincash" to BlockchainType.BitcoinCash,
            "litecoin" to BlockchainType.Litecoin,
            "dogecoin" to BlockchainType.Dogecoin,
            "stellar" to BlockchainType.Stellar,
            "ripple" to BlockchainType.Xrp,
            "near" to BlockchainType.Near,
            "ton" to BlockchainType.Ton,
            "dash" to BlockchainType.Dash,
            "ecash" to BlockchainType.ECash,
            "monero" to BlockchainType.Monero,
            "zano" to BlockchainType.Zano,
            "100" to BlockchainType.Gnosis,
            "4663" to BlockchainType.RobinhoodChain,
            "5042" to BlockchainType.Arc,
            "25" to EvmNetworkCatalog.cronos,
            "81457" to EvmNetworkCatalog.blast,
            "5000" to EvmNetworkCatalog.mantle,
            "1329" to EvmNetworkCatalog.sei,
            "999" to EvmNetworkCatalog.hyperEvm,
            "thorchain-1" to BlockchainType.Thorchain,
            "mayachain-mainnet-v1" to BlockchainType.Mayachain,
            "cosmoshub-4" to BlockchainType.Cosmos,
        )

        // Wrapped-SOL mint — the JUPITER server adapter reads it as native SOL.
        private const val WSOL_MINT = "So11111111111111111111111111111111111111112"

        // LI.FI has no token list, so assets are encoded self-describingly as `<CHAIN>.<address>`.
        private val lifiChainCodes = mapOf(
            BlockchainType.Ethereum to "ETH",
            BlockchainType.Polygon to "POL",
            BlockchainType.ArbitrumOne to "ARB",
            BlockchainType.Optimism to "OP",
            BlockchainType.Base to "BASE",
            BlockchainType.Avalanche to "AVAX",
            BlockchainType.BinanceSmartChain to "BSC",
            BlockchainType.Gnosis to "GNO",
            BlockchainType.RobinhoodChain to "ROBINHOOD",
            BlockchainType.Arc to "ARC",
            EvmNetworkCatalog.cronos to "CRO",
            EvmNetworkCatalog.blast to "BLAST",
            EvmNetworkCatalog.mantle to "MANTLE",
            EvmNetworkCatalog.sei to "SEI",
            EvmNetworkCatalog.hyperEvm to "HYPEREVM",
        )
    }

    data class SwapQuoteExtraData(
        val route: UnstoppableAPI.Response.Route,
        val sessionId: String? = null,
    ) : SwapQuote.ExtraData
}

interface UnstoppableAPI {
    @GET("providers")
    suspend fun providers(): List<Response.Provider>

    @GET("tokens")
    suspend fun tokens(
        @Query("provider") provider: String,
    ): Response.Tokens

    // /v3/tokens/all — unified token catalog (default) or full swappable token list (?scope=all),
    // optionally filtered to a single chain (?chain=ETH or ?chain=1). Supports ETag / If-None-Match (304).
    @GET("tokens/all")
    suspend fun tokensAll(
        @Query("scope") scope: String? = null,
        @Query("chain") chain: String? = null,
        @Header("If-None-Match") ifNoneMatch: String? = null,
    ): retrofit2.Response<List<Response.UnifiedToken>>

    // /v3/rate — read-only, prices the swap across the requested providers (60 req/min IP limit).
    // Returns { routes, providerErrors } on 200, or 404 { providerErrors } when 0 routes match.
    @POST("rate")
    suspend fun rate(
        @Body request: Request.Rate,
        @Header(USwapApiClient.HEADER_SESSION_ID) sessionId: String? = null,
    ): Response.Rate

    // /v3/preview — builds the committed route shape for ONE provider without side effects
    // (no fixed rate limit). Returns a Route carrying `previewToken` and non-transfer `execution`
    // (or `stubDepositAddress` for transfer providers).
    @POST("preview")
    suspend fun preview(
        @Body request: Request.Preview,
        @Header(USwapApiClient.HEADER_SESSION_ID) sessionId: String? = null,
    ): Response.Route

    // /v3/commit — creates the order for a previewed route and returns its tracking `uuid`,
    // plus `execution` (deposit address + exact amount) for transfer providers.
    // Idempotent on `previewToken`.
    @POST("commit")
    suspend fun commit(
        @Body request: Request.Commit,
        @Header(USwapApiClient.HEADER_SESSION_ID) sessionId: String? = null,
    ): Response.Commit

    // /v3/signed — reports the inbound tx hash for a committed swap.
    @POST("signed")
    suspend fun signed(
        @Body request: Request.Signed,
        @Header(USwapApiClient.HEADER_SESSION_ID) sessionId: String? = null,
    ): Response.Signed

    // /v3/track — strict schema: ONLY `{ uuid, inboundTxHash? }`; any other field returns 400.
    @POST("track")
    suspend fun track(
        @Body request: Request.Track,
        @Header(USwapApiClient.HEADER_SESSION_ID) sessionId: String? = null,
    ): Response.Track

    object Request {
        // /v3/rate request — compare routes across providers.
        // Exactly one of sellAmount / buyAmount must be set — neither or both is a 400.
        data class Rate(
            val sellAsset: String,
            val buyAsset: String,
            val sellAmount: String? = null,
            val slippage: BigDecimal,
            val providers: Set<String>? = null,
            val chainId: String? = null,
            val buyAmount: String? = null,
            val guaranteedOnly: Boolean? = null,
            val privacy: List<String>? = null,
            val streamingInterval: Int? = null,
            val streamingQuantity: Int? = null,
        )

        // /v3/preview request — confirmation route for one provider.
        data class Preview(
            val sellAsset: String,
            val buyAsset: String,
            val sellAmount: String? = null,
            val slippage: BigDecimal,
            val provider: String,
            val destinationAddress: String,
            val refundAddress: String? = null,
            val sourceAddress: String? = null,
            val chainId: String? = null,
            val buyAmount: String? = null,
            val networkFee: NetworkFee? = null,
            val guaranteedOnly: Boolean? = null,
            val streamingInterval: Int? = null,
            val streamingQuantity: Int? = null,
            val generateQR: Boolean? = null,
            val destinationMemo: String? = null,
        )

        // One object discriminated by `kind`; must match the sell asset's chain.
        data class NetworkFee(
            val kind: String,                         // legacy | eip1559 | utxo | solana
            val gasPrice: String? = null,             // legacy: wei
            val maxFeePerGas: String? = null,         // eip1559: wei
            val maxPriorityFeePerGas: String? = null, // eip1559: wei
            val feeRate: Int? = null,                 // utxo: sat/vB
            val computeUnitPrice: Int? = null,        // solana: micro-lamports/CU
        ) {
            companion object {
                private val utxoFeeRateChains = setOf(
                    BlockchainType.Bitcoin,
                    BlockchainType.Litecoin,
                    BlockchainType.BitcoinCash,
                    BlockchainType.Dogecoin,
                    BlockchainType.Dash,
                    BlockchainType.Zcash,
                )

                fun of(tokenIn: Token, settings: SendTransactionSettings?): NetworkFee? =
                    when (val fee = settings?.networkFee) {
                        is SwapNetworkFee.Legacy -> if (tokenIn.blockchainType.isEvm) {
                            NetworkFee(kind = "legacy", gasPrice = fee.gasPrice.toString())
                        } else {
                            null
                        }

                        is SwapNetworkFee.Eip1559 -> if (tokenIn.blockchainType.isEvm) {
                            NetworkFee(
                                kind = "eip1559",
                                maxFeePerGas = fee.maxFeePerGas.toString(),
                                maxPriorityFeePerGas = fee.maxPriorityFeePerGas.toString(),
                            )
                        } else {
                            null
                        }

                        is SwapNetworkFee.Utxo -> if (tokenIn.blockchainType in utxoFeeRateChains) {
                            NetworkFee(kind = "utxo", feeRate = fee.feeRate)
                        } else {
                            null
                        }

                        is SwapNetworkFee.Solana -> if (tokenIn.blockchainType == BlockchainType.Solana) {
                            NetworkFee(kind = "solana", computeUnitPrice = fee.computeUnitPrice)
                        } else {
                            null
                        }

                        null -> null
                    }
            }
        }

        // /v3/commit request. `inboundTxHash` optional when preview's tx was signed beforehand.
        data class Commit(
            val previewToken: String,
            val inboundTxHash: String? = null,
        )

        data class Signed(
            val uuid: String,
            val inboundTxHash: String,
        )

        // Strict /v3/track schema: ONLY `uuid` and optional `inboundTxHash` (max 255 chars).
        // Any additional key returns HTTP 400 on api.thorchain.org/v3.
        data class Track(
            val uuid: String,
            val inboundTxHash: String? = null,
        )
    }

    object Response {
        data class Provider(
            val provider: String,
            val name: String? = null,
            val count: Int? = null,
            val quotes: Boolean = true,
            val supportedChainIds: List<String> = emptyList(),
            val executionType: String? = null,
            val splitSwaps: Boolean = false,
            val exactOutput: Boolean = false,
            val amlPolicy: String? = null,
            val amlPolicyDescription: String? = null,
            val contacts: Contacts? = null,
            val suspended: Boolean = false,
            val privacy: JsonElement? = null,
            val suspensions: List<SwapSuspension>? = null,
            val accuracy: Route.Accuracy? = null,
        ) {
            data class Contacts(
                val email: String? = null,
                val telegram: String? = null,
                val twitter: String? = null,
                val website: String? = null,
            )

            // Any privacy level other than "none" marks the rail as confidential; the object
            // form reports it explicitly.
            val isConfidential: Boolean
                get() {
                    val privacy = privacy ?: return false
                    return when {
                        privacy.isJsonPrimitive ->
                            privacy.asJsonPrimitive.isString &&
                                privacy.asString.isNotEmpty() &&
                                privacy.asString != "none"

                        privacy.isJsonObject ->
                            privacy.asJsonObject.get("confidential")
                                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                                ?.asBoolean == true

                        else -> false
                    }
                }
        }

        data class Tokens(
            val tokens: List<Token>,
            val supportedChainIds: List<String> = emptyList(),
        )

        data class Token(
            val chain: String,
            val chainId: String,
            val address: String?,
            val identifier: String,
            // Asset code for chains whose assets are identified by code + issuer (Stellar:
            // `address` carries the issuer, `ticker` the code).
            val ticker: String? = null,
        )

        // Entry returned by GET /v3/tokens/all (with optional `source` when `?scope=all`).
        data class UnifiedToken(
            val identifier: String,
            val address: String? = null,
            val chain: String,
            val chainId: String,
            val coingeckoId: String? = null,
            val decimals: Int? = null,
            val logoURI: String? = null,
            val name: String? = null,
            val shortCode: String? = null,
            val ticker: String? = null,
            val providers: List<String> = emptyList(),
            val source: String? = null,
        )

        // /v3/rate response (200 with routes, or 404 with providerErrors).
        data class Rate(
            val routes: List<Route>? = null,
            val providerErrors: List<ProviderError>? = null,
        )

        data class ProviderError(
            val provider: String? = null,
            val providerId: String? = null,
            val message: String? = null,
            val error: String? = null,
            val errorCode: String? = null,
            val minimumAmount: BigDecimal? = null,
            val maximumAmount: BigDecimal? = null,
        ) {
            val resolvedProviderId: String?
                get() = provider ?: providerId

            val resolvedMessage: String?
                get() = message ?: error
        }

        // Route-level ZEC address rules returned on /v3/rate, /v3/preview, and 400 rule refusals.
        data class AddressRules(
            val destination: AddressRule? = null,
            val refund: AddressRule? = null,
            val source: AddressRule? = null,
        )

        data class AddressRule(
            val unified: UnifiedRule? = null,
            val transparent: Boolean? = null,
            val tex: Boolean? = null,
            val sameAsRefund: Boolean? = null,
        ) {
            val allowsUnified: Boolean
                get() = unified != null
        }

        data class UnifiedRule(
            val receivers: List<String>? = null,
            val requiresOneOf: List<String>? = null,
        )

        data class AddressRulesError(
            val message: String? = null,
            val field: String? = null,
            val addressRules: AddressRules? = null,
        )

        // A single route from /v3/rate or /v3/preview.
        data class Route(
            val sellAsset: String?,
            val buyAsset: String?,
            val expectedBuyAmount: BigDecimal?,
            val minBuyAmount: BigDecimal?,
            val estimatedTime: EstimatedTime?,
            val approvalSpender: String?,
            val execution: Execution?,
            val uuid: String?,
            val providers: List<String>? = null,
            val sellAmount: BigDecimal? = null,
            val expectedSellAmount: BigDecimal? = null,
            val fees: List<Fee>? = null,
            val amlPolicy: String? = null,
            val accuracy: Accuracy? = null,
            val addressRules: AddressRules? = null,
            val rate: RateInfo? = null,
            val meta: Meta? = null,
            val previewToken: String? = null,
            val stubDepositAddress: String? = null,
            // Millisecond epoch after which the route (and its preview token) is no longer honoured.
            val expiresAt: Long? = null,
        ) {
            val expectedBuyAmountOrZero: BigDecimal
                get() = expectedBuyAmount ?: BigDecimal.ZERO

            val providerId: String?
                get() = providers?.firstOrNull()

            val approvalSpenderOrExecution: String?
                get() = approvalSpender ?: execution?.approvalSpender

            fun merging(commit: Commit): Route {
                val mergedMeta = when {
                    commit.meta == null -> meta
                    meta == null -> commit.meta
                    else -> {
                        val previewTc = meta.thorchain
                        val commitTc = commit.meta.thorchain
                        val mergedThorchain = when {
                            commitTc == null -> previewTc
                            previewTc == null -> commitTc
                            else -> commitTc.copy(
                                slippageBps = commitTc.slippageBps ?: previewTc.slippageBps,
                                totalBps = commitTc.totalBps ?: previewTc.totalBps,
                                memoless = when {
                                    commitTc.memoless == null -> previewTc.memoless
                                    previewTc.memoless == null -> commitTc.memoless
                                    else -> commitTc.memoless.copy(
                                        requestedAmount = commitTc.memoless.requestedAmount ?: previewTc.memoless.requestedAmount,
                                        quotedAmount = commitTc.memoless.quotedAmount ?: previewTc.memoless.quotedAmount,
                                        maxReduction = commitTc.memoless.maxReduction ?: previewTc.memoless.maxReduction,
                                        reference = commitTc.memoless.reference ?: previewTc.memoless.reference,
                                        registrationHash = commitTc.memoless.registrationHash ?: previewTc.memoless.registrationHash,
                                    )
                                },
                            )
                        }
                        commit.meta.copy(thorchain = mergedThorchain)
                    }
                }
                return copy(
                    expectedBuyAmount = commit.expectedBuyAmount ?: expectedBuyAmount,
                    minBuyAmount = commit.minBuyAmount ?: minBuyAmount,
                    execution = commit.execution ?: execution,
                    uuid = commit.uuid,
                    sellAmount = commit.sellAmount ?: sellAmount,
                    expectedSellAmount = commit.expectedSellAmount ?: expectedSellAmount,
                    meta = mergedMeta,
                    previewToken = null,
                    stubDepositAddress = null,
                    expiresAt = commit.expiresAt ?: expiresAt,
                )
            }

            data class EstimatedTime(
                val total: Long,
                val inbound: Long? = null,
                val swap: Long? = null,
                val outbound: Long? = null,
            )

            data class Fee(
                val type: String? = null,
                val protocol: String? = null,
                val chain: String? = null,
                val asset: String? = null,
                val amount: String? = null,
            )

            data class Accuracy(
                val matched: Int? = null,
                val total: Int? = null,
                val avgDeviation: Double? = null,
            )

            data class RateInfo(
                val id: String? = null,
                val floating: Boolean? = null,
            )

            data class Meta(
                val near: Near? = null,
                val thorchain: Thorchain? = null,
                val houdini: Houdini? = null,
                val pancakeswap: PancakeSwap? = null,
            ) {
                data class Near(
                    val minSellAmount: BigDecimal? = null,
                    val exactOutput: Boolean? = null,
                )

                data class Thorchain(
                    val slippageBps: Int? = null,
                    val totalBps: Int? = null,
                    val memoless: Memoless? = null,
                ) {
                    data class Memoless(
                        val requestedAmount: String? = null,
                        val quotedAmount: String? = null,
                        val maxReduction: String? = null,
                        val reference: String? = null,
                        val registrationHash: String? = null,
                    )
                }

                data class Houdini(
                    val swapName: String? = null,
                    val min: BigDecimal? = null,
                    val max: BigDecimal? = null,
                    val requiresRefundAddress: Boolean? = null,
                    val houdiniId: String? = null,
                    val orderUrl: String? = null,
                    val depositXAddress: String? = null,
                )

                data class PancakeSwap(
                    val venues: List<String>? = null,
                )
            }

            val minSellAmount: BigDecimal?
                get() = meta?.near?.minSellAmount

            // What ranks exact-output routes against each other: `sellAmount` is the most a
            // venue may take, and a buffered ceiling would lose to a fixed price that costs more.
            // The ceiling stands in only for a route that states no usable expectation.
            val exactOutputCost: BigDecimal?
                get() = expectedSellAmount?.takeIf { it > BigDecimal.ZERO } ?: sellAmount
        }

        // /v3/commit 200 body.
        data class Commit(
            val status: String,
            val uuid: String?,
            val sellAmount: BigDecimal? = null,
            val expectedSellAmount: BigDecimal? = null,
            val expectedBuyAmount: BigDecimal? = null,
            val minBuyAmount: BigDecimal? = null,
            val expiresAt: Long? = null,
            val replayed: Boolean = false,
            val meta: Route.Meta? = null,
            val execution: Execution? = null,
        )

        data class Signed(
            val uuid: String,
            val status: String,
            val hash: String? = null,
        )

        // `execution` discriminated union — switch on `method`.
        data class Execution(
            val method: String,        // signed_transaction | transfer | thorchain_deposit
            val chain: String?,
            // signed_transaction
            val transactions: List<SignableTx>?,
            val approval: Approval?,
            // transfer
            val depositAddress: String?,
            val amount: String?,
            val asset: String?,
            val attachment: Attachment?,
            val unsignedTx: SignableTx?,
            // thorchain_deposit
            val protocol: String?,
            val inboundAddress: String?,
            val memo: String?,
            val delivery: Delivery?,
            // epoch-SECONDS string on thorchain_deposit
            val expiry: String? = null,
            // optional QR payload on transfer when generateQR = true
            val qr: QrCode? = null,
        ) {
            val primarySignable: SignableTx?
                get() = when (method) {
                    "signed_transaction" -> transactions?.firstOrNull()
                    "transfer" -> unsignedTx
                    ThorChainDepositRoute.METHOD -> delivery?.unsignedTx
                    else -> null
                }

            fun resolvedDepositAddress(): String? = when (method) {
                "transfer" -> depositAddress?.takeIf { it.isNotBlank() }
                ThorChainDepositRoute.METHOD -> inboundAddress?.takeIf { it.isNotBlank() }
                else -> null
            }

            fun resolvedMemo(): String? = when (method) {
                ThorChainDepositRoute.METHOD -> memo
                "transfer" -> attachment?.value
                else -> null
            }

            fun resolvedDestinationTag(): Long? {
                if (method != "transfer") return null
                val attachment = attachment ?: return null

                if (attachment.type != "destination_tag") {
                    throw IllegalStateException("XRP cannot deliver a `${attachment.type}` attachment")
                }

                return XrpDestinationTag.parse(attachment.value)
                    ?: throw IllegalStateException("Destination tag out of range")
            }

            val approvalSpender: String?
                get() = when (method) {
                    "signed_transaction" -> approval?.spender
                    ThorChainDepositRoute.METHOD -> delivery?.approval?.spender
                    else -> null
                }
        }

        data class QrCode(
            val str: String? = null,
            val dataURL: String? = null,
        )

        // A signable transaction the server built. Switch decoding on `kind`, never `chain`.
        data class SignableTx(
            val kind: String,
            // evm
            val to: String?,
            val from: String?,
            val value: String?,
            val data: String?,
            val gas: String?,
            val gasPrice: String?,
            val maxFeePerGas: String? = null,
            val maxPriorityFeePerGas: String? = null,
            // base64 forms
            val psbt: String?,
            val message: String?,
            val xdr: String?,
            // object forms (cosmos / ripple / ton / tron / near)
            val tx: JsonElement?,
        )

        data class Approval(
            val token: String?,
            val spender: String,
            val amount: String?,
        )

        data class Attachment(
            val type: String,   // destination_tag | text
            val value: String,
        )

        data class Delivery(
            val kind: String,   // evm_contract_call | utxo_op_return | cosmos_memo
            val router: String?,
            val approval: Approval?,
            val shieldedMemoAddress: String?,
            val unsignedTx: SignableTx?,
        )

        data class Track(
            val status: String, // committing, not_started, signed, pending, swapping, completed, refunded, unknown, failed, expired, action_required
            val type: String?,
            val hash: String?,
            val chainId: String?,
            val fromAsset: String?,
            val fromAmount: String?,
            val fromAddress: String?,
            val toAsset: String?,
            val toAmount: String?,
            val toAddress: String?,
            val legs: List<Leg>?,
            val meta: Meta? = null,
        ) {
            data class Leg(
                val type: String,   // "swap" | "native_send"
                val status: String,
                val hash: String?,
                val chainId: String?,
                val fromAsset: String?,
                val fromAmount: String?,
                val fromAddress: String?,
                val toAsset: String?,
                val toAmount: String?,
                val toAddress: String?,
                val meta: LegMeta? = null,
            ) {
                data class LegMeta(
                    val refund: Boolean? = null,
                    val pauseReason: String? = null,
                )
            }

            data class Meta(
                val provider: String? = null,
                val sellAmountUsd: BigDecimal? = null,
                // "overdue_with_funds" | "aml" | "frozen" | "kyc_required" | "provider_error" | "manual_review"
                val pauseReason: String? = null,
            )
        }
    }

    /**
     * A `/v3/preview` refused for an address the route does not take: `400 { message, field,
     * addressRules? }`. [addressRules] are the rules the server checked against, when supplied,
     * so the caller can preview again with the addresses they point to.
     */
    class PreviewAddressException(
        override val message: String,
        val field: String,
        val addressRules: Response.AddressRules?,
        cause: Throwable,
    ) : Exception(message, cause)

    /**
     * A failed /v3/commit. [status] is the server's discriminator when the body carried one:
     * `in_progress`, `refresh_required`, `rate_changed`, or `provider_error`.
     */
    class CommitException(
        val httpStatus: Int?,
        val status: String?,
        val reason: String?,
        val providerError: Response.ProviderError?,
        val errorCode: String? = providerError?.errorCode,
        val requestId: String? = null,
        cause: Throwable? = null,
    ) : Exception(reason ?: status ?: cause?.message, cause) {
        val isAddressBlacklisted: Boolean
            get() = errorCode == "addressBlacklisted" || providerError?.errorCode == "addressBlacklisted"

        companion object {
            private val gson = Gson()

            fun from(error: Throwable): CommitException {
                if (error is CommitException) return error

                if (error !is HttpException) {
                    return CommitException(null, null, null, null, cause = error)
                }

                val reqId = USwapApiClient.requestId(error)
                val body = try {
                    error.response()?.errorBody()?.string()
                } catch (_: Throwable) {
                    null
                }

                val json = try {
                    body?.let { JsonParser.parseString(it) }?.takeIf { it.isJsonObject }?.asJsonObject
                } catch (_: Throwable) {
                    null
                }

                val status = json?.get("status")?.takeIf { it.isJsonPrimitive }?.asString
                val errorCode = json?.get("errorCode")?.takeIf { it.isJsonPrimitive }?.asString
                val reason = listOf("reason", "error", "message")
                    .firstNotNullOfOrNull { key -> json?.get(key)?.takeIf { it.isJsonPrimitive }?.asString }

                val providerError = if ((status == "provider_error" || errorCode != null) && json != null) {
                    try {
                        gson.fromJson(json, Response.ProviderError::class.java)
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }

                return CommitException(
                    httpStatus = error.code(),
                    status = status,
                    reason = reason,
                    providerError = providerError,
                    errorCode = errorCode ?: providerError?.errorCode,
                    requestId = reqId,
                    cause = error,
                )
            }
        }
    }
}

/** The commit outcome as the confirmation screens present it, from the server's discriminator. */
fun UnstoppableAPI.CommitException.toSwapCommitFailure(): SwapCommitFailure = when {
    isAddressBlacklisted -> SwapCommitFailure.AddressBlacklisted
    status == "rate_changed" -> SwapCommitFailure.RateChanged
    status == "refresh_required" -> SwapCommitFailure.RefreshRequired
    else -> SwapCommitFailure.Failed
}

// Chains where we consume the server-built tx from `execution` (so we send sourceAddress
// on /v3/preview). Everything else builds its own transfer to the deposit address.
private val Token.needsServerBuiltTx: Boolean
    get() = blockchainType.isEvm || blockchainType in setOf(
        BlockchainType.Tron,
        BlockchainType.Ton,
        BlockchainType.Solana,
    )

// Whether a provider's route for [token] is a server-built tx we sign (so /v3/preview gets the
// source address). Per chain by default; STELLAR_DEX is server-built on Stellar, while
// THORCHAIN_MEMOLESS is always a plain transfer built locally.
private fun UProvider.consumesServerBuiltTx(token: Token): Boolean = when (this) {
    UProvider.StellarDex -> true
    UProvider.ThorChainMemoless -> false
    else -> token.needsServerBuiltTx
}
