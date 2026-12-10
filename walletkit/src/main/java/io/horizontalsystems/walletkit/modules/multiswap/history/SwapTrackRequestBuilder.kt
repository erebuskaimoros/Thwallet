package io.horizontalsystems.walletkit.modules.multiswap.history

import io.horizontalsystems.walletkit.entities.SwapRecord
import io.horizontalsystems.walletkit.modules.multiswap.providers.THORCHAIN_PROVIDER_ID
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI

object SwapTrackRequestBuilder {

    /**
     * How a persisted [SwapRecord] is tracked:
     * - [Recorded]: aggregator-committed swap carrying a `uuid`, tracked strictly via
     *   `POST /v3/track { uuid, inboundTxHash? }`.
     * - [DirectThorNode]: native direct THORChain swap (`providerId == "thorchain"` with no
     *   commit `uuid`), tracked directly via THORNode `GET /thorchain/tx/status/{hash}`.
     */
    sealed class TrackTarget {
        data class Recorded(val request: UnstoppableAPI.Request.Track) : TrackTarget()

        data class DirectThorNode(
            val inboundTxHash: String,
            val expectedToAddress: String?,
            val expectedToAsset: String?,
            val tokenInBlockchainTypeUid: String,
            val tokenOutBlockchainTypeUid: String,
        ) : TrackTarget()
    }

    /**
     * Resolves the tracking target for [record], or `null` when the record cannot be polled
     * (e.g., native THORChain swap before a tx hash is known, or a retired legacy stateless
     * record such as `mayachain`/`oneinch`/`uniswap_v3`/`pancake_v3` without a v3 commit `uuid`).
     */
    fun build(record: SwapRecord): TrackTarget? {
        val uuid = record.providerSwapId?.takeIf { it.isNotBlank() }
        if (uuid != null) {
            // Strict /v3/track schema: ONLY `uuid` and optional `inboundTxHash`.
            return TrackTarget.Recorded(
                UnstoppableAPI.Request.Track(
                    uuid = uuid,
                    inboundTxHash = record.transactionHash?.takeIf { it.isNotBlank() },
                )
            )
        }

        if (record.providerId == THORCHAIN_PROVIDER_ID) {
            val hash = record.transactionHash?.takeIf { it.isNotBlank() } ?: return null
            return TrackTarget.DirectThorNode(
                inboundTxHash = hash,
                expectedToAddress = record.recipientAddress,
                expectedToAsset = record.toAsset,
                tokenInBlockchainTypeUid = record.tokenInBlockchainTypeUid,
                tokenOutBlockchainTypeUid = record.tokenOutBlockchainTypeUid,
            )
        }

        // Retired stateless providers (mayachain, oneinch, uniswap_v3, pancake_v3) have no
        // v3 commit uuid and /v3/track/thorchain + /v3/track/evm do not exist on api.thorchain.org.
        return null
    }
}
