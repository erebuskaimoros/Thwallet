package io.horizontalsystems.walletkit.mpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MpcLanDiscoveryTest {
    @Test fun nearbyLabelsCannotInjectExtraLinesOrDirectionControls() {
        assertEquals("Thwallet (2)", nearbyVaultLabel("Thwallet (2)"))
        assertNull(nearbyVaultLabel("Thwallet\nApproved"))
        assertNull(nearbyVaultLabel("Thwallet\u202E"))
        assertNull(nearbyVaultLabel("   "))
    }
}
