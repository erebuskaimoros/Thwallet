package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.bitcoincore.models.UnsignedTransaction
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal suspend fun AccountType.MpcVault.signUtxo(chain: BlockchainType, tx: UnsignedTransaction): List<ByteArray> {
    val symbol = when (chain) {
        BlockchainType.Bitcoin -> "BTC"
        BlockchainType.BitcoinCash -> "BCH"
        BlockchainType.Litecoin -> "LTC"
        BlockchainType.Dogecoin -> "DOGE"
        BlockchainType.Dash -> "DASH"
        BlockchainType.ECash -> "ECASH"
        else -> error("Unsupported UTXO chain")
    }
    val key = vault().publicKey(symbol)
    val digests = tx.inputDigests.mapIndexed { index, input ->
        require(input.inputIndex == index && key.contentEquals(input.publicKey))
        input.sighash
    }
    return mpcCoordinator.signEnvelope(record(), symbol, tx.reviewPackage(), digests).map { requireNotNull(it.der) }
}

// Native UtxoPackage protobuf. Both the value and locking script come from the
// kit's selected prevout, in wire input order. Never infer these from a destination.
internal fun UnsignedTransaction.reviewPackage() = ByteArrayOutputStream().apply {
    bytes(1, rawUnsignedTx)
    require(mutableTransaction.inputsToSign.size == inputDigests.size)
    mutableTransaction.inputsToSign.forEachIndexed { index, input ->
        val output = input.previousOutput
        val outpoint = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            .put(input.input.previousOutputTxHash).putInt(input.input.previousOutputIndex.toInt()).array()
        require(output.value == inputDigests[index].value && output.value > 0)
        val prevout = ByteArrayOutputStream().apply {
            bytes(1, outpoint)
            write(2 shl 3)
            varint(output.value)
            bytes(3, output.lockingScript)
        }
        bytes(2, prevout.toByteArray())
    }
}.toByteArray()

private fun ByteArrayOutputStream.bytes(field: Int, bytes: ByteArray) {
    write((field shl 3) or 2)
    varint(bytes.size.toLong())
    write(bytes)
}

private fun ByteArrayOutputStream.varint(value: Long) {
    var rest = value
    while (rest >= 128) {
        write((rest.toInt() and 127) or 128)
        rest = rest ushr 7
    }
    write(rest.toInt())
}
