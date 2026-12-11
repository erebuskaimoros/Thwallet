package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.JsonParser
import io.horizontalsystems.bitcoincore.crypto.Base58
import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Attachment
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Delivery
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Route
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.SignableTx
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

class ThorChainXrpSolTronDepositTest {

    private val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:240909/0/2"

    private val xrpNative = Token(
        coin = Coin("ripple", "XRP", "XRP"),
        blockchain = Blockchain(BlockchainType.Xrp, "XRP Ledger", null),
        type = TokenType.Native,
        decimals = 6,
    )
    private val xrpIssued = Token(
        coin = Coin("rlusd", "RLUSD", "RLUSD"),
        blockchain = Blockchain(BlockchainType.Xrp, "XRP Ledger", null),
        type = TokenType.XrpAsset("RLUSD", "rMxCKbEDwqr76QuheSUMdEGf4B9xJ8m5De"),
        decimals = 6,
    )
    private val solNative = Token(
        coin = Coin("solana", "Solana", "SOL"),
        blockchain = Blockchain(BlockchainType.Solana, "Solana", null),
        type = TokenType.Native,
        decimals = 9,
    )
    private val solSpl = Token(
        coin = Coin("usdc-sol", "USD Coin", "USDC"),
        blockchain = Blockchain(BlockchainType.Solana, "Solana", null),
        type = TokenType.Spl("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"),
        decimals = 6,
    )
    private val tronNative = Token(
        coin = Coin("tron", "TRON", "TRX"),
        blockchain = Blockchain(BlockchainType.Tron, "TRON", null),
        type = TokenType.Native,
        decimals = 6,
    )
    private val tronUsdt = Token(
        coin = Coin("usdt-tron", "Tether", "USDT"),
        blockchain = Blockchain(BlockchainType.Tron, "TRON", null),
        type = TokenType.Eip20("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"),
        decimals = 6,
    )

    private val thorProvider = USwapProvider(
        provider = UProvider.ThorChain,
        supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainDepositSource,
    )

    private fun route(execution: Execution) = Route(
        sellAsset = null,
        buyAsset = null,
        expectedBuyAmount = BigDecimal("0.01"),
        minBuyAmount = BigDecimal("0.0099"),
        estimatedTime = null,
        approvalSpender = null,
        execution = execution,
        uuid = null,
    )

    private fun vaultExecution(
        chain: String,
        inboundAddress: String?,
        memo: String? = this.memo,
        delivery: Delivery? = Delivery(kind = "cosmos_memo", router = null, approval = null, shieldedMemoAddress = null, unsignedTx = null),
    ) = Execution(
        method = ThorChainDepositRoute.METHOD,
        chain = chain,
        transactions = null,
        approval = null,
        depositAddress = null,
        amount = null,
        asset = null,
        attachment = null,
        unsignedTx = null,
        protocol = "THORCHAIN",
        inboundAddress = inboundAddress,
        memo = memo,
        delivery = delivery,
    )

    // =========================================================================
    // 1. XRP THORCHAIN Sells
    // =========================================================================

    @Test
    fun `xrp thorchain_deposit builds SendTransactionData Xrp with memo and null destinationTag and shows depositMemo`() {
        val vault = "rUJURXHxYA5L1QmPSMyQYvy8DoCZHC8oqp"
        val exec = vaultExecution(chain = "XRP", inboundAddress = vault, memo = memo)
        val txData = thorProvider.getSendTransactionData(xrpNative, BigDecimal("200"), route(exec)) as SendTransactionData.Xrp

        assertEquals(vault, txData.address)
        assertEquals(BigDecimal("200"), txData.amount)
        assertNull(txData.destinationTag)
        assertEquals(memo, txData.memo)

        // Display depositMemo is shown on XRP thorchain_deposit, hidden on XRP transfer
        assertEquals(memo, USwapProvider.resolveDisplayDepositMemo(exec, BlockchainType.Xrp))

        val transferExec = Execution(
            method = "transfer",
            chain = "ripple",
            transactions = null,
            approval = null,
            depositAddress = vault,
            amount = "200",
            asset = "XRP.XRP",
            attachment = Attachment("destination_tag", "12345"),
            unsignedTx = null,
            protocol = null,
            inboundAddress = null,
            memo = null,
            delivery = null,
        )
        assertNull(USwapProvider.resolveDisplayDepositMemo(transferExec, BlockchainType.Xrp))
        val transferData = thorProvider.getSendTransactionData(xrpNative, BigDecimal("200"), route(transferExec)) as SendTransactionData.Xrp
        assertEquals(12345L, transferData.destinationTag)
        assertNull(transferData.memo)
    }

