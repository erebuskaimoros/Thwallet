package io.horizontalsystems.walletkit.entities

import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.mpc.MpcCoordinator
import io.horizontalsystems.walletkit.mpc.MpcVaultBackupCodec
import io.horizontalsystems.walletkit.mpc.sameVaultAs
import io.horizontalsystems.walletkit.mpc.MpcVaultRecord

fun MpcVaultRecord.accountType() = AccountType.MpcVault(
    vaultId, ecdsaPubKeyHex, eddsaPubKeyHex, chainCodeHex, threshold, signerCount, isFastVault
)

fun AccountType.MpcVault.record() = MpcVaultRecord(
    vaultId, ecdsaPubKeyHex, eddsaPubKeyHex, chainCodeHex, threshold, signerCount, isFastVault
)

internal fun AccountType.MpcVault.encodeBackup() = MpcVaultBackupCodec.encode(record())

internal fun decodeMpcVault(value: String) = MpcVaultBackupCodec.decode(value).accountType()

// An account backup contains public metadata only, never a vault signing share.
internal fun AccountType.restoredBackupFlag(value: Boolean) = this !is AccountType.MpcVault && value

internal fun Account.withInstalledShare(record: MpcVaultRecord): Account {
    require(type is AccountType.MpcVault && type.record().sameVaultAs(record))
    return copy(type = record.accountType(), isBackedUp = false, isFileBackedUp = false)
}

/** Called on account load and when a reshare finishes. Replay is safe even when the
 * process died after updating Room but before promoting the staged encrypted file. */
internal fun reconcileVaultAccounts(
    accounts: List<Account>,
    onError: (Exception) -> Unit = { throw it },
    persist: (Account) -> Unit
) {
    val vaults = accounts.filter { it.type is AccountType.MpcVault && !it.type.isFastVault }
    vaults.groupBy { (it.type as AccountType.MpcVault).vaultId }
        .forEach { (id, group) ->
            // Some cross-platform metadata has an opaque ID with no Android share.
            if (!id.matches(Regex("[a-f0-9]{64}"))) return@forEach
            try {
                val record = (group.first().type as AccountType.MpcVault).record()
                mpcCoordinator.store.reconcile(record) { installed ->
                    group.filter { (it.type as AccountType.MpcVault).record().sameVaultAs(installed) }
                        .forEach { persist(it.withInstalledShare(installed)) }
                }
            } catch (error: Exception) {
                onError(error)
            }
        }
}

val mpcCoordinator: MpcCoordinator by lazy {
    MpcCoordinator(App.instance) { staged ->
        val manager = App.accountManager
        val existing = manager.accounts.filter {
            (it.type as? AccountType.MpcVault)?.record()?.sameVaultAs(staged) == true
        }
        reconcileVaultAccounts(existing) { current ->
            manager.update(current)
            App.walletManager.refreshVaultAdapters(current)
        }
    }
}

fun AccountType.MpcVault.vault() = mpcCoordinator.store.lookup(record())
