package io.horizontalsystems.walletkit.chain.zcash

import io.horizontalsystems.walletkit.core.AdapterState
import io.horizontalsystems.walletkit.core.BalanceData
import io.horizontalsystems.walletkit.core.IAdapter
import io.horizontalsystems.walletkit.core.IBalanceAdapter
import io.horizontalsystems.walletkit.core.IReceiveAdapter
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.vault
import kotlinx.coroutines.flow.emptyFlow

/** The native verifier supports t1 derivation only. Never expose the shielded SDK for a vault. */
internal class MpcTransparentZcashAdapter(vault: AccountType.MpcVault) : IAdapter, IReceiveAdapter, IBalanceAdapter {
    // Old backups may still enable ZEC. Report unavailable rather than inventing a zero balance.
    override val balanceData: BalanceData? = null
    override val balanceState = AdapterState.NotSynced(UnsupportedOperationException("Vault Zcash is receive-only"))
    override val balanceUpdatedFlow = emptyFlow<Unit>()
    override val balanceStateUpdatedFlow = emptyFlow<Unit>()

    override val receiveAddress = vault.vault().address("ZEC").also { require(it.startsWith("t1")) }
    override val receiveAddressTransparent = receiveAddress
    override val isMainNet = true
    override val debugInfo = "Transparent address only"
    override fun start() = Unit
    override fun stop() = Unit
    override fun refresh() = Unit
}
