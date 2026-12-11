package io.horizontalsystems.walletkit.modules.multiswap.providers

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.horizontalsystems.bitcoincore.crypto.Base58
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * Strict integrity and semantic validator for server-built TRON `thorchain_deposit` transactions.
 *
 * `tron-kit-android`'s `Signer.sign(CreatedTransaction)` signs `SHA256(raw_data_hex)` directly
 * without verifying `txID` or cross-checking `raw_data` JSON against the protobuf bytes in
 * `raw_data_hex`. This validator decodes `raw_data_hex` directly with a zero-dependency protobuf
 * wire reader, verifies `SHA256(raw_data_hex) == txID`, enforces `visible == false`, and
 * cross-checks every protobuf field AND JSON `raw_data` field against `sourceAddress`,
 * `inboundAddress`, `tokenIn`, `amountIn`, `delivery.router`, and `execution.memo`.
 */
object ThorChainTronDeposit {
    private const val CONTRACT_TYPE_TRANSFER = 1
    private const val CONTRACT_TYPE_TRIGGER_SMART_CONTRACT = 31

    private const val TYPE_URL_TRANSFER = "type.googleapis.com/protocol.TransferContract"
    private const val TYPE_URL_TRIGGER_SMART_CONTRACT = "type.googleapis.com/protocol.TriggerSmartContract"

    private const val TRC20_TRANSFER_SELECTOR = "a9059cbb"
    private const val DEPOSIT_WITH_EXPIRY_SELECTOR = "44bc937b"
    private val ZERO_EVM_ADDRESS = ByteArray(20)

    private const val TRON_ADDRESS_PREFIX: Byte = 0x41

