package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.xrpkit.XrpKit
import io.horizontalsystems.xrpkit.crypto.AccountId
import io.horizontalsystems.xrpkit.models.Amount
import io.horizontalsystems.xrpkit.network.RpcProvider
import io.horizontalsystems.xrpkit.transaction.ISigner
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigDecimal
import java.net.URL

/** Build the canonical, single-sign Payment beside the kit. A ledger, sequence or fee
 * change between reads causes a digest mismatch and requires a fresh payment review. */
internal class MpcXrpSigner private constructor(
    private val account: AccountType.MpcVault,
    private val unsigned: ByteArray
) : ISigner {
    override val publicKey get() = account.vault().publicKey("XRP")

    override suspend fun sign(digest: ByteArray): ByteArray =
        mpcCoordinator.signEnvelope(account.record(), "XRP", unsigned, listOf(digest)).single().compact

    companion object {
        suspend fun payment(kit: XrpKit, account: AccountType.MpcVault, urls: List<URL>,
                            amount: BigDecimal, address: String, tag: Long?, memo: String?): String {
            require(memo.isNullOrEmpty()) { "Vault payments support a destination tag only" }
            val decoded = XrpKit.decodeXAddress(address)
            val recipient = decoded?.first ?: address
            val destinationTag = decoded?.second ?: tag
            val source = kit.receiveAddress
            val sequence = requireNotNull(kit.getAccountInfo(source)).sequence
            val fee = kit.estimateFee().drops.longValueExact()
            val lastLedger = RpcProvider.create(urls).serverState().validatedLedger + 20L
            val drops = Amount.Xrp.fromXrp(amount).drops.longValueExact()
            val body = paymentBytes(source, recipient, account.vault().publicKey("XRP"),
                sequence, destinationTag, lastLedger, drops, fee)
            return kit.sendXrp(address, amount, tag, memo, MpcXrpSigner(account, body)).hash
        }

        internal fun paymentBytes(source: String, recipient: String, key: ByteArray, sequence: Long,
                                  tag: Long?, lastLedger: Long, drops: Long, fee: Long): ByteArray {
            require(drops in 1..100_000_000_000_000_000L && fee in 1..10_000L && key.size == 33)
            val output = ByteArrayOutputStream()
            DataOutputStream(output).use { tx ->
                fun uint(value: Long) {
                    require(value in 0..0xffff_ffffL)
                    tx.writeInt(value.toInt())
                }
                tx.writeByte(0x12); tx.writeShort(0) // Payment
                tx.writeByte(0x22); uint(0x8000_0000L) // tfFullyCanonicalSig
                tx.writeByte(0x24); uint(sequence)
                tag?.let { tx.writeByte(0x2e); uint(it) }
                tx.writeShort(0x201b); uint(lastLedger)
                tx.writeByte(0x61); tx.writeLong(drops or (1L shl 62))
                tx.writeByte(0x68); tx.writeLong(fee or (1L shl 62))
                tx.writeShort(0x7321); tx.write(key)
                tx.writeShort(0x8114); tx.write(AccountId.fromAddress(source).bytes)
                tx.writeShort(0x8314); tx.write(AccountId.fromAddress(recipient).bytes)
            }
            return output.toByteArray()
        }
    }
}
