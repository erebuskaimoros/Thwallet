package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the provider-id half of the suspension contract against a captured `GET /providers`
 * response, and verifies the active vs retired THORChain provider registration. A rule can only
 * be enforced if the id it is published under resolves to the id the app offers that provider by,
 * and nothing else in the app compares the two — an id the server spells differently produces no
 * error, just a provider that quietly cannot be suspended.
 *
 * The fixture is deliberately trimmed to ids and rules; it is not a snapshot of live policy, and
 * this test asserts nothing about which rules happen to be configured.
 */
class SwapProviderIdMappingTest {

    private val responses: List<UnstoppableAPI.Response.Provider> = Gson().fromJson(
        javaClass.classLoader!!.getResource("providers-dev.json")!!.readText(),
        Array<UnstoppableAPI.Response.Provider>::class.java,
    ).toList()

    private val appProviderIds = UProvider.entries.map { "u_${it.id}" } + listOf(
        THORCHAIN_PROVIDER_ID,
        MAYA_PROVIDER_ID,
        ONEINCH_PROVIDER_ID,
        UNISWAP_V3_PROVIDER_ID,
        PANCAKE_V3_PROVIDER_ID,
    )

    @Test
    fun `every provider the app offers resolves to a server provider id`() {
        val serverIds = responses.map { it.provider }.toSet()

        val unmatched = appProviderIds.filterNot { SwapSuspensionIndex.serverId(it) in serverIds }

        assertEquals(listOf<String>(), unmatched)
    }

    @Test
    fun `registry activates u_THORCHAIN without duplicating legacy thorchain while keeping thorchain retired for history`() {
        val activeIds = MultiSwapProviderRegistry.allProviders.map { it.id }
        val retiredIds = MultiSwapProviderRegistry.retiredProviders.map { it.id }
        val serverIds = responses.map { it.provider }.toSet()

        assertEquals("Active providers must have unique ids", activeIds.distinct(), activeIds)
        assertTrue("u_THORCHAIN must be active", "u_${UProvider.ThorChain.id}" in activeIds)
        assertTrue("u_THORCHAIN_MEMOLESS must be active", "u_${UProvider.ThorChainMemoless.id}" in activeIds)
        assertFalse("u_THORCHAIN_MEMOLESS must not be in retiredProviders", "u_${UProvider.ThorChainMemoless.id}" in retiredIds)
        assertFalse("Legacy native thorchain must not be active alongside u_THORCHAIN", THORCHAIN_PROVIDER_ID in activeIds)
        assertTrue("Legacy native thorchain must remain in retiredProviders for history", THORCHAIN_PROVIDER_ID in retiredIds)

        assertEquals(SwapProviderType.DEX, MultiSwapProviderRegistry.providerType("u_${UProvider.ThorChain.id}"))
        assertEquals(SwapProviderType.DEX, MultiSwapProviderRegistry.providerType("u_${UProvider.ThorChainMemoless.id}"))
        assertEquals(SwapProviderType.DEX, MultiSwapProviderRegistry.providerType(THORCHAIN_PROVIDER_ID))
        assertFalse(MultiSwapProviderRegistry.isSingleTransactionSwap("u_${UProvider.ThorChain.id}", "ethereum", "bitcoin"))
        assertFalse(MultiSwapProviderRegistry.isSingleTransactionSwap("u_${UProvider.ThorChainMemoless.id}", "zcash", "bitcoin"))
        assertFalse(MultiSwapProviderRegistry.isSingleTransactionSwap(THORCHAIN_PROVIDER_ID, "ethereum", "bitcoin"))

        val unmatchedActive = activeIds.filterNot { SwapSuspensionIndex.serverId(it) in serverIds }
        assertEquals(listOf<String>(), unmatchedActive)
    }
}