    fun validateTronVaultDeposit(
        execution: Execution,
        tokenIn: Token,
        amountIn: BigDecimal,
        sourceAddress: String,
    ) {
        if (execution.method != ThorChainDepositRoute.METHOD) return
        if (tokenIn.blockchainType != BlockchainType.Tron) {
            throw IllegalStateException("Expected TRON token for TRON vault deposit validation")
        }

        val signable = execution.primarySignable?.takeIf { it.kind == "tron" }
            ?: throw IllegalStateException("No tron tx found")
        val txElement = signable.tx
            ?: throw IllegalStateException("No tron tx payload found")
        if (!txElement.isJsonObject) {
            throw IllegalStateException("TRON vault deposit tx must be a JSON object")
        }
        val tx = txElement.asJsonObject

        // 0. Refuse any top-level Error reported by TronGrid / node.
        tx.get("Error")?.takeIf { !it.isJsonNull }?.let { errEl ->
            val msg = if (errEl.isJsonPrimitive && errEl.asJsonPrimitive.isString) errEl.asString else errEl.toString()
            if (msg.isNotBlank()) {
                throw IllegalStateException("TRON vault deposit carries top-level Error: $msg")
            }
        }

        // 1. Require visible == false (41-prefixed hex addresses).
        val visible = tx.get("visible")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean
            ?: throw IllegalStateException("TRON vault deposit missing boolean `visible`")
        if (visible) {
            throw IllegalStateException("TRON vault deposit must have visible=false")
        }

        // 2. Require non-empty valid hex raw_data_hex AND SHA256(raw_data_hex) == txID.
        val rawDataHex = tx.requireString("raw_data_hex")
        val rawDataBytes = decodeStrictHex(rawDataHex, "raw_data_hex")
        if (rawDataBytes.isEmpty()) {
            throw IllegalStateException("TRON vault deposit raw_data_hex is empty")
        }
        val txId = tx.requireString("txID")
        val txIdBytes = decodeStrictHex(txId, "txID")
        if (txIdBytes.size != 32) {
            throw IllegalStateException("TRON vault deposit txID must be 32 bytes")
        }
        val computedTxId = sha256(rawDataBytes)
        if (!computedTxId.contentEquals(txIdBytes)) {
            throw IllegalStateException("TRON vault deposit SHA256(raw_data_hex) does not match txID")
        }

        // 3. Parse JSON raw_data and protobuf Transaction.raw; require contract count == 1 in both.
        val rawDataJson = tx.get("raw_data")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw IllegalStateException("TRON vault deposit missing raw_data")
        val contractsJson = rawDataJson.get("contract")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: throw IllegalStateException("TRON vault deposit missing raw_data.contract")
        if (contractsJson.size() != 1) {
            throw IllegalStateException("TRON vault deposit must contain exactly 1 contract")
        }
        val contractJson = contractsJson[0]
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw IllegalStateException("TRON vault deposit contract entry must be a JSON object")

        val protoRaw = decodeTransactionRaw(rawDataBytes)
        if (protoRaw.contracts.size != 1) {
            throw IllegalStateException("TRON protobuf Transaction.raw must contain exactly 1 contract")
        }
        val protoContract = protoRaw.contracts.single()

        // Cross-check Permission_id (must be 0 / absent).
        val jsonPermissionId = contractJson.optionalBigInteger("Permission_id") ?: BigInteger.ZERO
        if (jsonPermissionId != BigInteger.ZERO || protoContract.permissionId != 0L) {
            throw IllegalStateException("TRON vault deposit must not use custom Permission_id")
        }

        // Reject injected JSON raw_data.auths / raw_data.scripts.
        rawDataJson.get("auths")?.takeIf { !it.isJsonNull }?.let { authsEl ->
            if (!authsEl.isJsonArray || authsEl.asJsonArray.size() != 0) {
                throw IllegalStateException("TRON vault deposit raw_data.auths must be empty")
            }
        }
        rawDataJson.get("scripts")?.takeIf { !it.isJsonNull }?.let { scriptsEl ->
            if (!scriptsEl.isJsonPrimitive || !scriptsEl.asJsonPrimitive.isString || scriptsEl.asString.isNotEmpty()) {
                throw IllegalStateException("TRON vault deposit raw_data.scripts must be empty")
            }
        }

        // Cross-check Transaction.raw header fields & fee_limit between JSON and protobuf.
        val jsonRefBlockBytes = rawDataJson.optionalString("ref_block_bytes")
            ?.let { decodeStrictHex(it, "raw_data.ref_block_bytes") } ?: ByteArray(0)
        if (!protoRaw.refBlockBytes.contentEquals(jsonRefBlockBytes)) {
            throw IllegalStateException("TRON vault deposit raw_data.ref_block_bytes mismatches protobuf")
        }
        val jsonRefBlockNum = rawDataJson.optionalBigInteger("ref_block_num") ?: BigInteger.ZERO
        if (jsonRefBlockNum.signum() < 0 || jsonRefBlockNum != BigInteger.valueOf(protoRaw.refBlockNum)) {
            throw IllegalStateException("TRON vault deposit raw_data.ref_block_num mismatches protobuf")
        }
        val jsonRefBlockHash = rawDataJson.optionalString("ref_block_hash")
            ?.let { decodeStrictHex(it, "raw_data.ref_block_hash") } ?: ByteArray(0)
        if (!protoRaw.refBlockHash.contentEquals(jsonRefBlockHash)) {
            throw IllegalStateException("TRON vault deposit raw_data.ref_block_hash mismatches protobuf")
        }
        val jsonExpiration = rawDataJson.optionalBigInteger("expiration") ?: BigInteger.ZERO
        if (jsonExpiration.signum() < 0 || jsonExpiration != BigInteger.valueOf(protoRaw.expiration)) {
            throw IllegalStateException("TRON vault deposit raw_data.expiration mismatches protobuf")
        }
        val jsonTimestamp = rawDataJson.optionalBigInteger("timestamp") ?: BigInteger.ZERO
        if (jsonTimestamp.signum() < 0 || jsonTimestamp != BigInteger.valueOf(protoRaw.timestamp)) {
            throw IllegalStateException("TRON vault deposit raw_data.timestamp mismatches protobuf")
        }
        val jsonFeeLimit = rawDataJson.optionalBigInteger("fee_limit") ?: BigInteger.ZERO
        if (jsonFeeLimit.signum() < 0 || jsonFeeLimit != BigInteger.valueOf(protoRaw.feeLimit)) {
            throw IllegalStateException("TRON vault deposit raw_data.fee_limit mismatches protobuf")
        }

        // Cross-check raw_data.data between JSON and protobuf Transaction.raw.data (field 10).
        val jsonMemoHex = rawDataJson.optionalString("data")
        val jsonMemoBytes = if (jsonMemoHex != null) decodeStrictHex(jsonMemoHex, "raw_data.data") else ByteArray(0)
        if (!protoRaw.data.contentEquals(jsonMemoBytes)) {
            throw IllegalStateException("TRON vault deposit raw_data.data mismatches protobuf Transaction.raw.data")
        }

        // Expected values from verified execution + wallet state.
        val expectedOwner = normalizeTronAddressTo21Bytes(sourceAddress, "sourceAddress")
        val expectedVault = normalizeTronAddressTo21Bytes(
            execution.resolvedDepositAddress() ?: throw IllegalStateException("No TRON vault deposit address"),
            "inboundAddress",
        )
        val expectedMemo = execution.memo?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No THORChain deposit memo")
        val expectedMemoBytes = expectedMemo.toByteArray(Charsets.UTF_8)
        val expectedRawAmount = exactRawAmount(amountIn, tokenIn)

        val jsonContractType = contractJson.requireString("type")
        val paramJson = contractJson.get("parameter")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw IllegalStateException("TRON vault deposit contract missing parameter")
        val jsonTypeUrl = paramJson.requireString("type_url")
        val valueJson = paramJson.get("value")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw IllegalStateException("TRON vault deposit contract missing parameter.value")

        when (val tokenType = tokenIn.type) {
            TokenType.Native -> {
                when (protoContract.type) {
                    CONTRACT_TYPE_TRANSFER -> {
                        validateNativeTransferContract(
                            protoContract = protoContract,
                            protoMemoBytes = protoRaw.data,
                            jsonContractType = jsonContractType,
                            jsonTypeUrl = jsonTypeUrl,
                            valueJson = valueJson,
                            expectedOwner = expectedOwner,
                            expectedVault = expectedVault,
                            expectedRawAmount = expectedRawAmount,
                            expectedMemo = expectedMemo,
                            expectedMemoBytes = expectedMemoBytes,
                        )
                    }

                    CONTRACT_TYPE_TRIGGER_SMART_CONTRACT -> {
                        val router = execution.delivery?.router?.takeIf { it.isNotBlank() }
                            ?: throw IllegalStateException("Native TRX TriggerSmartContract requires delivery.router")
                        validateTriggerSmartContract(
                            protoContract = protoContract,
                            protoMemoBytes = protoRaw.data,
                            jsonContractType = jsonContractType,
                            jsonTypeUrl = jsonTypeUrl,
                            valueJson = valueJson,
                            expectedOwner = expectedOwner,
                            expectedVault = expectedVault,
                            expectedTokenContract = null,
                            expectedRouter = normalizeTronAddressTo21Bytes(router, "delivery.router"),
                            expectedRawAmount = expectedRawAmount,
                            expectedMemo = expectedMemo,
                            expectedMemoBytes = expectedMemoBytes,
                        )
                    }

                    else -> throw IllegalStateException("Unexpected TRON contract type for native TRX: ${protoContract.type}")
                }
            }

            is TokenType.Eip20 -> {
                if (protoContract.type != CONTRACT_TYPE_TRIGGER_SMART_CONTRACT) {
                    throw IllegalStateException("TRC-20 vault deposit must use TriggerSmartContract")
                }
                val expectedTokenContract = normalizeTronAddressTo21Bytes(tokenType.address, "tokenIn.address")
                val expectedRouter = execution.delivery?.router?.takeIf { it.isNotBlank() }
                    ?.let { normalizeTronAddressTo21Bytes(it, "delivery.router") }
                validateTriggerSmartContract(
                    protoContract = protoContract,
                    protoMemoBytes = protoRaw.data,
                    jsonContractType = jsonContractType,
                    jsonTypeUrl = jsonTypeUrl,
                    valueJson = valueJson,
                    expectedOwner = expectedOwner,
                    expectedVault = expectedVault,
                    expectedTokenContract = expectedTokenContract,
                    expectedRouter = expectedRouter,
                    expectedRawAmount = expectedRawAmount,
                    expectedMemo = expectedMemo,
                    expectedMemoBytes = expectedMemoBytes,
                )
            }

            else -> throw IllegalStateException("Unsupported TRON token type for THORChain vault deposit")
        }
    }

