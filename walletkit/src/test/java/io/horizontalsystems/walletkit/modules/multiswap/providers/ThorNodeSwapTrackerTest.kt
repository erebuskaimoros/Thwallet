package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import io.horizontalsystems.walletkit.entities.SwapRecord
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapStatus
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapTrackRequestBuilder
import io.horizontalsystems.walletkit.modules.multiswap.providers.ThorNodeTxStatusApi.Response
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException

class ThorNodeSwapTrackerTest {

    private val gson = Gson()
    private val sampleHexLower = "0241741cf0123456789abcdef0123456789abcdef0123456789abcdef0126101"
    private val sampleHexUpper = sampleHexLower.uppercase()

    // --- Hash normalization ---

    @Test
    fun `normalizeTxHash trims, strips 0x and 0X, and uppercases 64-char hex and cosmos indexed hashes`() {
        assertEquals(sampleHexUpper, ThorNodeSwapTracker.normalizeTxHash("  0x$sampleHexLower  "))
        assertEquals(sampleHexUpper, ThorNodeSwapTracker.normalizeTxHash("0X$sampleHexLower"))
        assertEquals(sampleHexUpper, ThorNodeSwapTracker.normalizeTxHash(sampleHexLower))
        assertEquals("$sampleHexUpper-0", ThorNodeSwapTracker.normalizeTxHash("0x$sampleHexLower-0"))
    }

    @Test
    fun `normalizeTxHash preserves base58 Solana signature case verbatim`() {
        val solSig = "5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d8xY4mQ3sJ6wR7bT9pL2vK1nM5hF8cZ3qW4rX9aB2cD1"
        assertEquals(solSig, ThorNodeSwapTracker.normalizeTxHash("  $solSig "))
    }

    // --- State machine ---

    @Test
    fun `unobserved HTTP 200 response maps to Depositing`() {
        val response = gson.fromJson(
            """{"stages":{"inbound_observed":{"started":false,"final_count":0,"completed":false}}}""",
            Response.TxStatusResponse::class.java,
        )

        val result = ThorNodeSwapTracker.evaluate(response, "bc1qdest", "BTC.BTC")

        assertEquals(SwapStatus.Depositing, result.status)
        assertNull(result.outboundTransactionHash)
        assertNull(result.amountOut)
    }

    @Test
    fun `observed but unfinalised or confirmation-counting inbound maps to Depositing`() {
        val counting = Response.TxStatusResponse(
            stages = Response.Stages(
                inbound_observed = Response.InboundObserved(completed = true, final_count = 80),
                inbound_confirmation_counted = Response.InboundConfirmationCounted(completed = false),
                inbound_finalised = Response.InboundFinalised(completed = false),
            )
        )
        assertEquals(SwapStatus.Depositing, ThorNodeSwapTracker.evaluate(counting, "bc1qdest", "BTC.BTC").status)

        val unfinalised = Response.TxStatusResponse(
            stages = Response.Stages(
                inbound_observed = Response.InboundObserved(completed = true, final_count = 80),
                inbound_finalised = Response.InboundFinalised(completed = false),
            )
        )
        assertEquals(SwapStatus.Depositing, ThorNodeSwapTracker.evaluate(unfinalised, "bc1qdest", "BTC.BTC").status)
    }

    @Test
    fun `queued or streaming swap maps to Swapping`() {
        val streaming = Response.TxStatusResponse(
            stages = Response.Stages(
                inbound_observed = Response.InboundObserved(completed = true, final_count = 80),
                inbound_finalised = Response.InboundFinalised(completed = true),
                swap_status = Response.SwapStatusStage(
                    pending = true,
                    streaming = Response.SwapStatusStage.Streaming(interval = 1, quantity = 10, count = 4),
                ),
                swap_finalised = Response.SwapFinalised(completed = false),
            )
        )
        assertEquals(SwapStatus.Swapping, ThorNodeSwapTracker.evaluate(streaming, "bc1qdest", "BTC.BTC").status)
    }

