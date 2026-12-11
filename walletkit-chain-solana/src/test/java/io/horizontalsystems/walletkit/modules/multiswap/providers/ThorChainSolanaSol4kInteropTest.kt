package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Delivery
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import io.horizontalsystems.walletkit.modules.walletconnect.solana.WCSolanaTxSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Base64

/**
 * Verifies cross-kit interoperability of locally built THORChain Solana vault-deposit wire
 * transactions with `org.sol4k.VersionedTransaction.from` (on `solana-kit-android`'s runtime
 * classpath), blockhash refresh + Ed25519 signing, and [WCSolanaTxSummary].
 */
class ThorChainSolanaSol4kInteropTest {

    private val solNative = Token(
        coin = Coin("solana", "Solana", "SOL"),
        blockchain = Blockchain(BlockchainType.Solana, "Solana", null),
        type = TokenType.Native,
        decimals = 9,
    )

    @Test
    fun `locally built Solana vault deposit parses in org sol4k VersionedTransaction from and signs cleanly after blockhash refresh`() {
        val keypairClass = Class.forName("org.sol4k.Keypair")
        val versionedTxClass = Class.forName("org.sol4k.VersionedTransaction")
        val txMessageClass = Class.forName("org.sol4k.TransactionMessage")

        val generateKeypair = keypairClass.getMethod("generate")
        val signerKeypair = generateKeypair.invoke(null)
        val signerPubKey = keypairClass.getMethod("getPublicKey").invoke(signerKeypair)
        val sourceAddress = signerPubKey.javaClass.getMethod("toBase58").invoke(signerPubKey) as String

        val vaultAddress = "4yGL3J4qDFVZLtEWq9ah2VJqNE8UpuxzzowhpW8Hkg6i"
        val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:240909/0/2"
        val amount = BigDecimal("2")

        val execution = Execution(
            method = ThorChainDepositRoute.METHOD,
            chain = "SOL",
            transactions = null,
            approval = null,
            depositAddress = null,
            amount = "2",
            asset = "SOL.SOL",
            attachment = null,
            unsignedTx = null,
            protocol = "THORCHAIN",
            inboundAddress = vaultAddress,
            memo = memo,
            delivery = Delivery(
                kind = "cosmos_memo",
                router = null,
                approval = null,
                shieldedMemoAddress = null,
                unsignedTx = null,
            ),
        )

        val wireBytes = ThorChainSolanaDeposit.buildSolanaVaultDepositTransaction(
            sourceAddress = sourceAddress,
            execution = execution,
            tokenIn = solNative,
            amountIn = amount,
        )

        // 1. Validate with our strict validator
        ThorChainSolanaDeposit.validateSolanaVaultDeposit(wireBytes, sourceAddress, execution, solNative, amount)

        // 2. Parse with real org.sol4k.VersionedTransaction.from(base64) — exact call SolanaKit.estimateFee & sendRawTransaction make
        val base64 = Base64.getEncoder().encodeToString(wireBytes)
        val sol4kTx = versionedTxClass.getMethod("from", String::class.java).invoke(null, base64)
        val estimatedFee = versionedTxClass.getMethod("calculateFee", Int::class.javaPrimitiveType)
            .invoke(sol4kTx, 5000) as BigDecimal
        assertEquals(0, BigDecimal("0.000005").compareTo(estimatedFee))

        // 3. Mirror SolanaKit.sendRawTransaction: withNewBlockhash -> VersionedTransaction(msg) -> sign -> serialize
        val freshBlockhashKey = keypairClass.getMethod("getPublicKey").invoke(generateKeypair.invoke(null))
        val freshBlockhash = freshBlockhashKey.javaClass.getMethod("toBase58").invoke(freshBlockhashKey) as String
        val origMessage = versionedTxClass.getMethod("getMessage").invoke(sol4kTx)
        val refreshedMessage = txMessageClass.getMethod("withNewBlockhash", String::class.java)
            .invoke(origMessage, freshBlockhash)
        val refreshedTx = versionedTxClass.getConstructor(txMessageClass).newInstance(refreshedMessage)
        versionedTxClass.getMethod("sign", keypairClass).invoke(refreshedTx, signerKeypair)
        val signedWireBytes = versionedTxClass.getMethod("serialize").invoke(refreshedTx) as ByteArray

        // Signed wire transaction still passes our strict validator!
        ThorChainSolanaDeposit.validateSolanaVaultDeposit(signedWireBytes, sourceAddress, execution, solNative, amount)

        // 4. Also verified by WCSolanaTxSummary decoder
        val summary = WCSolanaTxSummary.decode(signedWireBytes)
        assertFalse(summary.usesLookupTables)
        assertFalse(summary.hasUnknownInstructions)
        assertEquals(1, summary.transfers.size)
        assertEquals(BigInteger.valueOf(2_000_000_000L), summary.transfers.single().amount)
        assertEquals(WCSolanaTxSummary.AccountRef.Static(sourceAddress), summary.transfers.single().payer)
        assertEquals(WCSolanaTxSummary.AccountRef.Static(vaultAddress), summary.transfers.single().destination)
    }
}
