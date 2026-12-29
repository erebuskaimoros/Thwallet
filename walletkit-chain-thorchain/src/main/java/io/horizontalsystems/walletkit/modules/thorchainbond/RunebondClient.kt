package io.horizontalsystems.walletkit.modules.thorchainbond

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.TimeUnit

data class RunebondIndexSnapshot(
    val listingsByNode: Map<String, RunebondListing>,
    val whitelistRequests: List<RunebondWhitelistRequest>,
    val vaultTopUps: List<RunebondVaultTopUp>,
)

data class MidgardNetworkInfo(
    val nextChurnHeight: Long,
    val bondingApyFraction: Double?,
)

data class RunebondMidgardAction(
    val txHash: String,
    val senderAddress: String,
    val recipientAddress: String,
    val amountBase: BigInteger,
    val memo: String,
    val timestampSeconds: Long,
    val height: Long,
    val isSuccess: Boolean,
)

/**
 * Pure parser and state-reconciler for RUNEBond protocol transactions indexed from
 * public THORChain Midgard `/v2/actions` (`MsgSend` transfers to RUNEBOND_LISTING_ADDRESS).
 *
 * Works with ZERO API key while enforcing operator-ownership verification against live
 * `/thorchain/nodes` state so third-party spoofed TB:V2:LIST / TB:DELIST memos are ignored.
 */
object RunebondOnChainParser {

    fun parseMidgardActionsPage(json: String): Pair<List<RunebondMidgardAction>, String?> {
        val root = JsonParser.parseString(json).asJsonObject
        val nextPageToken = root.get("meta")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("nextPageToken")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
        val actionsEl = root.get("actions") ?: return emptyList<RunebondMidgardAction>() to nextPageToken
        if (!actionsEl.isJsonArray) return emptyList<RunebondMidgardAction>() to nextPageToken

        val parsed = mutableListOf<RunebondMidgardAction>()
        for (item in actionsEl.asJsonArray) {
            if (!item.isJsonObject) continue
            val obj = item.asJsonObject
            val status = obj.stringOrEmpty("status")
            val isSuccess = status.equals("success", ignoreCase = true)

            val sendMeta = obj.get("metadata")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("send")?.takeIf { it.isJsonObject }?.asJsonObject
            val memo = sendMeta?.stringOrEmpty("memo")?.trim().orEmpty()
            if (memo.isEmpty()) continue
            val sendCode = sendMeta?.stringOrEmpty("code")
            if (!sendCode.isNullOrEmpty() && sendCode != "0") continue

            val inArr = obj.get("in")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val outArr = obj.get("out")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            if (inArr.size() == 0 || outArr.size() == 0) continue

            val firstIn = inArr[0].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val sender = firstIn.stringOrEmpty("address").trim().lowercase(Locale.US)
            val txHash = firstIn.stringOrEmpty("txID").trim()

            // Find the output leg directed to the pinned RUNEBond listing address in THOR.RUNE
            var matchingAmount: BigInteger? = null
            var matchedRecipient = ""
            for (outEl in outArr) {
                val outObj = outEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val recipient = outObj.stringOrEmpty("address").trim().lowercase(Locale.US)
                if (recipient != ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS) continue
                val coins = outObj.get("coins")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                for (coinEl in coins) {
                    val coinObj = coinEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val asset = coinObj.stringOrEmpty("asset")
                    if (!asset.equals(ThorchainBondConstants.RUNE_ASSET, ignoreCase = true)) continue
                    val amount = coinObj.stringOrEmpty("amount").toBigIntegerOrNull() ?: continue
                    matchingAmount = (matchingAmount ?: BigInteger.ZERO) + amount
                    matchedRecipient = recipient
                }
            }
            val amountBase = matchingAmount ?: continue
            val dateNanos = obj.stringOrEmpty("date").toLongOrNull() ?: 0L
            val timestampSeconds = if (dateNanos > 1_000_000_000_000L) dateNanos / 1_000_000_000L else dateNanos
            val height = obj.stringOrEmpty("height").toLongOrNull() ?: 0L

            parsed.add(
                RunebondMidgardAction(
                    txHash = txHash,
                    senderAddress = sender,
                    recipientAddress = matchedRecipient,
                    amountBase = amountBase,
                    memo = memo,
                    timestampSeconds = timestampSeconds,
                    height = height,
                    isSuccess = isSuccess,
                )
            )
        }
        return parsed to nextPageToken
    }

