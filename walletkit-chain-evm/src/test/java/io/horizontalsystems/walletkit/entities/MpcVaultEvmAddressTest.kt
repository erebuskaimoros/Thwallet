package io.horizontalsystems.walletkit.entities

import io.horizontalsystems.ethereumkit.models.Chain
import org.junit.Assert.assertNull
import org.junit.Test

class MpcVaultEvmAddressTest {
    @Test fun metadataOnlyOrDisabledVaultDoesNotCrashAnalytics() {
        val metadata = AccountType.MpcVault("a".repeat(64), "02" + "ab".repeat(32), "cd".repeat(32), "ef".repeat(32), 2, 3)
        assertNull(metadata.evmAddress(Chain.Ethereum))
        assertNull(metadata.copy(isFastVault = true).evmAddress(Chain.Ethereum))
    }
}