    @Test
    fun `external outbound in flight stays Sending even for planned refund`() {
        val outboundInFlight = Response.TxStatusResponse(
            planned_out_txs = listOf(
                Response.PlannedOutTx(
                    chain = "ETH",
                    to_address = "0xsender",
                    coin = Response.Coin(asset = "ETH.ETH", amount = "50000000"),
                    refund = true,
                )
            ),
            stages = Response.Stages(
                inbound_observed = Response.InboundObserved(completed = true, final_count = 80),
                inbound_finalised = Response.InboundFinalised(completed = true),
                swap_status = Response.SwapStatusStage(pending = false),
                swap_finalised = Response.SwapFinalised(completed = true),
                outbound_signed = Response.OutboundSigned(completed = false),
            ),
        )

        val result = ThorNodeSwapTracker.evaluate(outboundInFlight, "bc1qdest", "BTC.BTC")
        assertEquals(SwapStatus.Sending, result.status)
        assertNull(result.amountOut)
    }

    @Test
    fun `completed L1 swap divides by 1e8 ignoring coin decimals and prepends 0x for EVM outbound hash`() {
        val ethOutHash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789".uppercase()
        val response = Response.TxStatusResponse(
            out_txs = listOf(
                Response.Tx(
                    id = ethOutHash,
                    chain = "ETH",
                    to_address = "0xAbCdEf0000000000000000000000000000001234",
                    // decimals=18 is external metadata only; amount is STILL 1e8 base units (1.25 ETH).
                    coins = listOf(Response.Coin(asset = "ETH.ETH", amount = "125000000", decimals = 18)),
                    memo = "OUT:$sampleHexUpper",
                )
            ),
            stages = settledStages(outboundSigned = true),
        )

        val result = ThorNodeSwapTracker.evaluate(
            response = response,
            expectedToAddress = "0xabcdef0000000000000000000000000000001234",
            expectedToAsset = "ETH.ETH",
            tokenOutBlockchainTypeUid = "ethereum",
        )

        assertEquals(SwapStatus.Completed, result.status)
        assertEquals("0x$ethOutHash", result.outboundTransactionHash)
        assertEquals("1.25", result.amountOut)
        assertEquals("ETH.ETH", result.toAsset)
    }

    @Test
    fun `native RUNE or secured payout with absent outbound_signed and BLANK_TX_ID completes without persisting BLANK_TX_ID`() {
        val response = Response.TxStatusResponse(
            out_txs = listOf(
                Response.Tx(
                    id = ThorNodeSwapTracker.BLANK_TX_ID,
                    chain = "THOR",
                    to_address = "thor1userdest",
                    coins = listOf(Response.Coin(asset = "THOR.RUNE", amount = "450000000", decimals = 8)),
                    memo = "OUT:$sampleHexUpper",
                )
            ),
            stages = settledStages(outboundSigned = null),
        )

        val result = ThorNodeSwapTracker.evaluate(
            response = response,
            expectedToAddress = "thor1userdest",
            expectedToAsset = "THOR.RUNE",
            tokenOutBlockchainTypeUid = "thorchain",
        )

        assertEquals(SwapStatus.Completed, result.status)
        assertNull(result.outboundTransactionHash)
        assertEquals("4.5", result.amountOut)
    }

