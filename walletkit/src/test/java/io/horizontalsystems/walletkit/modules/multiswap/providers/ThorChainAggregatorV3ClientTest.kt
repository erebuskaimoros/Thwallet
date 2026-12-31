package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitFailedException
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitFailure
import io.horizontalsystems.walletkit.modules.multiswap.SwapFinalQuote
import io.horizontalsystems.walletkit.modules.multiswap.SwapQuote
import io.horizontalsystems.walletkit.modules.multiswap.SwapQuoteService
import io.horizontalsystems.walletkit.modules.multiswap.history.PauseReason
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapInfoViewModel
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapStatus
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapSyncService
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.math.BigDecimal

class ThorChainAggregatorV3ClientTest {

    private val eth = Token(Coin("ethereum", "Ethereum", "ETH"), Blockchain(BlockchainType.Ethereum, "Ethereum", null), TokenType.Native, 18)
    private val usdc = Token(
        Coin("usd-coin", "USD Coin", "USDC"),
        Blockchain(BlockchainType.Ethereum, "Ethereum", null),
        TokenType.Eip20("0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48"),
        6,
    )
    private val xlm = Token(Coin("stellar", "Stellar", "XLM"), Blockchain(BlockchainType.Stellar, "Stellar", null), TokenType.Native, 7)
    private val yxlm = Token(
        Coin("yxlm", "yXLM", "yXLM"),
        Blockchain(BlockchainType.Stellar, "Stellar", null),
        TokenType.Asset("yXLM", "GARDNV3Q7YGT4AKSDF25LT32YSCCW4EV22Y2TV3I2PU2MMXJTEDL5T55"),
        7,
    )
    private val soroban = Token(
        Coin("soroban", "SOR", "SOR"),
        Blockchain(BlockchainType.Stellar, "Stellar", null),
        TokenType.Asset("SOR", "CB64D3G7SM2RTH6JSGG34DDTFTQ5CFDKVDZJZSODMCX4NJ2HV2KN7OHT"),
        7,
    )

    // --- Batched /v3/rate ---

