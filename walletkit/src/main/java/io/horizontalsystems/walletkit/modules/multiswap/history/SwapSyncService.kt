package io.horizontalsystems.walletkit.modules.multiswap.history

import android.util.Log
import io.horizontalsystems.walletkit.core.Clearable
import io.horizontalsystems.walletkit.core.providers.IAppConfigProvider
import io.horizontalsystems.walletkit.entities.SwapRecord
import io.horizontalsystems.walletkit.modules.multiswap.providers.IMultiSwapProvider
import io.horizontalsystems.walletkit.modules.multiswap.providers.ThorNodeSwapTracker
import io.horizontalsystems.walletkit.modules.multiswap.providers.USwapApiClient
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap

class SwapSyncService(
    private val swapRecordManager: SwapRecordManager,
    appConfigProvider: IAppConfigProvider,
    private val thorNodeSwapTracker: ThorNodeSwapTracker = ThorNodeSwapTracker(),
) : Clearable {

    private val unstoppableAPI: UnstoppableAPI = USwapApiClient.get(appConfigProvider)

    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sessionIdsBySwapId = ConcurrentHashMap<String, String>()

    fun start() {
        coroutineScope.launch {
            while (isActive) {
                syncPending()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Reports a broadcast inbound tx hash to the provider's backend, off the send path: funds have
     * moved, so the screen must not wait on it, and a failure only costs the server its head start
     * on tracking (it discovers the deposit on its own, and `/v3/track` also carries `inboundTxHash`).
     */
    fun reportInboundTxHash(
        provider: IMultiSwapProvider,
        providerSwapId: String,
        txHash: String,
        sessionId: String? = null,
    ) {
        if (!sessionId.isNullOrBlank()) {
            sessionIdsBySwapId[providerSwapId] = sessionId
        }
        coroutineScope.launch {
            try {
                provider.reportInboundTxHash(providerSwapId, txHash, sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to report inbound tx hash for $providerSwapId: ${e.message}", e)
            }
        }
    }

    private suspend fun syncPending() {
        val pending = swapRecordManager.getPending()
        for (record in pending) {
            syncRecord(record)
        }
    }

    private suspend fun syncRecord(record: SwapRecord) {
        // A tracking handle means the app advances this record through its own
        // tracking service — the server tracker must leave it alone.
        if (record.trackingHandle != null) return

        if (record.providerId == AllBridgeTracker.PROVIDER_ID) {
            syncAllBridgeRecord(record)
            return
        }

        val target = SwapTrackRequestBuilder.build(record) ?: return

        when (target) {
            is SwapTrackRequestBuilder.TrackTarget.DirectThorNode -> syncDirectThorNodeRecord(record, target)
            is SwapTrackRequestBuilder.TrackTarget.Recorded -> syncRecordedSwap(record, target.request)
        }
    }

    private suspend fun syncDirectThorNodeRecord(
        record: SwapRecord,
        target: SwapTrackRequestBuilder.TrackTarget.DirectThorNode,
    ) {
        try {
            val result = thorNodeSwapTracker.track(
                inboundTxHash = target.inboundTxHash,
                expectedToAddress = target.expectedToAddress,
                expectedToAsset = target.expectedToAsset,
                tokenInBlockchainTypeUid = target.tokenInBlockchainTypeUid,
                tokenOutBlockchainTypeUid = target.tokenOutBlockchainTypeUid,
            ) ?: return

            val outboundHash = result.outboundTransactionHash
            if (outboundHash != null && outboundHash != record.outboundTransactionHash) {
                swapRecordManager.updateOutboundTransactionHash(record.id, outboundHash)
            }

            val mappedStatus = result.status ?: return
            val currentStatus = runCatching { SwapStatus.valueOf(record.status) }.getOrNull()
            val newAmountOut = result.amountOut?.toBigDecimalOrNull()
            val amountOutChanged = newAmountOut != null &&
                newAmountOut > BigDecimal.ZERO &&
                result.amountOut != record.amountOut

            if (mappedStatus == currentStatus && !amountOutChanged) return

            if (newAmountOut != null && newAmountOut > BigDecimal.ZERO) {
                swapRecordManager.updateStatusAndAmountOut(record.id, mappedStatus, result.amountOut, null)
            } else {
                swapRecordManager.updateStatus(record.id, mappedStatus, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to sync THORNode record ${record.id}: ${e.message}", e)
        }
    }

    private suspend fun syncRecordedSwap(
        record: SwapRecord,
        request: UnstoppableAPI.Request.Track,
    ) {
        try {
            val sessionId = sessionIdsBySwapId[request.uuid]
            val response = USwapApiClient.executeWithRetry(
                operation = "track",
                maxAttempts = 2,
            ) {
                unstoppableAPI.track(request, sessionId)
            }

            if (record.transactionHash == null && !response.hash.isNullOrBlank()) {
                swapRecordManager.updateTransactionHash(record.id, response.hash)
            }

            val mappedStatus = mapStatus(response)
            if (mappedStatus != null && mappedStatus in TERMINAL_STATUSES) {
                sessionIdsBySwapId.remove(request.uuid)
            }
            val outboundHash = extractOutboundHash(response, mappedStatus)
            if (outboundHash != null && outboundHash != record.outboundTransactionHash) {
                swapRecordManager.updateOutboundTransactionHash(record.id, outboundHash)
            }

            if (mappedStatus == null) return
            val currentStatus = runCatching { SwapStatus.valueOf(record.status) }.getOrNull()
            val newPauseReason = (response.meta?.pauseReason ?: response.legs?.firstNotNullOfOrNull { it.meta?.pauseReason })
                ?.takeIf { mappedStatus == SwapStatus.ActionRequired }
            val statusChanged = mappedStatus != currentStatus
            val pauseReasonChanged = newPauseReason != record.pauseReason

            if (!statusChanged && !pauseReasonChanged) return

            val newAmountOut = response.toAmount?.toBigDecimalOrNull()
            if (newAmountOut != null && newAmountOut > BigDecimal.ZERO) {
                swapRecordManager.updateStatusAndAmountOut(record.id, mappedStatus, response.toAmount, newPauseReason)
            } else {
                swapRecordManager.updateStatus(record.id, mappedStatus, newPauseReason)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to sync record ${record.id}: ${e.message}", e)
        }
    }

    private suspend fun syncAllBridgeRecord(record: SwapRecord) {
        try {
            val txId = record.transactionHash ?: return
            val chain = AllBridgeTracker.chainSymbol(record.tokenInBlockchainTypeUid) ?: return
            val response = AllBridgeTracker.fetchTransferStatus(chain, txId)

            val outboundTxId = response.receive?.txId
            if (outboundTxId != null && outboundTxId != record.outboundTransactionHash) {
                swapRecordManager.updateOutboundTransactionHash(record.id, outboundTxId)
            }

            val newStatus = mapAllBridgeStatus(response)
                .takeIf { it != SwapStatus.valueOf(record.status) }
                ?: return
            val newAmountOut = response.receive?.amountFormatted?.takeIf { it > BigDecimal.ZERO }
            if (newAmountOut != null) {
                swapRecordManager.updateStatusAndAmountOut(record.id, newStatus, newAmountOut.toPlainString(), null)
            } else {
                swapRecordManager.updateStatus(record.id, newStatus, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to sync AllBridge record ${record.id}: ${e.message}")
        }
    }

    private fun mapAllBridgeStatus(response: AllBridgeTracker.TransferStatus): SwapStatus {
        if (response.isSuspended) return SwapStatus.Failed
        val receive = response.receive
        if (receive == null) {
            val send = response.send
            return if (send.confirmations >= send.confirmationsNeeded) SwapStatus.Swapping else SwapStatus.Depositing
        }
        return if (receive.blockTime != null) SwapStatus.Completed else SwapStatus.Sending
    }

    override fun clear() {
        coroutineScope.cancel()
    }

    companion object {
        private const val TAG = "SwapSyncService"
        private const val POLL_INTERVAL_MS = 60_000L
        private val TERMINAL_STATUSES = setOf(
            SwapStatus.Completed,
            SwapStatus.Refunded,
            SwapStatus.Failed,
            SwapStatus.Expired,
        )

        internal fun mapStatus(response: UnstoppableAPI.Response.Track): SwapStatus? = when (response.status) {
            // `committing`: commit in progress; `not_started`/`signed`: deposit not yet observed.
            "committing", "not_started", "signed" -> SwapStatus.Depositing
            "pending", "swapping" -> {
                val activeLeg = response.legs?.firstOrNull { it.status != "completed" }
                when (activeLeg?.type) {
                    "swap" -> SwapStatus.Swapping

                    "native_send" -> {
                        if (isOutboundLeg(activeLeg, response)) SwapStatus.Sending else SwapStatus.Depositing
                    }

                    else -> SwapStatus.Swapping
                }
            }

            "completed" -> SwapStatus.Completed
            "refunded" -> SwapStatus.Refunded
            "failed" -> SwapStatus.Failed
            "expired" -> SwapStatus.Expired
            "action_required" -> SwapStatus.ActionRequired
            else -> null // "unknown" — leave status unchanged
        }

        internal fun extractOutboundHash(
            response: UnstoppableAPI.Response.Track,
            mappedStatus: SwapStatus?,
        ): String? {
            val legs = response.legs.orEmpty()
            if (mappedStatus == SwapStatus.Refunded) {
                return legs.firstOrNull { leg ->
                    leg.meta?.refund == true && !leg.hash.isNullOrBlank()
                }?.hash
            }
            return legs.firstOrNull { leg ->
                leg.type == "native_send" &&
                    leg.meta?.refund != true &&
                    isOutboundLeg(leg, response) &&
                    !leg.hash.isNullOrBlank()
            }?.hash
        }

        private fun isOutboundLeg(
            leg: UnstoppableAPI.Response.Track.Leg,
            response: UnstoppableAPI.Response.Track,
        ): Boolean =
            (!response.toAsset.isNullOrBlank() && leg.toAsset == response.toAsset) ||
                (!response.toAddress.isNullOrBlank() && leg.toAddress == response.toAddress)
    }
}
