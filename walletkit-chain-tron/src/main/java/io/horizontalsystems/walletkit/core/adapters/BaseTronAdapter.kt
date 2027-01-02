package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.walletkit.core.IAdapter
import io.horizontalsystems.walletkit.core.IBalanceAdapter
import io.horizontalsystems.walletkit.core.IReceiveAdapter
import io.horizontalsystems.walletkit.core.ISendTronAdapter
import io.horizontalsystems.walletkit.core.managers.TronKitWrapper
import io.horizontalsystems.walletkit.entities.transactionrecords.tron.TronTransactionRecord
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.Network
import io.horizontalsystems.tronkit.transaction.Fee
import io.horizontalsystems.tronkit.network.TronGridProvider
import io.horizontalsystems.tronkit.transaction.TransactionSender
import io.horizontalsystems.tronkit.transaction.Signer
import io.horizontalsystems.walletkit.core.toRawHexString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.BigInteger

abstract class BaseTronAdapter(
    tronKitWrapper: TronKitWrapper,
    val decimal: Int
) : IAdapter, IBalanceAdapter, IReceiveAdapter, ISendTronAdapter {

    val tronKit = tronKitWrapper.tronKit
    private val vault = tronKitWrapper.vault
    protected val signer: Signer? = tronKitWrapper.signer
    private val rpcSource: RpcSource? = tronKitWrapper.rpcSource

    override val debugInfo: String
        get() = ""

    val statusInfo: Map<String, Any>
        get() = tronKit.statusInfo()

    // IReceiveAdapter

    override val receiveAddress: String
        get() = tronKit.address.base58

    override val isMainNet: Boolean
        get() = tronKit.network == Network.Mainnet

    // ISendTronAdapter

    override suspend fun estimateFee(contract: Contract): List<Fee> {
        return tronKit.estimateFee(contract)
    }

    override suspend fun estimateFee(transaction: CreatedTransaction): List<Fee> {
        return tronKit.estimateFee(transaction)
    }

    override suspend fun send(contract: Contract, feeLimit: Long?): String {
        if (vault != null) {
            val source = requireNotNull(rpcSource).endpoints.first()
            val node = TronGridProvider(source.url, source.apiKeys, source.auth)
            val created = TransactionSender(node).createTransaction(contract, feeLimit)
            return send(created)
        }
        return tronKit.send(contract, requireNotNull(signer), feeLimit)
    }

    override suspend fun send(createdTransaction: CreatedTransaction): String {
        val activeSigner = vault?.let { MpcTronSigner(it, createdTransaction) } ?: requireNotNull(signer)
        return tronKit.send(createdTransaction, activeSigner)
    }

    override suspend fun sendRawTransaction(
        rawTransactionJson: String,
        createdTransaction: CreatedTransaction,
    ): String {
        if (!TronRawTransactionBroadcaster.hasRawDataMemo(rawTransactionJson)) {
            return send(createdTransaction)
        }
        val activeRpcSource = rpcSource?.endpoints?.first() ?: throw IllegalStateException("Tron RPC source is not available")
        val signature = if (vault != null) {
            MpcTronSigner(vault, createdTransaction).sign(createdTransaction.txID.hexToByteArray())
        } else requireNotNull(signer).sign(createdTransaction)
        val encodedSignature = signature.toRawHexString()
        val signedJson = TronRawTransactionBroadcaster.buildSignedBroadcastJson(
            rawTransactionJson = rawTransactionJson,
            signatureHex = encodedSignature,
        )
        val txHash = TronRawTransactionBroadcaster.broadcastSignedTransaction(
            baseUrl = activeRpcSource.url,
            apiKeys = activeRpcSource.apiKeys,
            auth = activeRpcSource.auth,
            signedJson = signedJson,
            fallbackTxId = createdTransaction.txID,
        )
        tronKit.refresh()
        return txHash
    }

    override suspend fun isAddressActive(address: Address): Boolean = withContext(Dispatchers.IO) {
        tronKit.isAccountActive(address)
    }

    override fun isOwnAddress(address: Address): Boolean {
        return address == tronKit.address
    }

    protected fun balanceInBigDecimal(balance: BigInteger?, decimal: Int): BigDecimal {
        balance?.toBigDecimal()?.let {
            return scaleDown(it, decimal)
        } ?: return BigDecimal.ZERO
    }

    protected fun scaleDown(amount: BigDecimal, decimals: Int = decimal): BigDecimal {
        return amount.movePointLeft(decimals).stripTrailingZeros()
    }

    protected fun scaleUp(amount: BigDecimal, decimals: Int = decimal): BigInteger {
        return amount.movePointRight(decimals).toBigInteger()
    }

    companion object {
        const val confirmationsThreshold: Int = TronTransactionRecord.CONFIRMATIONS_THRESHOLD
    }

}
