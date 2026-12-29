package io.horizontalsystems.walletkit.modules.thorchainbond

import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import java.math.BigDecimal

interface IThorchainBondExecutor {
    val isWatchOnly: Boolean
    suspend fun execute(transaction: PreparedBondTransaction): String
}

class ThorchainBondExecutor(
    private val isWatchAccount: Boolean,
    private val depositAction: suspend (asset: String, amount: BigDecimal, memo: String) -> String,
    private val sendAction: suspend (amount: BigDecimal, address: String, memo: String) -> String,
) : IThorchainBondExecutor {

    constructor(adapter: ThorchainAdapter, isWatchAccount: Boolean) : this(
        isWatchAccount = isWatchAccount,
        depositAction = { asset, amount, memo -> adapter.deposit(asset, amount, memo) },
        sendAction = { amount, address, memo -> adapter.send(amount, address, memo) },
    )

    override val isWatchOnly: Boolean get() = isWatchAccount

    override suspend fun execute(transaction: PreparedBondTransaction): String {
        check(!isWatchAccount) { "Cannot sign bond transactions with a watch-only wallet" }
        val amountRune = ThorchainBondFormatter.baseToRune(transaction.amountBase)
        return when (transaction) {
            is PreparedBondTransaction.Deposit -> {
                require(transaction.asset == ThorchainBondConstants.RUNE_ASSET) {
                    "Bond deposits must use ${ThorchainBondConstants.RUNE_ASSET}"
                }
                require(transaction.memo.isNotBlank()) { "Deposit memo must not be empty" }
                depositAction(transaction.asset, amountRune, transaction.memo)
            }

            is PreparedBondTransaction.RunebondSend -> {
                // Re-verify the pinned RUNEBond protocol destination at broadcast time.
                require(transaction.recipient == ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS) {
                    "Refusing RUNEBond send to unpinned address"
                }
                require(transaction.amountBase >= ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE) {
                    "RUNEBond sends require at least 0.1 RUNE"
                }
                if (transaction.memo.startsWith("TB:WHT:", ignoreCase = true)) {
                    require(transaction.memo.split(":").size == 5) {
                        "Zero-affiliate policy violation: TB:WHT memo must not include an affiliate address"
                    }
                }
                sendAction(amountRune, ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, transaction.memo)
            }
        }
    }
}
