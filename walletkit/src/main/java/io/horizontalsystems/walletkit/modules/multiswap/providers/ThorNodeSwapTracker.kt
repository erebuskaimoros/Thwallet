package io.horizontalsystems.walletkit.modules.multiswap.providers

import android.util.Log
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.core.isEvm
import io.horizontalsystems.walletkit.core.managers.APIClient
import io.horizontalsystems.walletkit.modules.multiswap.history.SwapStatus
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import retrofit2.http.GET
import retrofit2.http.Path
import java.math.BigDecimal

/**
 * Direct THORNode swap tracker (`GET {thorNodeBaseUrl}/tx/status/{hash}`) for native direct
 * THORChain swaps (`providerId == "thorchain"` with no aggregator commit `uuid`).
 *
 * Cross-platform parity contract with iOS (`ThorNodeSwapTracker`):
 * - Trims whitespace, strips leading `0x`/`0X`, uppercases 64-char hex (and Cosmos `<hex>-<idx>`)
 *   while preserving base58 (Solana) case verbatim.
 * - Unobserved valid hashes return HTTP 200 with `inbound_observed.completed == false` -> `Depositing`.
 * - Every `Coin.amount` is ALWAYS in `1e8` THORChain base units; `coin.decimals` is ignored.
 * - `BLANK_TX_ID` (64 zeroes for native RUNE/Secured payouts) is never persisted as an outbound hash.
 * - Refund outbounds (`memo` starting with `REFUND`) are separated from user payouts and never
 *   counted into `amountOut`.
 * - Transient HTTP 5xx/429/network errors and HTTP 400 malformed hashes leave status unchanged.
 */
