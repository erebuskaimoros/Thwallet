package io.horizontalsystems.walletkit.entities

import org.junit.Assert.*
import org.junit.Test

class MpcAccountReconciliationTest {
    private val old = AccountType.MpcVault("a".repeat(64), "02" + "ab".repeat(32), "cd".repeat(32), "ef".repeat(32), 2, 2)
    private val account = Account("id", "My vault", old, AccountOrigin.Created, 1, true, true)

    @Test fun restoredMetadataNeverImpliesAShareBackup() {
        assertFalse(old.restoredBackupFlag(true))
        assertFalse(old.restoredBackupFlag(false))
        assertTrue(AccountType.EvmAddress("0x01").restoredBackupFlag(true))
    }

    @Test fun replayRefreshesTheQuorumAndInvalidatesBackupEvenWhenOnlyTheEpochChanged() {
        val changed = old.copy(threshold = 3, signerCount = 4)
        for (current in listOf(old, changed)) {
            val restored = account.withInstalledShare(current.record())
            assertEquals(account.id, restored.id)
            assertEquals(account.name, restored.name)
            assertEquals(current, restored.type)
            assertFalse(restored.hasAnyBackup)
        }
        assertThrows(IllegalArgumentException::class.java) {
            account.withInstalledShare(changed.copy(vaultId = "b".repeat(64)).record())
        }
    }
}
