package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwapExecutionTypesTest {

    private fun provider(id: String, executionType: String?, quotes: Boolean = true) =
        UnstoppableAPI.Response.Provider(provider = id, executionType = executionType, quotes = quotes)

    private val types = SwapExecutionTypes.from(
        listOf(
            provider("MAYACHAIN", "thorchain_deposit"),
            provider("THORCHAIN", "thorchain_deposit"),
            provider("THORCHAIN_MEMOLESS", "transfer"),
            provider("NEAR", "transfer"),
            provider("STELLAR_DEX", "signed_transaction"),
            provider("PANCAKESWAP_API", null),
            provider("SPLIT_ONLY", "thorchain_deposit", quotes = false),
        )
    )

    @Test
    fun `maya delivers shielded zcash under either id form`() {
        assertTrue(types.deliversShieldedZcash("u_MAYACHAIN"))
        assertTrue(types.deliversShieldedZcash(MAYA_PROVIDER_ID))
    }

    @Test
    fun `thorchain and thorchain memoless never deliver shielded zcash`() {
        assertFalse(types.deliversShieldedZcash("u_THORCHAIN"))
        assertFalse(types.deliversShieldedZcash(THORCHAIN_PROVIDER_ID))
        assertFalse(types.deliversShieldedZcash("u_THORCHAIN_MEMOLESS"))

        val rogueTypes = SwapExecutionTypes(mapOf("THORCHAIN_MEMOLESS" to "thorchain_deposit"))
        assertFalse(rogueTypes.deliversShieldedZcash("u_THORCHAIN_MEMOLESS"))
    }

    @Test
    fun `other providers, non-quoting providers, and unknown ids do not deliver shielded zcash`() {
        assertFalse(types.deliversShieldedZcash("u_NEAR"))
        assertFalse(types.deliversShieldedZcash("u_STELLAR_DEX"))
        assertFalse(types.deliversShieldedZcash(PANCAKE_V3_PROVIDER_ID))
        assertFalse(types.deliversShieldedZcash("u_SPLIT_ONLY"))
        assertFalse(types.deliversShieldedZcash("u_UNLISTED"))
        assertFalse(SwapExecutionTypes().deliversShieldedZcash("u_MAYACHAIN"))
    }

    @Test
    fun `round-trips through json unchanged`() {
        val gson = Gson()
        val restored = gson.fromJson(gson.toJson(types), SwapExecutionTypes::class.java)

        assertEquals(types, restored)
        assertTrue(restored.deliversShieldedZcash("u_MAYACHAIN"))
        assertFalse(restored.deliversShieldedZcash("u_THORCHAIN"))
    }
}
