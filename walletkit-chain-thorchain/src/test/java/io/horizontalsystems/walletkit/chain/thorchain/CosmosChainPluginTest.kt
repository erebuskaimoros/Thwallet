package io.horizontalsystems.walletkit.chain.thorchain

import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenQuery
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.models.AddressValidationException
import io.horizontalsystems.thorchainkit.models.CoinTransfer
import io.horizontalsystems.thorchainkit.models.Transaction
import io.horizontalsystems.thorchainkit.network.BroadcastAmbiguousError
import io.horizontalsystems.thorchainkit.network.BroadcastError
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import io.horizontalsystems.walletkit.core.ICoinManager
import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import io.horizontalsystems.walletkit.core.adapters.ThorchainTransactionConverter
import io.horizontalsystems.walletkit.core.chain.NodeError
import io.horizontalsystems.walletkit.core.managers.ThorchainRpcSourceManager
import io.horizontalsystems.walletkit.core.managers.thorchainNetwork
import io.horizontalsystems.walletkit.entities.Account
import io.horizontalsystems.walletkit.entities.AccountOrigin
import io.horizontalsystems.walletkit.entities.AccountType
import io.horizontalsystems.walletkit.entities.TransactionValue
import io.horizontalsystems.walletkit.entities.transactionrecords.thorchain.ThorchainIncomingTransactionRecord
import io.horizontalsystems.walletkit.entities.transactionrecords.thorchain.ThorchainOutgoingTransactionRecord
import io.horizontalsystems.walletkit.modules.memo.MemoVisibility
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionServiceThorchain
import io.horizontalsystems.walletkit.modules.send.SendNodeFailover
import io.horizontalsystems.walletkit.modules.thorchainnetwork.ThorchainNetworkPage
import io.horizontalsystems.walletkit.modules.transactions.TransactionSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger

class CosmosChainPluginTest {

    private val cosmosBlockchain = Blockchain(BlockchainType.Cosmos, "Cosmos Hub", null)
    private val atomToken = Token(
        coin = Coin("cosmos", "Cosmos Hub", "ATOM"),
        blockchain = cosmosBlockchain,
        type = TokenType.Native,
        decimals = 6,
    )

    @Test
    fun `CosmosChainPlugin resolves only native GAIA ATOM and maps Cosmos Hub network`() = runBlocking {
        val plugin = CosmosChainPlugin()

        assertEquals(BlockchainType.Cosmos, plugin.blockchainType)
        assertEquals(Network.CosmosMainnet, BlockchainType.Cosmos.thorchainNetwork())
        assertTrue(plugin.swapProviders().isEmpty())

        assertEquals(TokenType.Native, plugin.swapAssetTokenType("GAIA.ATOM"))
        assertNull(plugin.swapAssetTokenType("THOR.RUNE"))
        assertNull(plugin.swapAssetTokenType("MAYA.CACAO"))
        assertNull(plugin.swapAssetTokenType("ibc/27394FB092D2ECCD56123C74F36E4C1F926001CEADA9CA97EA622B25F41E5EB2"))
        assertNull(plugin.swapAssetTokenType("GAIA.USDC"))

        val memoSupport = plugin.sendMemoSupport(atomToken, null)
        assertEquals(250, memoSupport.maxBytes)
        assertEquals(MemoVisibility.Public, memoSupport.visibility)

        val sendData = plugin.sendTransactionData(
            token = atomToken,
            amount = BigDecimal("1.5"),
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
            extraInput = null,
            settings = null,
        )
        assertEquals(
            SendTransactionData.Thorchain.Send(
                address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
                amount = BigDecimal("1.5"),
                memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
            ),
            sendData,
        )

        assertEquals(ThorchainNetworkPage(BlockchainType.Cosmos), plugin.networkSettingsPage())
    }

    @Test
    fun `CosmosChainPlugin address handler accepts valid cosmos addresses and rejects thor or maya addresses`() {
        val plugin = CosmosChainPlugin()
        val handler = plugin.addressHandlers().single()

        assertEquals(BlockchainType.Cosmos, handler.blockchainType)
        assertTrue(handler.isSupported("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"))
        assertTrue(handler.isSupported("cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx"))
        assertFalse(handler.isSupported("thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"))
        assertFalse(handler.isSupported("maya1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"))
        assertFalse(handler.isSupported("not-an-address"))

        val parsed = handler.parseAddress("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4")
        assertEquals("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4", parsed.hex)
        assertEquals(BlockchainType.Cosmos, parsed.blockchainType)
    }

