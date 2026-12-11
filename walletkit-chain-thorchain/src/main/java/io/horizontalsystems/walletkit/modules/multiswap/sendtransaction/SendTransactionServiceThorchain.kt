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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class SendTransactionServiceThorchain(
    private val adapter: ThorchainAdapter,
    private val blockchainType: BlockchainType,
    private val maxApprovedFee: BigDecimal? = null,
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
        maxApprovedFee = maxApprovedFee,
    )

    @Volatile
    private var cautions: List<CautionViewItem> = emptyList()

    override val preparedTransactionData: SendTransactionData?
        get() = core.preparedData

    override fun isPreparedFor(data: SendTransactionData): Boolean =
        core.isPreparedFor(data)

    override fun fresh(): AbstractSendTransactionService =
        SendTransactionServiceThorchain(
            adapter = adapter,
            blockchainType = blockchainType,
            maxApprovedFee = core.freshMaxApprovedFee(),
        )

    override fun start(coroutineScope: CoroutineScope) = Unit

    override suspend fun setSendTransactionData(data: SendTransactionData) {
        check(data is SendTransactionData.Thorchain)

        val prepared = core.prepare(data) {
            cautions = emptyList()
            emitState()
        }
        if (prepared.superseded) return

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

                ValidationError.FeeIncreased -> CautionViewItem(
                    title = FEE_INCREASED_TITLE,
                    text = FEE_INCREASED_MESSAGE,
                    type = CautionViewItem.Type.Error,
                )
            }
        }

        emitState()
    }

    override suspend fun sendTransaction(mevProtectionEnabled: Boolean): SendTransactionResult {
        return core.send()
    }

    override fun createState(): SendTransactionServiceState {
        val currentData = core.preparedData
        val currentFee = core.approvedFee
        val currentCautions = cautions
        return SendTransactionServiceState(
            uuid = uuid,
            networkFee = currentFee?.let { getAmountData(CoinValue(feeToken, it)) },
            cautions = currentCautions,
            sendable = currentData != null && currentFee != null && currentCautions.none { it.type == CautionViewItem.Type.Error },
            loading = currentData == null || currentFee == null,
            fields = listOf(),
        )
    }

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
        FeeIncreased,
    }

    internal data class PreparedSend(
        val data: SendTransactionData.Thorchain,
        val approvedFee: BigDecimal,
        val errors: List<ValidationError>,
        val superseded: Boolean = false,
    ) {
        val sendable: Boolean get() = !superseded && errors.isEmpty()
    }

    internal class Core(
        private val adapter: AdapterPort,
        private val blockchainType: BlockchainType,
        private val maxApprovedFee: BigDecimal? = null,
    ) {
        private val stateLock = Any()
        private val generationCounter = AtomicLong(0L)
        private var activePrepareJob: Job? = null

        @Volatile
        var preparedData: SendTransactionData.Thorchain? = null
            private set

        @Volatile
        var approvedFee: BigDecimal? = null
            private set

        @Volatile
        var lastSettledApprovedFee: BigDecimal? = null
            private set

        @Volatile
        private var lastErrors: List<ValidationError> = emptyList()

        val sendData: SendTransactionData.Thorchain?
            get() = preparedData

        val sendable: Boolean
            get() = synchronized(stateLock) {
                preparedData != null && approvedFee != null && lastErrors.isEmpty()
            }

        fun isPreparedFor(data: SendTransactionData): Boolean = synchronized(stateLock) {
            preparedData == data && approvedFee != null
        }

        fun freshMaxApprovedFee(): BigDecimal? =
            if (blockchainType == BlockchainType.Cosmos) {
                lastSettledApprovedFee ?: maxApprovedFee
            } else {
                null
            }

        suspend fun prepare(
            data: SendTransactionData.Thorchain,
            onPrepareStarted: () -> Unit = {},
        ): PreparedSend {
            requireSupportedData(blockchainType, data)

            val currentJob = coroutineContext[Job]
            val previousJob: Job?
            val myGeneration: Long
            synchronized(stateLock) {
                previousJob = activePrepareJob
                myGeneration = generationCounter.incrementAndGet()
                activePrepareJob = currentJob
                // Immediately invalidate previous settled state before suspending on refreshFee()
                // so a concurrent tap can never see sendable = true for an earlier quote.
                preparedData = null
                approvedFee = null
                lastErrors = emptyList()
            }
            if (previousJob != null && previousJob !== currentJob) {
                previousJob.cancel()
            }
            onPrepareStarted()

            return try {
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

                    // Preserve the previewed fee ceiling across transfer-swap commit rebuilds so a
                    // live Cosmos feemarket spike cannot silently charge above what was approved.
                    if (maxApprovedFee != null && refreshedFee > maxApprovedFee) {
                        add(ValidationError.FeeIncreased)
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

                synchronized(stateLock) {
                    if (generationCounter.get() != myGeneration) {
                        PreparedSend(data = data, approvedFee = refreshedFee, errors = errors, superseded = true)
                    } else {
                        preparedData = data
                        approvedFee = refreshedFee
                        lastErrors = errors
                        if (errors.isEmpty()) {
                            lastSettledApprovedFee = refreshedFee
                        }
                        PreparedSend(data = data, approvedFee = refreshedFee, errors = errors, superseded = false)
                    }
                }
            } finally {
                synchronized(stateLock) {
                    if (generationCounter.get() == myGeneration && activePrepareJob === currentJob) {
                        activePrepareJob = null
                    }
                }
            }
        }

        suspend fun send(): SendTransactionResult.Thorchain {
            val (data, fee, errors) = synchronized(stateLock) {
                val currentData = preparedData ?: throw IllegalStateException("Send data not set")
                val currentFee = approvedFee ?: throw IllegalStateException("Fee not approved")
                Triple(currentData, currentFee, lastErrors)
            }
            requireSupportedData(blockchainType, data)

            val txHash = when (data) {
                is SendTransactionData.Thorchain.Deposit -> {
                    if (errors.isNotEmpty()) {
                        throw IllegalStateException("Transaction is not sendable: ${errors.joinToString()}")
                    }
                    adapter.deposit(data.asset, data.amount, data.memo)
                }

                is SendTransactionData.Thorchain.Send -> {
                    adapter.validate(data.address)
                    if (errors.isNotEmpty()) {
                        throw IllegalStateException("Transaction is not sendable: ${errors.joinToString()}")
                    }
                    adapter.send(data.amount, data.address, data.memo, fee)
                }
            }

            return SendTransactionResult.Thorchain(txHash = txHash)
        }
    }

    companion object {
        const val FEE_INCREASED_TITLE = "Network fee increased"
        const val FEE_INCREASED_MESSAGE = "Network fee increased; refresh quote to confirm"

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
