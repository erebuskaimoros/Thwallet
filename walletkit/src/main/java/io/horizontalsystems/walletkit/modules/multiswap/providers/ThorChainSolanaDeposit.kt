package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.bitcoincore.crypto.Base58
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Local wire-format builder and strict validator for Solana `thorchain_deposit` transactions.
 *
 * Live `api.thorchain.org/v3/preview` returns `delivery: { kind: "cosmos_memo" }` with no
 * `unsignedTx` for `SOL.SOL`, so the wallet constructs a Legacy wire Solana `VersionedTransaction`
 * (SystemProgram `Transfer` + SPL Memo v2) with a placeholder blockhash and 64-byte zero signature
 * slot that `SolanaKit.estimateFee` and `SolanaKit.sendRawTransaction` (which refreshes
 * `recentBlockhash` when `requiredSignatures <= 1`) consume directly.
 *
 * Both locally built and server-built (`kind == "solana"`) vault deposits MUST pass
 * [validateSolanaVaultDeposit] before signing.
 */
object ThorChainSolanaDeposit {
    const val SYSTEM_PROGRAM = "11111111111111111111111111111111"
    const val MEMO_V1_PROGRAM = "Memo1UhkJRfHyvLMcVucJwxXeuD728EqVDDwQDxFMNo"
    const val MEMO_V2_PROGRAM = "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"
    const val COMPUTE_BUDGET_PROGRAM = "ComputeBudget111111111111111111111111111111"

    /** SPL Memo v2 UTF-8 payload cap enforced on-chain. */
    const val MAX_MEMO_BYTES = 566

    /** Solana network packet MTU cap for a serialized transaction. */
    const val MAX_TX_BYTES = 1232

    /** Maximum Solana compute unit limit per transaction. */
    const val MAX_COMPUTE_UNIT_LIMIT = 1_400_000L

    /** Maximum total priority fee allowed on a server-built vault deposit (0.1 SOL). */
    const val MAX_PRIORITY_FEE_LAMPORTS = 100_000_000L

    private const val SOL_DECIMALS = 9
    private const val MICRO_LAMPORTS_PER_LAMPORT = 1_000_000L
    private const val SYSTEM_TRANSFER_DISCRIMINATOR = 2
    private const val SYSTEM_TRANSFER_DATA_LENGTH = 12
    private const val COMPUTE_BUDGET_SET_LIMIT_DISCRIMINATOR = 2
    private const val COMPUTE_BUDGET_SET_PRICE_DISCRIMINATOR = 3

    private val RESERVED_PROGRAMS = setOf(
        SYSTEM_PROGRAM,
        MEMO_V1_PROGRAM,
        MEMO_V2_PROGRAM,
        COMPUTE_BUDGET_PROGRAM,
    )

    private val SYSTEM_PROGRAM_BYTES = ByteArray(32)
    private val MEMO_V2_PROGRAM_BYTES = decodePubkey(MEMO_V2_PROGRAM, "MemoV2 program")