    @Test
    fun `SendTransactionServiceThorchain rejects MsgDeposit on Cosmos Hub while allowing Send`() {
        val cosmosSend = SendTransactionData.Thorchain.Send(
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            amount = BigDecimal("50"),
            memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
        )
        val deposit = SendTransactionData.Thorchain.Deposit(
            asset = "GAIA.ATOM",
            amount = BigDecimal("50"),
            memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
        )

        SendTransactionServiceThorchain.requireSupportedData(BlockchainType.Cosmos, cosmosSend)
        SendTransactionServiceThorchain.requireSupportedData(BlockchainType.Thorchain, deposit)

        assertThrows(IllegalArgumentException::class.java) {
            SendTransactionServiceThorchain.requireSupportedData(BlockchainType.Cosmos, deposit)
        }
    }

    @Test
    fun `ThorchainTransactionConverter resolves Cosmos uatom and GAIA ATOM with 6 decimals and ignores unknown IBC denoms`() {
        val userAddress = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"
        val vaultAddress = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx"
        val account = Account(
            id = "cosmos-test",
            name = "Test",
            type = AccountType.CosmosAddress(userAddress),
            origin = AccountOrigin.Restored,
            level = 0,
        )
        val source = TransactionSource(cosmosBlockchain, account, null)
        val emptyCoinManager = object : ICoinManager {
            override fun getToken(query: TokenQuery): Token? = null
        }
        val converter = ThorchainTransactionConverter(
            coinManager = emptyCoinManager,
            source = source,
            userAddress = userAddress,
            baseToken = atomToken,
            blockchainType = BlockchainType.Cosmos,
            network = Network.CosmosMainnet,
        )

        assertEquals(atomToken, converter.token("uatom"))
        assertEquals(atomToken, converter.token("GAIA.ATOM"))
        assertNull(converter.token("ibc/27394FB092D2ECCD56123C74F36E4C1F926001CEADA9CA97EA622B25F41E5EB2"))

        val tx = Transaction(
            hash = "ABCDEF123456",
            type = "send",
            status = "success",
            timestamp = 1_700_000_000L,
            blockHeight = 20_000_000L,
            memo = "=:b:bc1qdest",
            incoming = listOf(
                CoinTransfer(address = userAddress, asset = "uatom", amount = BigInteger("50000000")),
            ),
            outgoing = listOf(
                CoinTransfer(address = vaultAddress, asset = "uatom", amount = BigInteger("50000000")),
                CoinTransfer(address = userAddress, asset = "ibc/UNKNOWN", amount = BigInteger("1000000")),
            ),
        )

        val records = converter.convert(tx)
        assertEquals(2, records.size)

        val outgoing = records.filterIsInstance<ThorchainOutgoingTransactionRecord>().single()
        val outgoingValue = outgoing.value as TransactionValue.CoinValue
        assertEquals(atomToken, outgoingValue.token)
        assertEquals(BigDecimal("-50.000000"), outgoingValue.value)
        assertEquals(vaultAddress, outgoing.to)

        val incomingIbc = records.filterIsInstance<ThorchainIncomingTransactionRecord>().single()
        assertTrue(incomingIbc.value is TransactionValue.TokenValue)
    }

    @Test
    fun `ThorchainRpcSourceManager exposes all four Cosmos Hub mainnet endpoints with trailing slashes`() {
        val sources = ThorchainRpcSourceManager.cosmosSources
        assertEquals(
            listOf(
                "PublicNode" to "https://cosmos-rest.publicnode.com/",
                "Polkachu" to "https://cosmos-api.polkachu.com/",
                "Keplr" to "https://lcd-cosmoshub.keplr.app/",
                "LavenderFive" to "https://rest.lavenderfive.com/cosmoshub/",
            ),
            sources.map { it.name to it.url },
        )
        assertTrue(sources.all { it.url.endsWith("/") })
    }

    @Test
    fun `ThorchainAdapter initializes default cached fee per network`() {
        assertEquals(BigDecimal("0.005"), ThorchainAdapter.defaultFeeForNetwork(Network.CosmosMainnet))
        assertEquals(BigDecimal("0.2"), ThorchainAdapter.defaultFeeForNetwork(Network.MayaMainnet))
        assertEquals(BigDecimal("0.02"), ThorchainAdapter.defaultFeeForNetwork(Network.Mainnet))
        assertEquals(BigDecimal("0.02"), ThorchainAdapter.defaultFeeForNetwork(Network.Stagenet))
    }