    /**
     * Replays RUNEBond actions chronologically and joins against live THORNode nodes:
     * - TB:V2:LIST:<node>:<minBond>:<targetTotalBond>:<feeBps> (and legacy TB:LIST:...)
     *   requires sender == node.operatorAddress to prevent third-party listing spoofing.
     * - TB:DELIST:<node> requires sender == node.operatorAddress and cancels earlier listings.
     * - TB:WHT:<node>:<provider?>:<intendedBond>[:<ignoredAffiliate>] reconciles status against
     *   live `node.providers` (Bonded / Approved / Pending).
     * - TB:FFV:<operator> records finder-fee vault top-ups.
     */
    fun reconcile(
        actions: List<RunebondMidgardAction>,
        nodesByAddress: Map<String, ThorchainNodeInfo>,
        optimisticRequests: List<RunebondWhitelistRequest> = emptyList(),
        addressValidator: (String) -> Boolean = ThorchainBondMemoBuilder::isValidThorchainAddress,
    ): RunebondIndexSnapshot {
        val sortedChronological = actions
            .filter {
                it.isSuccess &&
                    it.recipientAddress.equals(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS, ignoreCase = true) &&
                    it.amountBase >= ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE
            }
            .sortedWith(compareBy<RunebondMidgardAction> { it.height }.thenBy { it.timestampSeconds })

        val activeListings = linkedMapOf<String, RunebondListing>()
        // Latest whitelist request per (node, provider)
        val latestWhitelistByPair = linkedMapOf<Pair<String, String>, RunebondWhitelistRequest>()
        val vaultTopUps = mutableListOf<RunebondVaultTopUp>()

        for (action in sortedChronological) {
            val parts = action.memo.trim().split(":")
            if (parts.size < 3 || !parts[0].equals("TB", ignoreCase = true)) continue
            val verb = parts[1].uppercase(Locale.US)

            when {
                // TB:V2:LIST:<node>:<minBond>:<targetTotalBond>:<feeBps>
                verb == "V2" && parts.size >= 7 && parts[2].equals("LIST", ignoreCase = true) -> {
                    val nodeAddr = parts[3].trim().lowercase(Locale.US)
                    val minBond = parts[4].trim().toBigIntegerOrNull() ?: continue
                    val targetBond = parts[5].trim().toBigIntegerOrNull() ?: continue
                    val feeBps = parts[6].trim().toIntOrNull() ?: continue
                    if (!addressValidator(nodeAddr)) continue
                    if (minBond <= BigInteger.ZERO || targetBond <= minBond || feeBps !in 0..ThorchainBondConstants.MAX_FEE_BPS) continue
                    val node = nodesByAddress[nodeAddr] ?: continue
                    // Security: only the actual on-chain node operator can list their node
                    if (!node.isOperator(action.senderAddress)) continue
                    activeListings[nodeAddr] = RunebondListing(
                        nodeAddress = nodeAddr,
                        operatorAddress = node.operatorAddress,
                        minBondBase = minBond,
                        targetTotalBondBase = targetBond,
                        feeBps = feeBps,
                        txHash = action.txHash,
                        timestampSeconds = action.timestampSeconds,
                    )
                }

                // Legacy TB:LIST:<node>:<minBond>:<targetTotalBond>:<feeBps>
                verb == "LIST" && parts.size >= 6 -> {
                    val nodeAddr = parts[2].trim().lowercase(Locale.US)
                    val minBond = parts[3].trim().toBigIntegerOrNull() ?: continue
                    val targetBond = parts[4].trim().toBigIntegerOrNull() ?: continue
                    val feeBps = parts[5].trim().toIntOrNull() ?: continue
                    if (!addressValidator(nodeAddr)) continue
                    if (minBond <= BigInteger.ZERO || targetBond <= minBond || feeBps !in 0..ThorchainBondConstants.MAX_FEE_BPS) continue
                    val node = nodesByAddress[nodeAddr] ?: continue
                    if (!node.isOperator(action.senderAddress)) continue
                    activeListings[nodeAddr] = RunebondListing(
                        nodeAddress = nodeAddr,
                        operatorAddress = node.operatorAddress,
                        minBondBase = minBond,
                        targetTotalBondBase = targetBond,
                        feeBps = feeBps,
                        txHash = action.txHash,
                        timestampSeconds = action.timestampSeconds,
                    )
                }

                // TB:DELIST:<node>
                verb == "DELIST" && parts.size >= 3 -> {
                    val nodeAddr = parts[2].trim().lowercase(Locale.US)
                    val node = nodesByAddress[nodeAddr] ?: continue
                    // Security: only the node operator can delist their node
                    if (!node.isOperator(action.senderAddress)) continue
                    activeListings.remove(nodeAddr)
                }

                // TB:WHT:<node>:<provider?>:<intendedBond>[:<affiliate>]
                verb == "WHT" && parts.size >= 5 -> {
                    val nodeAddr = parts[2].trim().lowercase(Locale.US)
                    val rawProvider = parts[3].trim().lowercase(Locale.US)
                    val providerAddr = rawProvider.ifEmpty { action.senderAddress }
                    val intendedBond = parts[4].trim().toBigIntegerOrNull() ?: continue
                    if (!addressValidator(nodeAddr) || !addressValidator(providerAddr)) continue
                    if (intendedBond <= BigInteger.ZERO) continue
                    val liveNode = nodesByAddress[nodeAddr]
                    val status = deriveWhitelistStatus(liveNode, providerAddr)
                    latestWhitelistByPair[nodeAddr to providerAddr] = RunebondWhitelistRequest(
                        nodeAddress = nodeAddr,
                        providerAddress = providerAddr,
                        intendedBondBase = intendedBond,
                        txHash = action.txHash,
                        timestampSeconds = action.timestampSeconds,
                        status = status,
                        isOptimistic = false,
                    )
                }

                // TB:FFV:<operatorAddress>
                verb == "FFV" && parts.size >= 3 -> {
                    val operatorAddr = parts[2].trim().lowercase(Locale.US)
                    if (!addressValidator(operatorAddr)) continue
                    vaultTopUps.add(
                        RunebondVaultTopUp(
                            operatorAddress = operatorAddr,
                            senderAddress = action.senderAddress,
                            amountBase = action.amountBase,
                            txHash = action.txHash,
                            timestampSeconds = action.timestampSeconds,
                        )
                    )
                }
            }
        }

        // Merge local optimistic requests if not yet confirmed by Midgard indexing
        for (opt in optimisticRequests) {
            val key = opt.nodeAddress.lowercase(Locale.US) to opt.providerAddress.lowercase(Locale.US)
            if (key !in latestWhitelistByPair) {
                val liveNode = nodesByAddress[key.first]
                latestWhitelistByPair[key] = opt.copy(
                    status = deriveWhitelistStatus(liveNode, key.second),
                )
            }
        }

        val requestsSorted = latestWhitelistByPair.values.sortedByDescending { it.timestampSeconds }
        val topUpsSorted = vaultTopUps.sortedByDescending { it.timestampSeconds }
        return RunebondIndexSnapshot(
            listingsByNode = activeListings,
            whitelistRequests = requestsSorted,
            vaultTopUps = topUpsSorted,
        )
    }

