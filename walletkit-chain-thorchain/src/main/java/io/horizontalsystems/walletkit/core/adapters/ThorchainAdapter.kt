package io.horizontalsystems.walletkit.core.adapters

import io.horizontalsystems.walletkit.core.AdapterState
import io.horizontalsystems.walletkit.core.BalanceData
import io.horizontalsystems.walletkit.core.IAdapter
import io.horizontalsystems.walletkit.core.IBalanceAdapter
import io.horizontalsystems.walletkit.core.IReceiveAdapter
import io.horizontalsystems.walletkit.core.ISendThorchainAdapter
import io.horizontalsystems.walletkit.core.UnsupportedAccountException
import io.horizontalsystems.walletkit.core.managers.ThorchainKitWrapper
import io.horizontalsystems.walletkit.core.managers.toAdapterState
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.models.Asset
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.transaction.Signer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.BigInteger

class ThorchainAdapter(
    thorchainKitWrapper: ThorchainKitWrapper,
    private val wallet: Wallet,
) : IAdapter, IBalanceAdapter, IReceiveAdapter, ISendThorchainAdapter {

    private val thorchainKit = thorchainKitWrapper.thorchainKit
    private val coroutineScope = CoroutineScope(Dispatchers.Default)

    private val denom = when (val tokenType = wallet.token.type) {
        is TokenType.Native -> thorchainKit.nativeDenom
        is TokenType.ThorchainAsset -> tokenType.denom
        else -> throw IllegalStateException("Unsupported token type: $tokenType")
    }

    private val signer: Signer by lazy {
        when (val accountType = wallet.account.type) {
            is AccountType.Mnemonic -> Signer.getInstance(accountType.seed, thorchainKit.network)
            else -> throw UnsupportedAccountException()
        }
    }

    // replay = 1, unlike the other adapters: the balance screen (re)subscribes to these
    // flows asynchronously, after the item list is built. The kit's state burst on
    // start can fire entirely inside that gap, and a lost event leaves the row frozen
    // on a stale snapshot forever — re-syncing an unchanged state emits nothing.
    // Replaying the last event makes every (re)subscription re-read the live state.
    private val _balanceUpdatedFlow = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST).apply { tryEmit(Unit) }
    private val _balanceStateUpdatedFlow = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST).apply { tryEmit(Unit) }

    override var balanceState: AdapterState = thorchainKit.syncState.toAdapterState()

    override val balanceData: BalanceData
        get() = BalanceData(availableBalance)

    override val balanceUpdatedFlow: Flow<Unit>
        get() = _balanceUpdatedFlow

    override val balanceStateUpdatedFlow: Flow<Unit>
        get() = _balanceStateUpdatedFlow

    override val receiveAddress: String
        get() = thorchainKit.receiveAddress

    override val isMainNet = true

    override fun start() {
        coroutineScope.launch {
            try {
                thorchainKit.getDenomBalanceFlow(denom).collect {
                    _balanceUpdatedFlow.tryEmit(Unit)
                }
            } catch (_: Throwable) {
            }
        }
        coroutineScope.launch {
            try {
                thorchainKit.syncStateFlow.collect {
                    balanceState = it.toAdapterState()
                    _balanceStateUpdatedFlow.tryEmit(Unit)
                }
            } catch (_: Throwable) {
            }
        }
        coroutineScope.launch {
            refreshFee()
        }
    }

    override fun stop() {
        coroutineScope.cancel()
    }

    override fun refresh() {
        thorchainKit.refresh()
        coroutineScope.launch {
            refreshFee()
        }
    }

    override val debugInfo: String
        get() = ""

    // ISendThorchainAdapter

    override val availableBalance: BigDecimal
        get() = thorchainKit.getDenomBalance(denom).toBigDecimal().movePointLeft(thorchainKit.decimals)

    override val runeAvailableBalance: BigDecimal
        get() = thorchainKit.runeBalance.toBigDecimal().movePointLeft(thorchainKit.decimals)

    override val isNativeCoin = denom == thorchainKit.nativeDenom

    // Cached network fee initialized per chain and refreshed from the node on start()/refresh()
    // and live on confirm screen entry.
    @Volatile
    private var cachedFee: BigDecimal = defaultFeeForNetwork(thorchainKit.network)

    override val fee: BigDecimal
        get() = cachedFee

    suspend fun refreshFee(): BigDecimal {
        return try {
            thorchainKit.estimateFee()
                .toBigDecimal()
                .movePointLeft(thorchainKit.decimals)
                .also { cachedFee = it }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            cachedFee
        }
    }

    override fun validate(address: String) {
        Address.fromString(address, thorchainKit.network)
    }

    override suspend fun send(amount: BigDecimal, address: String, memo: String?): String =
        send(amount, address, memo, feeAmount = null)

    suspend fun send(
        amount: BigDecimal,
        address: String,
        memo: String?,
        feeAmount: BigDecimal?
    ): String {
        val vault = wallet.account.type as? AccountType.MpcVault
        if (vault != null) {
            val unsigned = thorchainKit.buildSignDoc(
                Address.fromString(address, thorchainKit.network), toBaseUnits(amount, thorchainKit.decimals),
                denom, memo, vault.cosmosKey(thorchainKit.network),
                feeAmount?.let { toBaseUnits(it, thorchainKit.decimals) }
            )
            return thorchainKit.signAndBroadcast(vault, unsigned)
        }
        return thorchainKit.send(
            to = Address.fromString(address, thorchainKit.network),
            amount = toBaseUnits(amount, thorchainKit.decimals),
            denom = denom,
            memo = memo,
            signer = signer,
            feeAmount = feeAmount?.let { toBaseUnits(it, thorchainKit.decimals) }
        )
    }

    suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String {
        val vault = wallet.account.type as? AccountType.MpcVault
        if (vault != null) {
            val unsigned = thorchainKit.buildSignDoc(
                Asset.fromString(asset), toBaseUnits(amount, thorchainKit.decimals), memo,
                vault.cosmosKey(thorchainKit.network)
            )
            return thorchainKit.signAndBroadcast(vault, unsigned)
        }
        return thorchainKit.deposit(
            asset = Asset.fromString(asset),
            amount = toBaseUnits(amount, thorchainKit.decimals),
            memo = memo,
            signer = signer
        )
    }

    companion object {
        internal fun defaultFeeForNetwork(network: Network): BigDecimal = when (network) {
            Network.CosmosMainnet -> BigDecimal("0.005")
            Network.MayaMainnet -> BigDecimal("0.2")
            else -> BigDecimal("0.02")
        }

        internal fun toBaseUnits(amount: BigDecimal, decimals: Int): BigInteger {
            require(amount.signum() >= 0) { "Amount must not be negative: $amount" }
            return try {
                amount.movePointRight(decimals).stripTrailingZeros().toBigIntegerExact()
            } catch (error: ArithmeticException) {
                throw IllegalArgumentException(
                    "Amount $amount exceeds $decimals decimal places and would lose precision",
                    error,
                )
            }
        }
    }
}
