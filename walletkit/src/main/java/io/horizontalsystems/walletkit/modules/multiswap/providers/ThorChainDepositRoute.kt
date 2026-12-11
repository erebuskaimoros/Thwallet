package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.walletkit.modules.multiswap.ThorChainSwapMemo
import io.horizontalsystems.walletkit.modules.multiswap.providers.UnstoppableAPI.Response.Execution
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The rules a `thorchain_deposit` route must satisfy before its transaction is built. Pure
 * decisions on the route, kept apart from [USwapProvider] so they are testable without the app.
 */
object ThorChainDepositRoute {
    const val METHOD = "thorchain_deposit"

    /** A MsgDeposit on the settlement chain itself: the route names no vault. */
    const val COSMOS_MEMO_DELIVERY = "cosmos_memo"

    fun isVaultDeposit(execution: Execution?): Boolean = execution?.method == METHOD

    /**
     * Vault-settled providers ([UProvider.ThorChain], [UProvider.Maya]) must settle previews via
     * [METHOD]. Refusing a missing or different execution method prevents a compromised response
     * from downgrading a THORChain / Maya route to `transfer` or `signed_transaction` and
     * bypassing memo, router, and calldata validation.
     */
    fun requireVaultDeposit(provider: UProvider, execution: Execution?) {
        if (provider != UProvider.ThorChain && provider != UProvider.Maya) return
        if (execution == null) {
            throw IllegalStateException("${provider.id} preview returned no execution")
        }
        if (execution.method != METHOD) {
            throw IllegalStateException("${provider.id} preview returned unexpected execution method: ${execution.method}")
        }
    }

    /**
     * A vault deposit's memo is what routes the outbound leg on THORChain / Maya. Refuse a
     * `thorchain_deposit` route whose memo is missing or names a different destination than
     * [expectedDestination], so a corrupted or hostile aggregator response cannot redirect funds.
     * Routes of any other method pass untouched.
     */
    fun requireMemoDestination(
        execution: Execution,
        expectedDestination: String,
        destinationChain: BlockchainType,
    ) {
        if (execution.method != METHOD) return
        val memo = execution.memo?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No THORChain deposit memo")
        ThorChainSwapMemo.requireDestination(memo, expectedDestination, destinationChain)
    }

    /**
     * A vault deposit must reach the vault: either the router's depositWithExpiry (native and
     * ERC-20 sells alike) or the inbound vault itself. Router, vault and `to` all come from the
     * same response, so this catches an inconsistent route, not a hostile server; the calldata
     * (vault, amount, memo) is not decoded. Routes of any other method pass untouched.
     */
    fun requireEvmTarget(to: String, execution: Execution) {
        if (execution.method != METHOD) return

        val allowed = listOfNotNull(execution.delivery?.router, execution.inboundAddress)
            .filter { it.isNotBlank() }
            .map { it.lowercase() }
        if (to.lowercase() !in allowed) {
            throw IllegalStateException("Vault deposit targets neither the router nor the vault")
        }
    }

    /**
     * The router call an EVM vault deposit must be: `depositWithExpiry(vault, asset, amount,
     * memo, expiry)` paying the inbound vault the previewed amount of the sold token with the
     * memo the route was checked against. The server builds the calldata, so this ties the
     * transaction that is signed to the memo and vault that were verified; a native sell carries
     * the amount as the call's value with the zero asset, an ERC-20 sell names the token and
     * sends no value. Routes of any other method pass untouched.
     */
    fun requireEvmCalldata(data: ByteArray, value: BigInteger, execution: Execution, tokenIn: Token, amountIn: BigDecimal) {
        if (execution.method != METHOD) return

        val hex = data.joinToString("") { "%02x".format(it) }
        if (!hex.startsWith(DEPOSIT_WITH_EXPIRY_SELECTOR) || hex.length < 8 + 64 * 5) {
            throw IllegalStateException("Vault deposit calldata is not depositWithExpiry")
        }
        fun word(index: Int) = hex.substring(8 + index * 64, 8 + (index + 1) * 64)
        val vault = "0x" + word(0).takeLast(40)
        val asset = "0x" + word(1).takeLast(40)
        val amount = BigInteger(word(2), 16)
        // The memo's offset and length come from the same untrusted calldata: both must stay
        // inside it, or the route is refused like any other inconsistent one.
        val memoOffset = 8 + boundedWord(word(3), hex.length / 2) * 2
        if (memoOffset + 64 > hex.length) throw IllegalStateException("Vault deposit calldata memo is out of range")
        val memoLength = boundedWord(hex.substring(memoOffset, memoOffset + 64), hex.length / 2) * 2
        if (memoOffset + 64 + memoLength > hex.length) throw IllegalStateException("Vault deposit calldata memo is out of range")
        val memo = String(hexToBytes(hex.substring(memoOffset + 64, memoOffset + 64 + memoLength)), Charsets.UTF_8)

        val inboundAddress = execution.inboundAddress?.lowercase() ?: throw IllegalStateException("No vault")
        if (vault != inboundAddress) throw IllegalStateException("Vault deposit calldata pays a different vault")
        if (memo != execution.memo) throw IllegalStateException("Vault deposit calldata carries a different memo")

        val expectedAmount = try {
            amountIn.movePointRight(tokenIn.decimals).toBigIntegerExact()
        } catch (e: ArithmeticException) {
            throw IllegalStateException("Amount has more decimals than the token")
        }
        if (amount != expectedAmount) throw IllegalStateException("Vault deposit calldata moves a different amount")
        when (val type = tokenIn.type) {
            TokenType.Native -> if (asset != ZERO_ADDRESS || value != expectedAmount) {
                throw IllegalStateException("Vault deposit calldata does not deposit the native coin")
            }
            is TokenType.Eip20 -> if (asset != type.address.lowercase() || value.signum() != 0) {
                throw IllegalStateException("Vault deposit calldata deposits a different token")
            }
            else -> throw IllegalStateException("Unsupported EVM token for a vault deposit")
        }
    }