    @Test
    fun `SendTransactionServiceThorchain refreshes fee live, pins approvedFee on send, and rejects invalid address`() = runBlocking {
        var liveFee = BigDecimal("0.0075")
        var sentFeeAmount: BigDecimal? = null
        var sendCalls = 0
        var refreshCalls = 0

        val fakeAdapter = object : SendTransactionServiceThorchain.AdapterPort {
            override val availableBalance: BigDecimal = BigDecimal("10")
            override val runeAvailableBalance: BigDecimal = BigDecimal("10")
            override val fee: BigDecimal get() = liveFee
            override val isNativeCoin: Boolean = true

            override fun validate(address: String) {
                Address.fromString(address, Network.CosmosMainnet)
            }

            override suspend fun refreshFee(): BigDecimal {
                refreshCalls++
                return liveFee
            }

            override suspend fun send(
                amount: BigDecimal,
                address: String,
                memo: String?,
                feeAmount: BigDecimal?,
            ): String {
                sendCalls++
                sentFeeAmount = feeAmount
                return "AABBCC112233"
            }

            override suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String =
                throw AssertionError("deposit must not be called on Cosmos Hub")
        }

        val core = SendTransactionServiceThorchain.Core(fakeAdapter, BlockchainType.Cosmos)
        val validCosmosData = SendTransactionData.Thorchain.Send(
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            amount = BigDecimal("5"),
            memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
        )

        val prepared = core.prepare(validCosmosData)
        assertEquals(1, refreshCalls)
        assertEquals(BigDecimal("0.0075"), prepared.approvedFee)
        assertTrue(prepared.sendable)
        assertTrue(prepared.errors.isEmpty())

        // Even if the live fee spikes after the user reviews the confirm screen, send() pins approvedFee!
        liveFee = BigDecimal("0.45")
        val result = core.send()
        assertEquals("AABBCC112233", result.txHash)
        assertEquals(1, sendCalls)
        assertEquals(BigDecimal("0.0075"), sentFeeAmount)

        // Insufficient balance evaluated against the live refreshed fee (0.45 + 9.6 > 10)
        val insufficient = core.prepare(validCosmosData.copy(amount = BigDecimal("9.6")))
        assertFalse(insufficient.sendable)
        assertEquals(listOf(SendTransactionServiceThorchain.ValidationError.InsufficientBalance), insufficient.errors)

        // Invalid (non-cosmos) address marks state unsendable and send() re-validates and throws
        val invalidAddressData = validCosmosData.copy(address = "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0")
        val invalidPrepared = core.prepare(invalidAddressData)
        assertFalse(invalidPrepared.sendable)
        assertTrue(SendTransactionServiceThorchain.ValidationError.InvalidAddress in invalidPrepared.errors)

        assertThrows(AddressValidationException::class.java) {
            runBlocking { core.send() }
        }
        assertEquals(1, sendCalls)
    }