    @Test
    fun `xrp transfer still rejects text attachment`() {
        val transferWithText = Execution(
            method = "transfer",
            chain = "ripple",
            transactions = null,
            approval = null,
            depositAddress = "rUJURXHxYA5L1QmPSMyQYvy8DoCZHC8oqp",
            amount = "10",
            asset = "XRP.XRP",
            attachment = Attachment("text", "order-42"),
            unsignedTx = null,
            protocol = null,
            inboundAddress = null,
            memo = null,
            delivery = null,
        )
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpNative, BigDecimal("10"), route(transferWithText))
        }
    }

    @Test
    fun `xrp thorchain_deposit rejects blank memo, oversized memo, missing vault, and non-native XRP tokens`() {
        val vault = "rUJURXHxYA5L1QmPSMyQYvy8DoCZHC8oqp"

        // Exact XRPL 1024-byte Memos cap boundary: 999 UTF-8 bytes fits (1024B serialized), 1000 does not (1025B)
        assertEquals(1024, ThorChainDepositRoute.xrpSerializedMemosBytes(999))
        assertEquals(1025, ThorChainDepositRoute.xrpSerializedMemosBytes(1000))
        val maxFitMemo = "a".repeat(999)
        val fitData = thorProvider.getSendTransactionData(xrpNative, BigDecimal("50"), route(vaultExecution("XRP", vault, maxFitMemo))) as SendTransactionData.Xrp
        assertEquals(maxFitMemo, fitData.memo)

        // 1000 bytes -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpNative, BigDecimal("50"), route(vaultExecution("XRP", vault, "a".repeat(1000))))
        }
        // Blank / null memo -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpNative, BigDecimal("50"), route(vaultExecution("XRP", vault, "   ")))
        }
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpNative, BigDecimal("50"), route(vaultExecution("XRP", vault, null)))
        }
        // Missing vault -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpNative, BigDecimal("50"), route(vaultExecution("XRP", "", memo)))
        }
        // Non-native XRP issued token -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(xrpIssued, BigDecimal("50"), route(vaultExecution("XRP", vault, memo)))
        }
        // X-address (embeds hidden DestinationTag) -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(
                xrpNative,
                BigDecimal("50"),
                route(vaultExecution("XRP", "XV5sbjUmgPpvXv4ixFWZ5ptAYZ6PD28Sq49uo34VyjnmK5H", memo)),
            )
        }
        // Whitespace-padded classic address -> rejected
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(
                xrpNative,
                BigDecimal("50"),
                route(vaultExecution("XRP", " $vault ", memo)),
            )
        }
    }

    // =========================================================================
    // 2. SOL THORCHAIN Sells (Builder + Strict Validator)
    // =========================================================================

    private val solSource = Base58.encode(ByteArray(32) { (it + 1).toByte() })
    private val solVault = "4yGL3J4qDFVZLtEWq9ah2VJqNE8UpuxzzowhpW8Hkg6i"
    private val solAttacker = Base58.encode(ByteArray(32) { (0x90 + it).toByte() })

    @Test
    fun `sol thorchain_deposit builds local Legacy wire tx when unsignedTx is null and passes strict validator`() {
        val exec = vaultExecution(chain = "SOL", inboundAddress = solVault, memo = memo)
        val txData = thorProvider.getSendTransactionData(
            tokenIn = solNative,
            amountIn = BigDecimal("2"),
            bestRoute = route(exec),
            sourceAddress = solSource,
        ) as SendTransactionData.Solana.WithRawTransaction

        assertEquals(BigDecimal("2"), txData.amount)
        assertNotNull(txData.rawTransaction)
        ThorChainSolanaDeposit.validateSolanaVaultDeposit(
            rawTransaction = txData.rawTransaction,
            sourceAddress = solSource,
            execution = exec,
            tokenIn = solNative,
            amountIn = BigDecimal("2"),
        )
    }

    @Test
    fun `sol strict validator accepts valid server-built Legacy and V0 txs with ComputeBudget and Memo v1 or v2`() {
        val amount = BigDecimal("1.5")
        val lamports = 1_500_000_000L
        val exec = vaultExecution(chain = "SOL", inboundAddress = solVault, memo = memo)

        // V0 tx with 0 ALTs, ComputeBudget SetComputeUnitLimit + SetComputeUnitPrice, SystemTransfer, Memo v1
        val v0Bytes = buildCustomSolanaTx(
            versionedV0 = true,
            accountKeys = listOf(
                solSource,
                solVault,
                ThorChainSolanaDeposit.COMPUTE_BUDGET_PROGRAM,
                ThorChainSolanaDeposit.SYSTEM_PROGRAM,
                ThorChainSolanaDeposit.MEMO_V1_PROGRAM,
            ),
            numReadonlyUnsigned = 3,
            instructions = listOf(
                SolIx(2, intArrayOf(), byteArrayOf(2, 0x40, 0x0D, 0x03, 0x00)), // SetComputeUnitLimit(200_000)
                SolIx(2, intArrayOf(), byteArrayOf(3, 0xE8.toByte(), 0x03, 0, 0, 0, 0, 0, 0)), // SetComputeUnitPrice(1000)
                SolIx(3, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(4, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
            altCount = 0,
        )
        ThorChainSolanaDeposit.validateSolanaVaultDeposit(v0Bytes, solSource, exec, solNative, amount)

        // Also verified end-to-end through USwapProvider when delivery.unsignedTx kind == "solana" is supplied
        val serverExec = exec.copy(
            delivery = Delivery(
                kind = "cosmos_memo",
                router = null,
                approval = null,
                shieldedMemoAddress = null,
                unsignedTx = SignableTx(
                    kind = "solana",
                    to = null,
                    from = null,
                    value = null,
                    data = null,
                    gas = null,
                    gasPrice = null,
                    psbt = null,
                    message = Base64.getEncoder().encodeToString(v0Bytes),
                    xdr = null,
                    tx = null,
                ),
            )
        )
        val serverTxData = thorProvider.getSendTransactionData(solNative, amount, route(serverExec), solSource) as SendTransactionData.Solana.WithRawTransaction
        assertEquals(amount, serverTxData.amount)
    }

    @Test
    fun `sol strict validator rejects ALT, extra instructions, wrong payer, wrong vault, wrong amount, wrong memo, and wrong program`() {
        val amount = BigDecimal("2")
        val lamports = 2_000_000_000L
        val exec = vaultExecution(chain = "SOL", inboundAddress = solVault, memo = memo)
        val baseKeys = listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM)

        // 1. Address Lookup Table present -> rejected
        val withAlt = buildCustomSolanaTx(
            versionedV0 = true,
            accountKeys = baseKeys,
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
            altCount = 1,
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(withAlt, solSource, exec, solNative, amount)
        }

        // 2. Extra transfer instruction draining funds -> rejected
        val withExtraTransfer = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = listOf(solSource, solVault, solAttacker, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(3, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(3, intArrayOf(0, 2), systemTransferData(1_000_000L)),
                SolIx(4, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(withExtraTransfer, solSource, exec, solNative, amount)
        }

        // 3. Wrong fee payer (accountKeys[0] != sourceAddress) -> rejected
        val wrongFeePayer = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = listOf(solAttacker, solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(3, intArrayOf(1, 2), systemTransferData(lamports)),
                SolIx(4, intArrayOf(1), memo.toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(wrongFeePayer, solSource, exec, solNative, amount)
        }

        // 4. Wrong vault recipient -> rejected
        val wrongVault = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = listOf(solSource, solAttacker, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(wrongVault, solSource, exec, solNative, amount)
        }

        // 5. Wrong amount -> rejected
        val wrongAmount = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = baseKeys,
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(2, intArrayOf(0, 1), systemTransferData(lamports + 1L)),
                SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(wrongAmount, solSource, exec, solNative, amount)
        }

        // 6. Wrong memo -> rejected
        val wrongMemo = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = baseKeys,
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(3, intArrayOf(0), "=:b:bc1qattacker:0/0/0".toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(wrongMemo, solSource, exec, solNative, amount)
        }

        // 7. Unknown/disallowed program (e.g. SPL Token) -> rejected
        val splTokenProgram = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        val unknownProgram = buildCustomSolanaTx(
            versionedV0 = false,
            accountKeys = listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM, splTokenProgram),
            numReadonlyUnsigned = 3,
            instructions = listOf(
                SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)),
                SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
                SolIx(4, intArrayOf(0), byteArrayOf(4, 1, 0, 0, 0, 0, 0, 0, 0)), // Approve
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(unknownProgram, solSource, exec, solNative, amount)
        }

        // 8. Non-native SPL token sell refused by builder & validator
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(solSource, exec, solSpl, BigDecimal("10"))
        }

        // 9. Oversized memo (> 566 bytes) refused by builder
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(
                solSource,
                vaultExecution("SOL", solVault, "m".repeat(ThorChainSolanaDeposit.MAX_MEMO_BYTES + 1)),
                solNative,
                amount,
            )
        }

        // 10. Multi-signer header (numRequiredSignatures = 2) -> rejected
        val multiSigner = buildCustomSolanaTx(
            versionedV0 = false,
            signatureCount = 2,
            numRequiredSignatures = 2,
            accountKeys = listOf(solSource, solAttacker, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(
                SolIx(3, intArrayOf(0, 2), systemTransferData(lamports)),
                SolIx(4, intArrayOf(0), memo.toByteArray(Charsets.UTF_8)),
            ),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(multiSigner, solSource, exec, solNative, amount)
        }
    }

    @Test
    fun `sol builder and validator reject ComputeBudget abuse, extra accounts, malformed wire encodings, self-send, and lamport overflow`() {
        val amount = BigDecimal("2")
        val lamports = 2_000_000_000L
        val exec = vaultExecution(chain = "SOL", inboundAddress = solVault, memo = memo)
        val cbKeys = listOf(
            solSource,
            solVault,
            ThorChainSolanaDeposit.COMPUTE_BUDGET_PROGRAM,
            ThorChainSolanaDeposit.SYSTEM_PROGRAM,
            ThorChainSolanaDeposit.MEMO_V2_PROGRAM,
        )
        val validLimitIx = SolIx(2, intArrayOf(), computeBudgetU32(2, 200_000L))
        val validPriceIx = SolIx(2, intArrayOf(), computeBudgetU64(3, BigInteger.valueOf(5_000L)))
        val transferIx = SolIx(3, intArrayOf(0, 1), systemTransferData(lamports))
        val memoIx = SolIx(4, intArrayOf(0), memo.toByteArray(Charsets.UTF_8))

        // Valid ComputeBudget pair within cap passes
        val validCb = buildCustomSolanaTx(false, cbKeys, 3, listOf(validLimitIx, validPriceIx, transferIx, memoIx))
        ThorChainSolanaDeposit.validateSolanaVaultDeposit(validCb, solSource, exec, solNative, amount)

        // ComputeBudget RequestUnitsDeprecated (disc 0) -> rejected
        val cbDisc0 = buildCustomSolanaTx(false, cbKeys, 3, listOf(SolIx(2, intArrayOf(), byteArrayOf(0, 1, 0, 0, 0, 1, 0, 0, 0)), transferIx, memoIx))
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(cbDisc0, solSource, exec, solNative, amount)
        }

        // ComputeBudget RequestHeapFrame (disc 1) & SetLoadedAccountsDataSizeLimit (disc 4) -> rejected
        for (disallowed in listOf(1, 4)) {
            val tx = buildCustomSolanaTx(false, cbKeys, 3, listOf(SolIx(2, intArrayOf(), computeBudgetU32(disallowed, 4096L)), transferIx, memoIx))
            assertThrows(IllegalStateException::class.java) {
                ThorChainSolanaDeposit.validateSolanaVaultDeposit(tx, solSource, exec, solNative, amount)
            }
        }

        // Lone SetComputeUnitPrice without SetComputeUnitLimit (sol4k fee-spoofing) -> rejected
        val lonePrice = buildCustomSolanaTx(false, cbKeys, 3, listOf(validPriceIx, transferIx, memoIx))
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(lonePrice, solSource, exec, solNative, amount)
        }

        // 3 ComputeBudget instructions (duplicate SetComputeUnitLimit -> sol4k returns 0 fee) -> rejected
        val threeCb = buildCustomSolanaTx(false, cbKeys, 3, listOf(validLimitIx, validLimitIx, validPriceIx, transferIx, memoIx))
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(threeCb, solSource, exec, solNative, amount)
        }

        // Priority fee exceeding 0.1 SOL safety cap (200_000 CU * 1_000_000_000 micro-lamports/CU = 0.2 SOL) -> rejected
        val hugeFee = buildCustomSolanaTx(
            false,
            cbKeys,
            3,
            listOf(validLimitIx, SolIx(2, intArrayOf(), computeBudgetU64(3, BigInteger.valueOf(1_000_000_000L))), transferIx, memoIx),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(hugeFee, solSource, exec, solNative, amount)
        }

        // MSB-set u64 SetComputeUnitPrice (wraps negative in sol4k signed Long) -> rejected
        val msbPrice = BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(1000L))
        val msbFeeTx = buildCustomSolanaTx(
            false,
            cbKeys,
            3,
            listOf(validLimitIx, SolIx(2, intArrayOf(), computeBudgetU64(3, msbPrice)), transferIx, memoIx),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(msbFeeTx, solSource, exec, solNative, amount)
        }

        // Extra unreferenced writable account -> rejected
        val extraWritable = buildCustomSolanaTx(
            false,
            listOf(solSource, solVault, solAttacker, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2, // solAttacker at index 2 is writable!
            instructions = listOf(transferIx, memoIx),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(extraWritable, solSource, exec, solNative, amount)
        }

        // Extra unreferenced readonly account outside allowlist -> rejected
        val extraReadonly = buildCustomSolanaTx(
            false,
            listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM, solAttacker),
            numReadonlyUnsigned = 3,
            instructions = listOf(SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)), SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8))),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(extraReadonly, solSource, exec, solNative, amount)
        }

        // Duplicate account keys -> rejected
        val duplicateKeys = buildCustomSolanaTx(
            false,
            listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM, ThorChainSolanaDeposit.SYSTEM_PROGRAM),
            numReadonlyUnsigned = 3,
            instructions = listOf(SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)), SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8))),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(duplicateKeys, solSource, exec, solNative, amount)
        }

        // signatureCount != 1 -> rejected
        val twoSigs = buildCustomSolanaTx(
            false,
            listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)), SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8))),
            signatureCount = 2,
            numRequiredSignatures = 1,
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(twoSigs, solSource, exec, solNative, amount)
        }

        // numReadonlySignedAccounts != 0 -> rejected
        val readonlyFeePayer = buildCustomSolanaTx(
            false,
            listOf(solSource, solVault, ThorChainSolanaDeposit.SYSTEM_PROGRAM, ThorChainSolanaDeposit.MEMO_V2_PROGRAM),
            numReadonlyUnsigned = 2,
            instructions = listOf(SolIx(2, intArrayOf(0, 1), systemTransferData(lamports)), SolIx(3, intArrayOf(0), memo.toByteArray(Charsets.UTF_8))),
            numReadonlySigned = 1,
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(readonlyFeePayer, solSource, exec, solNative, amount)
        }

        // Trailing bytes, truncated buffer, and non-canonical shortvec -> rejected
        val goodTx = ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(solSource, exec, solNative, amount)
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(goodTx + byteArrayOf(0x00), solSource, exec, solNative, amount)
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(goodTx.copyOf(goodTx.size - 1), solSource, exec, solNative, amount)
        }
        // Replace initial 0x01 signature count with non-canonical 2-byte shortvec [0x81, 0x00]
        val nonCanonicalShortVec = byteArrayOf(0x81.toByte(), 0x00) + goodTx.copyOfRange(1, goodTx.size)
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(nonCanonicalShortVec, solSource, exec, solNative, amount)
        }

        // Self-send (inboundAddress == sourceAddress) -> rejected by builder and validator
        val selfExec = vaultExecution("SOL", solSource, memo)
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(solSource, selfExec, solNative, amount)
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.validateSolanaVaultDeposit(goodTx, solSource, selfExec, solNative, amount)
        }

        // Lamport precision loss (10 decimals) and Long overflow -> rejected
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(solSource, exec, solNative, BigDecimal("1.0000000001"))
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(solSource, exec, solNative, BigDecimal("10000000000"))
        }
    }

    // =========================================================================
    // 3. TRON THORCHAIN Sells (Strict Protobuf + txID + JSON Validation)
    // =========================================================================

    private val tronSourceBytes = byteArrayOf(0x41) + ByteArray(20) { (0x11 + it).toByte() }
    private val tronVaultBytes = byteArrayOf(0x41) + ByteArray(20) { (0x41 + it).toByte() }
    private val tronAttackerBytes = byteArrayOf(0x41) + ByteArray(20) { (0x71 + it).toByte() }
    private val tronRouterBytes = byteArrayOf(0x41) + ByteArray(20) { (0xA1 + it).toByte() }
    private val tronUsdtBytes = ThorChainTronDeposit.normalizeTronAddressTo21Bytes("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t", "usdt")

    private val tronSourceBase58 = tronBase58Check(tronSourceBytes)
    private val tronVaultBase58 = tronBase58Check(tronVaultBytes)
    private val tronRouterBase58 = tronBase58Check(tronRouterBytes)

    @Test
    fun `tron thorchain_deposit accepts live-shaped TRON TRX TransferContract with raw_data data memo`() {
        val amountSun = 1_000_000_000L // 1000 TRX
        val txJson = buildTronTransferTxJson(
            ownerBytes = tronSourceBytes,
            toBytes = tronVaultBytes,
            amountSun = amountSun,
            memoText = memo,
        )
        val exec = tronVaultExecution(txJson = txJson)
        val txData = thorProvider.getSendTransactionData(
            tokenIn = tronNative,
            amountIn = BigDecimal("1000"),
            bestRoute = route(exec),
            sourceAddress = tronSourceBase58,
        ) as SendTransactionData.Tron.WithCreateTransaction

        assertNull(txData.tokenAmount)
        assertEquals(txJson, txData.rawTransaction)
    }

    @Test
    fun `tron thorchain_deposit accepts live-shaped TRON USDT TriggerSmartContract a9059cbb with raw_data data memo`() {
        val amountRaw = BigInteger.valueOf(200_000_000L) // 200 USDT (6 decimals)
        val calldata = encodeTrc20Transfer(tronVaultBytes.copyOfRange(1, 21), amountRaw)
        val txJson = buildTronTriggerTxJson(
            ownerBytes = tronSourceBytes,
            contractBytes = tronUsdtBytes,
            calldata = calldata,
            memoText = memo,
            omitCallValueInJson = true, // live api.thorchain.org/v3 omits call_value when 0
        )
        val exec = tronVaultExecution(txJson = txJson)
        val txData = thorProvider.getSendTransactionData(
            tokenIn = tronUsdt,
            amountIn = BigDecimal("200"),
            bestRoute = route(exec),
            sourceAddress = tronSourceBase58,
        ) as SendTransactionData.Tron.WithCreateTransaction

        assertEquals(BigDecimal("200"), txData.tokenAmount)
        assertEquals(txJson, txData.rawTransaction)
    }

    @Test
    fun `tron thorchain_deposit accepts router depositWithExpiry when delivery router is present`() {
        val amountRaw = BigInteger.valueOf(200_000_000L)
        val trc20Calldata = encodeDepositWithExpiry(
            vault20 = tronVaultBytes.copyOfRange(1, 21),
            asset20 = tronUsdtBytes.copyOfRange(1, 21),
            amount = amountRaw,
            memoText = memo,
        )
        val trc20TxJson = buildTronTriggerTxJson(
            ownerBytes = tronSourceBytes,
            contractBytes = tronRouterBytes,
            calldata = trc20Calldata,
            memoText = null,
            callValue = 0L,
        )
        val execTrc20 = tronVaultExecution(txJson = trc20TxJson, router = tronRouterBase58)
        ThorChainTronDeposit.validateTronVaultDeposit(execTrc20, tronUsdt, BigDecimal("200"), tronSourceBase58)

        // Native TRX via router depositWithExpiry (asset == zero, call_value == amountSun)
        val trxCalldata = encodeDepositWithExpiry(
            vault20 = tronVaultBytes.copyOfRange(1, 21),
            asset20 = ByteArray(20),
            amount = BigInteger.valueOf(500_000_000L),
            memoText = memo,
        )
        val trxTxJson = buildTronTriggerTxJson(
            ownerBytes = tronSourceBytes,
            contractBytes = tronRouterBytes,
            calldata = trxCalldata,
            memoText = null,
            callValue = 500_000_000L,
        )
        val execTrx = tronVaultExecution(txJson = trxTxJson, router = tronRouterBase58)
        ThorChainTronDeposit.validateTronVaultDeposit(execTrx, tronNative, BigDecimal("500"), tronSourceBase58)
    }

    @Test
    fun `tron thorchain_deposit rejects txID mismatch, protobuf vs JSON mismatch, visible true, multiple contracts, and tampered fields`() {
        val amountSun = 1_000_000_000L

        // 1. SHA256(raw_data_hex) != txID
        val badTxId = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, overrideTxId = "0".repeat(64))
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(badTxId), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 2. Protobuf-vs-JSON mismatch: JSON shows honest vault, protobuf raw_data_hex pays attacker!
        val protoToAttacker = buildTronTransferTxJson(
            ownerBytes = tronSourceBytes,
            toBytes = tronAttackerBytes,
            amountSun = amountSun,
            memoText = memo,
            jsonToBytesOverride = tronVaultBytes,
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(protoToAttacker), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 3. Protobuf-vs-JSON memo mismatch: JSON has memo, protobuf drops field 10 data
        val protoMissingMemo = buildTronTransferTxJson(
            ownerBytes = tronSourceBytes,
            toBytes = tronVaultBytes,
            amountSun = amountSun,
            memoText = null,
            jsonMemoHexOverride = memo.toByteArray(Charsets.UTF_8).toHex(),
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(protoMissingMemo), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 4. visible == true
        val visibleTrue = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, visible = true)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(visibleTrue), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 5. Wrong owner_address
        val wrongOwner = buildTronTransferTxJson(tronAttackerBytes, tronVaultBytes, amountSun, memo)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(wrongOwner), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 6. Wrong to_address
        val wrongTo = buildTronTransferTxJson(tronSourceBytes, tronAttackerBytes, amountSun, memo)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(wrongTo), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 7. Wrong amount
        val wrongAmount = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun + 1L, memo)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(wrongAmount), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 8. Wrong memo
        val wrongMemo = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, "=:b:bc1qattacker:0/0/0")
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(wrongMemo), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 9. Multiple contracts in protobuf & JSON
        val multiContract = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, duplicateContract = true)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(multiContract), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 10. TRC-20 wrong contract_address
        val usdtCalldata = encodeTrc20Transfer(tronVaultBytes.copyOfRange(1, 21), BigInteger.valueOf(200_000_000L))
        val wrongContract = buildTronTriggerTxJson(tronSourceBytes, tronAttackerBytes, usdtCalldata, memo)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(wrongContract), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }

        // 11. TRC-20 non-zero call_value
        val nonZeroCallValue = buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, callValue = 1_000_000L)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(nonZeroCallValue), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }

        // 12. TRC-20 non-zero call_token_value / token_id
        val nonZeroTokenId = buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, callTokenValue = 10L, tokenId = 1000001L)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(nonZeroTokenId), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }

        // 13. TRC-20 depositWithExpiry rejected when delivery.router is absent
        val routerCalldata = encodeDepositWithExpiry(tronVaultBytes.copyOfRange(1, 21), tronUsdtBytes.copyOfRange(1, 21), BigInteger.valueOf(200_000_000L), memo)
        val noRouterTx = buildTronTriggerTxJson(tronSourceBytes, tronRouterBytes, routerCalldata, memoText = null)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(noRouterTx, router = null), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }
    }

    @Test
    fun `tron validator rejects adversarial protobuf wire encodings, duplicate fields, negative values, ABI dirty padding, and header divergence`() {
        val amountSun = 1_000_000_000L

        fun wrapRawProtoWithMatchingTxId(rawBytes: ByteArray, rawDataJson: String = """{"contract":[{"type":"TransferContract","parameter":{"type_url":"type.googleapis.com/protocol.TransferContract","value":{"owner_address":"${tronSourceBytes.toHex()}","to_address":"${tronVaultBytes.toHex()}","amount":$amountSun}}}]}"""): String {
            val txId = sha256(rawBytes).toHex()
            return """{"visible":false,"txID":"$txId","raw_data":$rawDataJson,"raw_data_hex":"${rawBytes.toHex()}"}"""
        }

        // 1. Truncated varint (continuation bit set on final byte)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(wrapRawProtoWithMatchingTxId(byteArrayOf(0x08, 0x80.toByte()))),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }

        // 2. >64-bit varint (10th byte > 0x01)
        val over64Varint = byteArrayOf(0x40) + ByteArray(9) { 0x80.toByte() } + byteArrayOf(0x02)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(wrapRawProtoWithMatchingTxId(over64Varint)),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }

        // 3. 64-bit tag truncation: tag = (1L << 35) | (11L << 3) | 2L -> low 32 bits look like field 11!
        val forged64Tag = protoBytes {
            writeVarint((1L shl 35) or (11L shl 3) or 2L)
            writeVarint(0L)
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(wrapRawProtoWithMatchingTxId(forged64Tag)),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }

        // 4. Truncated length-delimited field (declares 50 bytes, only 2 present)
        val truncatedLen = byteArrayOf(0x52, 50, 0x61, 0x62)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(wrapRawProtoWithMatchingTxId(truncatedLen)),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }

        // 5. Unknown/disallowed wire type (field 10 with wire type 3 / start-group)
        val badWireType = byteArrayOf(((10 shl 3) or 3).toByte())
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(wrapRawProtoWithMatchingTxId(badWireType)),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }

        // 6. Duplicate field in TransferContract (first to_address = attacker, second to_address = vault)
        val dupTransferProto = protoBytes {
            writeBytesField(1, tronSourceBytes)
            writeBytesField(2, tronAttackerBytes)
            writeBytesField(2, tronVaultBytes)
            writeVarintField(3, amountSun)
        }
        val dupTransferTx = buildTronRawWithCustomContract(
            contractType = 1L,
            typeUrl = "type.googleapis.com/protocol.TransferContract",
            contractValueBytes = dupTransferProto,
            memoText = memo,
            jsonContractType = "TransferContract",
            jsonValue = """{"owner_address":"${tronSourceBytes.toHex()}","to_address":"${tronVaultBytes.toHex()}","amount":$amountSun}""",
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(dupTransferTx), tronNative, BigDecimal("1000"), tronSourceBase58)
        }

        // 7. Duplicate field in TriggerSmartContract (duplicate call_value)
        val usdtCalldata = encodeTrc20Transfer(tronVaultBytes.copyOfRange(1, 21), BigInteger.valueOf(200_000_000L))
        val dupTriggerProto = protoBytes {
            writeBytesField(1, tronSourceBytes)
            writeBytesField(2, tronUsdtBytes)
            writeVarintField(3, 500_000_000L)
            writeVarintField(3, 0L)
            writeBytesField(4, usdtCalldata)
        }
        val dupTriggerTx = buildTronRawWithCustomContract(
            contractType = 31L,
            typeUrl = "type.googleapis.com/protocol.TriggerSmartContract",
            contractValueBytes = dupTriggerProto,
            memoText = memo,
            jsonContractType = "TriggerSmartContract",
            jsonValue = """{"owner_address":"${tronSourceBytes.toHex()}","contract_address":"${tronUsdtBytes.toHex()}","data":"${usdtCalldata.toHex()}"}""",
            feeLimit = 100_000_000L,
        )
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(dupTriggerTx), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }

        // 8. Negative amount, negative call_value, negative call_token_value, negative token_id, negative fee_limit
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, -1L, memo)),
                tronNative,
                BigDecimal("1000"),
                tronSourceBase58,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, callValue = -5L)),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, callTokenValue = -1L)),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, tokenId = -1L)),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, feeLimit = -100L)),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }

        // 9. Nonzero upper 12 bytes in ABI address words (both a9059cbb AND 44bc937b)
        val dirtyTrc20Calldata = usdtCalldata.copyOf().apply { this[4] = 0x01 }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, dirtyTrc20Calldata, memo)),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }
        val cleanRouterCalldata = encodeDepositWithExpiry(tronVaultBytes.copyOfRange(1, 21), tronUsdtBytes.copyOfRange(1, 21), BigInteger.valueOf(200_000_000L), memo)
        val dirtyRouterVault = cleanRouterCalldata.copyOf().apply { this[4] = 0xFF.toByte() }
        val dirtyRouterAsset = cleanRouterCalldata.copyOf().apply { this[36] = 0x01 }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronRouterBytes, dirtyRouterVault, null), router = tronRouterBase58),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(
                tronVaultExecution(buildTronTriggerTxJson(tronSourceBytes, tronRouterBytes, dirtyRouterAsset, null), router = tronRouterBase58),
                tronUsdt,
                BigDecimal("200"),
                tronSourceBase58,
            )
        }

        // 10. JSON-vs-protobuf divergence on fee_limit, expiration, ref_block_bytes, ref_block_hash, plus injected JSON auths/scripts/Error
        val divergedFeeLimit = buildTronTriggerTxJson(tronSourceBytes, tronUsdtBytes, usdtCalldata, memo, feeLimit = 500_000_000L, jsonFeeLimitOverride = 100_000_000L)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(divergedFeeLimit), tronUsdt, BigDecimal("200"), tronSourceBase58)
        }
        val divergedExpiration = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, jsonExpirationOverride = 999L)
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(divergedExpiration), tronNative, BigDecimal("1000"), tronSourceBase58)
        }
        val divergedRefBlock = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, jsonRefBlockBytesOverride = "9999")
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(divergedRefBlock), tronNative, BigDecimal("1000"), tronSourceBase58)
        }
        val withJsonAuths = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, extraRawDataJson = """"auths":[{"permission_name":"active"}],""")
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(withJsonAuths), tronNative, BigDecimal("1000"), tronSourceBase58)
        }
        val withJsonScripts = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, extraRawDataJson = """"scripts":"deadbeef",""")
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(withJsonScripts), tronNative, BigDecimal("1000"), tronSourceBase58)
        }
        val withTopLevelError = buildTronTransferTxJson(tronSourceBytes, tronVaultBytes, amountSun, memo, topLevelError = "CONTRACT_VALIDATE_ERROR")
        assertThrows(IllegalStateException::class.java) {
            ThorChainTronDeposit.validateTronVaultDeposit(tronVaultExecution(withTopLevelError), tronNative, BigDecimal("1000"), tronSourceBase58)
        }
    }

    // =========================================================================
    // Test Fixture Builders (Solana wire & Tron protobuf + JSON)
    // =========================================================================

    private class SolIx(val programIndex: Int, val accounts: IntArray, val data: ByteArray)

    private fun systemTransferData(lamports: Long): ByteArray {
        val out = ByteArrayOutputStream(12)
        out.write(2); out.write(0); out.write(0); out.write(0)
        for (i in 0 until 8) out.write(((lamports ushr (i * 8)) and 0xFFL).toInt())
        return out.toByteArray()
    }

    private fun computeBudgetU32(discriminator: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream(5)
        out.write(discriminator)
        for (i in 0 until 4) out.write(((value ushr (i * 8)) and 0xFFL).toInt())
        return out.toByteArray()
    }

    private fun computeBudgetU64(discriminator: Int, value: BigInteger): ByteArray {
        val out = ByteArrayOutputStream(9)
        out.write(discriminator)
        for (i in 0 until 8) out.write(value.shiftRight(i * 8).and(BigInteger.valueOf(0xFFL)).toInt())
        return out.toByteArray()
    }

    private fun buildCustomSolanaTx(
        versionedV0: Boolean,
        accountKeys: List<String>,
        numReadonlyUnsigned: Int,
        instructions: List<SolIx>,
        signatureCount: Int = 1,
        numRequiredSignatures: Int = 1,
        numReadonlySigned: Int = 0,
        altCount: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun shortVec(v: Int) {
            var r = v
            while (true) {
                var e = r and 0x7F
                r = r ushr 7
                if (r == 0) { out.write(e); break } else out.write(e or 0x80)
            }
        }
        shortVec(signatureCount)
        out.write(ByteArray(signatureCount * 64))
        if (versionedV0) out.write(0x80)
        out.write(numRequiredSignatures)
        out.write(numReadonlySigned)
        out.write(numReadonlyUnsigned)
        shortVec(accountKeys.size)
        for (key in accountKeys) out.write(Base58.decode(key))
        out.write(ByteArray(32)) // blockhash
        shortVec(instructions.size)
        for (ix in instructions) {
            out.write(ix.programIndex)
            shortVec(ix.accounts.size)
            for (acc in ix.accounts) out.write(acc)
            shortVec(ix.data.size)
            out.write(ix.data)
        }
        if (versionedV0) {
            shortVec(altCount)
            repeat(altCount) {
                out.write(ByteArray(32) { 7 })
                shortVec(1); out.write(0)
                shortVec(0)
            }
        }
        return out.toByteArray()
    }

    private fun tronVaultExecution(txJson: String, router: String? = null) = vaultExecution(
        chain = "TRON",
        inboundAddress = tronVaultBase58,
        memo = memo,
        delivery = Delivery(
            kind = "cosmos_memo",
            router = router,
            approval = null,
            shieldedMemoAddress = null,
            unsignedTx = SignableTx(
                kind = "tron",
                to = null,
                from = null,
                value = null,
                data = null,
                gas = null,
                gasPrice = null,
                psbt = null,
                message = null,
                xdr = null,
                tx = JsonParser.parseString(txJson),
            ),
        ),
    )

    private fun buildTronTransferTxJson(
        ownerBytes: ByteArray,
        toBytes: ByteArray,
        amountSun: Long,
        memoText: String?,
        visible: Boolean = false,
        overrideTxId: String? = null,
        jsonToBytesOverride: ByteArray? = null,
        jsonMemoHexOverride: String? = null,
        duplicateContract: Boolean = false,
        jsonExpirationOverride: Long? = null,
        jsonRefBlockBytesOverride: String? = null,
        extraRawDataJson: String = "",
        topLevelError: String? = null,
    ): String {
        val transferProto = protoBytes {
            writeBytesField(1, ownerBytes)
            writeBytesField(2, toBytes)
            writeVarintField(3, amountSun)
        }
        val anyProto = protoBytes {
            writeBytesField(1, "type.googleapis.com/protocol.TransferContract".toByteArray(Charsets.UTF_8))
            writeBytesField(2, transferProto)
        }
        val contractProto = protoBytes {
            writeVarintField(1, 1L) // TransferContract
            writeBytesField(2, anyProto)
        }
        val rawDataBytes = protoBytes {
            writeBytesField(1, byteArrayOf(0x12, 0x34)) // ref_block_bytes
            writeBytesField(4, ByteArray(8) { 0x56 }) // ref_block_hash
            writeVarintField(8, 1_796_941_636_000L) // expiration
            memoText?.let { writeBytesField(10, it.toByteArray(Charsets.UTF_8)) }
            writeBytesField(11, contractProto)
            if (duplicateContract) writeBytesField(11, contractProto)
            writeVarintField(14, 1_796_941_000_000L) // timestamp
        }
        val rawDataHex = rawDataBytes.toHex()
        val txId = overrideTxId ?: sha256(rawDataBytes).toHex()
        val jsonToHex = (jsonToBytesOverride ?: toBytes).toHex()
        val jsonMemoHex = jsonMemoHexOverride ?: memoText?.toByteArray(Charsets.UTF_8)?.toHex()
        val dataJsonField = jsonMemoHex?.let { "\"data\":\"$it\"," } ?: ""
        val refBlockBytesJson = jsonRefBlockBytesOverride ?: "1234"
        val expirationJson = jsonExpirationOverride ?: 1_796_941_636_000L
        val errorField = topLevelError?.let { "\"Error\":\"$it\"," } ?: ""
        val contractEntry = """{"type":"TransferContract","parameter":{"type_url":"type.googleapis.com/protocol.TransferContract","value":{"owner_address":"${ownerBytes.toHex()}","to_address":"$jsonToHex","amount":$amountSun}}}"""
        val contractsArray = if (duplicateContract) "[$contractEntry,$contractEntry]" else "[$contractEntry]"
        return """{${errorField}"visible":$visible,"txID":"$txId","raw_data":{${extraRawDataJson}${dataJsonField}"contract":$contractsArray,"ref_block_bytes":"$refBlockBytesJson","ref_block_hash":"5656565656565656","expiration":$expirationJson,"timestamp":1796941000000},"raw_data_hex":"$rawDataHex"}"""
    }

    private fun buildTronTriggerTxJson(
        ownerBytes: ByteArray,
        contractBytes: ByteArray,
        calldata: ByteArray,
        memoText: String?,
        callValue: Long = 0L,
        callTokenValue: Long = 0L,
        tokenId: Long = 0L,
        omitCallValueInJson: Boolean = false,
        feeLimit: Long = 100_000_000L,
        jsonFeeLimitOverride: Long? = null,
    ): String {
        val triggerProto = protoBytes {
            writeBytesField(1, ownerBytes)
            writeBytesField(2, contractBytes)
            if (callValue != 0L) writeVarintField(3, callValue)
            writeBytesField(4, calldata)
            if (callTokenValue != 0L) writeVarintField(5, callTokenValue)
            if (tokenId != 0L) writeVarintField(6, tokenId)
        }
        val anyProto = protoBytes {
            writeBytesField(1, "type.googleapis.com/protocol.TriggerSmartContract".toByteArray(Charsets.UTF_8))
            writeBytesField(2, triggerProto)
        }
        val contractProto = protoBytes {
            writeVarintField(1, 31L) // TriggerSmartContract
            writeBytesField(2, anyProto)
        }
        val rawDataBytes = protoBytes {
            writeBytesField(1, byteArrayOf(0x12, 0x34))
            writeBytesField(4, ByteArray(8) { 0x56 })
            writeVarintField(8, 1_796_941_636_000L)
            memoText?.let { writeBytesField(10, it.toByteArray(Charsets.UTF_8)) }
            writeBytesField(11, contractProto)
            writeVarintField(14, 1_796_941_000_000L)
            writeVarintField(18, feeLimit)
        }
        val rawDataHex = rawDataBytes.toHex()
        val txId = sha256(rawDataBytes).toHex()
        val dataJsonField = memoText?.let { "\"data\":\"${it.toByteArray(Charsets.UTF_8).toHex()}\"," } ?: ""
        val callValueField = if (omitCallValueInJson && callValue == 0L) "" else ",\"call_value\":$callValue"
        val tokenValueField = if (callTokenValue != 0L) ",\"call_token_value\":$callTokenValue" else ""
        val tokenIdField = if (tokenId != 0L) ",\"token_id\":$tokenId" else ""
        val jsonFeeLimit = jsonFeeLimitOverride ?: feeLimit
        val valueJson = """{"owner_address":"${ownerBytes.toHex()}","contract_address":"${contractBytes.toHex()}","data":"${calldata.toHex()}"$callValueField$tokenValueField$tokenIdField}"""
        val contractEntry = """{"type":"TriggerSmartContract","parameter":{"type_url":"type.googleapis.com/protocol.TriggerSmartContract","value":$valueJson}}"""
        return """{"visible":false,"txID":"$txId","raw_data":{${dataJsonField}"contract":[$contractEntry],"ref_block_bytes":"1234","ref_block_hash":"5656565656565656","expiration":1796941636000,"timestamp":1796941000000,"fee_limit":$jsonFeeLimit},"raw_data_hex":"$rawDataHex"}"""
    }

    private fun buildTronRawWithCustomContract(
        contractType: Long,
        typeUrl: String,
        contractValueBytes: ByteArray,
        memoText: String?,
        jsonContractType: String,
        jsonValue: String,
        feeLimit: Long? = null,
    ): String {
        val anyProto = protoBytes {
            writeBytesField(1, typeUrl.toByteArray(Charsets.UTF_8))
            writeBytesField(2, contractValueBytes)
        }
        val contractProto = protoBytes {
            writeVarintField(1, contractType)
            writeBytesField(2, anyProto)
        }
        val rawDataBytes = protoBytes {
            writeBytesField(1, byteArrayOf(0x12, 0x34))
            writeBytesField(4, ByteArray(8) { 0x56 })
            writeVarintField(8, 1_796_941_636_000L)
            memoText?.let { writeBytesField(10, it.toByteArray(Charsets.UTF_8)) }
            writeBytesField(11, contractProto)
            writeVarintField(14, 1_796_941_000_000L)
            feeLimit?.let { writeVarintField(18, it) }
        }
        val txId = sha256(rawDataBytes).toHex()
        val dataJsonField = memoText?.let { "\"data\":\"${it.toByteArray(Charsets.UTF_8).toHex()}\"," } ?: ""
        val feeLimitField = feeLimit?.let { ",\"fee_limit\":$it" } ?: ""
        return """{"visible":false,"txID":"$txId","raw_data":{${dataJsonField}"contract":[{"type":"$jsonContractType","parameter":{"type_url":"$typeUrl","value":$jsonValue}}],"ref_block_bytes":"1234","ref_block_hash":"5656565656565656","expiration":1796941636000,"timestamp":1796941000000$feeLimitField},"raw_data_hex":"${rawDataBytes.toHex()}"}"""
    }

    private fun encodeTrc20Transfer(recipient20: ByteArray, amount: BigInteger): ByteArray {
        val hex = "a9059cbb" +
            recipient20.toHex().padStart(64, '0') +
            amount.toString(16).padStart(64, '0')
        return hexToBytes(hex)
    }

    private fun encodeDepositWithExpiry(vault20: ByteArray, asset20: ByteArray, amount: BigInteger, memoText: String): ByteArray {
        fun word(hex: String) = hex.padStart(64, '0')
        val memoBytes = memoText.toByteArray(Charsets.UTF_8)
        val memoHex = memoBytes.toHex().padEnd((memoBytes.size + 31) / 32 * 64, '0')
        val hex = "44bc937b" +
            word(vault20.toHex()) +
            word(asset20.toHex()) +
            word(amount.toString(16)) +
            word((5 * 32).toString(16)) +
            word(1_796_941_636L.toString(16)) +
            word(memoBytes.size.toString(16)) +
            memoHex
        return hexToBytes(hex)
    }

    private class ProtoWriter {
        val out = ByteArrayOutputStream()
        fun writeVarint(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7FL) or 0x80L).toInt())
                x = x ushr 7
            }
        }
        fun writeVarintField(field: Int, v: Long) {
            writeVarint(((field shl 3) or 0).toLong())
            writeVarint(v)
        }
        fun writeBytesField(field: Int, data: ByteArray) {
            writeVarint(((field shl 3) or 2).toLong())
            writeVarint(data.size.toLong())
            out.write(data)
        }
    }

    private fun protoBytes(block: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(block).out.toByteArray()

    private fun tronBase58Check(payload21: ByteArray): String {
        val checksum = sha256(sha256(payload21)).copyOfRange(0, 4)
        return Base58.encode(payload21 + checksum)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