    /**
     * Builds a wire-format Legacy Solana `VersionedTransaction` paying [amountIn] native SOL from
     * [sourceAddress] to `execution.inboundAddress` with an SPL Memo v2 instruction carrying
     * `execution.memo`.
     */
    fun buildSolanaVaultDepositTransaction(
        sourceAddress: String,
        execution: Execution,
        tokenIn: Token,
        amountIn: BigDecimal,
    ): ByteArray {
        requireNativeSolDeposit(execution, tokenIn)
        val inboundAddress = execution.resolvedDepositAddress()
            ?: throw IllegalStateException("No Solana vault deposit address")
        val sourceKey = decodePubkey(sourceAddress, "sourceAddress")
        val inboundKey = decodePubkey(inboundAddress, "inboundAddress")
        if (sourceAddress == inboundAddress) {
            throw IllegalStateException("Solana vault inboundAddress matches sourceAddress")
        }
        if (sourceAddress in RESERVED_PROGRAMS || inboundAddress in RESERVED_PROGRAMS) {
            throw IllegalStateException("Solana vault deposit account conflicts with a program id")
        }

        val lamports = exactLamports(amountIn, tokenIn)
        val memoBytes = requireMemoBytes(execution)

        val out = ByteArrayOutputStream(256 + memoBytes.size)
        // Wire transaction prefix: 1 signature slot (64 zero bytes) for the fee payer.
        writeShortVec(out, 1)
        out.write(ByteArray(64))

        // Legacy message header: 1 required signature, 0 readonly signed, 2 readonly unsigned
        // (SystemProgram + MemoV2).
        out.write(1)
        out.write(0)
        out.write(2)

        // Static account keys: [sourceAddress, inboundAddress, SystemProgram, MemoV2].
        writeShortVec(out, 4)
        out.write(sourceKey)
        out.write(inboundKey)
        out.write(SYSTEM_PROGRAM_BYTES)
        out.write(MEMO_V2_PROGRAM_BYTES)

        // Placeholder recent blockhash (32 zero bytes = 11111111111111111111111111111111);
        // SolanaKit.sendRawTransaction replaces this with a fresh finalized blockhash pre-signing.
        out.write(ByteArray(32))

        // 2 instructions: SystemProgram.Transfer + MemoV2.
        writeShortVec(out, 2)

        // Instruction 0: SystemProgram Transfer(from = 0, to = 1, lamports)
        out.write(2) // programIdIndex -> SystemProgram
        writeShortVec(out, 2)
        out.write(0) // from: sourceAddress
        out.write(1) // to: inboundAddress
        writeShortVec(out, SYSTEM_TRANSFER_DATA_LENGTH)
        writeU32LE(out, SYSTEM_TRANSFER_DISCRIMINATOR)
        writeU64LE(out, lamports)

        // Instruction 1: SPL Memo v2 (signer = 0, data = UTF-8 memo)
        out.write(3) // programIdIndex -> MemoV2
        writeShortVec(out, 1)
        out.write(0) // signer: sourceAddress
        writeShortVec(out, memoBytes.size)
        out.write(memoBytes)

        val bytes = out.toByteArray()
        if (bytes.size > MAX_TX_BYTES) {
            throw IllegalStateException("Solana vault deposit transaction exceeds $MAX_TX_BYTES bytes")
        }
        return bytes
    }