    @Test
    fun `SendTransactionServiceThorchain clears state immediately on re-prepare and cancels stale in-flight quote`() = runBlocking {
        val quoteA = SendTransactionData.Thorchain.Send(
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            amount = BigDecimal("1"),
            memo = "quote-A",
        )
        val quoteB = SendTransactionData.Thorchain.Send(
            address = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4",
            amount = BigDecimal("2"),
            memo = "quote-B",
        )

        val slowFeeStarted = CompletableDeferred<Unit>()
        val releaseSlowFee = CompletableDeferred<BigDecimal>()
        var callCount = 0
        var sentMemo: String? = null

        val adapter = object : SendTransactionServiceThorchain.AdapterPort {
            override val availableBalance: BigDecimal = BigDecimal("10")
            override val runeAvailableBalance: BigDecimal = BigDecimal("10")
            override val fee: BigDecimal = BigDecimal("0.005")
            override val isNativeCoin: Boolean = true
            override fun validate(address: String) {
                Address.fromString(address, Network.CosmosMainnet)
            }

            override suspend fun refreshFee(): BigDecimal {
                return when (++callCount) {
                    1 -> BigDecimal("0.005") // initial quoteA settle
                    2 -> {
                        slowFeeStarted.complete(Unit)
                        releaseSlowFee.await()
                    }
                    else -> BigDecimal("0.006") // quoteB settle
                }
            }

            override suspend fun send(amount: BigDecimal, address: String, memo: String?, feeAmount: BigDecimal?): String {
                sentMemo = memo
                return "HASH_B"
            }

            override suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String =
                throw AssertionError("deposit not supported")
        }

        val core = SendTransactionServiceThorchain.Core(adapter, BlockchainType.Cosmos)
        // First settle cleanly on quoteA
        val initial = core.prepare(quoteA)
        assertTrue(initial.sendable)
        assertTrue(core.isPreparedFor(quoteA))
        assertEquals(quoteA, core.preparedData)
        assertEquals(BigDecimal("0.005"), core.approvedFee)

        // Start a slow silent-refresh preparation; immediately before refreshFee() resumes,
        // preparedData, approvedFee, and sendable MUST already be cleared!
        var clearedOnStart = false
        val slowJob = launch(Dispatchers.Default) {
            core.prepare(quoteA.copy(memo = "stale-refresh")) {
                clearedOnStart = core.preparedData == null && core.approvedFee == null && !core.sendable
            }
        }
        slowFeeStarted.await()
        assertTrue("State must be cleared immediately before refreshFee suspends", clearedOnStart)
        assertNull(core.preparedData)
        assertNull(core.approvedFee)
        assertFalse(core.sendable)
        assertFalse(core.isPreparedFor(quoteA))

        // Starting quoteB cancels the stale in-flight slowJob and settles cleanly on quoteB
        val jobB = launch(Dispatchers.Default) {
            val res = core.prepare(quoteB)
            assertFalse(res.superseded)
            assertTrue(res.sendable)
        }
        jobB.join()
        slowJob.join()
        assertTrue("Stale in-flight preparation job must be cancelled", slowJob.isCancelled)

        assertEquals(quoteB, core.preparedData)
        assertEquals(BigDecimal("0.006"), core.approvedFee)
        assertTrue(core.isPreparedFor(quoteB))
        assertFalse(core.isPreparedFor(quoteA))

        val txResult = core.send()
        assertEquals("HASH_B", txResult.txHash)
        assertEquals("quote-B", sentMemo)
    }

    @Test
    fun `SendTransactionServiceThorchain enforces Cosmos preview approvedFee ceiling across transfer commit rebuild`() = runBlocking {
        var liveFee = BigDecimal("0.005")
        var sendCalls = 0
        var sentFee: BigDecimal? = null
        val adapter = object : SendTransactionServiceThorchain.AdapterPort {
            override val availableBalance: BigDecimal = BigDecimal("10")
            override val runeAvailableBalance: BigDecimal = BigDecimal("10")
            override val fee: BigDecimal get() = liveFee
            override val isNativeCoin: Boolean = true
            override fun validate(address: String) {
                Address.fromString(address, Network.CosmosMainnet)
            }
            override suspend fun refreshFee(): BigDecimal = liveFee
            override suspend fun send(amount: BigDecimal, address: String, memo: String?, feeAmount: BigDecimal?): String {
                sendCalls++
                sentFee = feeAmount
                return "COMMIT_TX"
            }
            override suspend fun deposit(asset: String, amount: BigDecimal, memo: String): String =
                throw AssertionError("deposit not supported")
        }

        val previewStub = SendTransactionData.Thorchain.Send(
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            amount = BigDecimal("2"),
            memo = "",
        )
        val commitReal = SendTransactionData.Thorchain.Send(
            address = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4",
            amount = BigDecimal("2"),
            memo = "order-99",
        )

        val previewCore = SendTransactionServiceThorchain.Core(adapter, BlockchainType.Cosmos)
        val previewPrepared = previewCore.prepare(previewStub)
        assertTrue(previewPrepared.sendable)
        assertEquals(BigDecimal("0.005"), previewCore.freshMaxApprovedFee())

        // 1. Live fee spikes to 0.45 ATOM before transfer commit rebuild -> MUST be rejected!
        liveFee = BigDecimal("0.45")
        val spikedCommitCore = SendTransactionServiceThorchain.Core(
            adapter = adapter,
            blockchainType = BlockchainType.Cosmos,
            maxApprovedFee = previewCore.freshMaxApprovedFee(),
        )
        val spikedPrepared = spikedCommitCore.prepare(commitReal)
        assertFalse(spikedPrepared.sendable)
        assertTrue(SendTransactionServiceThorchain.ValidationError.FeeIncreased in spikedPrepared.errors)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { spikedCommitCore.send() }
        }
        assertEquals(0, sendCalls)