class ThorNodeSwapTracker(
    private val api: ThorNodeTxStatusApi = APIClient
        .retrofit(DEFAULT_BASE_URL, 60)
        .create(ThorNodeTxStatusApi::class.java),
) {
    data class TrackResult(
        val status: SwapStatus?,
        val outboundTransactionHash: String?,
        val amountOut: String?,
        val toAsset: String?,
    )

    suspend fun track(
        inboundTxHash: String,
        expectedToAddress: String?,
        expectedToAsset: String?,
        tokenInBlockchainTypeUid: String? = null,
        tokenOutBlockchainTypeUid: String? = null,
    ): TrackResult? {
        val normalizedHash = normalizeTxHash(inboundTxHash)
        if (normalizedHash.isBlank()) return null

        val response = try {
            api.txStatus(normalizedHash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            // 400 (malformed hash), 429, 5xx are all non-fatal: leave persisted status unchanged.
            runCatching { Log.w(TAG, "THORNode tx/status HTTP ${e.code()} for $normalizedHash: ${e.message()}") }
            return null
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "THORNode tx/status failed for $normalizedHash: ${e.message}", e) }
            return null
        }

        return evaluate(
            response = response,
            expectedToAddress = expectedToAddress,
            expectedToAsset = expectedToAsset,
            tokenInBlockchainTypeUid = tokenInBlockchainTypeUid,
            tokenOutBlockchainTypeUid = tokenOutBlockchainTypeUid,
        )
    }

    companion object {
        private const val TAG = "ThorNodeSwapTracker"
        const val DEFAULT_BASE_URL = "https://gateway.liquify.com/chain/thorchain_api/thorchain/"
        const val BLANK_TX_ID = "0000000000000000000000000000000000000000000000000000000000000000"
        private const val THOR_AMOUNT_DECIMALS = 8

        private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val COSMOS_INDEXED_HEX_REGEX = Regex("^[0-9a-fA-F]{64}-\\d+$")

        /**
         * Normalizes an inbound tx hash for `GET /thorchain/tx/status/{hash}`:
         * 1. Trim whitespace.
         * 2. Strip leading `0x` / `0X` prefix (Bifrost strips `0x` before indexing EVM txs).
         * 3. Uppercase 64-char hex / Cosmos `<64hex>-<idx>`; preserve base58 (Solana) case verbatim.
         */
        fun normalizeTxHash(hash: String): String {
            val trimmed = hash.trim()
            val stripped = if (trimmed.startsWith("0x", ignoreCase = true)) {
                trimmed.substring(2)
            } else {
                trimmed
            }
            return if (HEX_64_REGEX.matches(stripped) || COSMOS_INDEXED_HEX_REGEX.matches(stripped)) {
                stripped.uppercase()
            } else {
                stripped
            }
        }

        internal fun normalizeAddress(addr: String): String {
            val trimmed = addr.trim()
            val bare = if (trimmed.startsWith("bitcoincash:", ignoreCase = true)) {
                trimmed.substring("bitcoincash:".length)
            } else {
                trimmed
            }
            return bare.lowercase()
        }

        internal fun isRefundOutTx(tx: ThorNodeTxStatusApi.Response.Tx): Boolean =
            tx.memo?.trim()?.uppercase()?.startsWith("REFUND") == true

        internal fun isUserPayoutOutTx(
            tx: ThorNodeTxStatusApi.Response.Tx,
            expectedToAddress: String?,
            expectedToAsset: String?,
        ): Boolean {
            if (isRefundOutTx(tx)) return false

            if (!expectedToAddress.isNullOrBlank()) {
                val actualTo = tx.to_address ?: return false
                if (normalizeAddress(actualTo) != normalizeAddress(expectedToAddress)) return false
            }

            if (!expectedToAsset.isNullOrBlank()) {
                val coins = tx.coins.orEmpty()
                if (coins.none { it.asset?.equals(expectedToAsset, ignoreCase = true) == true }) {
                    return false
                }
            }

            return true
        }

        /**
         * Pure deterministic state machine mapping THORNode `TxStatusResponse` to Thwallet's
         * `SwapStatus`, outbound tx hash, `amountOut`, and `toAsset`.
         */
        fun evaluate(
            response: ThorNodeTxStatusApi.Response.TxStatusResponse,
            expectedToAddress: String?,
            expectedToAsset: String?,
            tokenInBlockchainTypeUid: String? = null,
            tokenOutBlockchainTypeUid: String? = null,
        ): TrackResult {
            val stages = response.stages ?: return TrackResult(null, null, null, null)
            val outTxs = response.out_txs.orEmpty()
            val plannedOutTxs = response.planned_out_txs.orEmpty()

            // Step A: Partition outbounds
            val userOutTxs = outTxs.filter { isUserPayoutOutTx(it, expectedToAddress, expectedToAsset) }
            val refundOutTxs = outTxs.filter { isRefundOutTx(it) }
            val hasPlannedRefund = plannedOutTxs.any { it.refund }
            val hasPlannedUserPayout = plannedOutTxs.any { planned ->
                !planned.refund && (
                    expectedToAddress.isNullOrBlank() ||
                        (planned.to_address != null && normalizeAddress(planned.to_address) == normalizeAddress(expectedToAddress))
                    )
            }

            // Step B: Evaluate stages strictly top-to-bottom
            val status: SwapStatus? = when {
                // 1. Inbound not observed or not finalised
                stages.inbound_observed?.completed != true ||
                    stages.inbound_finalised?.completed != true ||
                    stages.inbound_confirmation_counted?.completed == false ->
                    SwapStatus.Depositing

                // 2. Swap queued / streaming
                stages.swap_status?.pending == true ||
                    stages.swap_finalised?.completed == false ->
                    SwapStatus.Swapping

                // 3. External outbound in flight
                stages.outbound_signed != null && !stages.outbound_signed.completed ->
                    SwapStatus.Sending

                // 4. Outbound settled (outbound_signed == null || outbound_signed.completed == true)
                // 4a. User payout executed (normal L1, native RUNE/Secured, or streaming partial refund)
                userOutTxs.isNotEmpty() ->
                    SwapStatus.Completed

                // 4b. Full refund
                !hasPlannedUserPayout && (refundOutTxs.isNotEmpty() || hasPlannedRefund) ->
                    SwapStatus.Refunded

                // 4c. Planned outbound exists but out_txs not populated yet
                plannedOutTxs.isNotEmpty() && outTxs.isEmpty() ->
                    SwapStatus.Sending

                // 4d. Finalised with zero planned or executed outbounds
                plannedOutTxs.isEmpty() && outTxs.isEmpty() ->
                    SwapStatus.Failed

                // 4e. Fallback (out_txs non-empty with mismatched address edge case)
                stages.outbound_signed?.completed == true && outTxs.any { !isRefundOutTx(it) } ->
                    SwapStatus.Completed

                else -> null
            }

            // Step C: Outbound txHash, amountOut, toAsset
            val rawOutboundHash: String? = when (status) {
                SwapStatus.Completed, SwapStatus.Sending -> firstRealTxId(userOutTxs)
                SwapStatus.Refunded -> firstRealTxId(refundOutTxs)
                else -> null
            }
            val outboundChainUid = if (status == SwapStatus.Refunded) {
                tokenInBlockchainTypeUid
            } else {
                tokenOutBlockchainTypeUid
            }
            val formattedOutboundHash = rawOutboundHash?.let { formatOutboundTxHash(it, outboundChainUid) }

            val amountOut: String? = if (status == SwapStatus.Completed) {
                computeAmountOut(userOutTxs, expectedToAsset)
            } else {
                null
            }

            val toAsset: String? = firstMatchingAsset(userOutTxs, expectedToAsset)
                ?: if (status == SwapStatus.Sending) {
                    plannedOutTxs.firstOrNull { !it.refund }?.coin?.asset
                } else {
                    null
                }

            return TrackResult(
                status = status,
                outboundTransactionHash = formattedOutboundHash,
                amountOut = amountOut,
                toAsset = toAsset,
            )
        }

        private fun firstRealTxId(txs: List<ThorNodeTxStatusApi.Response.Tx>): String? =
            txs.asSequence()
                .mapNotNull { it.id?.trim() }
                .firstOrNull { it.isNotBlank() && !it.equals(BLANK_TX_ID, ignoreCase = true) }

        private fun formatOutboundTxHash(txId: String, blockchainTypeUid: String?): String {
            val isEvmChain = blockchainTypeUid?.let { BlockchainType.fromUid(it).isEvm } == true
            return if (isEvmChain && HEX_64_REGEX.matches(txId)) {
                "0x$txId"
            } else {
                txId
            }
        }

        private fun computeAmountOut(
            userOutTxs: List<ThorNodeTxStatusApi.Response.Tx>,
            expectedToAsset: String?,
        ): String? {
            var totalBaseUnits = BigDecimal.ZERO
            for (tx in userOutTxs) {
                val coins = tx.coins.orEmpty()
                val matchingCoins = if (!expectedToAsset.isNullOrBlank()) {
                    coins.filter { it.asset?.equals(expectedToAsset, ignoreCase = true) == true }
                } else {
                    coins
                }
                for (coin in matchingCoins) {
                    val amount = coin.amount?.trim()?.toBigDecimalOrNull() ?: continue
                    if (amount > BigDecimal.ZERO) {
                        totalBaseUnits = totalBaseUnits.add(amount)
                    }
                }
            }
            if (totalBaseUnits <= BigDecimal.ZERO) return null
            // THORNode coin amounts are ALWAYS 1e8 base units; ignore coin.decimals.
            return totalBaseUnits.movePointLeft(THOR_AMOUNT_DECIMALS).stripTrailingZeros().toPlainString()
        }

        private fun firstMatchingAsset(
            userOutTxs: List<ThorNodeTxStatusApi.Response.Tx>,
            expectedToAsset: String?,
        ): String? {
            for (tx in userOutTxs) {
                val coins = tx.coins.orEmpty()
                val match = if (!expectedToAsset.isNullOrBlank()) {
                    coins.firstOrNull { it.asset?.equals(expectedToAsset, ignoreCase = true) == true }
                } else {
                    coins.firstOrNull { !it.asset.isNullOrBlank() }
                }
                if (match?.asset != null) return match.asset
            }
            return null
        }
    }
}

