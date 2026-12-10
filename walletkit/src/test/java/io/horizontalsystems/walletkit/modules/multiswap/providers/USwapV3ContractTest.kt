package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.horizontalsystems.marketkit.models.Blockchain
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Coin
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.SwapCommitFailure
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * Pins the THORChain Aggregator v3 wire contract on both sides of the swap API client.
 */
class USwapV3ContractTest {

    private val gson = Gson()

    private val previewTransfer: UnstoppableAPI.Response.Route = gson.fromJson(
        javaClass.classLoader!!.getResource("preview-transfer-dev.json")!!.readText(),
        UnstoppableAPI.Response.Route::class.java,
    )

    @Test
    fun `a transfer preview carries a token and a stand-in but no execution or uuid`() {
        assertEquals("preview-token-fixture", previewTransfer.previewToken)
        assertEquals("bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh", previewTransfer.stubDepositAddress)
        assertNull(previewTransfer.execution)
        assertNull(previewTransfer.uuid)
        assertEquals("NEAR", previewTransfer.providerId)
        assertEquals(BigDecimal("0.002"), previewTransfer.sellAmount)
        assertTrue(previewTransfer.expectedBuyAmountOrZero > BigDecimal.ZERO)
        assertNull(previewTransfer.minBuyAmount)
    }

    @Test
    fun `merging a commit adds the uuid and the deposit and drops the token and the stand-in`() {
        val commit = gson.fromJson(
            """
            {
              "status": "ok",
              "uuid": "b5b1b8c1-0000-4000-8000-000000000000",
              "sellAmount": "0.002",
              "expectedSellAmount": "0.00198",
              "expectedBuyAmount": "0.0615",
              "replayed": false,
              "execution": {
                "method": "transfer",
                "chain": "BTC",
                "depositAddress": "bc1qdeposit",
                "amount": "0.002",
                "asset": "BTC.BTC",
                "attachment": { "type": "text", "value": "order-42" }
              }
            }
            """.trimIndent(),
            UnstoppableAPI.Response.Commit::class.java,
        )

        val route = previewTransfer.merging(commit)

        assertEquals("b5b1b8c1-0000-4000-8000-000000000000", route.uuid)
        assertEquals("bc1qdeposit", route.execution?.resolvedDepositAddress())
        assertEquals("order-42", route.execution?.resolvedMemo())
        assertEquals(BigDecimal("0.0615"), route.expectedBuyAmount)
        assertEquals(BigDecimal("0.00198"), route.expectedSellAmount)
        assertNull(route.previewToken)
        assertNull(route.stubDepositAddress)
    }

    @Test
    fun `a commit without an execution keeps the previewed one`() {
        val commit = UnstoppableAPI.Response.Commit(status = "ok", uuid = "uuid")
        val previewed = previewTransfer.copy(
            execution = UnstoppableAPI.Response.Execution(
                method = "signed_transaction", chain = "ETH", transactions = emptyList(), approval = null,
                depositAddress = null, amount = null, asset = null, attachment = null, unsignedTx = null,
                protocol = null, inboundAddress = null, memo = null, delivery = null,
            )
        )

        assertEquals("signed_transaction", previewed.merging(commit).execution?.method)
    }

    @Test
    fun `strict track request serializes only uuid and optional inboundTxHash`() {
        val uuidOnly = JsonParser.parseString(gson.toJson(UnstoppableAPI.Request.Track(uuid = "uuid"))).asJsonObject
        assertEquals(setOf("uuid"), uuidOnly.keySet())

        val withHash = JsonParser.parseString(
            gson.toJson(UnstoppableAPI.Request.Track(uuid = "uuid", inboundTxHash = "0xabc123"))
        ).asJsonObject
        assertEquals(setOf("uuid", "inboundTxHash"), withHash.keySet())
        assertEquals("0xabc123", withHash["inboundTxHash"].asString)
    }

