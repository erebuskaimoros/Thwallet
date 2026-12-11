package io.horizontalsystems.walletkit.modules.multiswap.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the fallback ZEC unified-refund policy when route-level `addressRules` is absent.
 * Only Maya and NEAR take a unified ZEC refund by default; THORChain, THORChain Memoless,
 * and Houdini Private require a transparent ZEC refund address.
 */
class UProviderZcashRefundTest {

    @Test
    fun `only Maya and NEAR take a unified ZEC refund by default`() {
        val flagged = UProvider.entries.filter { it.acceptsUnifiedZcashRefund }

        assertEquals(listOf(UProvider.Near, UProvider.Maya), flagged)
    }

    @Test
    fun `thorchain, thorchain memoless, and houdini private refund to the transparent address`() {
        assertEquals("THORCHAIN", UProvider.ThorChain.id)
        assertEquals("THORChain", UProvider.ThorChain.title)
        assertFalse(UProvider.ThorChain.acceptsUnifiedZcashRefund)

        assertEquals("THORCHAIN_MEMOLESS", UProvider.ThorChainMemoless.id)
        assertEquals("THORChain Memoless", UProvider.ThorChainMemoless.title)
        assertEquals(SwapProviderType.DEX, UProvider.ThorChainMemoless.type)
        assertTrue(UProvider.ThorChainMemoless.supportsSimpleUtxoTransactions)
        assertFalse(UProvider.ThorChainMemoless.acceptsUnifiedZcashRefund)

        assertFalse(UProvider.HoudiniPrivate.acceptsUnifiedZcashRefund)
    }
}
