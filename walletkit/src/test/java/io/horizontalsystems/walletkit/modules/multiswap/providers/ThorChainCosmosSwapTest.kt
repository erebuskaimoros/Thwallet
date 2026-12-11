package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionData
import io.horizontalsystems.walletkit.modules.privatesend.PrivateSendDepositBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class ThorChainCosmosSwapTest {

    private val gson = Gson()

    private val atomNative = Token(
        coin = Coin("cosmos", "Cosmos Hub", "ATOM"),
        blockchain = Blockchain(BlockchainType.Cosmos, "Cosmos Hub", null),
        type = TokenType.Native,
        decimals = 6,
    )
    private val cosmosNonNative = Token(
        coin = Coin("cosmos-ibc", "IBC Token", "IBC"),
        blockchain = Blockchain(BlockchainType.Cosmos, "Cosmos Hub", null),
        type = TokenType.ThorchainAsset("ibc/abc"),
        decimals = 6,
    )
    private val btcNative = Token(
        coin = Coin("bitcoin", "Bitcoin", "BTC"),
        blockchain = Blockchain(BlockchainType.Bitcoin, "Bitcoin", null),
        type = TokenType.Native,
        decimals = 8,
    )

    private val thorProvider = USwapProvider(
        provider = UProvider.ThorChain,
        supportsSourceToken = MultiSwapProviderRegistry::supportsThorChainDepositSource,
    ).apply {
        seedForTesting(
            assets = mapOf(
                atomNative to "GAIA.ATOM",
                cosmosNonNative to "GAIA.IBC",
                btcNative to "BTC.BTC",
            )
        )
    }

    @Test
    fun `u_THORCHAIN supports native GAIA ATOM on both buy and sell sides and excludes non-native tokens and memoless`() {
        assertTrue(MultiSwapProviderRegistry.supportsThorChainDepositSource(atomNative))
        assertFalse(MultiSwapProviderRegistry.supportsThorChainDepositSource(cosmosNonNative))
        assertFalse(MultiSwapProviderRegistry.supportsThorChainMemolessSource(atomNative))

        assertTrue(thorProvider.supports(atomNative, btcNative))
        assertTrue(thorProvider.supports(btcNative, atomNative))
        assertFalse(thorProvider.supports(cosmosNonNative, btcNative))

        // Maya Protocol excludes Cosmos Hub as a source chain
        assertFalse(MultiSwapProviderRegistry.supportsMayaDepositSource(atomNative))
        assertTrue(MultiSwapProviderRegistry.supportsMayaDepositSource(btcNative))
        val mayaProvider = USwapProvider(
            provider = UProvider.Maya,
            supportsSourceToken = MultiSwapProviderRegistry::supportsMayaDepositSource,
        ).apply {
            seedForTesting(assets = mapOf(atomNative to "GAIA.ATOM", btcNative to "BTC.BTC"))
        }
        assertFalse(mayaProvider.supports(atomNative, btcNative))
        assertTrue(mayaProvider.supports(btcNative, atomNative))
    }

    @Test
    fun `GAIA ATOM sell preview routes cosmos_memo with inboundAddress to SendTransactionData Thorchain Send`() {
        val vault = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx"
        val btcDest = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"
        val memo = "=:b:$btcDest:27504/1/0"
        val routeJson = """
            {
              "providers": ["THORCHAIN"],
              "sellAsset": "GAIA.ATOM",
              "buyAsset": "BTC.BTC",
              "sellAmount": "50",
              "expectedBuyAmount": "0.0025",
              "minBuyAmount": "0.00245",
              "previewToken": "tok-gaia-btc",
              "execution": {
                "method": "thorchain_deposit",
                "protocol": "THORCHAIN",
                "chain": "GAIA",
                "inboundAddress": "$vault",
                "amount": "50",
                "asset": "GAIA.ATOM",
                "memo": "$memo",
                "expiry": "1790750600",
                "delivery": { "kind": "cosmos_memo" }
              }
            }
        """.trimIndent()

        val route = gson.fromJson(routeJson, UnstoppableAPI.Response.Route::class.java)
        val execution = route.execution!!

        assertEquals(BlockchainType.Cosmos, USwapProvider.executionChainBlockchainType(execution.chain!!))
        ThorChainDepositRoute.requireVaultDeposit(UProvider.ThorChain, execution)
        ThorChainDepositRoute.requireMemoDestination(execution, btcDest, BlockchainType.Bitcoin)
        assertEquals(vault, execution.resolvedDepositAddress())
        assertEquals(memo, USwapProvider.resolveDisplayDepositMemo(execution, BlockchainType.Cosmos))

        val txData = thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), route) as SendTransactionData.Thorchain.Send
        assertEquals(vault, txData.address)
        assertEquals(BigDecimal("50"), txData.amount)
        assertEquals(memo, txData.memo)
    }

    @Test
    fun `GAIA ATOM sell refuses missing or blank inboundAddress and never produces MsgDeposit`() {
        val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:27504/1/0"
        for (inbound in listOf(null, "", "   ")) {
            val route = UnstoppableAPI.Response.Route(
                sellAsset = "GAIA.ATOM",
                buyAsset = "BTC.BTC",
                expectedBuyAmount = BigDecimal("0.0025"),
                minBuyAmount = BigDecimal("0.00245"),
                estimatedTime = null,
                approvalSpender = null,
                execution = UnstoppableAPI.Response.Execution(
                    method = ThorChainDepositRoute.METHOD,
                    chain = "GAIA",
                    transactions = null,
                    approval = null,
                    depositAddress = null,
                    amount = "50",
                    asset = "GAIA.ATOM",
                    attachment = null,
                    unsignedTx = null,
                    protocol = "THORCHAIN",
                    inboundAddress = inbound,
                    memo = memo,
                    delivery = UnstoppableAPI.Response.Delivery(
                        kind = ThorChainDepositRoute.COSMOS_MEMO_DELIVERY,
                        router = null,
                        approval = null,
                        shieldedMemoAddress = null,
                        unsignedTx = null,
                    ),
                ),
                uuid = null,
            )

            assertThrows(IllegalStateException::class.java) {
                thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), route)
            }
        }
    }

    @Test
    fun `GAIA ATOM sell preview rejects non-cosmos inboundAddress, wrong delivery kind, wrong chain, and bad transfer depositAddress`() {
        val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:27504/1/0"
        val validVault = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx"

        fun cosmosVaultRoute(
            inbound: String? = validVault,
            chain: String? = "GAIA",
            deliveryKind: String? = ThorChainDepositRoute.COSMOS_MEMO_DELIVERY,
        ) = UnstoppableAPI.Response.Route(
            sellAsset = "GAIA.ATOM",
            buyAsset = "BTC.BTC",
            expectedBuyAmount = BigDecimal("0.0025"),
            minBuyAmount = BigDecimal("0.00245"),
            estimatedTime = null,
            approvalSpender = null,
            execution = UnstoppableAPI.Response.Execution(
                method = ThorChainDepositRoute.METHOD,
                chain = chain,
                transactions = null,
                approval = null,
                depositAddress = null,
                amount = "50",
                asset = "GAIA.ATOM",
                attachment = null,
                unsignedTx = null,
                protocol = "THORCHAIN",
                inboundAddress = inbound,
                memo = memo,
                delivery = deliveryKind?.let {
                    UnstoppableAPI.Response.Delivery(
                        kind = it,
                        router = null,
                        approval = null,
                        shieldedMemoAddress = null,
                        unsignedTx = null,
                    )
                },
            ),
            uuid = null,
        )

        for (badInbound in listOf(
            "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0",
            "maya1gm00vwsfcp48enm4uv9e5dhm37jtd0ye2fs0sl",
            "0x6b4068070d95d87b321909bb21c8979fba2b8876",
            " $validVault",
            "$validVault ",
        )) {
            assertThrows(IllegalStateException::class.java) {
                thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), cosmosVaultRoute(inbound = badInbound))
            }
        }

        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), cosmosVaultRoute(deliveryKind = "utxo_op_return"))
        }
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), cosmosVaultRoute(deliveryKind = null))
        }
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(atomNative, BigDecimal("50"), cosmosVaultRoute(chain = "THOR"))
        }

        // Transfer routes on Cosmos Hub also reject non-cosmos deposit addresses
        assertThrows(IllegalStateException::class.java) {
            thorProvider.depositTransactionData(
                tokenIn = atomNative,
                depositAmount = BigDecimal("10"),
                depositAddress = "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0",
                attachment = null,
            )
        }
    }

    @Test
    fun `BTC to GAIA ATOM buy route validates cosmos destination address and builds BTC vault deposit`() {
        val cosmosDest = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"
        val btcVault = "bc1qvault0000000000000000000000000000000000"
        val memo = "=:GAIA.ATOM:$cosmosDest:100000000/1/0"
        val route = UnstoppableAPI.Response.Route(
            sellAsset = "BTC.BTC",
            buyAsset = "GAIA.ATOM",
            expectedBuyAmount = BigDecimal("100"),
            minBuyAmount = BigDecimal("98"),
            estimatedTime = null,
            approvalSpender = null,
            execution = UnstoppableAPI.Response.Execution(
                method = ThorChainDepositRoute.METHOD,
                chain = "BTC",
                transactions = null,
                approval = null,
                depositAddress = null,
                amount = "0.01",
                asset = "BTC.BTC",
                attachment = null,
                unsignedTx = null,
                protocol = "THORCHAIN",
                inboundAddress = btcVault,
                memo = memo,
                delivery = UnstoppableAPI.Response.Delivery(
                    kind = "utxo_op_return",
                    router = null,
                    approval = null,
                    shieldedMemoAddress = null,
                    unsignedTx = null,
                ),
            ),
            uuid = null,
        )

        val execution = route.execution!!
        ThorChainDepositRoute.requireVaultDeposit(UProvider.ThorChain, execution)
        ThorChainDepositRoute.requireMemoDestination(execution, cosmosDest, BlockchainType.Cosmos)
        ThorChainDepositRoute.requireMemoDestination(execution, cosmosDest.uppercase(), BlockchainType.Cosmos)

        assertThrows(IllegalStateException::class.java) {
            ThorChainDepositRoute.requireMemoDestination(
                execution,
                "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
                BlockchainType.Cosmos,
            )
        }

        val btcTxData = thorProvider.getSendTransactionData(btcNative, BigDecimal("0.01"), route) as SendTransactionData.Btc
        assertEquals(btcVault, btcTxData.address)
        assertEquals(BigDecimal("0.01"), btcTxData.amount)
        assertEquals(memo, btcTxData.memo)
        assertTrue(btcTxData.changeToFirstInput)
    }

    @Test
    fun `Cosmos Hub delivers public on-chain memos and builds transfer send data`() {
        assertEquals(MemoDelivery.OnChainPublic, BlockchainType.Cosmos.memoDelivery)
        assertTrue(BlockchainType.Cosmos.memoDelivery.deliversAttachment)

        val deposit = PrivateSendDepositBuilder.build(
            token = atomNative,
            amount = BigDecimal("10"),
            address = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx",
            attachment = UnstoppableAPI.Response.Attachment("text", "order-123"),
        ) as SendTransactionData.Thorchain.Send

        assertEquals("cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx", deposit.address)
        assertEquals(BigDecimal("10"), deposit.amount)
        assertEquals("order-123", deposit.memo)
    }

    @Test
    fun `Cosmos transfer route validates exact 6-decimal uatom precision, execution chain, and attachment type`() {
        val validCosmosAddress = "cosmos10y356csjsefu3gtqe505he6p40a8dm7kmqr0nx"
        val validThorAddress = "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"
        val runeNative = Token(
            coin = Coin("thorchain", "THORChain", "RUNE"),
            blockchain = Blockchain(BlockchainType.Thorchain, "THORChain", null),
            type = TokenType.Native,
            decimals = 8,
        )

        fun transferRoute(
            chain: String? = "GAIA",
            depositAddress: String = validCosmosAddress,
            attachment: UnstoppableAPI.Response.Attachment? = UnstoppableAPI.Response.Attachment("text", "order-123"),
        ) = UnstoppableAPI.Response.Route(
            sellAsset = "GAIA.ATOM",
            buyAsset = "BTC.BTC",
            expectedBuyAmount = BigDecimal("0.001"),
            minBuyAmount = BigDecimal("0.00095"),
            estimatedTime = null,
            approvalSpender = null,
            execution = UnstoppableAPI.Response.Execution(
                method = "transfer",
                chain = chain,
                transactions = null,
                approval = null,
                depositAddress = depositAddress,
                amount = "1.234567",
                asset = "GAIA.ATOM",
                attachment = attachment,
                unsignedTx = null,
                protocol = null,
                inboundAddress = null,
                memo = null,
                delivery = null,
            ),
            uuid = "order-uuid",
        )

        // Exact 6-decimal uatom, matching chain ("GAIA" / "cosmoshub-4" / null), text & memo attachments succeed
        val okText = thorProvider.getSendTransactionData(
            atomNative,
            BigDecimal("1.234567"),
            transferRoute(chain = "GAIA", attachment = UnstoppableAPI.Response.Attachment("text", "order-123")),
        ) as SendTransactionData.Thorchain.Send
        assertEquals(validCosmosAddress, okText.address)
        assertEquals(BigDecimal("1.234567"), okText.amount)
        assertEquals("order-123", okText.memo)

        val okMemo = thorProvider.getSendTransactionData(
            atomNative,
            BigDecimal("1.0000000"), // harmless trailing zero beyond 6 decimals
            transferRoute(chain = "cosmoshub-4", attachment = UnstoppableAPI.Response.Attachment("memo", "order-456")),
        ) as SendTransactionData.Thorchain.Send
        assertEquals("order-456", okMemo.memo)

        val okNoAttachment = thorProvider.getSendTransactionData(
            atomNative,
            BigDecimal("1"),
            transferRoute(chain = null, attachment = null),
        ) as SendTransactionData.Thorchain.Send
        assertEquals("", okNoAttachment.memo)

        // Fractional 7-decimal ATOM amounts must be rejected (never silently truncated)
        assertThrows(IllegalArgumentException::class.java) {
            thorProvider.getSendTransactionData(atomNative, BigDecimal("1.0000005"), transferRoute())
        }
        assertThrows(IllegalArgumentException::class.java) {
            thorProvider.getSendTransactionData(atomNative, BigDecimal("0.0000001"), transferRoute())
        }

        // Mismatched execution.chain on transfer route must be rejected
        for (badChain in listOf("THOR", "MAYA", "ETH", "OSMOSIS")) {
            assertThrows(IllegalStateException::class.java) {
                thorProvider.getSendTransactionData(atomNative, BigDecimal("1"), transferRoute(chain = badChain))
            }
        }
        assertThrows(IllegalStateException::class.java) {
            thorProvider.getSendTransactionData(
                runeNative,
                BigDecimal("1"),
                transferRoute(chain = "GAIA", depositAddress = validThorAddress),
            )
        }

        // Unsupported attachment types must be rejected rather than blindly copied into memo
        for (badAttachment in listOf(
            UnstoppableAPI.Response.Attachment("destination_tag", "12345"),
            UnstoppableAPI.Response.Attachment("binary", "deadbeef"),
            UnstoppableAPI.Response.Attachment("refund_tag", "abc"),
            UnstoppableAPI.Response.Attachment("", "abc"),
        )) {
            assertThrows(IllegalStateException::class.java) {
                thorProvider.getSendTransactionData(atomNative, BigDecimal("1"), transferRoute(attachment = badAttachment))
            }
        }
    }
}