    @Test
    fun `networkFee serializes legacy, eip1559, utxo (including doge and zec), and solana`() {
        val legacy = JsonParser.parseString(
            gson.toJson(UnstoppableAPI.Request.NetworkFee(kind = "legacy", gasPrice = "30000000000"))
        ).asJsonObject
        assertEquals(setOf("kind", "gasPrice"), legacy.keySet())

        val doge = Token(Coin("dogecoin", "Dogecoin", "DOGE"), Blockchain(BlockchainType.Dogecoin, "Dogecoin", null), TokenType.Native, 8)
        val dogeFee = UnstoppableAPI.Request.NetworkFee.of(doge, SendTransactionSettings.Btc(feeRate = 1000))
        assertEquals("utxo", dogeFee?.kind)
        assertEquals(1000, dogeFee?.feeRate)

        val zec = Token(Coin("zcash", "Zcash", "ZEC"), Blockchain(BlockchainType.Zcash, "Zcash", null), TokenType.Native, 8)
        val zecFee = UnstoppableAPI.Request.NetworkFee.of(zec, SendTransactionSettings.Zcash(feeRate = 5))
        assertEquals("utxo", zecFee?.kind)
        assertEquals(5, zecFee?.feeRate)

        val sol = Token(Coin("solana", "Solana", "SOL"), Blockchain(BlockchainType.Solana, "Solana", null), TokenType.Native, 9)
        val solFee = UnstoppableAPI.Request.NetworkFee.of(sol, SendTransactionSettings.Solana(computeUnitPrice = 25_000))
        val solJson = JsonParser.parseString(gson.toJson(solFee)).asJsonObject
        assertEquals(setOf("kind", "computeUnitPrice"), solJson.keySet())
        assertEquals("solana", solJson["kind"].asString)
        assertEquals(25_000, solJson["computeUnitPrice"].asInt)
    }

    @Test
    fun `a refused commit is read from its status and body`() {
        val body = """{"status":"rate_changed","uuid":"u","field":"expectedBuyAmount","previewed":"1","committed":"0.9"}"""
        val exception = UnstoppableAPI.CommitException.from(httpException(409, body))

        assertEquals(409, exception.httpStatus)
        assertEquals("rate_changed", exception.status)
        assertEquals(SwapCommitFailure.RateChanged, exception.toSwapCommitFailure())
        assertNull(exception.providerError)
        assertFalse(exception.isAddressBlacklisted)
    }

    @Test
    fun `a provider refusal at commit carries its provider error`() {
        val body = """{"status":"provider_error","error":"Amount too small","provider":"NEAR","errorCode":"amountTooSmall","minimumAmount":"0.001"}"""
        val exception = UnstoppableAPI.CommitException.from(httpException(400, body))

        assertEquals("provider_error", exception.status)
        assertEquals("amountTooSmall", exception.providerError?.errorCode)
        assertEquals(BigDecimal("0.001"), exception.providerError?.minimumAmount)
        assertEquals(SwapCommitFailure.Failed, exception.toSwapCommitFailure())
    }

    @Test
    fun `403 addressBlacklisted is recognized on both preview and commit`() {
        val previewError = httpException(403, """{"message":"Address is blacklisted","errorCode":"addressBlacklisted"}""")
        assertTrue(USwapProvider.isAddressBlacklisted(previewError))

        val commitError = httpException(
            403,
            """{"status":"provider_error","error":"Address is blacklisted","provider":"NEAR","errorCode":"addressBlacklisted"}"""
        )
        val commitException = UnstoppableAPI.CommitException.from(commitError)
        assertTrue(commitException.isAddressBlacklisted)
        assertEquals(SwapCommitFailure.AddressBlacklisted, commitException.toSwapCommitFailure())
    }

    @Test
    fun `route parses addressRules, expiry, EIP-1559 signable tx, and provider meta`() {
        val routeJson = """
            {
              "providers": ["MAYACHAIN"],
              "sellAsset": "ETH.ETH",
              "buyAsset": "ZEC.ZEC",
              "expectedBuyAmount": "12.5",
              "minBuyAmount": "12.3",
              "expiresAt": 1790750000000,
              "addressRules": {
                "destination": {
                  "unified": { "receivers": ["sapling", "transparent"], "requiresOneOf": ["sapling", "transparent"] },
                  "transparent": true,
                  "tex": true
                }
              },
              "execution": {
                "method": "thorchain_deposit",
                "protocol": "MAYACHAIN",
                "chain": "ETH",
                "inboundAddress": "0xvault",
                "memo": "=:ZEC.ZEC:u1dest",
                "expiry": "1790750600",
                "delivery": {
                  "kind": "evm_contract_call",
                  "router": "0xrouter",
                  "unsignedTx": {
                    "kind": "evm",
                    "to": "0xrouter",
                    "from": "0xsender",
                    "value": "0x1",
                    "data": "0x44bc937b",
                    "gas": "0x5208",
                    "maxFeePerGas": "0x77359400",
                    "maxPriorityFeePerGas": "0x3b9aca00"
                  }
                }
              }
            }
        """.trimIndent()

        val route = gson.fromJson(routeJson, UnstoppableAPI.Response.Route::class.java)
        assertEquals(true, route.addressRules?.destination?.allowsUnified)
        assertEquals("1790750600", route.execution?.expiry)
        assertEquals("0x77359400", route.execution?.primarySignable?.maxFeePerGas)
        assertEquals("0x3b9aca00", route.execution?.primarySignable?.maxPriorityFeePerGas)
    }