    private fun validateNativeTransferContract(
        protoContract: ProtoContract,
        protoMemoBytes: ByteArray,
        jsonContractType: String,
        jsonTypeUrl: String,
        valueJson: JsonObject,
        expectedOwner: ByteArray,
        expectedVault: ByteArray,
        expectedRawAmount: BigInteger,
        expectedMemo: String,
        expectedMemoBytes: ByteArray,
    ) {
        if (jsonContractType != "TransferContract") {
            throw IllegalStateException("TRON JSON contract type mismatches protobuf TransferContract")
        }
        if (protoContract.typeUrl != TYPE_URL_TRANSFER || jsonTypeUrl != TYPE_URL_TRANSFER) {
            throw IllegalStateException("TRON TransferContract type_url mismatch")
        }

        val protoTransfer = decodeTransferContract(protoContract.valueBytes)
        val jsonOwner = parseTronHex21Bytes(valueJson.requireString("owner_address"), "owner_address")
        val jsonTo = parseTronHex21Bytes(valueJson.requireString("to_address"), "to_address")
        val jsonAmount = valueJson.requireBigInteger("amount")

        if (!protoTransfer.ownerAddress.contentEquals(jsonOwner) || !protoTransfer.ownerAddress.contentEquals(expectedOwner)) {
            throw IllegalStateException("TRON TransferContract owner_address does not match sourceAddress")
        }
        if (!protoTransfer.toAddress.contentEquals(jsonTo) || !protoTransfer.toAddress.contentEquals(expectedVault)) {
            throw IllegalStateException("TRON TransferContract to_address does not match inboundAddress")
        }
        val protoAmount = BigInteger.valueOf(protoTransfer.amount)
        if (protoTransfer.amount <= 0L || protoAmount != jsonAmount || protoAmount != expectedRawAmount) {
            throw IllegalStateException("TRON TransferContract amount does not match sell amount")
        }

        requireMemoEquals(protoMemoBytes, expectedMemo, expectedMemoBytes)
    }