    private const val DEPOSIT_WITH_EXPIRY_SELECTOR = "44bc937b"
    private const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"

    // A word used as a byte offset or length within calldata of [limit] bytes.
    private fun boundedWord(word: String, limit: Int): Int {
        val value = BigInteger(word, 16)
        if (value.bitLength() > 31 || value.toInt() > limit) {
            throw IllegalStateException("Vault deposit calldata memo is out of range")
        }
        return value.toInt()
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    sealed class SettlementTransfer {
        /** MsgDeposit of the sell amount carrying the memo: the chain itself is the vault. */
        data class Deposit(val memo: String) : SettlementTransfer()

        /** Bank send to the inbound vault, carrying the memo. */
        data class Send(val inboundAddress: String, val memo: String) : SettlementTransfer()
    }

    /**
     * How a Cosmos-family sell (RUNE, CACAO, a secured asset, or GAIA.ATOM) executes the route.
     * The server labels every delivery that rides the chain's own memo field `cosmos_memo`, with
     * or without a vault: a route that names an inbound vault (Maya's THORChain inbound for RUNE,
     * or THORChain's GAIA inbound for ATOM) is a bank `MsgSend` to it, while one that names none
     * is a `MsgDeposit` on the settlement chain itself (only when [allowMsgDeposit] is true —
     * standard Cosmos Hub has no `MsgDeposit` and MUST always carry an inbound vault address).
     * A delivery of another kind that names no vault contradicts itself and is refused rather
     * than sent somewhere.
     */
    fun settlementTransfer(
        execution: Execution,
        allowMsgDeposit: Boolean = true,
        expectedAddressPrefix: String? = null,
    ): SettlementTransfer {
        if (execution.method != METHOD) {
            throw IllegalStateException("Only vault deposits are supported on the settlement chains")
        }
        val memo = execution.memo?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No THORChain deposit memo")
        val rawInboundAddress = execution.inboundAddress
        val inboundAddress = execution.resolvedDepositAddress()
        val cosmosMemo = execution.delivery?.kind == COSMOS_MEMO_DELIVERY

        if (!allowMsgDeposit) {
            if (!cosmosMemo) {
                throw IllegalStateException("Vault deposit requires $COSMOS_MEMO_DELIVERY delivery on this chain, got: ${execution.delivery?.kind}")
            }
            val executionChain = execution.chain?.takeIf { it.isNotBlank() }
            if (executionChain != null && expectedAddressPrefix != null) {
                val expectedChain = expectedExecutionBlockchainType(expectedAddressPrefix)
                val resolvedChain = USwapProvider.executionChainBlockchainType(executionChain)
                if (expectedChain != null && resolvedChain != expectedChain) {
                    throw IllegalStateException("Vault deposit execution chain $executionChain does not match expected prefix $expectedAddressPrefix")
                }
            }
        }

        if (inboundAddress != null) {
            if (expectedAddressPrefix != null) {
                requireBech32Prefix(
                    rawAddress = rawInboundAddress ?: inboundAddress,
                    expectedPrefix = expectedAddressPrefix,
                    label = "Vault inbound address",
                )
            }
            return SettlementTransfer.Send(inboundAddress, memo)
        }

        return when {
            cosmosMemo && allowMsgDeposit -> SettlementTransfer.Deposit(memo)
            cosmosMemo -> throw IllegalStateException("Vault deposit requires an inbound address on this chain")
            else -> throw IllegalStateException("A ${execution.delivery?.kind} route names no vault")
        }
    }

    internal fun requireBech32Prefix(rawAddress: String, expectedPrefix: String, label: String) {
        val canonicalPrefix = "${expectedPrefix}1"
        if (rawAddress != rawAddress.trim() ||
            !rawAddress.startsWith(canonicalPrefix) ||
            rawAddress.length <= canonicalPrefix.length ||
            !rawAddress.all { it in 'a'..'z' || it in '0'..'9' }
        ) {
            throw IllegalStateException("$label must be a canonical lowercase ${expectedPrefix}1... address")
        }
    }

    private fun expectedExecutionBlockchainType(addressPrefix: String): BlockchainType? = when (addressPrefix) {
        "cosmos" -> BlockchainType.Cosmos
        "thor" -> BlockchainType.Thorchain
        "maya" -> BlockchainType.Mayachain
        else -> null
    }

    /**
     * A Zcash vault deposit: the amount goes to the transparent inbound address, where the vault
     * matches it, and the memo rides a zero-value output to the vault's shielded memo address,
     * where the vault decrypts it.
     */
    data class ShieldedMemoDeposit(val inboundAddress: String, val memoShieldedAddress: String, val memo: String)

    /**
     * Without a shielded memo address the memo cannot be delivered, and a shielded inbound
     * address would hide the amount from the vault; both refuse the route rather than send.
     */
    fun shieldedMemoDeposit(execution: Execution): ShieldedMemoDeposit {
        if (execution.method != METHOD) {
            throw IllegalStateException("Not a vault deposit")
        }
        val inboundAddress = execution.resolvedDepositAddress() ?: throw IllegalStateException("No deposit address")
        val memoShieldedAddress = execution.delivery?.shieldedMemoAddress?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Vault publishes no shielded memo address")
        if (!inboundAddress.startsWith("t")) {
            throw IllegalStateException("Vault inbound address is not transparent")
        }
        val memo = execution.memo ?: throw IllegalStateException("No THORChain deposit memo")

        return ShieldedMemoDeposit(inboundAddress, memoShieldedAddress, memo)
    }

    /**
     * Maximum serialized XRPL `Memos` field size accepted by rippled and `XrpKit` (1024 bytes).
     * `XrpKit` wraps a single text memo with `MemoType = "Memo"` (6 bytes) and
     * `MemoFormat = "text/plain"` (12 bytes) inside `Memos` / `Memo` delimiters (4 bytes) plus
     * `MemoData` header (1 byte) and variable-length prefix (1 byte for <=192B, 2 bytes for
     * 193..12480B), leaving up to 999 UTF-8 bytes for `MemoData`.
     */
    const val XRP_MAX_MEMOS_SERIALIZED_BYTES = 1024

    /** Serialized byte size of the `Memos` array `XrpKit` builds for a UTF-8 memo of [memoUtf8Bytes]. */
    fun xrpSerializedMemosBytes(memoUtf8Bytes: Int): Int {
        val vlLength = when {
            memoUtf8Bytes <= 192 -> 1
            memoUtf8Bytes <= 12480 -> 2
            else -> 3
        }
        // 1 (Memos hdr) + 1 (Memo hdr) + 6 (MemoType) + 12 (MemoFormat) + 1 (MemoData hdr)
        // + vlLength + memoUtf8Bytes + 1 (Memo end) + 1 (Memos end)
        return 23 + vlLength + memoUtf8Bytes
    }

    /** An XRP native vault deposit carrying the THORChain swap memo in XRPL `Memos`. */
    data class XrpVaultDeposit(val inboundAddress: String, val memo: String)

    /**
     * Validates an XRP `thorchain_deposit` route before building a local `XrpKit.sendXrp`
     * payment with `Memos`. Only native XRP is accepted; issued XRPL tokens, blank vaults,
     * blank memos, and memos exceeding XRPL's 1024-byte `Memos` limit are refused.
     */
    fun xrpVaultDeposit(execution: Execution, tokenIn: Token): XrpVaultDeposit {
        if (execution.method != METHOD) {
            throw IllegalStateException("Not a vault deposit")
        }
        if (tokenIn.blockchainType != BlockchainType.Xrp || tokenIn.type != TokenType.Native) {
            throw IllegalStateException("Only native XRP is supported for THORChain vault deposits")
        }
        val inboundAddress = execution.resolvedDepositAddress()
            ?: throw IllegalStateException("No XRP vault deposit address")
        if (inboundAddress != inboundAddress.trim() || !inboundAddress.startsWith("r")) {
            throw IllegalStateException("XRP vault deposit requires a classic r-address without embedded destination tag")
        }
        val memo = execution.memo?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No THORChain deposit memo")
        val memoBytes = memo.toByteArray(Charsets.UTF_8)
        if (xrpSerializedMemosBytes(memoBytes.size) > XRP_MAX_MEMOS_SERIALIZED_BYTES) {
            throw IllegalStateException("XRP THORChain deposit memo exceeds XRPL 1024-byte Memos limit")
        }
        return XrpVaultDeposit(inboundAddress = inboundAddress, memo = memo)
    }
}
