package io.horizontalsystems.walletkit.modules.multiswap

import io.horizontalsystems.walletkit.core.ethereum.CautionViewItem
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionServiceState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class SwapConfirmSendServiceResolutionTest {

    private class FakeService(
        var prepared: SendTransactionData? = null,
        var state: SendTransactionServiceState = settledSendable(),
        var freshFactory: (() -> FakeService?)? = null,
        var onSetData: (FakeService, SendTransactionData) -> Unit = { svc, data ->
            svc.prepared = data
            svc.state = settledSendable()
        },
    ) {
        var started = false
        var cleared = false
        val setDataCalls = mutableListOf<SendTransactionData>()
    }

    private val port = object : SwapConfirmViewModel.Companion.SendServicePort<FakeService> {
        override fun isPreparedFor(service: FakeService, data: SendTransactionData): Boolean =
            service.prepared == data

        override suspend fun setSendTransactionData(service: FakeService, data: SendTransactionData) {
            service.setDataCalls.add(data)
            service.onSetData(service, data)
        }

        override suspend fun awaitSettled(service: FakeService): SendTransactionServiceState =
            service.state

        override fun fresh(service: FakeService): FakeService? =
            service.freshFactory?.invoke()

        override fun start(service: FakeService) {
            service.started = true
        }

        override fun clear(service: FakeService) {
            service.cleared = true
        }
    }

    @Test
    fun `silent refresh stale-quote race never returns on-screen service settled on quote A when committing quote B`() = runBlocking {
        val quoteA = SendTransactionData.Thorchain.Send("cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx", BigDecimal("1"), "memo-A")
        val quoteB = SendTransactionData.Thorchain.Send("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4", BigDecimal("2"), "memo-B")

        val rebuilt = FakeService()
        val onScreen = FakeService(
            prepared = quoteA,
            state = settledSendable(),
            freshFactory = { rebuilt },
        )

        // Tap happens during silent refresh: finalQuote is already B, committedData == B,
        // but onScreen was only prepared on A (and dispatchedData was cleared to null).
        val resolved = SwapConfirmViewModel.resolveSendService(
            onScreenService = onScreen,
            previewedData = quoteB,
            committedData = quoteB,
            dispatchedData = null,
            port = port,
        )

        assertNotSame(onScreen, resolved)
        assertSame(rebuilt, resolved)
        assertTrue(rebuilt.started)
        assertEquals(listOf(quoteB), rebuilt.setDataCalls)
        assertEquals(quoteB, rebuilt.prepared)
    }

    @Test
    fun `already-settled on-screen service for the committed quote is reused directly without rebuilding`() = runBlocking {
        val quoteA = SendTransactionData.Thorchain.Send("cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx", BigDecimal("1"), "memo-A")
        var freshCalled = false
        val onScreen = FakeService(
            prepared = quoteA,
            state = settledSendable(),
            freshFactory = {
                freshCalled = true
                FakeService()
            },
        )

        val resolved = SwapConfirmViewModel.resolveSendService(
            onScreenService = onScreen,
            previewedData = quoteA,
            committedData = quoteA,
            dispatchedData = quoteA,
            port = port,
        )

        assertSame(onScreen, resolved)
        assertTrue(onScreen.setDataCalls.isEmpty())
        assertTrue(!freshCalled)
    }

    @Test
    fun `transfer commit rebuild rejects fee-increased caution and clears fresh service`() {
        val previewStub = SendTransactionData.Thorchain.Send("cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx", BigDecimal("5"), "")
        val commitReal = SendTransactionData.Thorchain.Send("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4", BigDecimal("5"), "order-1")

        val feeIncreasedCaution = CautionViewItem(
            title = "Network fee increased",
            text = "Network fee increased; refresh quote to confirm",
            type = CautionViewItem.Type.Error,
        )
        val rebuilt = FakeService(
            onSetData = { svc, data ->
                svc.prepared = data
                svc.state = SendTransactionServiceState(
                    uuid = "u2",
                    networkFee = null,
                    cautions = listOf(feeIncreasedCaution),
                    sendable = false,
                    loading = false,
                    fields = emptyList(),
                )
            },
        )
        val onScreen = FakeService(
            prepared = previewStub,
            state = settledSendable(),
            freshFactory = { rebuilt },
        )

        val error = assertThrows(DepositNotSendableException::class.java) {
            runBlocking {
                SwapConfirmViewModel.resolveSendService(
                    onScreenService = onScreen,
                    previewedData = previewStub,
                    committedData = commitReal,
                    dispatchedData = previewStub,
                    port = port,
                )
            }
        }

        assertEquals("Network fee increased; refresh quote to confirm", error.message)
        assertTrue(rebuilt.cleared)
        assertTrue(!onScreen.cleared)
    }

    companion object {
        private fun settledSendable() = SendTransactionServiceState(
            uuid = "u1",
            networkFee = null,
            cautions = emptyList(),
            sendable = true,
            loading = false,
            fields = emptyList(),
        )
    }
}