    @Test
    fun `groupRateBatches collapses catalog providers into one batch and raw EVM DEXes into one batch`() {
        val fakeApi = FakeApi()
        val catalogAssets = mapOf(
            eth to "ETH.ETH",
            usdc to "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
        )
        val thorChain = USwapProvider(UProvider.ThorChain, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val maya = USwapProvider(UProvider.Maya, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val near = USwapProvider(UProvider.Near, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val houdini = USwapProvider(UProvider.HoudiniPrivate, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }

        val evmChains = setOf(BlockchainType.Ethereum)
        val oneInch = USwapProvider(UProvider.OneInch, api = fakeApi).apply { seedForTesting(chains = evmChains) }
        val barter = USwapProvider(UProvider.Barter, api = fakeApi).apply { seedForTesting(chains = evmChains) }
        val uniswap = USwapProvider(UProvider.Uniswap, api = fakeApi).apply { seedForTesting(chains = evmChains) }
        val pancake = USwapProvider(UProvider.PancakeSwap, api = fakeApi).apply { seedForTesting(chains = evmChains) }

        val batches = USwapProvider.groupRateBatches(
            listOf(thorChain, maya, near, houdini, oneInch, barter, uniswap, pancake),
            eth,
            usdc,
        )

        assertEquals(2, batches.size)
        val catalogKey = USwapProvider.RateBatchKey(
            sellAsset = "ETH.ETH",
            buyAsset = "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
            chainId = null,
        )
        val evmDexKey = USwapProvider.RateBatchKey(
            sellAsset = "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
            buyAsset = "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
            chainId = "1",
        )
        assertEquals(listOf(thorChain, maya, near, houdini), batches[catalogKey])
        assertEquals(listOf(oneInch, barter, uniswap, pancake), batches[evmDexKey])
    }

    @Test
    fun `fetchBatchQuotes sends one batched POST rate including u_THORCHAIN with shared X-Session-Id`() = runBlocking {
        val capturedRequests = mutableListOf<Pair<UnstoppableAPI.Request.Rate, String?>>()
        val fakeApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate {
                capturedRequests.add(request to sessionId)
                return UnstoppableAPI.Response.Rate(
                    routes = listOf(
                        sampleRoute(provider = "THORCHAIN", expectedBuyAmount = "2520"),
                        sampleRoute(provider = "MAYACHAIN", expectedBuyAmount = "2500"),
                        sampleRoute(provider = "NEAR", expectedBuyAmount = "2510"),
                    )
                )
            }
        }
        val catalogAssets = mapOf(eth to "ETH.ETH", usdc to "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48")
        val thorChain = USwapProvider(UProvider.ThorChain, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val maya = USwapProvider(UProvider.Maya, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val near = USwapProvider(UProvider.Near, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val batchKey = USwapProvider.RateBatchKey("ETH.ETH", "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", null)

        val quotes = USwapProvider.fetchBatchQuotes(
            providers = listOf(thorChain, maya, near),
            batchKey = batchKey,
            tokenIn = eth,
            tokenOut = usdc,
            amountIn = BigDecimal.ONE,
            sessionId = "session-uuid-123",
            delayFn = {},
        )

        assertEquals(1, capturedRequests.size)
        assertEquals(setOf("THORCHAIN", "MAYACHAIN", "NEAR"), capturedRequests.single().first.providers)
        assertEquals("session-uuid-123", capturedRequests.single().second)
        assertEquals(3, quotes.size)
        assertEquals(setOf("u_THORCHAIN", "u_MAYACHAIN", "u_NEAR"), quotes.map { it.provider.id }.toSet())
        val extra = quotes.first().swapQuote.extraData as USwapProvider.SwapQuoteExtraData
        assertEquals("session-uuid-123", extra.sessionId)
    }

    // --- 404 providerErrors on /v3/rate ---

    @Test
    fun `executeRate parses HTTP 404 providerErrors without throwing`() = runBlocking {
        val fakeApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate {
                throw httpException(
                    code = 404,
                    body = """{"providerErrors":[{"provider":"NEAR","error":"Amount too small","errorCode":"amountTooSmall","minimumAmount":0.01}]}""",
                )
            }
        }

        val response = USwapProvider.executeRate(
            api = fakeApi,
            request = UnstoppableAPI.Request.Rate("BTC.BTC", "ETH.ETH", "0.0001", BigDecimal.ONE, setOf("NEAR")),
            delayFn = {},
        )

        assertTrue(response.routes.orEmpty().isEmpty())
        assertEquals(1, response.providerErrors?.size)
        assertEquals("amountTooSmall", response.providerErrors?.first()?.errorCode)
        assertEquals(BigDecimal("0.01"), response.providerErrors?.first()?.minimumAmount)
    }

    // --- 429 Retry-After & 502/503/504 backoff ---

    @Test
    fun `executeWithRetry honors 429 Retry-After and 502 exponential backoff`() = runBlocking {
        val delays = mutableListOf<Long>()
        var attempts = 0

        val result = USwapApiClient.executeWithRetry(
            operation = "rate",
            maxAttempts = 4,
            baseDelayMs = 1_000L,
            delayFn = { delays.add(it) },
        ) {
            attempts++
            when (attempts) {
                1 -> throw httpException(429, """{"message":"Too many requests"}""", mapOf("Retry-After" to "3"))
                2 -> throw httpException(502, """{"message":"Bad gateway"}""")
                else -> "ok"
            }
        }

        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(listOf(3_000L, 2_000L), delays)
    }

    // --- 409 in_progress & 502 idempotent commit retry ---

    @Test
    fun `commitWithRetry retries 409 in_progress and 502 with the exact same previewToken before marking consumed`() = runBlocking {
        val receivedTokens = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        val consumed = mutableSetOf<String>()
        val inFlight = mutableSetOf<String>()

        val fakeApi = object : FakeApi() {
            override suspend fun commit(
                request: UnstoppableAPI.Request.Commit,
                sessionId: String?,
            ): UnstoppableAPI.Response.Commit {
                receivedTokens.add(request.previewToken)
                return when (receivedTokens.size) {
                    1 -> throw httpException(409, """{"status":"in_progress"}""")
                    2 -> throw httpException(502, """{"message":"upstream timeout"}""")
                    else -> UnstoppableAPI.Response.Commit(status = "ok", uuid = "order-uuid-1")
                }
            }
        }

        val commit = USwapProvider.commitWithRetry(
            api = fakeApi,
            previewToken = "tok-abc",
            sessionId = "sess-1",
            consumedTokens = consumed,
            inFlightTokens = inFlight,
            delayFn = { delays.add(it) },
        )

        assertEquals("order-uuid-1", commit.uuid)
        assertEquals(listOf("tok-abc", "tok-abc", "tok-abc"), receivedTokens)
        assertEquals(listOf(500L, 2_000L), delays)
        assertTrue("tok-abc" in consumed)
        assertTrue(inFlight.isEmpty())

        // Subsequent commit of the already-completed token must fail with refresh_required.
        val replayErr = assertThrows(UnstoppableAPI.CommitException::class.java) {
            runBlocking {
                USwapProvider.commitWithRetry(
                    api = fakeApi,
                    previewToken = "tok-abc",
                    consumedTokens = consumed,
                    inFlightTokens = inFlight,
                    delayFn = {},
                )
            }
        }
        assertEquals("refresh_required", replayErr.status)
    }

    @Test
    fun `commitWithRetry leaves previewToken unconsumed if retries exhaust on 409 in_progress`() = runBlocking {
        val consumed = mutableSetOf<String>()
        val inFlight = mutableSetOf<String>()
        var attempts = 0

        val fakeApi = object : FakeApi() {
            override suspend fun commit(
                request: UnstoppableAPI.Request.Commit,
                sessionId: String?,
            ): UnstoppableAPI.Response.Commit {
                attempts++
                throw httpException(409, """{"status":"in_progress"}""")
            }
        }

        val thrown = runCatching {
            USwapProvider.commitWithRetry(
                api = fakeApi,
                previewToken = "tok-retryable",
                consumedTokens = consumed,
                inFlightTokens = inFlight,
                maxAttempts = 2,
                delayFn = {},
            )
        }.exceptionOrNull()

        assertTrue(thrown is UnstoppableAPI.CommitException)
        assertEquals(2, attempts)
        assertFalse("tok-retryable" in consumed)
        assertTrue(inFlight.isEmpty())
    }

    // --- Transfer execution.amount honored on commit ---

    @Test
    fun `resolveCommittedTransferAmount honors execution amount down-adjustment and rejects increases`() {
        // e.g. THORCHAIN_MEMOLESS encodes 5-digit reference by reducing amount slightly.
        val adjusted = USwapProvider.resolveCommittedTransferAmount(
            previewedAmountIn = BigDecimal("0.01"),
            executionAmountRaw = "0.00999123",
            commitSellAmount = BigDecimal("0.01"),
        )
        assertEquals(BigDecimal("0.00999123"), adjusted)

        val fallbackCommit = USwapProvider.resolveCommittedTransferAmount(
            previewedAmountIn = BigDecimal("1.0"),
            executionAmountRaw = null,
            commitSellAmount = BigDecimal("0.995"),
        )
        assertEquals(BigDecimal("0.995"), fallbackCommit)

        val raised = assertThrows(SwapCommitFailedException::class.java) {
            USwapProvider.resolveCommittedTransferAmount(
                previewedAmountIn = BigDecimal("0.01"),
                executionAmountRaw = "0.011",
                commitSellAmount = null,
            )
        }
        assertEquals(SwapCommitFailure.RateChanged, raised.failure)

        assertThrows(IllegalStateException::class.java) {
            USwapProvider.resolveCommittedTransferAmount(
                previewedAmountIn = BigDecimal("0.01"),
                executionAmountRaw = "0",
                commitSellAmount = null,
            )
        }
    }

    // --- STELLAR_DEX, PANCAKESWAP_API, HOUDINI_PRIVATE & PrivateSend ---

    @Test
    fun `new TC v3 providers encode identifiers and policies accurately`() {
        val stellar = USwapProvider(UProvider.StellarDex, api = FakeApi())
        assertEquals("STELLAR_DEX", stellar.serverProviderId)
        assertEquals("XLM.XLM", stellar.deriveIdentifier(xlm))
        assertEquals("XLM.yXLM-GARDNV3Q7YGT4AKSDF25LT32YSCCW4EV22Y2TV3I2PU2MMXJTEDL5T55", stellar.deriveIdentifier(yxlm))
        assertNull(stellar.deriveIdentifier(soroban))

        val pancake = USwapProvider(UProvider.PancakeSwap, api = FakeApi())
        assertEquals("PANCAKESWAP_API", pancake.serverProviderId)
        assertEquals("0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee", pancake.deriveIdentifier(eth))
        assertEquals("0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", pancake.deriveIdentifier(usdc))

        assertEquals("HOUDINI_PRIVATE", UProvider.HoudiniPrivate.id)
        assertTrue(UProvider.HoudiniPrivate.supportsSimpleUtxoTransactions)
        assertFalse(UProvider.HoudiniPrivate.acceptsUnifiedZcashRefund)

        // PrivateSend is disabled cleanly when no provider has both privacy=basic and exactOutput=true.
        assertTrue(MultiSwapProviderRegistry.confidentialProviders.isEmpty())
        val houdiniEntry = UnstoppableAPI.Response.Provider(
            provider = "HOUDINI_PRIVATE",
            quotes = true,
            executionType = "transfer",
            exactOutput = false,
            privacy = com.google.gson.JsonPrimitive("basic"),
        )
        assertTrue(houdiniEntry.isConfidential)
        assertFalse(houdiniEntry.exactOutput)
    }

    // --- Tracking statuses, 6 PauseReasons, Leg.meta.refund ---

    @Test
    fun `SwapSyncService maps committing to Depositing, handles all 6 PauseReasons, and separates refund legs`() {
        assertEquals(SwapStatus.Depositing, SwapSyncService.mapStatus(sampleTrack("committing")))
        assertEquals(SwapStatus.Depositing, SwapSyncService.mapStatus(sampleTrack("not_started")))
        assertEquals(SwapStatus.Depositing, SwapSyncService.mapStatus(sampleTrack("signed")))
        assertEquals(SwapStatus.Completed, SwapSyncService.mapStatus(sampleTrack("completed")))
        assertEquals(SwapStatus.ActionRequired, SwapSyncService.mapStatus(sampleTrack("action_required")))

        assertEquals(PauseReason.OverdueWithFunds, PauseReason.fromApi("overdue_with_funds"))
        assertEquals(PauseReason.Aml, PauseReason.fromApi("aml"))
        assertEquals(PauseReason.Frozen, PauseReason.fromApi("frozen"))
        assertEquals(PauseReason.KycRequired, PauseReason.fromApi("kyc_required"))
        assertEquals(PauseReason.ProviderError, PauseReason.fromApi("provider_error"))
        assertEquals(PauseReason.ManualReview, PauseReason.fromApi("manual_review"))
        assertNull(PauseReason.fromApi("something_unknown"))

        val trackWithRefundLeg = sampleTrack(
            status = "completed",
            legs = listOf(
                UnstoppableAPI.Response.Track.Leg(
                    type = "native_send",
                    status = "completed",
                    hash = "0xrefund",
                    chainId = "1",
                    fromAsset = "ETH.ETH",
                    fromAmount = "0.1",
                    fromAddress = "0xvault",
                    toAsset = "BTC.BTC",
                    toAmount = "0.01",
                    toAddress = "bc1qdest",
                    meta = UnstoppableAPI.Response.Track.Leg.LegMeta(refund = true),
                ),
                UnstoppableAPI.Response.Track.Leg(
                    type = "native_send",
                    status = "completed",
                    hash = "0xpayout",
                    chainId = "bitcoin",
                    fromAsset = "BTC.BTC",
                    fromAmount = "0.05",
                    fromAddress = "bc1qvault",
                    toAsset = "BTC.BTC",
                    toAmount = "0.05",
                    toAddress = "bc1qdest",
                    meta = null,
                ),
            ),
        )
        assertEquals("0xpayout", SwapSyncService.extractOutboundHash(trackWithRefundLeg, SwapStatus.Completed))
        assertEquals("0xrefund", SwapSyncService.extractOutboundHash(trackWithRefundLeg, SwapStatus.Refunded))
    }

    @Test
    fun `SwapSyncService does not treat null toAsset and toAddress on inbound leg as outbound`() {
        val partialTrack = UnstoppableAPI.Response.Track(
            status = "pending",
            type = "swap",
            hash = "0xinbound",
            chainId = "1",
            fromAsset = "ETH.ETH",
            fromAmount = "1",
            fromAddress = "0xfrom",
            toAsset = null,
            toAmount = null,
            toAddress = null,
            legs = listOf(
                UnstoppableAPI.Response.Track.Leg(
                    type = "native_send",
                    status = "pending",
                    hash = "0xinbound",
                    chainId = "1",
                    fromAsset = "ETH.ETH",
                    fromAmount = "1",
                    fromAddress = "0xfrom",
                    toAsset = null,
                    toAmount = null,
                    toAddress = null,
                    meta = null,
                ),
            ),
        )

        assertEquals(SwapStatus.Depositing, SwapSyncService.mapStatus(partialTrack))
        assertNull(SwapSyncService.extractOutboundHash(partialTrack, SwapStatus.Depositing))
    }

    // --- Batch failure isolation & quote timeout resilience ---

    @Test
    fun `fetchBatchQuotes isolates per-provider quote build failures inside a batch`() = runBlocking {
        val fakeApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate = UnstoppableAPI.Response.Rate(
                routes = listOf(
                    sampleRoute(provider = "ONEINCH", expectedBuyAmount = "2500"),
                    sampleRoute(provider = "UNISWAP", expectedBuyAmount = "2490"),
                ),
            )
        }

        val oneInch = USwapProvider(UProvider.OneInch, api = fakeApi)
        val uniswap = USwapProvider(UProvider.Uniswap, api = fakeApi)
        val batches = USwapProvider.groupRateBatches(listOf(oneInch, uniswap), eth, usdc)
        val (key, grouped) = batches.entries.single()

        val quotes = USwapProvider.fetchBatchQuotes(
            providers = grouped,
            batchKey = key,
            tokenIn = eth,
            tokenOut = usdc,
            amountIn = BigDecimal("1"),
            sessionId = "sess-isolation",
            quoteBuilder = { provider, route ->
                if (provider === oneInch) {
                    throw RuntimeException("simulated allowance RPC failure")
                }
                SwapQuote(
                    amountOut = route.expectedBuyAmountOrZero,
                    tokenIn = eth,
                    tokenOut = usdc,
                    amountIn = BigDecimal("1"),
                    actionRequired = null,
                    estimationTime = route.estimatedTime?.total,
                )
            },
        )

        assertEquals(1, quotes.size)
        assertEquals(uniswap.id, quotes.single().provider.id)
        assertEquals(BigDecimal("2490"), quotes.single().amountOut)
    }

    @Test
    fun `SwapQuoteService fetchQuotes does not cancel sibling quotes on provider or batch timeout`() = runBlocking {
        val hangingBatchApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate {
                delay(5_000L)
                return UnstoppableAPI.Response.Rate(emptyList())
            }
        }
        val fastBatchApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate = UnstoppableAPI.Response.Rate(
                routes = listOf(sampleRoute(provider = "LIFI", expectedBuyAmount = "2400")),
            )
        }

        // OneInch (raw-address key) and LiFi (chain-code key) land in separate batches so one can
        // time out while the other completes.
        val hangingBatchProvider = USwapProvider(UProvider.OneInch, api = hangingBatchApi)
        val fastBatchProvider = USwapProvider(UProvider.Lifi, api = fastBatchApi)
        val hangingDirectProvider = FakeDirectProvider("hanging_direct") {
            delay(5_000L)
            SwapQuote(BigDecimal("9999"), eth, usdc, BigDecimal("1"), null, 60L)
        }
        val fastDirectProvider = FakeDirectProvider("fast_direct") {
            SwapQuote(BigDecimal("2500"), eth, usdc, BigDecimal("1"), null, 60L)
        }

        val results = SwapQuoteService.fetchQuotes(
            supportedProviders = listOf(
                hangingBatchProvider,
                fastBatchProvider,
                hangingDirectProvider,
                fastDirectProvider,
            ),
            tokenIn = eth,
            tokenOut = usdc,
            amountIn = BigDecimal("1"),
            batchTimeoutMs = 50L,
            directTimeoutMs = 50L,
        )

        assertEquals(listOf("fast_direct", fastBatchProvider.id), results.map { it.provider.id })
        assertEquals(listOf(BigDecimal("2500"), BigDecimal("2400")), results.map { it.amountOut })
    }

    // --- ZEC addressRules enforcement on /v3/preview 200 ---

    @Test
    fun `enforcePreviewZcashDestinationRules rejects custom unified ZEC recipient returned by preview 200`() = runBlocking {
        val transparentOnlyRules = UnstoppableAPI.Response.AddressRules(
            destination = UnstoppableAPI.Response.AddressRule(
                transparent = true,
                tex = false,
                unified = null,
            ),
        )
        val previewRoute = sampleRoute("MAYACHAIN", "5").copy(addressRules = transparentOnlyRules)
        var repreviewCalled = false

        val thrown = runCatching {
            USwapProvider.enforcePreviewZcashDestinationRules(
                tokenOutBlockchainType = BlockchainType.Zcash,
                hasCustomRecipient = true,
                destination = "u1customunifiedrecipient",
                previewRoute = previewRoute,
                resolveOwnDestination = { "t1own" },
                repreview = {
                    repreviewCalled = true
                    previewRoute
                },
            )
        }.exceptionOrNull()

        assertTrue(thrown is SwapError.TransparentZcashRequired)
        assertFalse(repreviewCalled)
    }

    @Test
    fun `enforcePreviewZcashDestinationRules re-previews own wallet with transparent address on preview 200`() = runBlocking {
        val transparentOnlyRules = UnstoppableAPI.Response.AddressRules(
            destination = UnstoppableAPI.Response.AddressRule(
                transparent = true,
                tex = false,
                unified = null,
            ),
        )
        val initialPreview = sampleRoute("MAYACHAIN", "5").copy(
            previewToken = "tok-initial",
            addressRules = transparentOnlyRules,
        )
        val retriedPreview = sampleRoute("MAYACHAIN", "4.99").copy(
            previewToken = "tok-transparent",
            addressRules = transparentOnlyRules,
        )
        val repreviewedDestinations = mutableListOf<String>()

        val (finalRoute, finalDestination) = USwapProvider.enforcePreviewZcashDestinationRules(
            tokenOutBlockchainType = BlockchainType.Zcash,
            hasCustomRecipient = false,
            destination = "u1ownunifiedaddress",
            previewRoute = initialPreview,
            resolveOwnDestination = { "t1owntransparentaddress" },
            repreview = { updatedDestination ->
                repreviewedDestinations.add(updatedDestination)
                retriedPreview
            },
        )

        assertEquals(listOf("t1owntransparentaddress"), repreviewedDestinations)
        assertEquals("t1owntransparentaddress", finalDestination)
        assertEquals("tok-transparent", finalRoute.previewToken)
    }

    @Test
    fun `u_THORCHAIN enforces transparent or TEX ZEC destination even when preview omits addressRules`() = runBlocking {
        val routeWithoutRules = sampleRoute("THORCHAIN", "5").copy(
            previewToken = "tok-no-rules",
            addressRules = null,
        )

        // Custom unified recipient MUST be rejected even when preview returns no addressRules.
        val thrown = runCatching {
            USwapProvider.enforcePreviewZcashDestinationRules(
                provider = UProvider.ThorChain,
                tokenOutBlockchainType = BlockchainType.Zcash,
                hasCustomRecipient = true,
                destination = "u1customunifiedrecipient",
                previewRoute = routeWithoutRules,
                resolveOwnDestination = { "t1own" },
                repreview = { routeWithoutRules },
            )
        }.exceptionOrNull()
        assertTrue(thrown is SwapError.TransparentZcashRequired)

        // Transparent (t1/t3) and TEX (tex1) custom recipients succeed cleanly.
        for (validDest in listOf("t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU", "t3Vz22vK5z2LcKEdg16Yv4FFneEL1zg9ojd", "tex1qexample")) {
            val (_, resolvedDest) = USwapProvider.enforcePreviewZcashDestinationRules(
                provider = UProvider.ThorChain,
                tokenOutBlockchainType = BlockchainType.Zcash,
                hasCustomRecipient = true,
                destination = validDest,
                previewRoute = routeWithoutRules,
                resolveOwnDestination = { "t1own" },
                repreview = { throw AssertionError("Should not re-preview valid transparent/TEX destination") },
            )
            assertEquals(validDest, resolvedDest)
        }

        // Own wallet unified destination re-previews to transparent even when addressRules is omitted.
        val repreviewed = mutableListOf<String>()
        val (_, ownDest) = USwapProvider.enforcePreviewZcashDestinationRules(
            provider = UProvider.ThorChain,
            tokenOutBlockchainType = BlockchainType.Zcash,
            hasCustomRecipient = false,
            destination = "u1ownunified",
            previewRoute = routeWithoutRules,
            resolveOwnDestination = { "t1owntransparent" },
            repreview = { updated ->
                repreviewed.add(updated)
                routeWithoutRules.copy(previewToken = "tok-repreviewed")
            },
        )
        assertEquals(listOf("t1owntransparent"), repreviewed)
        assertEquals("t1owntransparent", ownDest)
    }

    @Test
    fun `u_THORCHAIN sell-chain gate allows TRON, native SOL, and native XRP while excluding Zcash and non-native SOL or XRP tokens`() {
        val btc = Token(Coin("bitcoin", "Bitcoin", "BTC"), Blockchain(BlockchainType.Bitcoin, "Bitcoin", null), TokenType.Native, 8)
        val doge = Token(Coin("dogecoin", "Dogecoin", "DOGE"), Blockchain(BlockchainType.Dogecoin, "Dogecoin", null), TokenType.Native, 8)
        val rune = Token(Coin("thorchain", "THORChain", "RUNE"), Blockchain(BlockchainType.Thorchain, "THORChain", null), TokenType.Native, 8)
        val securedBtc = Token(Coin("btc-secured", "Bitcoin", "BTC"), Blockchain(BlockchainType.Thorchain, "THORChain", null), TokenType.ThorchainAsset("btc-btc"), 8)
        val trx = Token(Coin("tron", "Tron", "TRX"), Blockchain(BlockchainType.Tron, "Tron", null), TokenType.Native, 6)
        val trc20Usdt = Token(Coin("usdt", "Tether", "USDT"), Blockchain(BlockchainType.Tron, "Tron", null), TokenType.Eip20("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"), 6)
        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val xrp = Token(Coin("ripple", "XRP", "XRP"), Blockchain(BlockchainType.Xrp, "XRP", null), TokenType.Native, 6)
        val xrpIssued = Token(Coin("rlusd", "RLUSD", "RLUSD"), Blockchain(BlockchainType.Xrp, "XRP", null), TokenType.XrpAsset("RLUSD", "rMxCKbEDwqr76QuheSUMdEGf4B9xJ8m5De"), 6)
        val sol = Token(Coin("solana", "Solana", "SOL"), Blockchain(BlockchainType.Solana, "Solana", null), TokenType.Native, 9)
        val splUsdc = Token(Coin("usdc-sol", "USD Coin", "USDC"), Blockchain(BlockchainType.Solana, "Solana", null), TokenType.Spl("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"), 6)

        val thorProvider = USwapProvider(
            UProvider.ThorChain,
            supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainDepositSource,
            api = FakeApi(),
        ).apply {
            seedForTesting(
                assets = mapOf(
                    eth to "ETH.ETH",
                    usdc to "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
                    btc to "BTC.BTC",
                    doge to "DOGE.DOGE",
                    rune to "THOR.RUNE",
                    securedBtc to "BTC-BTC",
                    trx to "TRON.TRX",
                    trc20Usdt to "TRON.USDT-TR7NHQJEKQXGTCI8Q8ZY4PL8OTSZGJLJ6T",
                    zec to "ZEC.ZEC",
                    xrp to "XRP.XRP",
                    xrpIssued to "XRP.RLUSD",
                    sol to "SOL.SOL",
                    splUsdc to "SOL.USDC-EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
                )
            )
        }

        // Supported sell chains (EVM, UTXO, RUNE, Secured Asset, Tron TRX/TRC-20, native SOL, native XRP)
        assertTrue(thorProvider.supports(eth, btc))
        assertTrue(thorProvider.supports(usdc, btc))
        assertTrue(thorProvider.supports(btc, eth))
        assertTrue(thorProvider.supports(doge, btc))
        assertTrue(thorProvider.supports(rune, btc))
        assertTrue(thorProvider.supports(securedBtc, eth))
        assertTrue(thorProvider.supports(trx, btc))
        assertTrue(thorProvider.supports(trc20Usdt, btc))
        assertTrue(thorProvider.supports(sol, btc))
        assertTrue(thorProvider.supports(xrp, btc))

        // ZEC remains buy-only; non-native SOL SPL and XRP issued tokens are excluded on sell side
        assertTrue(thorProvider.supports(btc, zec))
        assertTrue(thorProvider.supports(eth, xrp))
        assertTrue(thorProvider.supports(eth, sol))
        assertFalse(thorProvider.supports(zec, btc))
        assertFalse(thorProvider.supports(splUsdc, btc))
        assertFalse(thorProvider.supports(xrpIssued, btc))
    }

    @Test
    fun `u_THORCHAIN builds DOGE P2PKH vault deposits and THORChain MsgDeposit for RUNE and Secured Assets`() {
        val doge = Token(Coin("dogecoin", "Dogecoin", "DOGE"), Blockchain(BlockchainType.Dogecoin, "Dogecoin", null), TokenType.Native, 8)
        val rune = Token(Coin("thorchain", "THORChain", "RUNE"), Blockchain(BlockchainType.Thorchain, "THORChain", null), TokenType.Native, 8)
        val securedBtc = Token(Coin("btc-secured", "Bitcoin", "BTC"), Blockchain(BlockchainType.Thorchain, "THORChain", null), TokenType.ThorchainAsset("btc-btc"), 8)

        val thorProvider = USwapProvider(UProvider.ThorChain, api = FakeApi()).apply {
            seedForTesting(
                assets = mapOf(
                    doge to "DOGE.DOGE",
                    rune to "THOR.RUNE",
                    securedBtc to "BTC-BTC",
                )
            )
        }

        // DOGE UTXO vault deposit: P2PKH-only filter, changeToFirstInput = true, OP_RETURN memo
        val dogeRoute = sampleRoute("THORCHAIN", "0.01").copy(
            execution = UnstoppableAPI.Response.Execution(
                method = ThorChainDepositRoute.METHOD,
                chain = "DOGE",
                transactions = null,
                approval = null,
                depositAddress = null,
                amount = "100",
                asset = "DOGE.DOGE",
                attachment = null,
                unsignedTx = null,
                protocol = "THORCHAIN",
                inboundAddress = "D9EGy2TqzyLmL1PJ9K8LhoM9HuZaogDkJY",
                memo = "=:BTC.BTC:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:0/1/0",
                delivery = UnstoppableAPI.Response.Delivery("utxo_op_return", null, null, null, null),
            )
        )
        val dogeData = thorProvider.getSendTransactionData(doge, BigDecimal("100"), dogeRoute) as SendTransactionData.Btc
        assertEquals("D9EGy2TqzyLmL1PJ9K8LhoM9HuZaogDkJY", dogeData.address)
        assertTrue(dogeData.changeToFirstInput)
        assertEquals(listOf(ScriptType.P2PKH), dogeData.utxoFilters.scriptTypes)
        assertEquals("=:BTC.BTC:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:0/1/0", dogeData.memo)

        // THORChain Secured Asset (BTC-BTC) cosmos_memo without inbound vault -> MsgDeposit
        val securedRoute = sampleRoute("THORCHAIN", "1.5").copy(
            execution = UnstoppableAPI.Response.Execution(
                method = ThorChainDepositRoute.METHOD,
                chain = "THOR",
                transactions = null,
                approval = null,
                depositAddress = null,
                amount = "0.1",
                asset = "BTC-BTC",
                attachment = null,
                unsignedTx = null,
                protocol = "THORCHAIN",
                inboundAddress = null,
                memo = "=:ETH.ETH:0xd8da6bf26964af9d7eed9e03e53415d37aa96045:0/1/0",
                delivery = UnstoppableAPI.Response.Delivery("cosmos_memo", null, null, null, null),
            )
        )
        val securedData = thorProvider.getSendTransactionData(securedBtc, BigDecimal("0.1"), securedRoute) as SendTransactionData.Thorchain.Deposit
        assertEquals("BTC-BTC", securedData.asset)
        assertEquals(BigDecimal("0.1"), securedData.amount)
        assertEquals("=:ETH.ETH:0xd8da6bf26964af9d7eed9e03e53415d37aa96045:0/1/0", securedData.memo)

        val runeData = thorProvider.getSendTransactionData(rune, BigDecimal("50"), securedRoute) as SendTransactionData.Thorchain.Deposit
        assertEquals("THOR.RUNE", runeData.asset)
    }

    @Test
    fun `u_THORCHAIN explorer URL and ZEC recipient transparency rules hold consistently`() {
        assertEquals("https://thorchain.net/tx/0xabc", SwapInfoViewModel.buildProviderTxUrl("u_THORCHAIN", "0xabc", null))
        assertEquals("https://thorchain.net/tx/0xabc", SwapInfoViewModel.buildProviderTxUrl(THORCHAIN_PROVIDER_ID, "0xabc", null))

        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val quoteWithoutRules = SwapQuote(
            amountOut = BigDecimal("5"),
            tokenIn = eth,
            tokenOut = zec,
            amountIn = BigDecimal.ONE,
            actionRequired = null,
            estimationTime = 60L,
            extraData = USwapProvider.SwapQuoteExtraData(sampleRoute("THORCHAIN", "5")),
        )
        val executionTypes = SwapExecutionTypes(mapOf("THORCHAIN" to "thorchain_deposit", "MAYACHAIN" to "thorchain_deposit"))

        assertTrue(SwapProviderInfoManager.zcashTransparentRecipientOnly("u_THORCHAIN", quoteWithoutRules, executionTypes))
        assertTrue(SwapProviderInfoManager.zcashTransparentRecipientOnly("u_THORCHAIN", quoteWithoutRules, SwapExecutionTypes()))
        assertTrue(SwapProviderInfoManager.zcashTransparentRecipientOnly(THORCHAIN_PROVIDER_ID, quoteWithoutRules, executionTypes))
        assertFalse(SwapProviderInfoManager.zcashTransparentRecipientOnly("u_MAYACHAIN", quoteWithoutRules, executionTypes))
    }

    // --- THORCHAIN_MEMOLESS (ZEC sells only + exact 1e-8 zatoshi commit validation) ---

    @Test
    fun `u_THORCHAIN_MEMOLESS supports only native ZEC sells, is active, and batches cleanly on ZEC sells`() = runBlocking {
        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val nonNativeZec = Token(Coin("zcash-wrapped", "Wrapped ZEC", "wZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Unsupported("custom", "x"), 8)
        val btc = Token(Coin("bitcoin", "Bitcoin", "BTC"), Blockchain(BlockchainType.Bitcoin, "Bitcoin", null), TokenType.Native, 8)
        val sol = Token(Coin("solana", "Solana", "SOL"), Blockchain(BlockchainType.Solana, "Solana", null), TokenType.Native, 9)
        val xrp = Token(Coin("ripple", "XRP", "XRP"), Blockchain(BlockchainType.Xrp, "XRP", null), TokenType.Native, 6)
        val trx = Token(Coin("tron", "Tron", "TRX"), Blockchain(BlockchainType.Tron, "Tron", null), TokenType.Native, 6)
        val rune = Token(Coin("thorchain", "THORChain", "RUNE"), Blockchain(BlockchainType.Thorchain, "THORChain", null), TokenType.Native, 8)
        val doge = Token(Coin("dogecoin", "Dogecoin", "DOGE"), Blockchain(BlockchainType.Dogecoin, "Dogecoin", null), TokenType.Native, 8)

        val catalogAssets = mapOf(
            zec to "ZEC.ZEC",
            nonNativeZec to "ZEC.WZEC",
            btc to "BTC.BTC",
            eth to "ETH.ETH",
            usdc to "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
            sol to "SOL.SOL",
            xrp to "XRP.XRP",
            trx to "TRON.TRX",
            rune to "THOR.RUNE",
            doge to "DOGE.DOGE",
        )

        val capturedRequests = mutableListOf<UnstoppableAPI.Request.Rate>()
        val fakeApi = object : FakeApi() {
            override suspend fun rate(
                request: UnstoppableAPI.Request.Rate,
                sessionId: String?,
            ): UnstoppableAPI.Response.Rate {
                capturedRequests.add(request)
                return UnstoppableAPI.Response.Rate(
                    routes = request.providers.orEmpty().map { providerId ->
                        sampleRoute(provider = providerId, expectedBuyAmount = "0.00315").copy(
                            sellAsset = request.sellAsset,
                            buyAsset = request.buyAsset,
                        )
                    }
                )
            }
        }

        val thorChain = USwapProvider(
            UProvider.ThorChain,
            supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainDepositSource,
            api = fakeApi,
        ).apply { seedForTesting(assets = catalogAssets) }
        val memoless = USwapProvider(
            UProvider.ThorChainMemoless,
            supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainMemolessSource,
            api = fakeApi,
        ).apply { seedForTesting(assets = catalogAssets) }
        val maya = USwapProvider(UProvider.Maya, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val near = USwapProvider(UProvider.Near, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }
        val houdini = USwapProvider(UProvider.HoudiniPrivate, api = fakeApi).apply { seedForTesting(assets = catalogAssets) }

        // Native ZEC sells are supported across buy assets.
        assertTrue(memoless.supports(zec, btc))
        assertTrue(memoless.supports(zec, eth))
        assertTrue(memoless.supports(zec, usdc))
        assertTrue(memoless.supports(zec, sol))
        assertTrue(memoless.supports(zec, xrp))
        assertTrue(memoless.supports(zec, trx))
        assertTrue(memoless.supports(zec, rune))

        // Every non-ZEC sell (and non-native ZEC token) is rejected so u_THORCHAIN is never duplicated.
        for (nonZecSell in listOf(btc, eth, usdc, sol, xrp, trx, rune, doge, nonNativeZec)) {
            assertFalse("u_THORCHAIN_MEMOLESS must not support ${nonZecSell.coin.code} sells", memoless.supports(nonZecSell, btc))
            assertFalse("u_THORCHAIN_MEMOLESS must not support ${nonZecSell.coin.code} -> ZEC", memoless.supports(nonZecSell, zec))
        }

        // Active in registry and NOT retired.
        assertTrue(MultiSwapProviderRegistry.allProviders.any { it.id == "u_THORCHAIN_MEMOLESS" })
        assertFalse(MultiSwapProviderRegistry.retiredProviders.any { it.id == "u_THORCHAIN_MEMOLESS" })

        // ZEC -> BTC batches THORCHAIN_MEMOLESS alongside MAYACHAIN, NEAR, HOUDINI_PRIVATE (and excludes THORCHAIN).
        val allTestProviders = listOf(thorChain, memoless, maya, near, houdini)
        val zecSupported = allTestProviders.filter { it.supports(zec, btc) }
        val zecQuotes = SwapQuoteService.fetchQuotes(
            supportedProviders = zecSupported,
            tokenIn = zec,
            tokenOut = btc,
            amountIn = BigDecimal("5"),
            sessionId = "sess-zec-sell",
        )
        assertEquals(1, capturedRequests.size)
        assertEquals(setOf("THORCHAIN_MEMOLESS", "MAYACHAIN", "NEAR", "HOUDINI_PRIVATE"), capturedRequests.last().providers)
        assertEquals(setOf("u_THORCHAIN_MEMOLESS", "u_MAYACHAIN", "u_NEAR", "u_HOUDINI_PRIVATE"), zecQuotes.map { it.provider.id }.toSet())

        // BTC -> ETH includes THORCHAIN and excludes THORCHAIN_MEMOLESS from /v3/rate.
        val btcSupported = allTestProviders.filter { it.supports(btc, eth) }
        SwapQuoteService.fetchQuotes(
            supportedProviders = btcSupported,
            tokenIn = btc,
            tokenOut = eth,
            amountIn = BigDecimal("0.1"),
            sessionId = "sess-btc-sell",
        )
        assertEquals(2, capturedRequests.size)
        assertTrue("THORCHAIN" in capturedRequests.last().providers.orEmpty())
        assertFalse("THORCHAIN_MEMOLESS" in capturedRequests.last().providers.orEmpty())
    }

    @Test
    fun `u_THORCHAIN_MEMOLESS enforces transparent ZEC policies and maps explorer URL to thorchain net`() {
        assertEquals(
            "https://thorchain.net/tx/zecTxHash123",
            SwapInfoViewModel.buildProviderTxUrl("u_THORCHAIN_MEMOLESS", "zecTxHash123", "t1deposit"),
        )
        assertFalse(UProvider.ThorChainMemoless.acceptsUnifiedZcashRefund)
        assertTrue(UProvider.ThorChainMemoless.supportsSimpleUtxoTransactions)

        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val quoteWithoutRules = SwapQuote(
            amountOut = BigDecimal("5"),
            tokenIn = eth,
            tokenOut = zec,
            amountIn = BigDecimal.ONE,
            actionRequired = null,
            estimationTime = 60L,
            extraData = USwapProvider.SwapQuoteExtraData(sampleRoute("THORCHAIN_MEMOLESS", "5")),
        )
        val executionTypes = SwapExecutionTypes(
            mapOf("THORCHAIN_MEMOLESS" to "transfer", "THORCHAIN" to "thorchain_deposit", "MAYACHAIN" to "thorchain_deposit")
        )
        assertFalse(executionTypes.deliversShieldedZcash("u_THORCHAIN_MEMOLESS"))
        assertTrue(SwapProviderInfoManager.zcashTransparentRecipientOnly("u_THORCHAIN_MEMOLESS", quoteWithoutRules, executionTypes))
        assertTrue(
            SwapProviderInfoManager.zcashTransparentRecipientOnly(
                "u_THORCHAIN_MEMOLESS",
                quoteWithoutRules,
                SwapExecutionTypes(mapOf("THORCHAIN_MEMOLESS" to "thorchain_deposit")),
            )
        )
    }

    @Test
    fun `u_THORCHAIN_MEMOLESS commit preserves exact 8-decimal zatoshi amount and rebuilds plain ZEC transfer against real deposit address`() = runBlocking {
        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val btc = Token(Coin("bitcoin", "Bitcoin", "BTC"), Blockchain(BlockchainType.Bitcoin, "Bitcoin", null), TokenType.Native, 8)
        val stubAddress = "t1StubVaultAddressOnlyForEstimate"
        val realVault = "t1RealThorchainVaultAddress999999"

        val commitJson = """
            {
              "status": "ok",
              "uuid": "memoless-order-42",
              "sellAmount": "4.99912345",
              "expectedBuyAmount": "0.00315",
              "minBuyAmount": "0.00310",
              "replayed": false,
              "meta": {
                "thorchain": {
                  "memoless": {
                    "reference": "12345",
                    "registrationHash": "TXREGHASH"
                  }
                }
              },
              "execution": {
                "method": "transfer",
                "chain": "ZEC",
                "depositAddress": "$realVault",
                "amount": "4.99912345",
                "asset": "ZEC.ZEC"
              }
            }
        """.trimIndent()
        val parsedCommit = com.google.gson.Gson().fromJson(commitJson, UnstoppableAPI.Response.Commit::class.java)

        val fakeApi = object : FakeApi() {
            override suspend fun commit(
                request: UnstoppableAPI.Request.Commit,
                sessionId: String?,
            ): UnstoppableAPI.Response.Commit = parsedCommit
        }

        val provider = USwapProvider(
            UProvider.ThorChainMemoless,
            supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainMemolessSource,
            api = fakeApi,
        )

        val previewRoute = sampleRoute("THORCHAIN_MEMOLESS", "0.00315").copy(
            sellAsset = "ZEC.ZEC",
            buyAsset = "BTC.BTC",
            minBuyAmount = BigDecimal("0.00310"),
            previewToken = "tok-memoless-ok",
            stubDepositAddress = stubAddress,
            execution = null,
            meta = UnstoppableAPI.Response.Route.Meta(
                thorchain = UnstoppableAPI.Response.Route.Meta.Thorchain(
                    memoless = UnstoppableAPI.Response.Route.Meta.Thorchain.Memoless(
                        requestedAmount = "5",
                        quotedAmount = "4.999",
                        maxReduction = "0.001",
                    )
                )
            ),
        )

        val finalQuote = SwapFinalQuote(
            tokenIn = zec,
            tokenOut = btc,
            amountIn = BigDecimal("5"),
            amountOut = BigDecimal("0.00315"),
            amountOutMin = BigDecimal("0.00310"),
            sendTransactionData = SendTransactionData.Zcash.Regular(address = stubAddress, amount = BigDecimal("5"), memo = ""),
            priceImpact = null,
            fields = emptyList(),
            estimatedTime = 60L,
            slippage = BigDecimal.ONE,
            providerSwapId = null,
            fromAsset = "ZEC.ZEC",
            toAsset = "BTC.BTC",
            depositAddress = null,
            depositMemo = null,
            approvalSpender = null,
            providerContext = USwapProvider.PreviewContext(
                previewToken = "tok-memoless-ok",
                route = previewRoute,
                tokenIn = zec,
                amountIn = BigDecimal("5"),
                sessionId = "sess-memoless-1",
            ),
        )

        val commitment = provider.commit(finalQuote)
        assertEquals("memoless-order-42", commitment.providerSwapId)
        assertEquals("sess-memoless-1", commitment.sessionId)
        assertEquals(BigDecimal("4.99912345"), commitment.quote.amountIn)
        assertEquals(499_912_345L, commitment.quote.amountIn.movePointRight(8).longValueExact())
        assertEquals(realVault, commitment.quote.depositAddress)
        assertNull(commitment.quote.depositMemo)
        assertNull(commitment.quote.providerContext)

        val zecData = commitment.quote.sendTransactionData as SendTransactionData.Zcash.Regular
        assertEquals(realVault, zecData.address)
        assertEquals(BigDecimal("4.99912345"), zecData.amount)
        assertEquals(499_912_345L, zecData.amount.movePointRight(8).longValueExact())
        assertEquals("", zecData.memo)

        // Harmless trailing zeros (> 8 raw scale, <= 8 effective scale) are accepted and normalized to <= 8 decimals.
        val normalizedWithTrailingZero = USwapProvider.resolveCommittedTransferAmount(
            previewedAmountIn = BigDecimal("5"),
            executionAmountRaw = "4.999123450",
            commitSellAmount = null,
            requireExecutionAmount = true,
            maxDecimals = 8,
        )
        assertEquals(BigDecimal("4.99912345"), normalizedWithTrailingZero)
        assertEquals(8, normalizedWithTrailingZero.scale())

        val normalizedWholeTrailingZeros = USwapProvider.resolveCommittedTransferAmount(
            previewedAmountIn = BigDecimal("5"),
            executionAmountRaw = "5.000000000",
            commitSellAmount = null,
            requireExecutionAmount = true,
            maxDecimals = 8,
        )
        assertEquals(BigDecimal("5"), normalizedWholeTrailingZeros)
        assertEquals(0, normalizedWholeTrailingZeros.scale())

        val normalizedHundredTrailingZeros = USwapProvider.resolveCommittedTransferAmount(
            previewedAmountIn = BigDecimal("500"),
            executionAmountRaw = "500.000000000",
            commitSellAmount = null,
            requireExecutionAmount = true,
            maxDecimals = 8,
        )
        assertEquals(BigDecimal("500"), normalizedHundredTrailingZeros)
        assertEquals(0, normalizedHundredTrailingZeros.scale())

        // End-to-end commit with harmless trailing zeros ("4.999123450" and "5.000000000") succeeds and normalizes.
        for ((rawAmount, expectedNormalized, expectedZatoshi) in listOf(
            Triple("4.999123450", BigDecimal("4.99912345"), 499_912_345L),
            Triple("5.000000000", BigDecimal("5"), 500_000_000L),
        )) {
            val tzProvider = USwapProvider(
                UProvider.ThorChainMemoless,
                supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainMemolessSource,
                api = object : FakeApi() {
                    override suspend fun commit(
                        request: UnstoppableAPI.Request.Commit,
                        sessionId: String?,
                    ): UnstoppableAPI.Response.Commit = parsedCommit.copy(
                        sellAmount = BigDecimal(rawAmount),
                        execution = parsedCommit.execution?.copy(amount = rawAmount),
                    )
                },
            )
            val tzCommit = tzProvider.commit(
                finalQuote.copy(
                    providerContext = USwapProvider.PreviewContext(
                        previewToken = "tok-tz-$rawAmount",
                        route = previewRoute.copy(previewToken = "tok-tz-$rawAmount"),
                        tokenIn = zec,
                        amountIn = BigDecimal("5"),
                        sessionId = "sess-tz",
                    )
                )
            )
            assertEquals(expectedNormalized, tzCommit.quote.amountIn)
            val tzData = tzCommit.quote.sendTransactionData as SendTransactionData.Zcash.Regular
            assertEquals(expectedNormalized, tzData.amount)
            assertEquals(expectedZatoshi, tzData.amount.movePointRight(8).longValueExact())
        }
    }

    @Test
    fun `u_THORCHAIN_MEMOLESS commit rejects missing, non-positive, increased, sub-zatoshi, attachment, or missing-execution payloads`() = runBlocking {
        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val btc = Token(Coin("bitcoin", "Bitcoin", "BTC"), Blockchain(BlockchainType.Bitcoin, "Bitcoin", null), TokenType.Native, 8)
        val realVault = "t1RealThorchainVaultAddress999999"

        fun makeFinalQuote(token: String) = SwapFinalQuote(
            tokenIn = zec,
            tokenOut = btc,
            amountIn = BigDecimal("5"),
            amountOut = BigDecimal("0.00315"),
            amountOutMin = BigDecimal("0.00310"),
            sendTransactionData = SendTransactionData.Zcash.Regular("t1Stub", BigDecimal("5"), ""),
            priceImpact = null,
            fields = emptyList(),
            estimatedTime = 60L,
            slippage = BigDecimal.ONE,
            providerSwapId = null,
            fromAsset = "ZEC.ZEC",
            toAsset = "BTC.BTC",
            depositAddress = null,
            depositMemo = null,
            approvalSpender = null,
            providerContext = USwapProvider.PreviewContext(
                previewToken = token,
                route = sampleRoute("THORCHAIN_MEMOLESS", "0.00315").copy(
                    sellAsset = "ZEC.ZEC",
                    buyAsset = "BTC.BTC",
                    minBuyAmount = BigDecimal("0.00310"),
                    previewToken = token,
                    stubDepositAddress = "t1Stub",
                    execution = null,
                ),
                tokenIn = zec,
                amountIn = BigDecimal("5"),
                sessionId = "sess-reject",
            ),
        )

        fun transferExecution(
            amount: String?,
            attachment: UnstoppableAPI.Response.Attachment? = null,
            chain: String? = "ZEC",
            depositAddress: String? = realVault,
            method: String = "transfer",
        ) = UnstoppableAPI.Response.Execution(
            method = method,
            chain = chain,
            transactions = null,
            approval = null,
            depositAddress = depositAddress,
            amount = amount,
            asset = "ZEC.ZEC",
            attachment = attachment,
            unsignedTx = null,
            protocol = null,
            inboundAddress = null,
            memo = null,
            delivery = null,
        )

        suspend fun commitWith(commitResponse: UnstoppableAPI.Response.Commit, token: String): SwapCommitFailedException {
            val provider = USwapProvider(
                UProvider.ThorChainMemoless,
                supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainMemolessSource,
                api = object : FakeApi() {
                    override suspend fun commit(
                        request: UnstoppableAPI.Request.Commit,
                        sessionId: String?,
                    ): UnstoppableAPI.Response.Commit = commitResponse
                },
            )
            val thrown = runCatching { provider.commit(makeFinalQuote(token)) }.exceptionOrNull()
            assertTrue("Expected SwapCommitFailedException for $token but got $thrown", thrown is SwapCommitFailedException)
            return thrown as SwapCommitFailedException
        }

        // 1. Missing execution.amount (even if commit.sellAmount is present!)
        val missingAmount = commitWith(
            UnstoppableAPI.Response.Commit(
                status = "ok",
                uuid = "u1",
                sellAmount = BigDecimal("4.99912345"),
                execution = transferExecution(amount = null),
            ),
            "tok-missing-amount",
        )
        assertEquals(SwapCommitFailure.Failed, missingAmount.failure)

        // 2. Blank execution.amount
        val blankAmount = commitWith(
            UnstoppableAPI.Response.Commit(
                status = "ok",
                uuid = "u2",
                execution = transferExecution(amount = "   "),
            ),
            "tok-blank-amount",
        )
        assertEquals(SwapCommitFailure.Failed, blankAmount.failure)

        // 3. Non-positive execution.amount
        for (bad in listOf("0", "0.00000000", "-0.001")) {
            val err = commitWith(
                UnstoppableAPI.Response.Commit(
                    status = "ok",
                    uuid = "u-nonpos-$bad",
                    execution = transferExecution(amount = bad),
                ),
                "tok-nonpos-$bad",
            )
            assertEquals(SwapCommitFailure.Failed, err.failure)
        }

        // 4. Amount increased above previewed context.amountIn
        val raised = commitWith(
            UnstoppableAPI.Response.Commit(
                status = "ok",
                uuid = "u4",
                execution = transferExecution(amount = "5.00000001"),
            ),
            "tok-raised",
        )
        assertEquals(SwapCommitFailure.RateChanged, raised.failure)

        // 5. Genuine sub-zatoshi precision (> 8 effective decimal places that would silently truncate)
        for (subZatoshi in listOf("4.999123456", "5.000000001", "0.000000001")) {
            val err = commitWith(
                UnstoppableAPI.Response.Commit(
                    status = "ok",
                    uuid = "u-sub-$subZatoshi",
                    execution = transferExecution(amount = subZatoshi),
                ),
                "tok-sub-$subZatoshi",
            )
            assertEquals(SwapCommitFailure.Failed, err.failure)
        }

        // 6. Any non-null attachment (text, empty text, destination_tag)
        for (att in listOf(
            UnstoppableAPI.Response.Attachment("text", "memo-123"),
            UnstoppableAPI.Response.Attachment("text", ""),
            UnstoppableAPI.Response.Attachment("destination_tag", "12345"),
        )) {
            val err = commitWith(
                UnstoppableAPI.Response.Commit(
                    status = "ok",
                    uuid = "u-att-${att.type}-${att.value}",
                    execution = transferExecution(amount = "4.99912345", attachment = att),
                ),
                "tok-att-${att.type}-${att.value}",
            )
            assertEquals(SwapCommitFailure.Failed, err.failure)
        }

        // 7. Missing execution altogether
        val noExec = commitWith(
            UnstoppableAPI.Response.Commit(status = "ok", uuid = "u7", execution = null),
            "tok-no-exec",
        )
        assertEquals(SwapCommitFailure.Failed, noExec.failure)

        // 8. Missing, blank, or mismatched execution.chain and blank deposit address
        for (badChain in listOf(null, "", "   ", "BTC")) {
            val err = commitWith(
                UnstoppableAPI.Response.Commit(
                    status = "ok",
                    uuid = "u8-${badChain ?: "null"}",
                    execution = transferExecution(amount = "4.99912345", chain = badChain),
                ),
                "tok-bad-chain-${badChain ?: "null"}",
            )
            assertEquals(SwapCommitFailure.Failed, err.failure)
        }

        val blankAddr = commitWith(
            UnstoppableAPI.Response.Commit(
                status = "ok",
                uuid = "u9",
                execution = transferExecution(amount = "4.99912345", depositAddress = "   "),
            ),
            "tok-blank-addr",
        )
        assertEquals(SwapCommitFailure.Failed, blankAddr.failure)
    }

    private class FakeDirectProvider(
        override val id: String,
        private val onFetchQuote: suspend () -> SwapQuote,
    ) : IMultiSwapProvider {
        override val title: String = id
        override val type: SwapProviderType = SwapProviderType.DEX
        override val requireTerms: Boolean = false
        override fun isSingleTransactionSwap(tokenInBlockchainTypeUid: String, tokenOutBlockchainTypeUid: String): Boolean = true
        override fun supports(blockchainType: BlockchainType): Boolean = true
        override suspend fun fetchQuote(tokenIn: Token, tokenOut: Token, amountIn: BigDecimal): SwapQuote = onFetchQuote()
        override suspend fun fetchFinalQuote(
            tokenIn: Token,
            tokenOut: Token,
            amountIn: BigDecimal,
            sendTransactionSettings: SendTransactionSettings?,
            swapQuote: SwapQuote,
            recipient: io.horizontalsystems.walletkit.entities.Address?,
            slippage: BigDecimal,
        ): SwapFinalQuote = throw UnsupportedOperationException()
    }

    @Test
    fun `USwapApiClient builds Thwallet User-Agent`() {
        assertEquals("Thwallet/0.53.1 (Android)", USwapApiClient.userAgent("0.53.1"))
        assertEquals("Thwallet (Android)", USwapApiClient.userAgent(null))
        assertNotNull(USwapApiClient.parseRetryAfterMs("5", 1_000L))
        assertEquals(5_000L, USwapApiClient.parseRetryAfterMs("5", 1_000L))
    }

    @Test
    fun `selectBestRoute ranks unsorted exact-input, guaranteedOnly, and exact-output routes`() {
        val low = sampleRoute("ONEINCH", expectedBuyAmount = "2400").copy(minBuyAmount = BigDecimal("2390"))
        val highFloating = sampleRoute("UNISWAP", expectedBuyAmount = "2550").copy(minBuyAmount = null)
        val midGuaranteed = sampleRoute("THORCHAIN", expectedBuyAmount = "2500").copy(minBuyAmount = BigDecimal("2480"))

        // Standard exact-input: unsorted server response -> highest expectedBuyAmount
        assertEquals(
            "UNISWAP",
            USwapProvider.selectBestRoute(listOf(low, highFloating, midGuaranteed))?.providerId,
        )

        // guaranteedOnly: drops floating routes (minBuyAmount == null), picks highest minBuyAmount
        assertEquals(
            "THORCHAIN",
            USwapProvider.selectBestRoute(listOf(low, highFloating, midGuaranteed), guaranteedOnly = true)?.providerId,
        )

        // exactOutput: picks lowest positive expectedSellAmount
        val pricey = sampleRoute("UNISWAP", expectedBuyAmount = "100").copy(
            sellAmount = BigDecimal("1.05"),
            expectedSellAmount = BigDecimal("1.04"),
        )
        val cheaper = sampleRoute("NEAR", expectedBuyAmount = "100").copy(
            sellAmount = BigDecimal("1.06"),
            expectedSellAmount = BigDecimal("1.01"),
        )
        assertEquals(
            "NEAR",
            USwapProvider.selectBestRoute(listOf(pricey, cheaper), exactOutput = true)?.providerId,
        )
    }

    @Test
    fun `USwapTokensAllRepository caches per scope and chain with ETag 304 and matches strictly by address`() = runBlocking {
        val calls = mutableListOf<Triple<String?, String?, String?>>()
        var currentTimeMs = 1_000L

        val ethTokens = listOf(
            UnstoppableAPI.Response.UnifiedToken(
                identifier = "ETH.USDC-0XA0B86991C6218B36C1D19D4A2E9EB0CE3606EB48",
                address = "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
                chain = "ETH",
                chainId = "1",
                decimals = 6,
                name = "USDC",
                ticker = "USDC",
                providers = listOf("THORCHAIN", "ONEINCH", "LIFI"),
                source = "catalog",
            ),
            UnstoppableAPI.Response.UnifiedToken(
                identifier = "ETH.0XB788144DF611029C60B859DF47E79B7726C4DEBA",
                address = "0xb788144df611029c60b859df47e79b7726c4deba",
                chain = "ETH",
                chainId = "1",
                decimals = 18,
                name = "Vultisig",
                ticker = "VULT",
                providers = listOf("ONEINCH", "UNISWAP", "LIFI"),
                source = "coingecko",
            ),
        )
        val solTokens = listOf(
            UnstoppableAPI.Response.UnifiedToken(
                identifier = "SOL.EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
                address = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
                chain = "SOL",
                chainId = "solana",
                decimals = 6,
                name = "USD Coin",
                ticker = "USDC",
                providers = listOf("JUPITER", "LIFI"),
                source = "lifi",
            ),
        )

        val fakeApi = object : FakeApi() {
            override suspend fun tokensAll(
                scope: String?,
                chain: String?,
                ifNoneMatch: String?,
            ): retrofit2.Response<List<UnstoppableAPI.Response.UnifiedToken>> {
                calls.add(Triple(scope, chain, ifNoneMatch))
                if (chain.equals("ETH", ignoreCase = true) && scope == "all") {
                    if (ifNoneMatch == "\"etag-eth-all\"") {
                        return notModifiedResponse("\"etag-eth-all\"")
                    }
                    return okResponse(ethTokens, "\"etag-eth-all\"")
                }
                if (chain.equals("SOL", ignoreCase = true) && scope == "all") {
                    return okResponse(solTokens, "\"etag-sol-all\"")
                }
                return okResponse(emptyList(), "\"etag-default\"")
            }
        }

        val repo = USwapTokensAllRepository(api = fakeApi, nowMs = { currentTimeMs })

        // 1. First fetch returns 200 and stores ETag + tokens
        val loadedEth = repo.loadTokens(scope = USwapTokenScope.All, chain = "eth")
        assertEquals(2, loadedEth.size)
        assertEquals("\"etag-eth-all\"", repo.cachedEtag(USwapTokenScope.All, "ETH"))
        assertEquals(USwapUnifiedTokenSource.Coingecko, USwapUnifiedTokenSource.fromRaw(loadedEth[1].source))

        // 2. Subsequent call within TTL uses cache without network call
        val cachedHit = repo.loadTokens(scope = USwapTokenScope.All, chain = "ETH")
        assertEquals(2, cachedHit.size)
        assertEquals(1, calls.size)

        // 3. Expired cache sends If-None-Match and honors 304 Not Modified cleanly
        currentTimeMs += USwapTokensAllRepository.DEFAULT_CACHE_TTL_MS + 1_000L
        val refreshed = repo.loadTokens(scope = USwapTokenScope.All, chain = "ETH")
        assertEquals(2, refreshed.size)
        assertEquals(Triple("all", "ETH", "\"etag-eth-all\""), calls[1])

        // 4. Separate (scope, chain) key maintains independent ETag & payload
        val loadedSol = repo.loadTokens(scope = USwapTokenScope.All, chain = "SOL")
        assertEquals(1, loadedSol.size)
        assertEquals("\"etag-sol-all\"", repo.cachedEtag(USwapTokenScope.All, "SOL"))
        assertEquals(USwapUnifiedTokenSource.Lifi, USwapUnifiedTokenSource.fromRaw(loadedSol[0].source))

        // 5. Rejects comma-separated multi-chain parameter up front
        assertThrows(IllegalArgumentException::class.java) {
            USwapTokensAllRepository.normalizeChainFilter("ETH,BSC")
        }

        // 6. Matches strictly by address: case-insensitive EVM, case-sensitive Solana Base58
        val matchedEvm = USwapTokensAllRepository.findByAddress(
            loadedEth,
            BlockchainType.Ethereum,
            "0xB788144DF611029C60B859DF47E79B7726C4DEBA",
        )
        assertEquals("ETH.0XB788144DF611029C60B859DF47E79B7726C4DEBA", matchedEvm?.identifier)

        val matchedSolExact = USwapTokensAllRepository.findByAddress(
            loadedSol,
            BlockchainType.Solana,
            "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v",
        )
        assertNotNull(matchedSolExact)
        val wrongCaseSol = USwapTokensAllRepository.findByAddress(
            loadedSol,
            BlockchainType.Solana,
            "epjfwdd5aufqssqem2qn1xzybapc8g4weggkzwytdt1v",
        )
        assertNull(wrongCaseSol)

        // 7. THORChain native match selects THOR.RUNE (not address-less THOR.TCY)
        val thorTokens = listOf(
            UnstoppableAPI.Response.UnifiedToken(
                identifier = "THOR.TCY",
                address = null,
                chain = "THOR",
                chainId = "thorchain-1",
                ticker = "TCY",
                providers = listOf("THORCHAIN"),
                source = "catalog",
            ),
            UnstoppableAPI.Response.UnifiedToken(
                identifier = "THOR.RUNE",
                address = null,
                chain = "THOR",
                chainId = "thorchain-1",
                ticker = "RUNE",
                providers = listOf("THORCHAIN"),
                source = "catalog",
            ),
        )
        assertEquals("THOR.RUNE", USwapTokensAllRepository.findNative(thorTokens, BlockchainType.Thorchain)?.identifier)
    }

    private fun <T> okResponse(body: T, etag: String): retrofit2.Response<T> {
        val raw = okhttp3.Response.Builder()
            .code(200)
            .message("OK")
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("https://api.thorchain.org/v3/tokens/all").build())
            .headers(Headers.headersOf("ETag", etag))
            .build()
        return retrofit2.Response.success(body, raw)
    }

    private fun <T> notModifiedResponse(etag: String): retrofit2.Response<T> {
        val raw = okhttp3.Response.Builder()
            .code(304)
            .message("Not Modified")
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("https://api.thorchain.org/v3/tokens/all").build())
            .headers(Headers.headersOf("ETag", etag))
            .build()
        return retrofit2.Response.error("".toResponseBody("application/json".toMediaType()), raw)
    }

    private open class FakeApi : UnstoppableAPI {
        override suspend fun providers(): List<UnstoppableAPI.Response.Provider> = emptyList()
        override suspend fun tokens(provider: String): UnstoppableAPI.Response.Tokens = UnstoppableAPI.Response.Tokens(emptyList())
        override suspend fun tokensAll(
            scope: String?,
            chain: String?,
            ifNoneMatch: String?,
        ): retrofit2.Response<List<UnstoppableAPI.Response.UnifiedToken>> = retrofit2.Response.success(emptyList())
        override suspend fun rate(request: UnstoppableAPI.Request.Rate, sessionId: String?): UnstoppableAPI.Response.Rate =
            UnstoppableAPI.Response.Rate(emptyList())
        override suspend fun preview(request: UnstoppableAPI.Request.Preview, sessionId: String?): UnstoppableAPI.Response.Route =
            throw UnsupportedOperationException()
        override suspend fun commit(request: UnstoppableAPI.Request.Commit, sessionId: String?): UnstoppableAPI.Response.Commit =
            throw UnsupportedOperationException()
        override suspend fun signed(request: UnstoppableAPI.Request.Signed, sessionId: String?): UnstoppableAPI.Response.Signed =
            UnstoppableAPI.Response.Signed(request.uuid, "ok", request.inboundTxHash)
        override suspend fun track(request: UnstoppableAPI.Request.Track, sessionId: String?): UnstoppableAPI.Response.Track =
            throw UnsupportedOperationException()
    }

    private fun sampleRoute(provider: String, expectedBuyAmount: String) = UnstoppableAPI.Response.Route(
        sellAsset = "ETH.ETH",
        buyAsset = "ETH.USDC-0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
        expectedBuyAmount = BigDecimal(expectedBuyAmount),
        minBuyAmount = BigDecimal(expectedBuyAmount),
        estimatedTime = UnstoppableAPI.Response.Route.EstimatedTime(total = 60),
        approvalSpender = null,
        execution = null,
        uuid = null,
        providers = listOf(provider),
    )

    private fun sampleTrack(
        status: String,
        legs: List<UnstoppableAPI.Response.Track.Leg> = emptyList(),
    ) = UnstoppableAPI.Response.Track(
        status = status,
        type = "swap",
        hash = "0xin",
        chainId = "1",
        fromAsset = "ETH.ETH",
        fromAmount = "1",
        fromAddress = "0xfrom",
        toAsset = "BTC.BTC",
        toAmount = "0.05",
        toAddress = "bc1qdest",
        legs = legs,
    )

    private fun httpException(
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpException {
        val rawResponse = okhttp3.Response.Builder()
            .code(code)
            .message("HTTP $code")
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("https://api.thorchain.org/v3/test").build())
            .headers(Headers.headersOf(*headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
            .build()
        val retrofitResponse = retrofit2.Response.error<Any>(
            body.toResponseBody("application/json".toMediaType()),
            rawResponse,
        )
        return HttpException(retrofitResponse)
    }
}
