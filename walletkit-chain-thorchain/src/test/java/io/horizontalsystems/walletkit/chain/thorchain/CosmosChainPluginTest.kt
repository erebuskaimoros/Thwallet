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
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.walletkit.core.ICoinManager
import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import io.horizontalsystems.walletkit.core.adapters.ThorchainTransactionConverter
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
import io.horizontalsystems.walletkit.modules.thorchainnetwork.ThorchainNetworkPage
import io.horizontalsystems.walletkit.modules.transactions.TransactionSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