        // 2. Live fee stays at or below preview ceiling (0.004 <= 0.005) -> allowed and pinned!
        liveFee = BigDecimal("0.004")
        val okCommitCore = SendTransactionServiceThorchain.Core(
            adapter = adapter,
            blockchainType = BlockchainType.Cosmos,
            maxApprovedFee = previewCore.freshMaxApprovedFee(),
        )
        val okPrepared = okCommitCore.prepare(commitReal)
        assertTrue(okPrepared.sendable)
        assertTrue(okPrepared.errors.isEmpty())
        assertEquals("COMMIT_TX", okCommitCore.send().txHash)
        assertEquals(1, sendCalls)
        assertEquals(BigDecimal("0.004"), sentFee)

        // Non-Cosmos (THORChain) does not carry a Cosmos fee ceiling
        val thorPreviewCore = SendTransactionServiceThorchain.Core(adapter, BlockchainType.Thorchain)
        assertNull(thorPreviewCore.freshMaxApprovedFee())
    }

    @Test
    fun `ThorchainAdapter toBaseUnits enforces exact precision and rejects fractional sub-uatom digits`() {
        assertEquals(BigInteger("1234567"), ThorchainAdapter.toBaseUnits(BigDecimal("1.234567"), 6))
        assertEquals(BigInteger("1000000"), ThorchainAdapter.toBaseUnits(BigDecimal("1.0000000"), 6))
        assertEquals(BigInteger.ONE, ThorchainAdapter.toBaseUnits(BigDecimal("0.000001"), 6))
        assertEquals(BigInteger.ZERO, ThorchainAdapter.toBaseUnits(BigDecimal.ZERO, 6))

        // Fractional 7-decimal ATOM amounts must be rejected instead of silently truncated
        assertThrows(IllegalArgumentException::class.java) {
            ThorchainAdapter.toBaseUnits(BigDecimal("1.0000001"), 6)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThorchainAdapter.toBaseUnits(BigDecimal("0.0000005"), 6)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThorchainAdapter.toBaseUnits(BigDecimal("-1"), 6)
        }
    }

    @Test
    fun `Thorchain, Mayachain, and Cosmos plugins classify PossiblyAccepted and BroadcastAmbiguousError as MaybeSent`() = runBlocking {
        val plugins = listOf(
            ThorchainChainPlugin(),
            MayachainChainPlugin(),
            CosmosChainPlugin(),
        )
        val expectedHash = "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789"
        val ambiguous = BroadcastAmbiguousError(expectedHash, IOException("timeout"))
        val possiblyAccepted = TransactionSender.SendError.PossiblyAccepted(expectedHash, ambiguous)
        val wrapped = RuntimeException("send failed", possiblyAccepted)

        for (plugin in plugins) {
            assertEquals(
                NodeError(preBroadcast = false, transactionHash = expectedHash),
                plugin.classifyNodeError(possiblyAccepted),
            )
            assertEquals(
                NodeError(preBroadcast = false, transactionHash = expectedHash),
                plugin.classifyNodeError(ambiguous),
            )
            assertEquals(
                NodeError(preBroadcast = false, transactionHash = expectedHash),
                plugin.classifyNodeError(wrapped),
            )

            // Definitive CheckTx rejection & pre-broadcast / unrelated errors must NOT map to MaybeSent
            assertNull(plugin.classifyNodeError(BroadcastError(5, "insufficient funds")))
            assertNull(plugin.classifyNodeError(TransactionSender.SendError.AccountNotFound()))
            assertNull(plugin.classifyNodeError(IOException("network error")))

            // End-to-end verification through SendNodeFailover -> Outcome.MaybeSent(txHash)
            val failover = SendNodeFailover(
                token = atomToken,
                classify = { plugin.classifyNodeError(it) },
                switchNode = { null },
                backgroundScope = CoroutineScope(Dispatchers.Unconfined),
                switchesNode = false,
            )
            assertEquals(
                SendNodeFailover.Outcome.MaybeSent(transactionHash = expectedHash, partlySent = false),
                failover.handle(possiblyAccepted),
            )
            assertEquals(
                SendNodeFailover.Outcome.MaybeSent(transactionHash = expectedHash, partlySent = false),
                failover.handle(ambiguous),
            )
            assertEquals(
                SendNodeFailover.Outcome.Unhandled,
                failover.handle(BroadcastError(5, "insufficient funds")),
            )
        }
    }
}
