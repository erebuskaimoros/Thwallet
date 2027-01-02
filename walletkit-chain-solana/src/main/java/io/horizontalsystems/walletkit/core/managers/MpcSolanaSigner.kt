package io.horizontalsystems.walletkit.core.managers

import io.horizontalsystems.solanakit.ISigner
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.mpcCoordinator
import io.horizontalsystems.walletkit.entities.record
import io.horizontalsystems.walletkit.entities.vault

internal class MpcSolanaSigner(private val account: AccountType.MpcVault) : ISigner {
    override val publicKey get() = account.vault().publicKey("SOL")

    override suspend fun sign(message: ByteArray): ByteArray =
        mpcCoordinator.signEnvelope(account.record(), "SOL", message, listOf(message)).single().compact
}
