package io.horizontalsystems.walletkit.core.managers

import com.google.gson.JsonParser
import com.solana.core.PublicKey
import com.solana.core.Transaction
import com.solana.programs.SystemProgram
import io.horizontalsystems.solanakit.transactions.ComputeBudgetProgram
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.sol4k.TransactionMessage
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngine

class MpcSolanaEnvelopeTest {
    private val senderBytes = ByteArray(32) { 9 }
    private val sender = PublicKey(senderBytes)
    private val recipient = PublicKey(ByteArray(32) { 8 })

    // Match TransactionManager.sendSol and its priorityFeeInstructions in 69fc32e55b.
    private fun kitMessage() = Transaction().apply {
        feePayer = sender
        recentBlockhash = PublicKey(ByteArray(32) { 3 }).toBase58()
        addInstruction(ComputeBudgetProgram.setComputeUnitLimit(300_000))
        addInstruction(ComputeBudgetProgram.setComputeUnitPrice(500_000))
        addInstruction(SystemProgram.transfer(sender, recipient, 42))
    }.serializeMessage()

    private fun refreshedMessage(): ByteArray {
        val raw = mpcSolTransfer(senderBytes, recipient, 42)
        assertArrayEquals(byteArrayOf(1) + ByteArray(64), raw.copyOf(65))
        // Same parser and blockhash refresh that sendRawTransaction runs before ISigner.sign.
        return TransactionMessage.deserialize(raw.copyOfRange(65, raw.size))
            .withNewBlockhash(PublicKey(ByteArray(32) { 3 }).toBase58()).serialize()
    }

    @Test fun sendSolUsesCanonicalUnitLimitWithoutChangingAnyOtherInstruction() {
        val kit = kitMessage()
        val canonical = refreshedMessage()
        // Legacy header, four static public keys, blockhash and compact instruction count.
        val budget = 4 + 4 * 32 + 32 + 1
        assertEquals(9, kit[budget + 2].toInt())
        assertEquals(2, kit[budget + 3].toInt())
        assertArrayEquals(ByteArray(4), kit.copyOfRange(budget + 8, budget + 12))
        val expected = kit.copyOfRange(0, budget + 8) + kit.copyOfRange(budget + 12, kit.size)
        expected[budget + 2] = 5
        assertArrayEquals(expected, canonical)
    }

    // The host library must match the generated Android bindings. No network or RPC is used.
    @Test fun sendSolBudgetAndPaymentAreVerifiedAgainstTheExactSignerBytes() = runBlocking {
        assumeTrue("Supply -PmpcNativeDir for the host UniFFI library", System.getProperty("jna.library.path") != null)
        ThwalletMpcEngine().use { engine ->
            val legacy = refreshedMessage()
            val v0 = byteArrayOf(0x80.toByte()) + legacy + byteArrayOf(0)
            for (bytes in listOf(legacy, v0)) {
                val envelope = engine.review("SOL", bytes, false)
                val review = JsonParser.parseString(engine.verify(envelope, null)).asJsonObject
                val summary = review.getAsJsonObject("summary")
                assertEquals("42", summary.get("amount").asString)
                assertEquals(recipient.toBase58(), summary.get("to").asString)
                val details = summary.getAsJsonArray("details").associate {
                    it.asJsonArray[0].asString to it.asJsonArray[1].asString
                }
                assertEquals("300000", details["computeUnitLimit"])
                assertEquals("500000", details["computeUnitPriceMicroLamports"])
                val input = review.getAsJsonArray("sighashes").single().asJsonArray
                assertArrayEquals(bytes, input.map { it.asInt.toByte() }.toByteArray())
            }
            assertTrue(runCatching { engine.review("SOL", kitMessage(), false) }.isFailure)
        }
    }
}
