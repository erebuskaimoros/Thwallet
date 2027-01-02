package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.ethereumkit.core.TransactionSigner
import io.horizontalsystems.ethereumkit.core.signer.IExternalEvmSigner
import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.models.RawTransaction
import io.horizontalsystems.ethereumkit.models.Signature
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault

internal class MpcEvmSigner(private val account: AccountType.MpcVault) : IExternalEvmSigner {
    override val address = Address(account.vault().address("ETH"))

    override suspend fun signTransaction(
        rawTransaction: RawTransaction, chainId: Int, unsignedRlp: ByteArray, sighash: ByteArray
    ): Signature {
        require(unsignedRlp.contentEquals(TransactionSigner.unsignedRlp(rawTransaction, chainId)))
        require(sighash.contentEquals(TransactionSigner.signatureHash(rawTransaction, chainId)))
        val result = mpcCoordinator.signEnvelope(
            account.record(), "eip155:$chainId", unsignedRlp, listOf(sighash)
        ).single()
        return TransactionSigner.signatureFromCompact(rawTransaction, chainId, result.compact,
            requireNotNull(result.recoveryId))
    }

    override suspend fun signByteArray(message: ByteArray): ByteArray =
        throw UnsupportedOperationException("Personal messages cannot be verified by the vault")

    override suspend fun signTypedData(rawJsonMessage: String, sighash: ByteArray): ByteArray =
        throw UnsupportedOperationException("Typed messages cannot be verified by the vault")
}