    @Test
    fun `multi-vault split sums all user payouts and ignores streaming partial refund in amountOut`() {
        val outHash1 = "1111111111111111111111111111111111111111111111111111111111111111"
        val outHash2 = "2222222222222222222222222222222222222222222222222222222222222222"
        val refundHash = "3333333333333333333333333333333333333333333333333333333333333333"

        val response = Response.TxStatusResponse(
            out_txs = listOf(
                Response.Tx(
                    id = refundHash,
                    chain = "ETH",
                    to_address = "0xsender",
                    coins = listOf(Response.Coin(asset = "ETH.ETH", amount = "999999999", decimals = 18)),
                    memo = "REFUND:$sampleHexUpper",
                ),
                Response.Tx(
                    id = outHash1,
                    chain = "BCH",
                    to_address = "qpm2qsznhks23z7629mms6s4cwef74vcwvy22gdx6a",
                    coins = listOf(Response.Coin(asset = "BCH.BCH", amount = "100000000", decimals = 8)),
                    memo = "OUT:$sampleHexUpper",
                ),
                Response.Tx(
                    id = outHash2,
                    chain = "BCH",
                    to_address = "qpm2qsznhks23z7629mms6s4cwef74vcwvy22gdx6a",
                    coins = listOf(Response.Coin(asset = "BCH.BCH", amount = "50000000", decimals = 8)),
                    memo = "OUT:$sampleHexUpper",
                ),
            ),
            stages = settledStages(outboundSigned = true),
        )

        // Expected address has CashAddr prefix while THORNode returns bare CashAddr.
        val result = ThorNodeSwapTracker.evaluate(
            response = response,
            expectedToAddress = "bitcoincash:qpm2qsznhks23z7629mms6s4cwef74vcwvy22gdx6a",
            expectedToAsset = "BCH.BCH",
            tokenOutBlockchainTypeUid = "bitcoin-cash",
        )

        assertEquals(SwapStatus.Completed, result.status)
        assertEquals(outHash1, result.outboundTransactionHash)
        assertEquals("1.5", result.amountOut)
    }

    @Test
    fun `full refund maps to Refunded with refund hash and null amountOut`() {
        val refundHash = "4444444444444444444444444444444444444444444444444444444444444444"
        val response = Response.TxStatusResponse(
            planned_out_txs = listOf(
                Response.PlannedOutTx(
                    chain = "BTC",
                    to_address = "bc1qsender",
                    coin = Response.Coin(asset = "BTC.BTC", amount = "50000000"),
                    refund = true,
                )
            ),
            out_txs = listOf(
                Response.Tx(
                    id = refundHash,
                    chain = "BTC",
                    to_address = "bc1qsender",
                    coins = listOf(Response.Coin(asset = "BTC.BTC", amount = "49900000", decimals = 8)),
                    memo = "REFUND:$sampleHexUpper",
                )
            ),
            stages = settledStages(outboundSigned = true),
        )

        val result = ThorNodeSwapTracker.evaluate(
            response = response,
            expectedToAddress = "0xrecipient",
            expectedToAsset = "ETH.ETH",
            tokenInBlockchainTypeUid = "bitcoin",
            tokenOutBlockchainTypeUid = "ethereum",
        )

        assertEquals(SwapStatus.Refunded, result.status)
        assertEquals(refundHash, result.outboundTransactionHash)
        assertNull(result.amountOut)
    }

    @Test
    fun `finalised swap with zero planned or executed outbounds maps to Failed`() {
        val response = Response.TxStatusResponse(
            planned_out_txs = emptyList(),
            out_txs = emptyList(),
            stages = settledStages(outboundSigned = null),
        )

        assertEquals(SwapStatus.Failed, ThorNodeSwapTracker.evaluate(response, "bc1qdest", "BTC.BTC").status)
    }

    @Test
    fun `defensive Sending when planned_out_txs exist and out_txs empty with null outbound_signed`() {
        val response = Response.TxStatusResponse(
            planned_out_txs = listOf(
                Response.PlannedOutTx(
                    chain = "BTC",
                    to_address = "bc1qdest",
                    coin = Response.Coin(asset = "BTC.BTC", amount = "10000000"),
                    refund = false,
                )
            ),
            out_txs = emptyList(),
            stages = settledStages(outboundSigned = null),
        )

        val result = ThorNodeSwapTracker.evaluate(response, "bc1qdest", "BTC.BTC")
        assertEquals(SwapStatus.Sending, result.status)
        assertEquals("BTC.BTC", result.toAsset)
    }

    @Test
    fun `transient 500, 429, 400 malformed hash, and IOException leave status unchanged`() = runBlocking {
        for (error in listOf(httpError(400), httpError(429), httpError(500), IOException("timeout"))) {
            val tracker = ThorNodeSwapTracker(
                api = object : ThorNodeTxStatusApi {
                    override suspend fun txStatus(hash: String): Response.TxStatusResponse = throw error
                }
            )
            assertNull(tracker.track("0x$sampleHexLower", "bc1qdest", "BTC.BTC"))
        }
    }

