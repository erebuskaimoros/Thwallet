package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SwapRouteScoresTest {

    private fun provider(id: String, amlPolicy: String?, quotes: Boolean = true) =
        UnstoppableAPI.Response.Provider(provider = id, amlPolicy = amlPolicy, quotes = quotes)

    private val scores = SwapRouteScores.from(
        listOf(
            provider("THORCHAIN", "excellent"),
            provider("MAYACHAIN", "excellent"),
            provider("NEAR", "fair"),
            provider("PANCAKESWAP_API", "GOOD"),
            provider("HOUDINI_PRIVATE", "unheard-of"),
            provider("CIRCLE", null),
            provider("SPLIT_ONLY", "excellent", quotes = false),
        )
    )

    @Test
    fun `maps the server policy to a risk level under either id form`() {
        assertEquals(RiskLevel.EXCELLENT, scores.riskLevel("u_THORCHAIN"))
        assertEquals(RiskLevel.EXCELLENT, scores.riskLevel(THORCHAIN_PROVIDER_ID))
        assertEquals(RiskLevel.FAIR, scores.riskLevel("u_NEAR"))
        assertEquals(RiskLevel.GOOD, scores.riskLevel(PANCAKE_V3_PROVIDER_ID))
        assertEquals(RiskLevel.GOOD, scores.riskLevel("u_PANCAKESWAP_API"))
    }

    @Test
    fun `unknown, non-quoting, and unmapped providers have no score`() {
        assertNull(scores.riskLevel("u_HOUDINI_PRIVATE"))
        assertNull(scores.riskLevel("u_CIRCLE"))
        assertNull(scores.riskLevel("u_SPLIT_ONLY"))
        assertNull(scores.riskLevel("u_UNLISTED"))
        assertNull(SwapRouteScores().riskLevel("u_THORCHAIN"))
    }

    @Test
    fun `round-trips through json unchanged`() {
        val gson = Gson()
        val restored = gson.fromJson(gson.toJson(scores), SwapRouteScores::class.java)

        assertEquals(scores, restored)
        assertEquals(RiskLevel.EXCELLENT, restored.riskLevel("u_THORCHAIN"))
    }
}
