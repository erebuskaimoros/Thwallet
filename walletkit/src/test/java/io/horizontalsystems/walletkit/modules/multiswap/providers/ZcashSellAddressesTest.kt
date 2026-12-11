package io.horizontalsystems.walletkit.modules.multiswap.providers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * A ZEC sell names its source and refund per route-level `addressRules` when present, or falls
 * back to the provider's static refund policy when absent.
 */
class ZcashSellAddressesTest {

    private val transparent = "t1RBzFrCTWSZe3FJbDewtveUMRX2og4kKph"
    private val shieldedOnly = "u1shieldedonly"

    @Test
    fun `a ZEC sell names no source address when the provider takes no unified refund`() = runBlocking {
        val providers = listOf(
            UProvider.ThorChain,
            UProvider.ThorChainMemoless,
            UProvider.HoudiniPrivate,
            UProvider.Barter,
            UProvider.Circle,
            UProvider.Jupiter,
            UProvider.Lifi,
            UProvider.AxelarIts,
            UProvider.OneInch,
            UProvider.Uniswap,
            UProvider.PancakeSwap,
            UProvider.StellarDex,
        )

        for (provider in providers) {
            val addresses = ZcashSellAddresses.resolve(
                provider = provider,
                transparentAddress = { transparent },
                shieldedOnlyAddress = { throw AssertionError("$provider asked for a shielded-only address") },
            )

            assertNull("$provider named a source", addresses.source)
            assertEquals("$provider refund", transparent, addresses.refund)
        }
    }

    @Test
    fun `a provider taking a unified refund gets the shielded-only address as refund and source`() = runBlocking {
        for (provider in listOf(UProvider.Near, UProvider.Maya)) {
            val addresses = ZcashSellAddresses.resolve(
                provider = provider,
                transparentAddress = { throw AssertionError("$provider asked for the transparent address") },
                shieldedOnlyAddress = { shieldedOnly },
            )

            assertEquals("$provider refund", shieldedOnly, addresses.refund)
            assertEquals("$provider source", shieldedOnly, addresses.source)
        }
    }

    @Test
    fun `route-level addressRules override static provider fallback`() = runBlocking {
        val transparentOnlyRules = UnstoppableAPI.Response.AddressRules(
            refund = UnstoppableAPI.Response.AddressRule(transparent = true, tex = true),
            source = UnstoppableAPI.Response.AddressRule(transparent = true),
        )

        // Even for Maya/NEAR, an explicit transparent-only addressRules forces transparent.
        val resolved = ZcashSellAddresses.resolve(
            provider = UProvider.Maya,
            transparentAddress = { transparent },
            shieldedOnlyAddress = { throw AssertionError("Should not request shielded address") },
            addressRules = transparentOnlyRules,
        )
        assertEquals(transparent, resolved.refund)
        assertEquals(transparent, resolved.source)

        // Unified refund + sameAsRefund source.
        val unifiedRules = UnstoppableAPI.Response.AddressRules(
            refund = UnstoppableAPI.Response.AddressRule(
                unified = UnstoppableAPI.Response.UnifiedRule(receivers = listOf("sapling", "transparent")),
                transparent = true,
            ),
            source = UnstoppableAPI.Response.AddressRule(sameAsRefund = true),
        )
        val unifiedResolved = ZcashSellAddresses.resolve(
            provider = UProvider.HoudiniPrivate,
            transparentAddress = { throw AssertionError("Should not request transparent address") },
            shieldedOnlyAddress = { shieldedOnly },
            addressRules = unifiedRules,
        )
        assertEquals(shieldedOnly, unifiedResolved.refund)
        assertEquals(shieldedOnly, unifiedResolved.source)
    }

