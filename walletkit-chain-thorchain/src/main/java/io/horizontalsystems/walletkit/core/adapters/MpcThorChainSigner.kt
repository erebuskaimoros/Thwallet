package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.thorchainkit.ThorchainKit
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.transaction.ISigner
import io.horizontalsystems.thorchainkit.transaction.UnsignedCosmosTx
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault

internal fun AccountType.MpcVault.cosmosKey(network: Network) = vault().publicKey(
    when (network) {
        Network.Mainnet -> "THOR"
        Network.MayaMainnet -> "MAYA"
        Network.CosmosMainnet -> "GAIA"
        else -> error("Unsupported vault network")
    }
)

/** Bind the kit's digest-only ISigner callback to a single reviewable SignDoc. */
internal class MpcThorChainSigner(
    private val account: AccountType.MpcVault,
    private val network: Network,
    private val unsigned: UnsignedCosmosTx
) : ISigner {
    override val publicKey get() = account.cosmosKey(network)

    override suspend fun sign(digest: ByteArray): ByteArray {
        require(unsigned.publicKey.contentEquals(publicKey) && digest.contentEquals(unsigned.digest))
        return mpcCoordinator.signEnvelope(
            account.record(), network.chainId, unsigned.signDocBytes, listOf(digest)
        ).single().compact
    }
}

internal suspend fun ThorchainKit.signAndBroadcast(account: AccountType.MpcVault, unsigned: UnsignedCosmosTx): String {
    val signer = MpcThorChainSigner(account, network, unsigned)
    return broadcastSigned(unsigned, signer.sign(unsigned.digest))
}