    /**
     * Strictly validates a serialized Legacy or Versioned V0 Solana `VersionedTransaction` for a
     * `thorchain_deposit` native SOL sell. Refuses Address Lookup Tables, multi-signer headers,
     * wrong fee payer, unexpected programs/instructions, duplicate/extra transfers or memos, and
     * mismatched vault, amount, or memo.
     */
    fun validateSolanaVaultDeposit(
        rawTransaction: ByteArray,
        sourceAddress: String,
        execution: Execution,
        tokenIn: Token,
        amountIn: BigDecimal,
    ) {
        requireNativeSolDeposit(execution, tokenIn)
        if (rawTransaction.isEmpty() || rawTransaction.size > MAX_TX_BYTES) {
            throw IllegalStateException("Solana vault deposit transaction size out of range")
        }
        val inboundAddress = execution.resolvedDepositAddress()
            ?: throw IllegalStateException("No Solana vault deposit address")
        decodePubkey(sourceAddress, "sourceAddress")
        decodePubkey(inboundAddress, "inboundAddress")
        if (sourceAddress == inboundAddress) {
            throw IllegalStateException("Solana vault inboundAddress matches sourceAddress")
        }
        val expectedLamports = BigInteger.valueOf(exactLamports(amountIn, tokenIn))
        val expectedMemoBytes = requireMemoBytes(execution)
        val expectedMemo = execution.memo!!

        val reader = WireReader(rawTransaction)
        val signatureCount = reader.readShortVec()
        if (signatureCount != 1) {
            throw IllegalStateException("Solana vault deposit must require exactly 1 signature")
        }
        reader.skip(signatureCount * 64)

        val firstMessageByte = reader.peekByte()
        val versioned = (firstMessageByte and 0x80) != 0
        if (versioned) {
            val version = reader.readByte() and 0x7F
            if (version != 0) {
                throw IllegalStateException("Unsupported Solana transaction message version: $version")
            }
        }

        val numRequiredSignatures = reader.readByte()
        val numReadonlySignedAccounts = reader.readByte()
        val numReadonlyUnsignedAccounts = reader.readByte()
        if (numRequiredSignatures != 1 || numReadonlySignedAccounts != 0) {
            throw IllegalStateException("Solana vault deposit header must have exactly 1 writable signer")
        }

        val accountCount = reader.readShortVec()
        if (accountCount < 3 || numRequiredSignatures + numReadonlyUnsignedAccounts > accountCount) {
            throw IllegalStateException("Solana vault deposit account table is malformed")
        }
        val accountKeys = List(accountCount) {
            Base58.encode(reader.readBytes(32))
        }
        if (accountKeys.toSet().size != accountKeys.size) {
            throw IllegalStateException("Solana vault deposit contains duplicate account keys")
        }
        if (accountKeys[0] != sourceAddress) {
            throw IllegalStateException("Solana vault deposit fee payer does not match sourceAddress")
        }
        val firstReadonlyUnsignedIndex = accountCount - numReadonlyUnsignedAccounts
        if (firstReadonlyUnsignedIndex != 2 || accountKeys[1] != inboundAddress) {
            throw IllegalStateException("Solana vault deposit writable unsigned accounts must contain only inboundAddress")
        }
        val allowedAccounts = setOf(
            sourceAddress,
            inboundAddress,
            SYSTEM_PROGRAM,
            MEMO_V1_PROGRAM,
            MEMO_V2_PROGRAM,
            COMPUTE_BUDGET_PROGRAM,
        )
        for (key in accountKeys) {
            if (key !in allowedAccounts) {
                throw IllegalStateException("Solana vault deposit includes unexpected account: $key")
            }
        }

        // recentBlockhash (32 bytes)
        reader.skip(32)

        val instructionCount = reader.readShortVec()
        if (instructionCount < 2) {
            throw IllegalStateException("Solana vault deposit must contain transfer and memo instructions")
        }

        val instructions = List(instructionCount) {
            val programIndex = reader.readByte()
            if (programIndex !in accountKeys.indices) {
                throw IllegalStateException("Solana vault deposit instruction program index out of range")
            }
            val ixAccountCount = reader.readShortVec()
            val ixAccounts = IntArray(ixAccountCount) {
                val accountIndex = reader.readByte()
                if (accountIndex !in accountKeys.indices) {
                    throw IllegalStateException("Solana vault deposit instruction account index out of range")
                }
                accountIndex
            }
            val dataLen = reader.readShortVec()
            val data = reader.readBytes(dataLen)
            CompiledInstruction(accountKeys[programIndex], ixAccounts, data)
        }

        if (versioned) {
            val addressTableLookupCount = reader.readShortVec()
            if (addressTableLookupCount != 0) {
                throw IllegalStateException("Solana vault deposit must not use Address Lookup Tables")
            }
        }
        if (reader.remaining != 0) {
            throw IllegalStateException("Solana vault deposit contains trailing bytes")
        }

        var transferCount = 0
        var memoCount = 0
        var computeUnitLimit: Long? = null
        var computeUnitPriceMicroLamports: Long? = null

        for (ix in instructions) {
            when (ix.programId) {
                COMPUTE_BUDGET_PROGRAM -> {
                    val (limit, price) = parseComputeBudgetInstruction(ix)
                    if (limit != null) {
                        if (computeUnitLimit != null) {
                            throw IllegalStateException("Duplicate SetComputeUnitLimit instruction in Solana vault deposit")
                        }
                        computeUnitLimit = limit
                    }
                    if (price != null) {
                        if (computeUnitPriceMicroLamports != null) {
                            throw IllegalStateException("Duplicate SetComputeUnitPrice instruction in Solana vault deposit")
                        }
                        computeUnitPriceMicroLamports = price
                    }
                }

                SYSTEM_PROGRAM -> {
                    if (ix.data.size != SYSTEM_TRANSFER_DATA_LENGTH) {
                        throw IllegalStateException("Unexpected SystemProgram instruction length in Solana vault deposit")
                    }
                    val discriminator = readU32LE(ix.data, 0)
                    if (discriminator != SYSTEM_TRANSFER_DISCRIMINATOR) {
                        throw IllegalStateException("Unexpected SystemProgram instruction discriminator: $discriminator")
                    }
                    if (ix.accountIndices.size != 2) {
                        throw IllegalStateException("SystemProgram Transfer must reference exactly 2 accounts")
                    }
                    val fromIndex = ix.accountIndices[0]
                    val toIndex = ix.accountIndices[1]
                    if (accountKeys[fromIndex] != sourceAddress) {
                        throw IllegalStateException("Solana vault deposit transfer source does not match sourceAddress")
                    }
                    if (accountKeys[toIndex] != inboundAddress) {
                        throw IllegalStateException("Solana vault deposit pays a different vault")
                    }
                    if (toIndex >= firstReadonlyUnsignedIndex) {
                        throw IllegalStateException("Solana vault deposit recipient account is not writable")
                    }
                    val lamports = readU64LE(ix.data, 4)
                    if (lamports != expectedLamports) {
                        throw IllegalStateException("Solana vault deposit transfers a different amount")
                    }
                    transferCount++
                }

                MEMO_V1_PROGRAM, MEMO_V2_PROGRAM -> {
                    if (ix.data.isEmpty() || ix.data.size > MAX_MEMO_BYTES) {
                        throw IllegalStateException("Solana vault deposit memo length out of range")
                    }
                    for (accountIndex in ix.accountIndices) {
                        if (accountKeys[accountIndex] != sourceAddress) {
                            throw IllegalStateException("Solana vault deposit memo references unexpected account")
                        }
                    }
                    val decodedMemo = decodeStrictUtf8(ix.data)
                    if (!ix.data.contentEquals(expectedMemoBytes) || decodedMemo != expectedMemo) {
                        throw IllegalStateException("Solana vault deposit carries a different memo")
                    }
                    memoCount++
                }

                else -> throw IllegalStateException("Unexpected program in Solana vault deposit: ${ix.programId}")
            }
        }

        if (computeUnitPriceMicroLamports != null) {
            val limit = computeUnitLimit
                ?: throw IllegalStateException("SetComputeUnitPrice requires SetComputeUnitLimit in Solana vault deposit")
            val microTotal = BigInteger.valueOf(limit).multiply(BigInteger.valueOf(computeUnitPriceMicroLamports))
            val priorityFeeLamports = microTotal
                .add(BigInteger.valueOf(MICRO_LAMPORTS_PER_LAMPORT - 1L))
                .divide(BigInteger.valueOf(MICRO_LAMPORTS_PER_LAMPORT))
            if (priorityFeeLamports > BigInteger.valueOf(MAX_PRIORITY_FEE_LAMPORTS)) {
                throw IllegalStateException("Solana vault deposit priority fee exceeds safety cap")
            }
        }

        if (transferCount != 1) {
            throw IllegalStateException("Solana vault deposit must contain exactly 1 SystemProgram Transfer")
        }
        if (memoCount != 1) {
            throw IllegalStateException("Solana vault deposit must contain exactly 1 Memo instruction")
        }
    }

