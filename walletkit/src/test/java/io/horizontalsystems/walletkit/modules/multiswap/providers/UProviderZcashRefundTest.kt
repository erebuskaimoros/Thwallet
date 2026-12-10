package io.horizontalsystems.walletkit.modules.multiswap.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Pins the fallback ZEC unified-refund policy when route-level `addressRules` is absent.
 * Only Maya and NEAR take a unified ZEC refund by default; THORChain and Houdini Private
 * require a transparent ZEC refund address.
 */
class UProviderZcashRefundTest {

    @Test
    fun `only Maya and NEAR take a unified ZEC refund by default`() {
        val flagged = UProvider.entries.filter { it.acceptsUnifiedZcashRefund }

        assertEquals(listOf(UProvider.Near, UProvider.Maya), flagged)
    }

    @Test
    fun `thorchain and houdini private refund to the transparent address`() {
        assertEquals("THORCHAIN", UProvider.ThorChain.id)
        assertEquals("THORChain", UProvider.ThorChain.title)
        assertFalse(UProvider.ThorChain.acceptsUnifiedZcashRefund)
        assertFalse(UProvider.HoudiniPrivate.acceptsUnifiedZcashRefund)
    }
}
