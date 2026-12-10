package io.horizontalsystems.walletkit.chain.thorchain

import io.horizontalsystems.marketkit.models.TokenType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThorchainChainPluginTest {

    @Test
    fun `ThorchainChainPlugin does not register duplicate direct swap providers`() {
        val plugin = ThorchainChainPlugin()
        assertTrue(plugin.swapProviders().isEmpty())
    }

    @Test
    fun `ThorchainChainPlugin resolves native RUNE, native tokens, and Secured Assets`() {
        val plugin = ThorchainChainPlugin()

        assertEquals(TokenType.Native, plugin.swapAssetTokenType("THOR.RUNE"))
        assertEquals(TokenType.ThorchainAsset("x/ruji"), plugin.swapAssetTokenType("THOR.RUJI"))
        assertEquals(TokenType.ThorchainAsset("btc-btc"), plugin.swapAssetTokenType("BTC-BTC"))
        assertEquals(TokenType.ThorchainAsset("eth-eth"), plugin.swapAssetTokenType("ETH-ETH"))
        assertNull(plugin.swapAssetTokenType("INVALID"))
    }
}
