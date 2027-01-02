package io.horizontalsystems.walletkit.core.adapters

import com.tonapps.blockchain.ton.contract.WalletVersion
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.icu.Coins
import com.tonapps.tonkeeper.core.entities.TransferEntity
import com.tonapps.wallet.api.entity.BalanceEntity
import com.tonapps.wallet.data.account.Wallet
import com.tonapps.wallet.data.account.entities.WalletEntity
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.core.TonKit
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ton.api.pub.PublicKeyEd25519
import org.ton.bitstring.BitString
import java.util.Base64

/** Retain the V4R2 signing cell so both devices can verify its destination, amount and mode. */
internal class MpcTonSigner(private val account: AccountType.MpcVault, private val cell: ByteArray) : ISigner {
    override val publicKey get() = account.vault().publicKey("TON")

    override suspend fun sign(message: ByteArray): ByteArray =
        mpcCoordinator.signEnvelope(account.record(), "TON", cell, listOf(message)).single().compact

    companion object {
        suspend fun transfer(kit: TonKit, account: AccountType.MpcVault, recipient: FriendlyAddress,
                             amount: TonKit.SendAmount, memo: String?) {
            require(amount is TonKit.SendAmount.Amount) { "Vault transfers require an explicit TON amount" }
            val key = PublicKeyEd25519(account.vault().publicKey("TON"))
            val wallet = WalletEntity(account.vaultId, key, Wallet.Type.Default, WalletVersion.V4R2,
                Wallet.Label("", "", 0), null)
            val api = TonKit.getTonApi(kit.network, App.appConfigProvider.tonApiKey)
            val seqno = api.getAccountSeqno(kit.receiveAddress)
            val expires = api.getRawTime() + 300L
            val transfer = TransferEntity.Builder(wallet)
                .setDestination(recipient.addrStd)
                .setBounceable(recipient.isBounceable)
                .setAmount(Coins.of(amount.value.toBigDecimal(Coins.DEFAULT_DECIMALS)))
                .setToken(BalanceEntity(true, kit.receiveAddress.toRaw()))
                .setComment(memo)
                .setMax(false)
                .setSeqno(seqno)
                .setValidUntil(expires)
                .build()
            val body = transfer.unsignedBody
            val signer = MpcTonSigner(account, Base64.getDecoder().decode(body.base64()))
            val digest = body.hash()
            val signature = signer.sign(digest)
            require(key.verify(digest, signature))
            check(api.getRawTime() < expires)
            currentCoroutineContext().ensureActive()
            kit.send(transfer.transferMessage(BitString(signature)).base64())
        }
    }
}