    private fun validateTriggerSmartContract(
        protoContract: ProtoContract,
        protoMemoBytes: ByteArray,
        jsonContractType: String,
        jsonTypeUrl: String,
        valueJson: JsonObject,
        expectedOwner: ByteArray,
        expectedVault: ByteArray,
        expectedTokenContract: ByteArray?,
        expectedRouter: ByteArray?,
        expectedRawAmount: BigInteger,
        expectedMemo: String,
        expectedMemoBytes: ByteArray,
    ) {
        if (jsonContractType != "TriggerSmartContract") {
            throw IllegalStateException("TRON JSON contract type mismatches protobuf TriggerSmartContract")
        }
        if (protoContract.typeUrl != TYPE_URL_TRIGGER_SMART_CONTRACT || jsonTypeUrl != TYPE_URL_TRIGGER_SMART_CONTRACT) {
            throw IllegalStateException("TRON TriggerSmartContract type_url mismatch")
        }

        val protoTrigger = decodeTriggerSmartContract(protoContract.valueBytes)
        val jsonOwner = parseTronHex21Bytes(valueJson.requireString("owner_address"), "owner_address")
        val jsonContractAddress = parseTronHex21Bytes(valueJson.requireString("contract_address"), "contract_address")
        val jsonCallValue = valueJson.optionalBigInteger("call_value") ?: BigInteger.ZERO
        val jsonCallTokenValue = valueJson.optionalBigInteger("call_token_value") ?: BigInteger.ZERO
        val jsonTokenId = valueJson.optionalBigInteger("token_id") ?: BigInteger.ZERO
        val jsonDataHex = valueJson.requireString("data")
        val jsonDataBytes = decodeStrictHex(jsonDataHex, "parameter.value.data")

        if (!protoTrigger.ownerAddress.contentEquals(jsonOwner) || !protoTrigger.ownerAddress.contentEquals(expectedOwner)) {
            throw IllegalStateException("TRON TriggerSmartContract owner_address does not match sourceAddress")
        }
        if (!protoTrigger.contractAddress.contentEquals(jsonContractAddress)) {
            throw IllegalStateException("TRON TriggerSmartContract contract_address mismatches JSON")
        }
        if (!protoTrigger.data.contentEquals(jsonDataBytes)) {
            throw IllegalStateException("TRON TriggerSmartContract data mismatches JSON")
        }
        if (protoTrigger.callValue < 0L || jsonCallValue.signum() < 0 || BigInteger.valueOf(protoTrigger.callValue) != jsonCallValue) {
            throw IllegalStateException("TRON TriggerSmartContract call_value mismatches JSON")
        }
        if (protoTrigger.callTokenValue != 0L || jsonCallTokenValue != BigInteger.ZERO) {
            throw IllegalStateException("TRON TriggerSmartContract must not carry TRC-10 call_token_value")
        }
        if (protoTrigger.tokenId != 0L || jsonTokenId != BigInteger.ZERO) {
            throw IllegalStateException("TRON TriggerSmartContract must not carry TRC-10 token_id")
        }

        if (protoTrigger.data.size < 4) {
            throw IllegalStateException("TRON TriggerSmartContract calldata is too short")
        }
        val selector = protoTrigger.data.copyOfRange(0, 4).toHexLower()

        when {
            // Direct TRC-20 transfer(address,uint256) with THORChain memo in raw_data.data
            selector == TRC20_TRANSFER_SELECTOR && expectedTokenContract != null -> {
                if (protoTrigger.callValue != 0L) {
                    throw IllegalStateException("TRC-20 transfer must have call_value == 0")
                }
                if (!protoTrigger.contractAddress.contentEquals(expectedTokenContract)) {
                    throw IllegalStateException("TRC-20 transfer targets a different token contract")
                }
                validateTrc20TransferCalldata(
                    calldata = protoTrigger.data,
                    expectedVault20 = toEvm20Bytes(expectedVault),
                    expectedRawAmount = expectedRawAmount,
                )
                requireMemoEquals(protoMemoBytes, expectedMemo, expectedMemoBytes)
            }

            // Router depositWithExpiry(vault,asset,amount,memo,expiry)
            selector == DEPOSIT_WITH_EXPIRY_SELECTOR && expectedRouter != null -> {
                if (!protoTrigger.contractAddress.contentEquals(expectedRouter)) {
                    throw IllegalStateException("TRON depositWithExpiry targets a different router")
                }
                if (expectedTokenContract == null) {
                    // Native TRX via router
                    if (BigInteger.valueOf(protoTrigger.callValue) != expectedRawAmount) {
                        throw IllegalStateException("TRON native depositWithExpiry call_value does not match amount")
                    }
                } else {
                    // TRC-20 via router
                    if (protoTrigger.callValue != 0L) {
                        throw IllegalStateException("TRC-20 depositWithExpiry must have call_value == 0")
                    }
                }
                validateDepositWithExpiryCalldata(
                    calldata = protoTrigger.data,
                    expectedVault20 = toEvm20Bytes(expectedVault),
                    expectedAsset20 = expectedTokenContract?.let(::toEvm20Bytes) ?: ZERO_EVM_ADDRESS,
                    expectedRawAmount = expectedRawAmount,
                    expectedMemo = expectedMemo,
                    expectedMemoBytes = expectedMemoBytes,
                )
                if (protoMemoBytes.isNotEmpty()) {
                    requireMemoEquals(protoMemoBytes, expectedMemo, expectedMemoBytes)
                }
            }

            else -> throw IllegalStateException("Unsupported TRON TriggerSmartContract selector or missing router: $selector")
        }
    }

    private fun validateTrc20TransferCalldata(
        calldata: ByteArray,
        expectedVault20: ByteArray,
        expectedRawAmount: BigInteger,
    ) {
        if (calldata.size != 4 + 32 + 32) {
            throw IllegalStateException("TRC-20 transfer calldata must be exactly 68 bytes")
        }
        val recipient20 = extractAbiAddress20(calldata, 4, "TRC-20 transfer recipient")
        if (!recipient20.contentEquals(expectedVault20)) {
            throw IllegalStateException("TRC-20 transfer pays a different vault")
        }
        val amount = BigInteger(1, calldata.copyOfRange(36, 68))
        if (amount != expectedRawAmount) {
            throw IllegalStateException("TRC-20 transfer moves a different amount")
        }
    }

