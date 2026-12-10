package io.horizontalsystems.walletkit.modules.multiswap

import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.entities.Address
import io.horizontalsystems.walletkit.modules.multiswap.providers.IMultiSwapProvider
import io.horizontalsystems.walletkit.modules.multiswap.providers.SwapProviderType
import io.horizontalsystems.walletkit.modules.multiswap.providers.SwapSuspensionIndex
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

class SwapQuoteServiceGenerationTest {

    private val btc = Token(Coin("bitcoin", "Bitcoin", "BTC"), Blockchain(BlockchainType.Bitcoin, "Bitcoin", null), TokenType.Native, 8)
    private val eth = Token(Coin("ethereum", "Ethereum", "ETH"), Blockchain(BlockchainType.Ethereum, "Ethereum", null), TokenType.Native, 18)

    @Test
    fun `superseded quotation result is dropped even if its fetch finishes after a newer quotation`() = runBlocking {
        val firstFetchStarted = CompletableDeferred<Unit>()
        val allowFirstFetchToFinish = CompletableDeferred<Unit>()
        val secondAmount = BigDecimal("2")

        val provider = object : IMultiSwapProvider {
            override val id = "test_provider"
            override val title = "Test"
            override val type = SwapProviderType.DEX
            override val requireTerms = false
            override fun isSingleTransactionSwap(tokenInBlockchainTypeUid: String, tokenOutBlockchainTypeUid: String) = false
            override fun supports(blockchainType: BlockchainType) = true
            override fun supports(tokenFrom: Token, tokenTo: Token) = true

            override suspend fun fetchQuote(tokenIn: Token, tokenOut: Token, amountIn: BigDecimal): SwapQuote {
                if (amountIn == BigDecimal.ONE) {
                    firstFetchStarted.complete(Unit)
                    // Wait without cancellation cooperative check until the second quotation completes,
                    // simulating a blocking/already-returned fetch racing into publication.
                    try {
                        allowFirstFetchToFinish.await()
                    } catch (_: Throwable) {
                        // Ignore cancellation to simulate returning right after cancel()
                    }
                    return SwapQuote(
                        amountOut = BigDecimal("100"),
                        tokenIn = tokenIn,
                        tokenOut = tokenOut,
                        amountIn = amountIn,
                        actionRequired = null,
                        estimationTime = 60L,
                    )
                }
                return SwapQuote(
                    amountOut = BigDecimal("200"),
                    tokenIn = tokenIn,
                    tokenOut = tokenOut,
                    amountIn = amountIn,
                    actionRequired = null,
                    estimationTime = 60L,
                )
            }

            override suspend fun fetchFinalQuote(
                tokenIn: Token,
                tokenOut: Token,
                amountIn: BigDecimal,
                sendTransactionSettings: SendTransactionSettings?,
                swapQuote: SwapQuote,
                recipient: Address?,
                slippage: BigDecimal,
            ): SwapFinalQuote = throw UnsupportedOperationException()
        }

        val service = SwapQuoteService(
            allProviders = listOf(provider),
            suspensionsFlow = MutableStateFlow(SwapSuspensionIndex()),
            syncSuspensions = {},
        )
        try {
            service.setTokenIn(btc)
            service.setTokenOut(eth)
            service.setAmount(BigDecimal.ONE)

            withTimeout(5_000) { firstFetchStarted.await() }

            // Supersede with a newer amount while the first fetch is still in flight.
            service.setAmount(secondAmount)

            val settled = withTimeout(5_000) {
                service.stateFlow.first { !it.quoting && it.quote?.amountIn == secondAmount }
            }
            assertEquals(BigDecimal("200"), settled.quote?.amountOut)

            // Now let the stale first fetch return and attempt to publish.
            allowFirstFetchToFinish.complete(Unit)
            Thread.sleep(50)

            assertEquals(secondAmount, service.stateFlow.value.amountIn)
            assertEquals(BigDecimal("200"), service.stateFlow.value.quote?.amountOut)

            // Clearing the amount supersedes any in-flight quote and keeps quote null.
            service.setAmount(null)
            assertNull(service.stateFlow.value.quote)
        } finally {
            service.clear()
        }
    }

    @Test
    fun `startNewSession rotates the X-Session-Id`() {
        val service = SwapQuoteService(
            allProviders = emptyList(),
            suspensionsFlow = MutableStateFlow(SwapSuspensionIndex()),
            syncSuspensions = {},
        )
        try {
            val first = service.currentSessionId()
            service.startNewSession()
            val second = service.currentSessionId()

            assertNotEquals(first, second)
        } finally {
            service.clear()
        }
    }
}
