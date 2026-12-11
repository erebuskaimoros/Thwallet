package io.horizontalsystems.walletkit.modules.multiswap.sendtransaction

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.core.providers.Translator
import io.horizontalsystems.walletkit.entities.CoinValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.math.BigDecimal

class SendTransactionServiceThorchain(
    private val adapter: ThorchainAdapter,
    private val blockchainType: BlockchainType,
) : AbstractSendTransactionService(false, false) {
    override val sendTransactionSettingsFlow = MutableStateFlow(SendTransactionSettings.Thorchain())

    // Fee is paid in the chain's native coin (RUNE on THORChain, CACAO on Maya, ATOM on Cosmos Hub).
    private val feeToken = App.coinManager.getToken(TokenQuery(blockchainType, TokenType.Native))
        ?: throw IllegalArgumentException("Native token not found for ${blockchainType.uid}")

    private val core = Core(
        adapter = object : AdapterPort {
            override val availableBalance: BigDecimal get() = adapter.availableBalance
            override val runeAvailableBalance: BigDecimal get() = adapter.runeAvailableBalance
            override val fee: BigDecimal get() = adapter.fee
            override val isNativeCoin: Boolean get() = adapter.isNativeCoin
            override fun validate(address: String) = adapter.validate(address)
            override suspend fun refreshFee(): BigDecimal = adapter.refreshFee()
            override suspend fun send(
                amount: BigDecimal,
                address: String,
                memo: String?,
                feeAmount: BigDecimal?,
            ): String = adapter.send(amount, address, memo, feeAmount)

            override suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String =
                adapter.deposit(asset, amount, memo)
        },
        blockchainType = blockchainType,
    )

    private var cautions: List<CautionViewItem> = emptyList()

    override fun start(coroutineScope: CoroutineScope) = Unit

    override suspend fun setSendTransactionData(data: SendTransactionData) {
        check(data is SendTransactionData.Thorchain)

        val prepared = core.prepare(data)
        cautions = prepared.errors.map { error ->
            when (error) {
                ValidationError.InvalidAddress -> CautionViewItem(
                    title = Translator.getString(R.string.Send_Address_Error_InvalidAddress),
                    text = Translator.getString(R.string.Send_Address_Error_InvalidAddress_Description),
                    type = CautionViewItem.Type.Error,
                )

                ValidationError.InsufficientBalance -> CautionViewItem(
                    title = Translator.getString(R.string.EthereumTransaction_Error_InsufficientBalance_Title),
                    text = Translator.getString(R.string.Swap_ErrorInsufficientBalance),
                    type = CautionViewItem.Type.Error,
                )
            }
        }

        emitState()
    }

    override suspend fun sendTransaction(mevProtectionEnabled: Boolean): SendTransactionResult {
        return core.send()
    }

    override fun createState() = SendTransactionServiceState(
        uuid = uuid,
        networkFee = getAmountData(CoinValue(feeToken, core.approvedFee)),
        cautions = cautions,
        sendable = core.sendData != null && cautions.none { it.type == CautionViewItem.Type.Error },
        loading = core.sendData == null,
        fields = listOf(),
    )

    internal interface AdapterPort {
        val availableBalance: BigDecimal
        val runeAvailableBalance: BigDecimal
        val fee: BigDecimal
        val isNativeCoin: Boolean
        fun validate(address: String)
        suspend fun refreshFee(): BigDecimal
        suspend fun send(amount: BigDecimal, address: String, memo: String?, feeAmount: BigDecimal?): String
        suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String
    }

    internal enum class ValidationError {
        InvalidAddress,
        InsufficientBalance,
    }

    internal data class PreparedSend(
        val data: SendTransactionData.Thorchain,
        val approvedFee: BigDecimal,
        val errors: List<ValidationError>,
    ) {
        val sendable: Boolean get() = errors.isEmpty()
    }

    internal class Core(
        private val adapter: AdapterPort,
        private val blockchainType: BlockchainType,
    ) {
        var sendData: SendTransactionData.Thorchain? = null
            private set
        var approvedFee: BigDecimal = adapter.fee
            private set

        suspend fun prepare(data: SendTransactionData.Thorchain): PreparedSend {
            requireSupportedData(blockchainType, data)

            val refreshedFee = adapter.refreshFee()
            val amount = when (data) {
                is SendTransactionData.Thorchain.Deposit -> data.amount
                is SendTransactionData.Thorchain.Send -> data.amount
            }

            val errors = buildList {
                if (data is SendTransactionData.Thorchain.Send) {
                    val validAddress = try {
                        adapter.validate(data.address)
                        true
                    } catch (_: Throwable) {
                        false
                    }
                    if (!validAddress) {
                        add(ValidationError.InvalidAddress)
                    }
                }

                // The network fee is always paid in the chain's native coin, on top of the sent amount.
                val insufficient = if (adapter.isNativeCoin) {
                    amount + refreshedFee > adapter.availableBalance
                } else {
                    amount > adapter.availableBalance || refreshedFee > adapter.runeAvailableBalance
                }
                if (insufficient) {
                    add(ValidationError.InsufficientBalance)
                }
            }

            sendData = data
            approvedFee = refreshedFee

            return PreparedSend(data = data, approvedFee = refreshedFee, errors = errors)
        }

        suspend fun send(): SendTransactionResult.Thorchain {
            val data = sendData ?: throw IllegalStateException("Send data not set")
            requireSupportedData(blockchainType, data)

            val txHash = when (data) {
                is SendTransactionData.Thorchain.Deposit -> {
                    adapter.deposit(data.asset, data.amount, data.memo)
                }

                is SendTransactionData.Thorchain.Send -> {
                    adapter.validate(data.address)
                    adapter.send(data.amount, data.address, data.memo, approvedFee)
                }
            }

            return SendTransactionResult.Thorchain(txHash = txHash)
        }
    }

    companion object {
        internal fun requireSupportedData(
            blockchainType: BlockchainType,
            data: SendTransactionData.Thorchain,
        ) {
            if (blockchainType == BlockchainType.Cosmos && data is SendTransactionData.Thorchain.Deposit) {
                throw IllegalArgumentException("MsgDeposit is not supported on Cosmos Hub; use bank MsgSend with memo")
            }
        }
    }
}