    @Test
    fun `executionChainBlockchainType resolves both chain codes and chain ids`() {
        assertEquals(BlockchainType.Ethereum, USwapProvider.executionChainBlockchainType("ETH"))
        assertEquals(BlockchainType.Ethereum, USwapProvider.executionChainBlockchainType("1"))
        assertEquals(BlockchainType.BinanceSmartChain, USwapProvider.executionChainBlockchainType("BSC"))
        assertEquals(BlockchainType.BinanceSmartChain, USwapProvider.executionChainBlockchainType("56"))
        assertEquals(BlockchainType.Bitcoin, USwapProvider.executionChainBlockchainType("BTC"))
        assertEquals(BlockchainType.Bitcoin, USwapProvider.executionChainBlockchainType("bitcoin"))
        assertEquals(BlockchainType.Solana, USwapProvider.executionChainBlockchainType("SOL"))
        assertEquals(BlockchainType.Stellar, USwapProvider.executionChainBlockchainType("XLM"))
        assertEquals(BlockchainType.Dogecoin, USwapProvider.executionChainBlockchainType("DOGE"))
        assertEquals(BlockchainType.Zcash, USwapProvider.executionChainBlockchainType("ZEC"))
        assertEquals(BlockchainType.Thorchain, USwapProvider.executionChainBlockchainType("THOR"))
        assertEquals(BlockchainType.Mayachain, USwapProvider.executionChainBlockchainType("MAYA"))
        assertEquals(BlockchainType.Arc, USwapProvider.executionChainBlockchainType("ARC"))
        assertNull(USwapProvider.executionChainBlockchainType("UNKNOWN_CHAIN"))
    }

    @Test
    fun `THORCHAIN thorchain_deposit preview routes parse secured assets and transparent ZEC addressRules`() {
        val routeJson = """
            {
              "providers": ["THORCHAIN"],
              "sellAsset": "BTC-BTC",
              "buyAsset": "ZEC.ZEC",
              "expectedBuyAmount": "24.5",
              "minBuyAmount": "24.1",
              "previewToken": "tok-tc-zec",
              "addressRules": {
                "destination": {
                  "transparent": true,
                  "tex": true
                }
              },
              "execution": {
                "method": "thorchain_deposit",
                "protocol": "THORCHAIN",
                "chain": "THOR",
                "inboundAddress": null,
                "amount": "0.1",
                "asset": "BTC-BTC",
                "memo": "=:ZEC.ZEC:t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU:2410000000/1/0",
                "expiry": "1790750600",
                "delivery": {
                  "kind": "cosmos_memo"
                }
              }
            }
        """.trimIndent()

        val route = gson.fromJson(routeJson, UnstoppableAPI.Response.Route::class.java)
        assertEquals("THORCHAIN", route.providerId)
        assertEquals(false, route.addressRules?.destination?.allowsUnified)
        assertEquals(true, route.addressRules?.destination?.transparent)
        assertEquals(true, route.addressRules?.destination?.tex)
        assertTrue(ThorChainDepositRoute.isVaultDeposit(route.execution))
        assertEquals("cosmos_memo", route.execution?.delivery?.kind)
        assertEquals(
            ThorChainDepositRoute.SettlementTransfer.Deposit("=:ZEC.ZEC:t1Rv4exT7bqhZqi2j7xz8bUHDMxwosrjADU:2410000000/1/0"),
            ThorChainDepositRoute.settlementTransfer(route.execution!!),
        )
    }

    private fun httpException(code: Int, body: String): retrofit2.HttpException {
        val response = retrofit2.Response.error<Any>(code, body.toResponseBody("application/json".toMediaType()))
        return retrofit2.HttpException(response)
    }
}