    /**
     * Parses a ComputeBudget instruction, returning `(computeUnitLimit, computeUnitPriceMicroLamports)`.
     *
     * Only `SetComputeUnitLimit` (disc 2) and `SetComputeUnitPrice` (disc 3) are permitted because
     * `sol4k`'s fee calculation ignores deprecated `RequestUnits` (0) and expects the exact pair
     * `(limit, price)` with a non-negative signed 64-bit price.
     */
    private fun parseComputeBudgetInstruction(ix: CompiledInstruction): Pair<Long?, Long?> {
        if (ix.accountIndices.isNotEmpty() || ix.data.isEmpty()) {
            throw IllegalStateException("Malformed ComputeBudget instruction in Solana vault deposit")
        }
        val discriminator = ix.data[0].toInt() and 0xFF
        return when (discriminator) {
            COMPUTE_BUDGET_SET_LIMIT_DISCRIMINATOR -> {
                if (ix.data.size != 5) {
                    throw IllegalStateException("Malformed SetComputeUnitLimit instruction length")
                }
                val limit = readU32LE(ix.data, 1).toLong() and 0xFFFFFFFFL
                if (limit !in 1L..MAX_COMPUTE_UNIT_LIMIT) {
                    throw IllegalStateException("Solana SetComputeUnitLimit out of range: $limit")
                }
                limit to null
            }

            COMPUTE_BUDGET_SET_PRICE_DISCRIMINATOR -> {
                if (ix.data.size != 9) {
                    throw IllegalStateException("Malformed SetComputeUnitPrice instruction length")
                }
                val price = readU64LE(ix.data, 1)
                if (price > BigInteger.valueOf(Long.MAX_VALUE)) {
                    throw IllegalStateException("Solana SetComputeUnitPrice overflows signed 64-bit integer")
                }
                null to price.longValueExact()
            }

            else -> throw IllegalStateException("Disallowed ComputeBudget instruction discriminator: $discriminator")
        }
    }

    private fun requireNativeSolDeposit(execution: Execution, tokenIn: Token) {
        if (execution.method != ThorChainDepositRoute.METHOD) {
            throw IllegalStateException("Not a THORChain vault deposit")
        }
        if (tokenIn.blockchainType != BlockchainType.Solana || tokenIn.type != TokenType.Native) {
            throw IllegalStateException("Only native SOL is supported for THORChain vault deposits")
        }
    }

