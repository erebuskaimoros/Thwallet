package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.thorchainkit.network.BroadcastAmbiguousError
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import io.horizontalsystems.walletkit.core.chain.NodeError
import java.util.Collections
import java.util.IdentityHashMap

// THORChain, MayaChain, and Cosmos Hub are served by the same kit; these map the app's
// BlockchainType to the kit's per-chain Network and to the matching secured-asset TokenType.
// Native RUNE/CACAO/ATOM is TokenType.Native; non-native THORChain denoms are ThorchainAsset.

fun BlockchainType.thorchainNetwork(): Network = when (this) {
    BlockchainType.Mayachain -> Network.MayaMainnet
    BlockchainType.Cosmos -> Network.CosmosMainnet
    else -> Network.Mainnet
}

// Maya support is CACAO-only for now: the native coin is TokenType.Native and Maya has no
// secured-asset tokens enabled, so every non-native denom here is a THORChain asset. Maya
// secured assets would additionally need TokenType.MayachainAsset in the published marketkit.
fun thorchainAssetType(blockchainType: BlockchainType, denom: String): TokenType =
    TokenType.ThorchainAsset(denom)

// Ambiguous broadcast outcomes across THORChain, Maya, and Cosmos Hub must be classified as
// post-broadcast NodeError(preBroadcast = false) so SendNodeFailover maps them to MaybeSent
// (carrying txHash) and never offers an ordinary retry that could double-spend.
fun classifyThorchainNodeError(error: Throwable): NodeError? {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && visited.add(current)) {
        when (current) {
            is TransactionSender.SendError.PossiblyAccepted ->
                return NodeError(preBroadcast = false, transactionHash = current.txHash)

            is BroadcastAmbiguousError ->
                return NodeError(preBroadcast = false, transactionHash = current.txHash)
        }
        current = current.cause
    }
    return null
}
