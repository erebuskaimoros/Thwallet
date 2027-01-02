package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.nearkit.NearKit
import io.horizontalsystems.nearkit.crypto.AccountId
import io.horizontalsystems.nearkit.crypto.Base58
import io.horizontalsystems.nearkit.crypto.PublicKey
import io.horizontalsystems.nearkit.network.RpcProvider
import io.horizontalsystems.nearkit.transaction.Action
import io.horizontalsystems.nearkit.transaction.ISigner
import io.horizontalsystems.nearkit.transaction.Transaction
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.math.BigInteger
import java.net.URL

/** Retain the Borsh transaction. The external signer callback receives only SHA-256. */
internal class MpcNearSigner private constructor(
    private val account: AccountType.MpcVault,
    private val transaction: Transaction
) : ISigner {
    override val publicKey get() = account.vault().publicKey("NEAR")

    override suspend fun sign(message: ByteArray): ByteArray =
        mpcCoordinator.signEnvelope(account.record(), "NEAR", transaction.encode(), listOf(message)).single().compact

    companion object {
        suspend fun transfer(kit: NearKit, account: AccountType.MpcVault, urls: List<URL>,
                             receiver: String, amount: BigInteger): String {
            NearKit.validateAccountId(receiver)
            require(amount.signum() > 0 && (AccountId.isImplicit(receiver) || kit.doesAccountExist(receiver)))
            val key = PublicKey(account.vault().publicKey("NEAR"))
            val access = requireNotNull(RpcProvider.create(urls).viewAccessKey(kit.accountId, key.toString()))
            require(access.isFullAccess)
            val unsigned = Transaction(kit.accountId, key, access.nonce.inc(), receiver,
                Base58.decode(access.blockHash), listOf(Action.Transfer(amount)))
            val signed = kit.signTransaction(unsigned, MpcNearSigner(account, unsigned))
            currentCoroutineContext().ensureActive()
            return kit.submit(signed).hash
        }
    }
}