    private fun requireMemoBytes(execution: Execution): ByteArray {
        val memo = execution.memo?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No THORChain deposit memo")
        val bytes = memo.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_MEMO_BYTES) {
            throw IllegalStateException("Solana THORChain deposit memo exceeds $MAX_MEMO_BYTES UTF-8 bytes")
        }
        return bytes
    }

    private fun exactLamports(amountIn: BigDecimal, tokenIn: Token): Long {
        if (tokenIn.decimals != SOL_DECIMALS) {
            throw IllegalStateException("Unexpected SOL decimals: ${tokenIn.decimals}")
        }
        if (amountIn <= BigDecimal.ZERO) {
            throw IllegalStateException("Solana vault deposit amount must be positive")
        }
        val raw = try {
            amountIn.movePointRight(tokenIn.decimals).toBigIntegerExact()
        } catch (e: ArithmeticException) {
            throw IllegalStateException("Amount has more decimals than the token", e)
        }
        if (raw <= BigInteger.ZERO || raw > BigInteger.valueOf(Long.MAX_VALUE)) {
            throw IllegalStateException("Solana vault deposit lamports out of range")
        }
        return raw.longValueExact()
    }

    private fun decodePubkey(address: String, label: String): ByteArray {
        if (address.isBlank() || address != address.trim()) {
            throw IllegalStateException("Invalid Solana $label")
        }
        val bytes = try {
            Base58.decode(address)
        } catch (e: Throwable) {
            throw IllegalStateException("Invalid base58 Solana $label", e)
        }
        if (bytes.size != 32 || Base58.encode(bytes) != address) {
            throw IllegalStateException("Invalid 32-byte Solana $label")
        }
        return bytes
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        throw IllegalStateException("Solana vault deposit memo is not valid UTF-8", e)
    }

    private fun writeShortVec(out: ByteArrayOutputStream, value: Int) {
        require(value in 0..0xFFFF) { "shortvec out of range: $value" }
        var remaining = value
        while (true) {
            var elem = remaining and 0x7F
            remaining = remaining ushr 7
            if (remaining == 0) {
                out.write(elem)
                break
            } else {
                elem = elem or 0x80
                out.write(elem)
            }
        }
    }

    private fun writeU32LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeU64LE(out: ByteArrayOutputStream, value: Long) {
        for (i in 0 until 8) {
            out.write(((value ushr (i * 8)) and 0xFFL).toInt())
        }
    }

    private fun readU32LE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun readU64LE(data: ByteArray, offset: Int): BigInteger {
        var value = BigInteger.ZERO
        for (i in 0 until 8) {
            value = value.or(BigInteger.valueOf(data[offset + i].toLong() and 0xFFL).shiftLeft(i * 8))
        }
        return value
    }

    private class CompiledInstruction(
        val programId: String,
        val accountIndices: IntArray,
        val data: ByteArray,
    )

    private class WireReader(private val bytes: ByteArray) {
        private var offset = 0
        val remaining: Int get() = bytes.size - offset

        fun peekByte(): Int {
            if (offset >= bytes.size) throw IllegalStateException("Solana transaction truncated")
            return bytes[offset].toInt() and 0xFF
        }

        fun readByte(): Int {
            if (offset >= bytes.size) throw IllegalStateException("Solana transaction truncated")
            return bytes[offset++].toInt() and 0xFF
        }

        fun readBytes(length: Int): ByteArray {
            if (length < 0 || length > remaining) throw IllegalStateException("Solana transaction truncated")
            val slice = bytes.copyOfRange(offset, offset + length)
            offset += length
            return slice
        }

        fun skip(length: Int) {
            if (length < 0 || length > remaining) throw IllegalStateException("Solana transaction truncated")
            offset += length
        }

        fun readShortVec(): Int {
            var value = 0
            var shift = 0
            var byteIndex = 0
            while (true) {
                val b = readByte()
                if (byteIndex == 2 && b > 0x03) {
                    throw IllegalStateException("Solana shortvec overflows u16")
                }
                if (byteIndex > 0 && b == 0) {
                    throw IllegalStateException("Non-canonical Solana shortvec encoding")
                }
                value = value or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                byteIndex++
                if (byteIndex >= 3) {
                    throw IllegalStateException("Solana shortvec exceeds 3 bytes")
                }
                shift += 7
            }
            if (value > remaining) {
                throw IllegalStateException("Solana shortvec length exceeds remaining bytes")
            }
            return value
        }
    }
}
