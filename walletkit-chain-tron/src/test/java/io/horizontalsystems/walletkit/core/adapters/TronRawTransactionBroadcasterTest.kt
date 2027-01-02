package io.horizontalsystems.walletkit.core.adapters

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.transaction.Signer
import io.horizontalsystems.walletkit.core.toRawHexString
import io.horizontalsystems.walletkit.modules.multiswap.sendtransaction.SendTransactionServiceTron
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URL
import java.security.MessageDigest

class TronRawTransactionBroadcasterTest {

    private val memo = "=:b:bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq:240909/0/2"
    private val memoHex = memo.toByteArray(Charsets.UTF_8).toRawHexString()
    private val ownerHex = "41" + "11".repeat(20)
    private val vaultHex = "41" + "22".repeat(20)
    private val usdtHex = "41a614f803b6fd780986a42c78ec9c7f77e6ded13c"

    @Test
    fun `TronKit round trips the exact memo and signed transaction fields`() {
        val rawTxJson = sampleTransferTxJson(memoHex)
        val original = JsonParser.parseString(rawTxJson).asJsonObject
        val gson = Gson()
        val createdTx = gson.fromJson(rawTxJson, CreatedTransaction::class.java)
        assertEquals(memoHex, createdTx.raw_data.data)
        assertNull(gson.fromJson(sampleTransferTxJson(null), CreatedTransaction::class.java).raw_data.data)

        val roundTrip = JsonParser.parseString(gson.toJson(createdTx)).asJsonObject
        assertEquals(memoHex, roundTrip.getAsJsonObject("raw_data").get("data").asString)
        assertEquals(original.get("raw_data_hex"), roundTrip.get("raw_data_hex"))
        assertEquals(original.get("txID"), roundTrip.get("txID"))
    }

    @Test
    fun `buildSignedBroadcastJson adds only the signature and preserves the complete transaction and memo`() {
        val rawTxJson = sampleTransferTxJson(memoHex)

        assertTrue(TronRawTransactionBroadcaster.hasRawDataMemo(rawTxJson))
        assertFalse(TronRawTransactionBroadcaster.hasRawDataMemo(sampleTransferTxJson(null)))

        val createdTx = Gson().fromJson(rawTxJson, CreatedTransaction::class.java)
        val parsedContract = Contract.from(createdTx.raw_data.contract.single())
        assertTrue(parsedContract is TransferContract)

        // Sign with real TronKit Signer and verify our broadcaster preserves raw_data.data verbatim
        val signer = Signer(BigInteger("1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef", 16))
        val signatureHex = signer.sign(createdTx).toRawHexString()
        assertEquals(130, signatureHex.length) // 65-byte r||s||v hex

        val signedJson = TronRawTransactionBroadcaster.buildSignedBroadcastJson(rawTxJson, signatureHex)
        val signedObj = JsonParser.parseString(signedJson).asJsonObject
        assertEquals(false, signedObj.get("visible").asBoolean)
        assertEquals(createdTx.txID, signedObj.get("txID").asString)
        assertEquals(createdTx.raw_data_hex, signedObj.get("raw_data_hex").asString)
        assertEquals(memoHex, signedObj.getAsJsonObject("raw_data").get("data").asString)
        assertEquals(1, signedObj.getAsJsonArray("signature").size())
        assertEquals(signatureHex, signedObj.getAsJsonArray("signature")[0].asString)
        assertEquals(JsonParser.parseString(rawTxJson), signedObj.deepCopy().apply { remove("signature") })
    }

    @Test
    fun `TronKit parses live-shaped TRC-20 TriggerSmartContract even when call_value is omitted`() {
        val calldata = "a9059cbb" + "22".repeat(20).padStart(64, '0') + "0bebc200".padStart(64, '0')
        val rawTxJson = """{"visible":false,"txID":"${"aa".repeat(32)}","raw_data":{"data":"$memoHex","contract":[{"type":"TriggerSmartContract","parameter":{"type_url":"type.googleapis.com/protocol.TriggerSmartContract","value":{"owner_address":"$ownerHex","contract_address":"$usdtHex","data":"$calldata"}}}],"ref_block_bytes":"1234","ref_block_hash":"5656565656565656","expiration":1796941636000,"timestamp":1796941000000,"fee_limit":100000000},"raw_data_hex":"0a021234"}"""
        val createdTx = Gson().fromJson(rawTxJson, CreatedTransaction::class.java)
        val contract = Contract.from(createdTx.raw_data.contract.single())
        assertTrue(contract is TriggerSmartContract)
        assertNotNull(contract)

        // Verify SendTransactionServiceTron.extractTrc20Amount decodes both a9059cbb and 44bc937b
        assertEquals(0, BigDecimal("200").compareTo(SendTransactionServiceTron.extractTrc20Amount(createdTx, 6)))

        val depositWithExpiryCalldata = "44bc937b" +
            "22".repeat(20).padStart(64, '0') +
            "a614f803b6fd780986a42c78ec9c7f77e6ded13c".padStart(64, '0') +
            "1dcd6500".padStart(64, '0') + // 500_000_000 = 500 USDT
            "000000a0".padStart(64, '0') +
            "6b1a0000".padStart(64, '0')
        val routerTxJson = """{"visible":false,"txID":"${"bb".repeat(32)}","raw_data":{"contract":[{"type":"TriggerSmartContract","parameter":{"type_url":"type.googleapis.com/protocol.TriggerSmartContract","value":{"owner_address":"$ownerHex","contract_address":"$usdtHex","data":"$depositWithExpiryCalldata"}}}],"ref_block_bytes":"1234","ref_block_hash":"5656565656565656","expiration":1796941636000,"timestamp":1796941000000,"fee_limit":100000000},"raw_data_hex":"0a021234"}"""
        val routerCreatedTx = Gson().fromJson(routerTxJson, CreatedTransaction::class.java)
        assertEquals(0, BigDecimal("500").compareTo(SendTransactionServiceTron.extractTrc20Amount(routerCreatedTx, 6)))

        // Non-TRC20 TransferContract returns null
        val transferCreatedTx = Gson().fromJson(sampleTransferTxJson(memoHex), CreatedTransaction::class.java)
        assertNull(SendTransactionServiceTron.extractTrc20Amount(transferCreatedTx, 6))
    }