    fun deriveWhitelistStatus(node: ThorchainNodeInfo?, providerAddress: String): WhitelistRequestStatus {
        val entry = node?.providerEntry(providerAddress) ?: return WhitelistRequestStatus.Pending
        return if (entry.bondBase > BigInteger.ZERO) {
            WhitelistRequestStatus.Bonded
        } else {
            WhitelistRequestStatus.Approved
        }
    }

    fun parseMidgardNetwork(json: String): MidgardNetworkInfo {
        val obj = JsonParser.parseString(json).asJsonObject
        val nextChurnHeight = obj.stringOrEmpty("nextChurnHeight").toLongOrNull() ?: 0L
        val bondingApy = obj.stringOrEmpty("bondingAPY").toDoubleOrNull()
        return MidgardNetworkInfo(
            nextChurnHeight = nextChurnHeight,
            bondingApyFraction = bondingApy,
        )
    }
}

class RunebondClient(
    private val midgardUrls: List<String> = ThorchainBondConstants.DEFAULT_MIDGARD_URLS,
    private val integratorsBaseUrl: String? = null,
    private val integratorsApiKey: String? = null,
    private val httpClient: OkHttpClient = defaultHttpClient,
) {
    suspend fun fetchMidgardNetwork(): MidgardNetworkInfo? = withContext(Dispatchers.IO) {
        for (base in midgardUrls) {
            val normalized = base.trimEnd('/')
            val url = "$normalized/v2/network"
            try {
                val body = httpGet(url)
                return@withContext RunebondOnChainParser.parseMidgardNetwork(body)
            } catch (_: Throwable) {
                continue
            }
        }
        null
    }

    /**
     * Fetches active RUNEBond listings, whitelist requests, and finder-fee vault top-ups.
     * Indexes on-chain Midgard actions with zero API key, and optionally enriches listings
     * when a RUNEBond Integrators API URL + API key are configured.
     */
    suspend fun fetchIndexSnapshot(
        nodesByAddress: Map<String, ThorchainNodeInfo>,
        optimisticRequests: List<RunebondWhitelistRequest>,
        maxPages: Int = 6,
    ): RunebondIndexSnapshot = withContext(Dispatchers.IO) {
        val collected = mutableListOf<RunebondMidgardAction>()
        var lastError: Throwable? = null
        var succeeded = false

        for (base in midgardUrls) {
            val normalized = base.trimEnd('/')
            try {
                var nextToken: String? = null
                val pageActions = mutableListOf<RunebondMidgardAction>()
                for (page in 0 until maxPages) {
                    val query = buildString {
                        append("$normalized/v2/actions?address=${ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS}&type=send&limit=50")
                        if (!nextToken.isNullOrBlank()) {
                            append("&nextPageToken=$nextToken")
                        }
                    }
                    val body = httpGet(query)
                    val (actions, token) = RunebondOnChainParser.parseMidgardActionsPage(body)
                    pageActions.addAll(actions)
                    nextToken = token
                    if (token.isNullOrBlank() || actions.isEmpty()) break
                }
                collected.addAll(pageActions)
                succeeded = true
                break
            } catch (error: Throwable) {
                lastError = error
            }
        }

        if (!succeeded && lastError != null) {
            throw lastError
        }

        val onChain = RunebondOnChainParser.reconcile(
            actions = collected,
            nodesByAddress = nodesByAddress,
            optimisticRequests = optimisticRequests,
        )

        // Optional enrichment from RUNEBond Integrators API if explicitly configured
        val apiBase = integratorsBaseUrl?.trim()?.trimEnd('/')
        val apiKey = integratorsApiKey?.trim()
        if (!apiBase.isNullOrEmpty() && !apiKey.isNullOrEmpty()) {
            val apiListings = fetchIntegratorsListings(apiBase, apiKey, nodesByAddress)
            if (apiListings.isNotEmpty()) {
                val merged = LinkedHashMap(onChain.listingsByNode)
                for ((nodeAddr, listing) in apiListings) {
                    merged[nodeAddr] = listing
                }
                return@withContext onChain.copy(listingsByNode = merged)
            }
        }

        onChain
    }

    private fun fetchIntegratorsListings(
        apiBase: String,
        apiKey: String,
        nodesByAddress: Map<String, ThorchainNodeInfo>,
    ): Map<String, RunebondListing> {
        return try {
            val body = httpGet(
                url = "$apiBase/v1/runebond/listed-nodes",
                headers = mapOf("x-api-key" to apiKey),
            )
            val root = JsonParser.parseString(body)
            val items = when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject && root.asJsonObject.get("data")?.isJsonArray == true ->
                    root.asJsonObject.getAsJsonArray("data")
                root.isJsonObject && root.asJsonObject.get("nodes")?.isJsonArray == true ->
                    root.asJsonObject.getAsJsonArray("nodes")
                else -> return emptyMap()
            }
            val result = linkedMapOf<String, RunebondListing>()
            for (el in items) {
                val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val nodeAddr = (obj.stringOrEmpty("node_address").ifEmpty { obj.stringOrEmpty("nodeAddress") })
                    .trim().lowercase(Locale.US)
                val node = nodesByAddress[nodeAddr] ?: continue
                val minBond = (obj.stringOrEmpty("min_bond").ifEmpty { obj.stringOrEmpty("minBond") })
                    .toBigIntegerOrNull() ?: continue
                val targetBond = (obj.stringOrEmpty("target_total_bond").ifEmpty { obj.stringOrEmpty("targetTotalBond") })
                    .toBigIntegerOrNull() ?: continue
                val feeBps = (obj.stringOrEmpty("fee_bps").ifEmpty { obj.stringOrEmpty("operatorFee") })
                    .toIntOrNull() ?: node.operatorFeeBps
                if (minBond <= BigInteger.ZERO || targetBond <= minBond) continue
                result[nodeAddr] = RunebondListing(
                    nodeAddress = nodeAddr,
                    operatorAddress = node.operatorAddress,
                    minBondBase = minBond,
                    targetTotalBondBase = targetBond,
                    feeBps = feeBps.coerceIn(0, ThorchainBondConstants.MAX_FEE_BPS),
                    txHash = obj.stringOrEmpty("tx_hash"),
                    timestampSeconds = obj.stringOrEmpty("updated_at").toLongOrNull() ?: 0L,
                    description = obj.stringOrEmpty("description").ifBlank { null },
                )
            }
            result
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} for $url")
            }
            return response.body.string()
        }
    }

    companion object {
        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()
        }
    }
}

private fun JsonObject.stringOrEmpty(key: String): String {
    val el: JsonElement = get(key) ?: return ""
    if (el.isJsonNull || !el.isJsonPrimitive) return ""
    return el.asString
}
