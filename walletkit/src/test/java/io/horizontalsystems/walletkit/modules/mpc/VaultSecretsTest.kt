package io.horizontalsystems.walletkit.modules.mpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class VaultSecretsTest {
    @Test fun inputRequiresConfirmedOfflineStateAndReconnectClearsSecrets() {
        var cleared = 0
        val gate = OfflineEntryGate { cleared++ }
        assertFalse(gate.allowed)
        gate.update(offline = true)
        assertTrue(gate.allowed)
        gate.update(offline = false)
        assertFalse(gate.allowed)
        assertEquals(1, cleared)
        gate.update(offline = true)
        assertTrue(gate.allowed)
        assertEquals(1, cleared)
    }

    @Test fun laterReadFailureWipesEarlierDocuments() {
        val first = byteArrayOf(1, 2)
        assertThrows(IOException::class.java) {
            runBlocking {
                withVaultDocuments(listOf(1, 2), { if (it == 1) first else throw IOException() }) {
                    error("Consumer must never receive incomplete input")
                }
            }
        }
        assertArrayEquals(ByteArray(2), first)
    }

    @Test fun documentBuffersAreWipedOnSuccessAndCancellation() = runBlocking {
        for (cancel in listOf(false, true)) {
            val input = listOf(byteArrayOf(1), byteArrayOf(2))
            val result = runCatching {
                withVaultDocuments(input, { it }) { files ->
                    assertArrayEquals(byteArrayOf(1), files.first())
                    if (cancel) throw CancellationException()
                }
            }
            if (cancel) assertTrue(result.exceptionOrNull() is CancellationException) else result.getOrThrow()
            input.forEach { assertArrayEquals(ByteArray(1), it) }
        }
    }

    @Test fun readScratchAndAccumulatorAreWipedEvenIfTheStreamFails() {
        val payload = ByteArray(25_000) { 42 }
        for (fail in listOf(false, true)) {
            val buffers = mutableListOf<ByteArray>()
            val stream = object : ByteArrayInputStream(payload) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    buffers += buffer
                    if (fail && pos >= 9_000) throw IOException()
                    return super.read(buffer, offset, length)
                }
            }
            if (fail) assertThrows(IOException::class.java) { readVaultBytes(stream) }
            else assertArrayEquals(payload, readVaultBytes(stream))
            assertTrue(buffers.isNotEmpty())
            buffers.forEach { assertArrayEquals(ByteArray(it.size), it) }
        }
    }

    @Test fun documentLimitEnforcedBeforeReturningContents() {
        val stream = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) { readVaultBytes(stream, limit = 2) }
    }
}
