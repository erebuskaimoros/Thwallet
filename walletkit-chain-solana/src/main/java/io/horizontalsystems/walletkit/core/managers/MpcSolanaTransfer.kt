package io.horizontalsystems.walletkit.core.managers

import com.solana.core.PublicKey
import com.solana.core.Transaction
import com.solana.core.TransactionInstruction
import com.solana.programs.SystemProgram
import io.horizontalsystems.solanakit.transactions.ComputeBudgetProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** SolanaKit 69fc32e55b encodes the unit limit as u64. Build its sendSol template with
 * the canonical u32 instead. sendRawTransaction refreshes the recent blockhash for
 * single-signer transactions before handing the final message to MpcSolanaSigner.
 */
internal fun mpcSolTransfer(sender: ByteArray, recipient: PublicKey, lamports: Long): ByteArray {
    require(lamports > 0)
    val payer = PublicKey(sender)
    val budget = PublicKey("ComputeBudget111111111111111111111111111111")
    val limit = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(2).putInt(300_000).array()
    val message = Transaction().apply {
        feePayer = payer
        recentBlockhash = PublicKey(ByteArray(32)).toBase58()
        addInstruction(TransactionInstruction(budget, emptyList(), limit))
        addInstruction(ComputeBudgetProgram.setComputeUnitPrice(500_000))
        addInstruction(SystemProgram.transfer(payer, recipient, lamports))
    }.serializeMessage()
    // Compact length 1 and a single empty Ed25519 signature slot.
    return byteArrayOf(1) + ByteArray(64) + message
}