interface ThorNodeTxStatusApi {
    @GET("tx/status/{hash}")
    suspend fun txStatus(@Path("hash") hash: String): Response.TxStatusResponse

    object Response {
        data class TxStatusResponse(
            val tx: Tx? = null,
            val planned_out_txs: List<PlannedOutTx>? = null,
            val out_txs: List<Tx>? = null,
            val stages: Stages? = null,
        )

        data class Tx(
            val id: String? = null,
            val chain: String? = null,
            val from_address: String? = null,
            val to_address: String? = null,
            val coins: List<Coin>? = null,
            val gas: List<Coin>? = null,
            val memo: String? = null,
        )

        data class Coin(
            val asset: String? = null,
            val amount: String? = null,
            val decimals: Int? = null,
        )

        data class PlannedOutTx(
            val chain: String? = null,
            val to_address: String? = null,
            val coin: Coin? = null,
            val refund: Boolean = false,
        )

        data class Stages(
            val inbound_observed: InboundObserved? = null,
            val inbound_confirmation_counted: InboundConfirmationCounted? = null,
            val inbound_finalised: InboundFinalised? = null,
            val swap_status: SwapStatusStage? = null,
            val swap_finalised: SwapFinalised? = null,
            val outbound_delay: OutboundDelay? = null,
            val outbound_signed: OutboundSigned? = null,
        )

        data class InboundObserved(
            val started: Boolean? = null,
            val pre_confirmation_count: Long? = null,
            val final_count: Long? = null,
            val completed: Boolean = false,
        )

        data class InboundConfirmationCounted(
            val counting_start_height: Long? = null,
            val chain: String? = null,
            val external_observed_height: Long? = null,
            val external_confirmation_delay_height: Long? = null,
            val remaining_confirmation_seconds: Long? = null,
            val completed: Boolean = false,
        )

        data class InboundFinalised(
            val completed: Boolean = false,
        )

        data class SwapStatusStage(
            val pending: Boolean = false,
            val streaming: Streaming? = null,
        ) {
            data class Streaming(
                val interval: Long? = null,
                val quantity: Long? = null,
                val count: Long? = null,
            )
        }

        data class SwapFinalised(
            val completed: Boolean = false,
        )

        data class OutboundDelay(
            val remaining_delay_blocks: Long? = null,
            val remaining_delay_seconds: Long? = null,
            val completed: Boolean = false,
        )

        data class OutboundSigned(
            val scheduled_outbound_height: Long? = null,
            val blocks_since_scheduled: Long? = null,
            val completed: Boolean = false,
        )
    }
}
