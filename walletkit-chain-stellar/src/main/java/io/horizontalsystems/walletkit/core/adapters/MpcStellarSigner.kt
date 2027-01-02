package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.stellarkit.ISigner
import io.horizontalsystems.stellarkit.StellarKit
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stellar.sdk.AssetTypeNative
import org.stellar.sdk.Memo
import org.stellar.sdk.Network
import org.stellar.sdk.Server
import org.stellar.sdk.Transaction
import org.stellar.sdk.TransactionBuilder
import org.stellar.sdk.operations.PaymentOperation
import org.stellar.sdk.xdr.PreconditionType
import org.stellar.sdk.xdr.Preconditions
import java.math.BigDecimal

/** The signing hash includes the network passphrase. The engine needs the XDR Transaction
 * itself, without the envelope type, network prefix or decorated signatures. */
internal class MpcStellarSigner(
    private val account: AccountType.MpcVault,
    kit: StellarKit,
    envelope: String
) : ISigner {
    override val publicKey get() = account.vault().publicKey("STELLAR")
    private val unsigned = kit.getTransaction(envelope).toEnvelopeXdr().v1.tx.toXdrByteArray()

    init {
        require(kit.isMainNet && kit.receiveAddress == account.vault().address("STELLAR"))
    }

    override suspend fun sign(hash: ByteArray): ByteArray =
        mpcCoordinator.signEnvelope(account.record(), "STELLAR", unsigned, listOf(hash)).single().compact

    companion object {
        suspend fun payment(kit: StellarKit, account: AccountType.MpcVault, recipient: String,
                            amount: BigDecimal, memo: String?) = withContext(Dispatchers.IO) {
            val horizon = requireNotNull(mpcCoordinator.stellarHorizon) {
                "Set your Stellar Horizon URL in Vault Settings to fetch the account sequence"
            }
            require(kit.isMainNet && kit.doesAccountExist(recipient))
            val source = Server(horizon).use { it.loadAccount(kit.receiveAddress) }
            val payment = PaymentOperation.builder().destination(recipient)
                .amount(amount).asset(AssetTypeNative()).build()
            val builder = TransactionBuilder(source, Network.PUBLIC)
                .setBaseFee(Transaction.MIN_BASE_FEE.toLong()).addOperation(payment)
            if (!memo.isNullOrEmpty()) builder.addMemo(Memo.text(memo))
            // The native verifier accepts only an ordinary, unconditional single payment.
            val xdr = builder.setTimeout(0L).build().toEnvelopeXdr()
            xdr.v1.tx.cond = Preconditions().apply { discriminant = PreconditionType.PRECOND_NONE }
            val envelope = xdr.toXdrBase64()
            kit.sendTransaction(envelope, MpcStellarSigner(account, kit, envelope))
        }
    }
}