    @Test
    fun `SwapTrackRequestBuilder routes uuid records strictly to v3 track, native thorchain to THORNode, and skips retired stateless records`() {
        val recorded = sampleRecord(providerId = "u_NEAR", providerSwapId = "uuid-1", transactionHash = "0xhash")
        val recordedTarget = SwapTrackRequestBuilder.build(recorded)
        assertTrue(recordedTarget is SwapTrackRequestBuilder.TrackTarget.Recorded)
        recordedTarget as SwapTrackRequestBuilder.TrackTarget.Recorded
        assertEquals("uuid-1", recordedTarget.request.uuid)
        assertEquals("0xhash", recordedTarget.request.inboundTxHash)

        val aggregatorThor = sampleRecord(providerId = "u_THORCHAIN", providerSwapId = "uuid-tc-1", transactionHash = "0x$sampleHexLower")
        val aggregatorThorTarget = SwapTrackRequestBuilder.build(aggregatorThor)
        assertTrue(aggregatorThorTarget is SwapTrackRequestBuilder.TrackTarget.Recorded)
        aggregatorThorTarget as SwapTrackRequestBuilder.TrackTarget.Recorded
        assertEquals("uuid-tc-1", aggregatorThorTarget.request.uuid)
        assertEquals("0x$sampleHexLower", aggregatorThorTarget.request.inboundTxHash)

        val nativeThor = sampleRecord(providerId = THORCHAIN_PROVIDER_ID, providerSwapId = null, transactionHash = "0x$sampleHexLower")
        val thorTarget = SwapTrackRequestBuilder.build(nativeThor)
        assertTrue(thorTarget is SwapTrackRequestBuilder.TrackTarget.DirectThorNode)

        val nativeThorNoHash = sampleRecord(providerId = THORCHAIN_PROVIDER_ID, providerSwapId = null, transactionHash = null)
        assertNull(SwapTrackRequestBuilder.build(nativeThorNoHash))

        for (retired in listOf(MAYA_PROVIDER_ID, ONEINCH_PROVIDER_ID, UNISWAP_V3_PROVIDER_ID, PANCAKE_V3_PROVIDER_ID)) {
            assertNull(SwapTrackRequestBuilder.build(sampleRecord(providerId = retired, providerSwapId = null, transactionHash = "0xabc")))
        }
    }

    private fun settledStages(outboundSigned: Boolean?) = Response.Stages(
        inbound_observed = Response.InboundObserved(completed = true, final_count = 80),
        inbound_finalised = Response.InboundFinalised(completed = true),
        swap_status = Response.SwapStatusStage(pending = false),
        swap_finalised = Response.SwapFinalised(completed = true),
        outbound_signed = outboundSigned?.let { Response.OutboundSigned(completed = it) },
    )

    private fun httpError(code: Int): HttpException = HttpException(
        retrofit2.Response.error<Any>(code, """{"code":3,"message":"err"}""".toResponseBody("application/json".toMediaType()))
    )

    private fun sampleRecord(
        providerId: String,
        providerSwapId: String?,
        transactionHash: String?,
    ) = SwapRecord(
        accountId = "acc-1",
        timestamp = 1_700_000_000_000L,
        providerId = providerId,
        providerName = providerId,
        tokenInUid = "ethereum|native",
        tokenInCoinCode = "ETH",
        tokenInCoinUid = "ethereum",
        tokenInBadge = null,
        tokenInBlockchainTypeUid = "ethereum",
        tokenOutUid = "bitcoin|native",
        tokenOutCoinCode = "BTC",
        tokenOutCoinUid = "bitcoin",
        tokenOutBadge = null,
        tokenOutBlockchainTypeUid = "bitcoin",
        amountIn = "1",
        amountOut = "0.05",
        amountOutMin = "0.049",
        recipientAddress = "bc1qdest",
        sourceAddress = "0xfrom",
        transactionHash = transactionHash,
        providerSwapId = providerSwapId,
        fromAsset = "ETH.ETH",
        toAsset = "BTC.BTC",
        depositAddress = "0xvault",
        status = SwapStatus.Depositing.name,
    )
}
