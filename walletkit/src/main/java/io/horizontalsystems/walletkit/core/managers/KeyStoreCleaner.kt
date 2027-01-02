package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.walletkit.IKeyStoreCleaner
import io.horizontalsystems.walletkit.core.IAccountManager
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.ILocalStorage
import io.horizontalsystems.walletkit.entities.mpcCoordinator

class KeyStoreCleaner(
        private val localStorage: ILocalStorage,
        private val accountManager: IAccountManager,
        private val walletManager: WalletManager)
    : IKeyStoreCleaner {

    override var encryptedSampleText: String?
        get() = localStorage.encryptedSampleText
        set(value) {
            localStorage.encryptedSampleText = value
        }

    override fun cleanApp() {
        if (App.instance.noBackupFilesDir.resolve("mpc").exists()) mpcCoordinator.reset()
        accountManager.clear()
        walletManager.clear()
        localStorage.clear()
    }
}
