package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.transaction.ISigner
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import java.security.MessageDigest

internal class MpcTronSigner(
    private val account: AccountType.MpcVault,
    transaction: CreatedTransaction
) : ISigner {
    override val publicKey get() = account.vault().publicKey("TRON")
    private val raw = transaction.raw_data_hex.hexToByteArray()
    private val txId = transaction.txID.hexToByteArray()

    override suspend fun sign(digest: ByteArray): ByteArray {
        require(txId.contentEquals(digest) && MessageDigest.getInstance("SHA-256").digest(raw).contentEquals(digest))
        val signature = mpcCoordinator.signEnvelope(account.record(), "TRON", raw, listOf(digest)).single()
        val recoveryId = requireNotNull(signature.recoveryId)
        require(recoveryId in 0..1)
        return signature.compact + recoveryId.toByte()
    }
}