    @Test
    fun `default broadcaster OkHttpClient disables HTTP and HTTPS redirects to prevent API key leakage`() {
        assertFalse(TronRawTransactionBroadcaster.defaultClient.followRedirects)
        assertFalse(TronRawTransactionBroadcaster.defaultClient.followSslRedirects)
    }

    @Test
    fun `broadcastSignedTransaction posts exact JSON with raw_data data, handles headers, 429 rotation, and error decoding`() = runBlocking {
        val rawTxJson = sampleTransferTxJson(memoHex)
        val expectedTxId = JsonParser.parseString(rawTxJson).asJsonObject.get("txID").asString
        val signedJson = TronRawTransactionBroadcaster.buildSignedBroadcastJson(rawTxJson, "ab".repeat(65))

        // Verify broadcastUrl never introduces double slashes
        assertEquals(
            "https://tron-rpc.unstoppable.money/wallet/broadcasttransaction",
            TronRawTransactionBroadcaster.broadcastUrl(URL("https://tron-rpc.unstoppable.money/")),
        )
        assertEquals(
            "https://api.trongrid.io/wallet/broadcasttransaction",
            TronRawTransactionBroadcaster.broadcastUrl(URL("https://api.trongrid.io")),
        )

        val seenKeys = mutableListOf<String?>()
        var capturedBody: String? = null
        var capturedAuth: String? = null
        var capturedUrl: String? = null

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                capturedUrl = req.url.toString()
                capturedAuth = req.header("Authorization")
                seenKeys.add(req.header("TRON-PRO-API-KEY"))
                val buf = Buffer()
                req.body!!.writeTo(buf)
                capturedBody = buf.readUtf8()

                val code = if (seenKeys.size == 1) 429 else 200
                val body = if (code == 429) {
                    """{"Error":"rate limited"}"""
                } else {
                    """{"result":true,"txid":"$expectedTxId"}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Too Many Requests")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val txId = TronRawTransactionBroadcaster.broadcastSignedTransaction(
            baseUrl = URL("https://tron-rpc.unstoppable.money/"),
            apiKeys = listOf("key-1", "key-2"),
            auth = "user:pass",
            signedJson = signedJson,
            fallbackTxId = "fallback",
            client = client,
        )

        assertEquals(expectedTxId, txId)
        assertEquals("https://tron-rpc.unstoppable.money/wallet/broadcasttransaction", capturedUrl)
        assertEquals(listOf("key-1", "key-2"), seenKeys)
        assertTrue(capturedAuth!!.startsWith("Basic "))

        assertEquals(signedJson, capturedBody)
        val posted = JsonParser.parseString(capturedBody).asJsonObject
        assertEquals(memoHex, posted.getAsJsonObject("raw_data").get("data").asString)
        assertEquals("ab".repeat(65), posted.getAsJsonArray("signature")[0].asString)

        // Verify node error response decodes hex message and throws IllegalStateException
        val errorClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val hexMsg = "Validate signature error".toByteArray(Charsets.UTF_8).toRawHexString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"result":false,"code":"SIGERROR","message":"$hexMsg"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                TronRawTransactionBroadcaster.broadcastSignedTransaction(
                    baseUrl = URL("https://tron-rpc.unstoppable.money/"),
                    apiKeys = emptyList(),
                    auth = null,
                    signedJson = signedJson,
                    fallbackTxId = "fallback",
                    client = errorClient,
                )
            }
        }
        assertTrue(error.message!!.contains("SIGERROR"))
        assertTrue(error.message!!.contains("Validate signature error"))
    }

    private fun sampleTransferTxJson(dataHex: String?): String {
        val rawBytes = ByteArrayOutputStream().apply {
            // Minimal valid raw_data_hex bytes (deterministic for SHA256 -> txID & Signer.sign)
            write(byteArrayOf(0x0A, 0x02, 0x12, 0x34))
            if (dataHex != null) {
                val memoBytes = dataHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                write(0x52) // field 10, wire type 2
                write(memoBytes.size)
                write(memoBytes)
            }
        }.toByteArray()
        val rawDataHex = rawBytes.toRawHexString()
        val txId = MessageDigest.getInstance("SHA-256").digest(rawBytes).toRawHexString()
        val dataField = dataHex?.let { "\"data\":\"$it\"," } ?: ""
        return """{"visible":false,"txID":"$txId","raw_data":{${dataField}"contract":[{"type":"TransferContract","parameter":{"type_url":"type.googleapis.com/protocol.TransferContract","value":{"owner_address":"$ownerHex","to_address":"$vaultHex","amount":1000000000}}}],"ref_block_bytes":"1234","ref_block_hash":"5656565656565656","expiration":1796941636000,"timestamp":1796941000000},"raw_data_hex":"$rawDataHex"}"""
    }
}