    @Test
    fun `validateDestination enforces transparent-only and tex rules`() {
        val transparentAndTex = UnstoppableAPI.Response.AddressRule(transparent = true, tex = true)
        val transparentOnly = UnstoppableAPI.Response.AddressRule(transparent = true, tex = false)
        val unifiedAllowed = UnstoppableAPI.Response.AddressRule(
            unified = UnstoppableAPI.Response.UnifiedRule(receivers = listOf("orchard", "transparent")),
            transparent = true,
        )

        ZcashSellAddresses.validateDestination("t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU", transparentAndTex)
        ZcashSellAddresses.validateDestination("t3Vz22vK5z2LcKEdg16Yv4FFneEL1zg9ojd", transparentAndTex)
        ZcashSellAddresses.validateDestination("tex1qexample", transparentAndTex)
        ZcashSellAddresses.validateDestination("TEX1QEXAMPLE", transparentAndTex)
        ZcashSellAddresses.validateDestination("u1example", unifiedAllowed)

        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("Tex1qexample", transparentAndTex)
        }
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("TEX1qexample", transparentAndTex)
        }
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("u1example", transparentAndTex)
        }
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("tex1qexample", transparentOnly)
        }
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("TEX1QEXAMPLE", transparentOnly)
        }
    }

    @Test
    fun `effectiveDestinationRule enforces transparent or TEX for THORCHAIN even when server omits addressRules`() {
        val omittedRule = ZcashSellAddresses.effectiveDestinationRule(
            provider = UProvider.ThorChain,
            serverRule = null,
            fallbackAllowsUnified = true,
        )
        ZcashSellAddresses.validateDestination("t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU", omittedRule)
        ZcashSellAddresses.validateDestination("t3Vz22vK5z2LcKEdg16Yv4FFneEL1zg9ojd", omittedRule)
        ZcashSellAddresses.validateDestination("tex1qexample", omittedRule)

        for (rejected in listOf("u1unified", "zs1sapling", "zc1sprout", "T1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU", "")) {
            assertThrows(rejected, SwapError.TransparentZcashRequired::class.java) {
                ZcashSellAddresses.validateDestination(rejected, omittedRule)
            }
        }

        // Even if a server payload erroneously claims unified for THORCHAIN, enforce transparent/TEX.
        val erroneousUnified = UnstoppableAPI.Response.AddressRule(
            unified = UnstoppableAPI.Response.UnifiedRule(receivers = listOf("sapling", "transparent")),
            transparent = true,
        )
        val clamped = ZcashSellAddresses.effectiveDestinationRule(UProvider.ThorChain, erroneousUnified, fallbackAllowsUnified = true)
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("u1unified", clamped)
        }

        // Stricter non-unified server constraint (e.g. tex = false) is still honored.
        val noTexRule = UnstoppableAPI.Response.AddressRule(transparent = true, tex = false)
        val effectiveNoTex = ZcashSellAddresses.effectiveDestinationRule(UProvider.ThorChain, noTexRule, fallbackAllowsUnified = false)
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("tex1qexample", effectiveNoTex)
        }

        // Maya preserves unified when serverRule is absent and fallbackAllowsUnified is true (e.g. EVM -> ZEC),
        // and enforces transparent/TEX when fallbackAllowsUnified is false (e.g. BTC OP_RETURN -> ZEC).
        val mayaEvm = ZcashSellAddresses.effectiveDestinationRule(UProvider.Maya, null, fallbackAllowsUnified = true)
        ZcashSellAddresses.validateDestination("u1unified", mayaEvm)

        val mayaUtxo = ZcashSellAddresses.effectiveDestinationRule(UProvider.Maya, null, fallbackAllowsUnified = false)
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("u1unified", mayaUtxo)
        }
    }

    @Test
    fun `THORCHAIN_MEMOLESS ZEC sells always use transparent refund with no sourceAddress and transparent destination rule`(): Unit = runBlocking {
        // Live api.thorchain.org/v3/rate returns refund: transparent|tex and source: transparent (sameAsRefund: false).
        val liveMemolessRules = UnstoppableAPI.Response.AddressRules(
            refund = UnstoppableAPI.Response.AddressRule(transparent = true, tex = true),
            source = UnstoppableAPI.Response.AddressRule(transparent = true, sameAsRefund = false),
        )
        val resolvedLive = ZcashSellAddresses.resolve(
            provider = UProvider.ThorChainMemoless,
            transparentAddress = { transparent },
            shieldedOnlyAddress = { throw AssertionError("THORCHAIN_MEMOLESS must never request shielded refund address") },
            addressRules = liveMemolessRules,
        )
        assertEquals(transparent, resolvedLive.refund)
        assertNull("THORCHAIN_MEMOLESS transfer preview must omit sourceAddress on ZEC", resolvedLive.source)

        // Even if server erroneously claims unified refund, THORCHAIN_MEMOLESS stays transparent with no sourceAddress.
        val erroneousUnifiedRules = UnstoppableAPI.Response.AddressRules(
            refund = UnstoppableAPI.Response.AddressRule(
                unified = UnstoppableAPI.Response.UnifiedRule(receivers = listOf("orchard", "sapling")),
                transparent = true,
            ),
            source = UnstoppableAPI.Response.AddressRule(sameAsRefund = true),
        )
        val resolvedClamped = ZcashSellAddresses.resolve(
            provider = UProvider.ThorChainMemoless,
            transparentAddress = { transparent },
            shieldedOnlyAddress = { throw AssertionError("THORCHAIN_MEMOLESS must never request shielded refund address") },
            addressRules = erroneousUnifiedRules,
        )
        assertEquals(transparent, resolvedClamped.refund)
        assertNull(resolvedClamped.source)

        // THORCHAIN_MEMOLESS is never shielded-destination capable.
        val destRule = ZcashSellAddresses.effectiveDestinationRule(
            provider = UProvider.ThorChainMemoless,
            serverRule = null,
            fallbackAllowsUnified = true,
        )
        ZcashSellAddresses.validateDestination("t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU", destRule)
        ZcashSellAddresses.validateDestination("tex1qexample", destRule)
        assertThrows(SwapError.TransparentZcashRequired::class.java) {
            ZcashSellAddresses.validateDestination("u1unified", destRule)
        }
        Unit
    }
}