    private fun validateDepositWithExpiryCalldata(
        calldata: ByteArray,
        expectedVault20: ByteArray,
        expectedAsset20: ByteArray,
        expectedRawAmount: BigInteger,
        expectedMemo: String,
        expectedMemoBytes: ByteArray,
    ) {
        if (calldata.size < 4 + 32 * 5) {
            throw IllegalStateException("TRON depositWithExpiry calldata is truncated")
        }
        val vault20 = extractAbiAddress20(calldata, 4 + 0 * 32, "depositWithExpiry vault")
        val asset20 = extractAbiAddress20(calldata, 4 + 1 * 32, "depositWithExpiry asset")
        val amount = BigInteger(1, calldata.copyOfRange(4 + 2 * 32, 4 + 3 * 32))
        val payloadLen = calldata.size - 4
        val memoOffset = boundedAbiInt(calldata, 4 + 3 * 32, payloadLen)
        val memoLenStart = 4 + memoOffset
        if (memoLenStart + 32 > calldata.size) {
            throw IllegalStateException("TRON depositWithExpiry memo offset out of range")
        }
        val memoLen = boundedAbiInt(calldata, memoLenStart, calldata.size - (memoLenStart + 32))
        val memoBytes = calldata.copyOfRange(memoLenStart + 32, memoLenStart + 32 + memoLen)

        if (!vault20.contentEquals(expectedVault20)) {
            throw IllegalStateException("TRON depositWithExpiry pays a different vault")
        }
        if (!asset20.contentEquals(expectedAsset20)) {
            throw IllegalStateException("TRON depositWithExpiry deposits a different asset")
        }
        if (amount != expectedRawAmount) {
            throw IllegalStateException("TRON depositWithExpiry moves a different amount")
        }
        requireMemoEquals(memoBytes, expectedMemo, expectedMemoBytes)
    }

    private fun extractAbiAddress20(calldata: ByteArray, wordOffset: Int, label: String): ByteArray {
        for (i in 0 until 12) {
            if (calldata[wordOffset + i] != 0.toByte()) {
                throw IllegalStateException("Non-canonical ABI address padding for $label")
            }
        }
        return calldata.copyOfRange(wordOffset + 12, wordOffset + 32)
    }

    private fun boundedAbiInt(calldata: ByteArray, wordOffset: Int, maxValue: Int): Int {
        val value = BigInteger(1, calldata.copyOfRange(wordOffset, wordOffset + 32))
        if (value.bitLength() > 31 || value.toInt() > maxValue) {
            throw IllegalStateException("TRON ABI offset/length out of range")
        }
        return value.toInt()
    }

    private fun requireMemoEquals(actualBytes: ByteArray, expectedMemo: String, expectedMemoBytes: ByteArray) {
        if (actualBytes.isEmpty()) {
            throw IllegalStateException("TRON vault deposit carries no memo")
        }
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(actualBytes))
                .toString()
        } catch (e: CharacterCodingException) {
            throw IllegalStateException("TRON vault deposit memo is not valid UTF-8", e)
        }
        if (!actualBytes.contentEquals(expectedMemoBytes) || decoded != expectedMemo) {
            throw IllegalStateException("TRON vault deposit carries a different memo")
        }
    }

    private fun exactRawAmount(amountIn: BigDecimal, tokenIn: Token): BigInteger {
        if (amountIn <= BigDecimal.ZERO) {
            throw IllegalStateException("TRON vault deposit amount must be positive")
        }
        val raw = try {
            amountIn.movePointRight(tokenIn.decimals).toBigIntegerExact()
        } catch (e: ArithmeticException) {
            throw IllegalStateException("Amount has more decimals than the token", e)
        }
        if (raw <= BigInteger.ZERO) {
            throw IllegalStateException("TRON vault deposit amount must be positive")
        }
        return raw
    }

    /**
     * Normalizes a TRON Base58Check (`T...`) or 41-prefixed 21-byte hex address to canonical
     * 21-byte raw form (`0x41` + 20-byte address).
     */
    internal fun normalizeTronAddressTo21Bytes(address: String, label: String): ByteArray {
        val trimmed = address.trim()
        if (trimmed.isEmpty() || trimmed != address) {
            throw IllegalStateException("Invalid TRON $label")
        }
        if (trimmed.startsWith("T")) {
            val decoded = try {
                Base58.decode(trimmed)
            } catch (e: Throwable) {
                throw IllegalStateException("Invalid Base58 TRON $label", e)
            }
            if (decoded.size != 25 || decoded[0] != TRON_ADDRESS_PREFIX) {
                throw IllegalStateException("Invalid TRON Base58Check address for $label")
            }
            val payload = decoded.copyOfRange(0, 21)
            val checksum = decoded.copyOfRange(21, 25)
            val expectedChecksum = sha256(sha256(payload)).copyOfRange(0, 4)
            if (!checksum.contentEquals(expectedChecksum)) {
                throw IllegalStateException("Invalid TRON Base58Check checksum for $label")
            }
            return payload
        }
        val hex = trimmed.removePrefix("0x").removePrefix("0X")
        return parseTronHex21Bytes(hex, label)
    }

    internal fun parseTronHex21Bytes(hex: String, label: String): ByteArray {
        val bytes = decodeStrictHex(hex, label)
        if (bytes.size != 21 || bytes[0] != TRON_ADDRESS_PREFIX) {
            throw IllegalStateException("TRON $label must be 21-byte 41-prefixed hex")
        }
        return bytes
    }

    private fun toEvm20Bytes(tron21Bytes: ByteArray): ByteArray = tron21Bytes.copyOfRange(1, 21)

    // --- Zero-dependency Protobuf wire decoder for Tron Transaction.raw ---

    private data class ProtoTransactionRaw(
        val refBlockBytes: ByteArray,
        val refBlockNum: Long,
        val refBlockHash: ByteArray,
        val expiration: Long,
        val data: ByteArray,
        val contracts: List<ProtoContract>,
        val timestamp: Long,
        val feeLimit: Long,
    )

    private data class ProtoContract(
        val type: Int,
        val typeUrl: String,
        val valueBytes: ByteArray,
        val permissionId: Long,
    )

    private data class ProtoTransferContract(
        val ownerAddress: ByteArray,
        val toAddress: ByteArray,
        val amount: Long,
    )

    private data class ProtoTriggerSmartContract(
        val ownerAddress: ByteArray,
        val contractAddress: ByteArray,
        val callValue: Long,
        val data: ByteArray,
        val callTokenValue: Long,
        val tokenId: Long,
    )

    private fun decodeTransactionRaw(bytes: ByteArray): ProtoTransactionRaw {
        val reader = ProtoReader(bytes)
        var refBlockBytes: ByteArray? = null
        var refBlockNum: Long? = null
        var refBlockHash: ByteArray? = null
        var expiration: Long? = null
        var data: ByteArray? = null
        val contracts = mutableListOf<ProtoContract>()
        var scriptsSeen = false
        var timestamp: Long? = null
        var feeLimit: Long? = null

        while (!reader.isAtEnd) {
            val tag = reader.readTag()
            when (tag.fieldNumber) {
                1 -> { // ref_block_bytes
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.ref_block_bytes")
                    if (refBlockBytes != null) throw IllegalStateException("Duplicate Transaction.raw.ref_block_bytes field")
                    refBlockBytes = reader.readLengthDelimited()
                }

                3 -> { // ref_block_num
                    requireWireType(tag, WIRE_VARINT, "Transaction.raw.ref_block_num")
                    if (refBlockNum != null) throw IllegalStateException("Duplicate Transaction.raw.ref_block_num field")
                    val v = reader.readVarint64()
                    if (v < 0L) throw IllegalStateException("Negative Transaction.raw.ref_block_num")
                    refBlockNum = v
                }

                4 -> { // ref_block_hash
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.ref_block_hash")
                    if (refBlockHash != null) throw IllegalStateException("Duplicate Transaction.raw.ref_block_hash field")
                    refBlockHash = reader.readLengthDelimited()
                }

                8 -> { // expiration
                    requireWireType(tag, WIRE_VARINT, "Transaction.raw.expiration")
                    if (expiration != null) throw IllegalStateException("Duplicate Transaction.raw.expiration field")
                    val v = reader.readVarint64()
                    if (v < 0L) throw IllegalStateException("Negative Transaction.raw.expiration")
                    expiration = v
                }

                9 -> { // repeated authority auths
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.auths")
                    throw IllegalStateException("Unexpected Transaction.raw.auths field")
                }

                10 -> { // data: bytes (memo)
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.data")
                    if (data != null) throw IllegalStateException("Duplicate Transaction.raw.data field")
                    data = reader.readLengthDelimited()
                }

                11 -> { // repeated Contract contract
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.contract")
                    contracts.add(decodeContract(reader.readLengthDelimited()))
                }

                12 -> { // bytes scripts
                    requireWireType(tag, WIRE_LEN, "Transaction.raw.scripts")
                    if (scriptsSeen) throw IllegalStateException("Duplicate Transaction.raw.scripts field")
                    scriptsSeen = true
                    if (reader.readLengthDelimited().isNotEmpty()) {
                        throw IllegalStateException("Unexpected Transaction.raw.scripts field")
                    }
                }

                14 -> { // timestamp
                    requireWireType(tag, WIRE_VARINT, "Transaction.raw.timestamp")
                    if (timestamp != null) throw IllegalStateException("Duplicate Transaction.raw.timestamp field")
                    val v = reader.readVarint64()
                    if (v < 0L) throw IllegalStateException("Negative Transaction.raw.timestamp")
                    timestamp = v
                }

                18 -> { // fee_limit
                    requireWireType(tag, WIRE_VARINT, "Transaction.raw.fee_limit")
                    if (feeLimit != null) throw IllegalStateException("Duplicate Transaction.raw.fee_limit field")
                    val v = reader.readVarint64()
                    if (v < 0L) throw IllegalStateException("Negative Transaction.raw.fee_limit")
                    feeLimit = v
                }

                else -> throw IllegalStateException("Unexpected protobuf field ${tag.fieldNumber} in Transaction.raw")
            }
        }
        return ProtoTransactionRaw(
            refBlockBytes = refBlockBytes ?: ByteArray(0),
            refBlockNum = refBlockNum ?: 0L,
            refBlockHash = refBlockHash ?: ByteArray(0),
            expiration = expiration ?: 0L,
            data = data ?: ByteArray(0),
            contracts = contracts,
            timestamp = timestamp ?: 0L,
            feeLimit = feeLimit ?: 0L,
        )
    }

    private fun decodeContract(bytes: ByteArray): ProtoContract {
        val reader = ProtoReader(bytes)
        var type: Int? = null
        var parameterBytes: ByteArray? = null
        var providerSeen = false
        var contractNameSeen = false
        var permissionId: Long? = null

        while (!reader.isAtEnd) {
            val tag = reader.readTag()
            when (tag.fieldNumber) {
                1 -> { // ContractType type
                    requireWireType(tag, WIRE_VARINT, "Contract.type")
                    if (type != null) throw IllegalStateException("Duplicate Contract.type field")
                    val rawType = reader.readVarint64()
                    if (rawType !in 0L..Int.MAX_VALUE.toLong()) {
                        throw IllegalStateException("Contract.type enum out of 32-bit range: $rawType")
                    }
                    type = rawType.toInt()
                }

                2 -> { // google.protobuf.Any parameter
                    requireWireType(tag, WIRE_LEN, "Contract.parameter")
                    if (parameterBytes != null) throw IllegalStateException("Duplicate Contract.parameter field")
                    parameterBytes = reader.readLengthDelimited()
                }

                3 -> { // provider
                    requireWireType(tag, WIRE_LEN, "Contract.provider")
                    if (providerSeen) throw IllegalStateException("Duplicate Contract.provider field")
                    providerSeen = true
                    if (reader.readLengthDelimited().isNotEmpty()) {
                        throw IllegalStateException("Unexpected Contract.provider field")
                    }
                }

                4 -> { // ContractName
                    requireWireType(tag, WIRE_LEN, "Contract.ContractName")
                    if (contractNameSeen) throw IllegalStateException("Duplicate Contract.ContractName field")
                    contractNameSeen = true
                    if (reader.readLengthDelimited().isNotEmpty()) {
                        throw IllegalStateException("Unexpected Contract.ContractName field")
                    }
                }

                5 -> { // int32 Permission_id
                    requireWireType(tag, WIRE_VARINT, "Contract.Permission_id")
                    if (permissionId != null) throw IllegalStateException("Duplicate Contract.Permission_id field")
                    permissionId = reader.readVarint64()
                }

                else -> throw IllegalStateException("Unexpected protobuf field ${tag.fieldNumber} in Contract")
            }
        }
        val any = decodeAny(parameterBytes ?: throw IllegalStateException("TRON protobuf Contract missing parameter"))
        return ProtoContract(
            type = type ?: 0,
            typeUrl = any.first,
            valueBytes = any.second,
            permissionId = permissionId ?: 0L,
        )
    }

    private fun decodeAny(bytes: ByteArray): Pair<String, ByteArray> {
        val reader = ProtoReader(bytes)
        var typeUrl: String? = null
        var value: ByteArray? = null
        while (!reader.isAtEnd) {
            val tag = reader.readTag()
            when (tag.fieldNumber) {
                1 -> {
                    requireWireType(tag, WIRE_LEN, "Any.type_url")
                    if (typeUrl != null) throw IllegalStateException("Duplicate Any.type_url field")
                    typeUrl = String(reader.readLengthDelimited(), Charsets.UTF_8)
                }

                2 -> {
                    requireWireType(tag, WIRE_LEN, "Any.value")
                    if (value != null) throw IllegalStateException("Duplicate Any.value field")
                    value = reader.readLengthDelimited()
                }

                else -> throw IllegalStateException("Unexpected protobuf field ${tag.fieldNumber} in Any")
            }
        }
        return (typeUrl ?: "") to (value ?: ByteArray(0))
    }

    private fun decodeTransferContract(bytes: ByteArray): ProtoTransferContract {
        val reader = ProtoReader(bytes)
        var ownerAddress: ByteArray? = null
        var toAddress: ByteArray? = null
        var amount: Long? = null

        while (!reader.isAtEnd) {
            val tag = reader.readTag()
            when (tag.fieldNumber) {
                1 -> {
                    requireWireType(tag, WIRE_LEN, "TransferContract.owner_address")
                    if (ownerAddress != null) throw IllegalStateException("Duplicate TransferContract.owner_address field")
                    ownerAddress = reader.readLengthDelimited()
                }

                2 -> {
                    requireWireType(tag, WIRE_LEN, "TransferContract.to_address")
                    if (toAddress != null) throw IllegalStateException("Duplicate TransferContract.to_address field")
                    toAddress = reader.readLengthDelimited()
                }

                3 -> {
                    requireWireType(tag, WIRE_VARINT, "TransferContract.amount")
                    if (amount != null) throw IllegalStateException("Duplicate TransferContract.amount field")
                    amount = reader.readVarint64()
                }

                else -> throw IllegalStateException("Unexpected protobuf field ${tag.fieldNumber} in TransferContract")
            }
        }
        return ProtoTransferContract(
            ownerAddress = ownerAddress ?: throw IllegalStateException("TransferContract missing owner_address"),
            toAddress = toAddress ?: throw IllegalStateException("TransferContract missing to_address"),
            amount = amount ?: 0L,
        )
    }

    private fun decodeTriggerSmartContract(bytes: ByteArray): ProtoTriggerSmartContract {
        val reader = ProtoReader(bytes)
        var ownerAddress: ByteArray? = null
        var contractAddress: ByteArray? = null
        var callValue: Long? = null
        var data: ByteArray? = null
        var callTokenValue: Long? = null
        var tokenId: Long? = null

        while (!reader.isAtEnd) {
            val tag = reader.readTag()
            when (tag.fieldNumber) {
                1 -> {
                    requireWireType(tag, WIRE_LEN, "TriggerSmartContract.owner_address")
                    if (ownerAddress != null) throw IllegalStateException("Duplicate TriggerSmartContract.owner_address field")
                    ownerAddress = reader.readLengthDelimited()
                }

                2 -> {
                    requireWireType(tag, WIRE_LEN, "TriggerSmartContract.contract_address")
                    if (contractAddress != null) throw IllegalStateException("Duplicate TriggerSmartContract.contract_address field")
                    contractAddress = reader.readLengthDelimited()
                }

                3 -> {
                    requireWireType(tag, WIRE_VARINT, "TriggerSmartContract.call_value")
                    if (callValue != null) throw IllegalStateException("Duplicate TriggerSmartContract.call_value field")
                    callValue = reader.readVarint64()
                }

                4 -> {
                    requireWireType(tag, WIRE_LEN, "TriggerSmartContract.data")
                    if (data != null) throw IllegalStateException("Duplicate TriggerSmartContract.data field")
                    data = reader.readLengthDelimited()
                }

                5 -> {
                    requireWireType(tag, WIRE_VARINT, "TriggerSmartContract.call_token_value")
                    if (callTokenValue != null) throw IllegalStateException("Duplicate TriggerSmartContract.call_token_value field")
                    callTokenValue = reader.readVarint64()
                }

                6 -> {
                    requireWireType(tag, WIRE_VARINT, "TriggerSmartContract.token_id")
                    if (tokenId != null) throw IllegalStateException("Duplicate TriggerSmartContract.token_id field")
                    tokenId = reader.readVarint64()
                }

                else -> throw IllegalStateException("Unexpected protobuf field ${tag.fieldNumber} in TriggerSmartContract")
            }
        }
        return ProtoTriggerSmartContract(
            ownerAddress = ownerAddress ?: throw IllegalStateException("TriggerSmartContract missing owner_address"),
            contractAddress = contractAddress ?: throw IllegalStateException("TriggerSmartContract missing contract_address"),
            callValue = callValue ?: 0L,
            data = data ?: ByteArray(0),
            callTokenValue = callTokenValue ?: 0L,
            tokenId = tokenId ?: 0L,
        )
    }

    private const val WIRE_VARINT = 0
    private const val WIRE_LEN = 2

    private data class ProtoTag(val fieldNumber: Int, val wireType: Int)

    private fun requireWireType(tag: ProtoTag, expected: Int, fieldName: String) {
        if (tag.wireType != expected) {
            throw IllegalStateException("Unexpected protobuf wire type ${tag.wireType} for $fieldName")
        }
    }

    private class ProtoReader(private val bytes: ByteArray) {
        private var offset = 0
        val isAtEnd: Boolean get() = offset >= bytes.size
        private val remaining: Int get() = bytes.size - offset

        fun readTag(): ProtoTag {
            val raw = readVarint64()
            if (raw !in 1L..0xFFFFFFFFL) {
                throw IllegalStateException("Protobuf tag out of 32-bit range: $raw")
            }
            val fieldNumber = (raw ushr 3).toInt()
            val wireType = (raw and 0x07L).toInt()
            if (fieldNumber <= 0) {
                throw IllegalStateException("Invalid protobuf field number: $fieldNumber")
            }
            return ProtoTag(fieldNumber, wireType)
        }

        fun readVarint64(): Long {
            var result = 0L
            var shift = 0
            for (i in 0 until 10) {
                if (offset >= bytes.size) throw IllegalStateException("Truncated protobuf varint")
                val b = bytes[offset++].toInt() and 0xFF
                if (i == 9 && b > 1) throw IllegalStateException("Protobuf varint overflow")
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalStateException("Protobuf varint exceeds 10 bytes")
        }

        fun readLengthDelimited(): ByteArray {
            val lenLong = readVarint64()
            if (lenLong < 0L || lenLong > remaining.toLong()) {
                throw IllegalStateException("Protobuf length-delimited field out of range")
            }
            val len = lenLong.toInt()
            val slice = bytes.copyOfRange(offset, offset + len)
            offset += len
            return slice
        }
    }

    // --- JSON & Hex helpers ---

    private fun JsonObject.requireString(key: String): String =
        optionalString(key) ?: throw IllegalStateException("TRON vault deposit missing `$key`")

    private fun JsonObject.optionalString(key: String): String? {
        val el: JsonElement = get(key) ?: return null
        if (el.isJsonNull) return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw IllegalStateException("TRON vault deposit field `$key` must be a string")
        }
        return el.asString
    }

    private fun JsonObject.requireBigInteger(key: String): BigInteger =
        optionalBigInteger(key) ?: throw IllegalStateException("TRON vault deposit missing numeric `$key`")

    private fun JsonObject.optionalBigInteger(key: String): BigInteger? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalStateException("TRON vault deposit field `$key` must be a number")
        }
        return try {
            BigDecimal(el.asString).toBigIntegerExact()
        } catch (e: Throwable) {
            throw IllegalStateException("TRON vault deposit field `$key` must be an exact integer", e)
        }
    }

    private fun decodeStrictHex(hex: String, label: String): ByteArray {
        if (hex.length % 2 != 0) {
            throw IllegalStateException("TRON `$label` hex has odd length")
        }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(hex[i * 2], label)
            val lo = hexDigit(hex[i * 2 + 1], label)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(c: Char, label: String): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalStateException("Invalid hex character in TRON `$label`")
    }

    private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
