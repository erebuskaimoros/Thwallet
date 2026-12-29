package io.horizontalsystems.walletkit.modules.thorchainbond

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.managers.ThorchainRpcSourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.math.BigInteger
import java.net.URL
import java.util.Locale

object ThornodeBondParser {

    fun parseNodes(json: String): List<ThorchainNodeInfo> {
        val arr = JsonParser.parseString(json)
        if (!arr.isJsonArray) return emptyList()
        return arr.asJsonArray.mapNotNull { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val nodeAddress = obj.str("node_address").trim().lowercase(Locale.US)
            if (nodeAddress.isEmpty()) return@mapNotNull null

            val bondProvidersObj = obj.get("bond_providers")?.takeIf { it.isJsonObject }?.asJsonObject
            val operatorFeeBps = bondProvidersObj?.str("node_operator_fee")?.toIntOrNull() ?: 0
            val providers = bondProvidersObj?.get("providers")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { pEl ->
                    val pObj = pEl.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val addr = pObj.str("bond_address").trim().lowercase(Locale.US)
                    if (addr.isEmpty()) return@mapNotNull null
                    val bond = pObj.str("bond").toBigIntegerOrNull() ?: BigInteger.ZERO
                    BondProviderEntry(address = addr, bondBase = bond)
                }
                .orEmpty()

            val signMembership = obj.get("signer_membership")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { sEl -> sEl.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } }
                .orEmpty()

            ThorchainNodeInfo(
                nodeAddress = nodeAddress,
                status = ThorchainNodeStatus.fromRaw(obj.str("status")),
                totalBondBase = obj.str("total_bond").toBigIntegerOrNull() ?: BigInteger.ZERO,
                currentAwardBase = obj.str("current_award").toBigIntegerOrNull() ?: BigInteger.ZERO,
                slashPoints = obj.longVal("slash_points"),
                statusSinceHeight = obj.longVal("status_since"),
                activeBlockHeight = obj.longVal("active_block_height"),
                operatorAddress = obj.str("node_operator_address").trim().lowercase(Locale.US),
                requestedToLeave = obj.boolVal("requested_to_leave"),
                forcedToLeave = obj.boolVal("forced_to_leave"),
                maintenance = obj.boolVal("maintenance"),
                signMembership = signMembership,
                operatorFeeBps = operatorFeeBps,
                providers = providers,
            )
        }
    }

    fun parseMimir(json: String): Map<String, Long> {
        val obj = JsonParser.parseString(json).asJsonObject
        val map = linkedMapOf<String, Long>()
        for ((k, v) in obj.entrySet()) {
            if (v.isJsonPrimitive) {
                v.asString.toLongOrNull()?.let { map[k.uppercase(Locale.US)] = it }
            }
        }
        return map
    }

    fun parseConstantsInt64(json: String): Map<String, Long> {
        val root = JsonParser.parseString(json).asJsonObject
        val int64Obj = root.get("int_64_values")?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyMap()
        val map = linkedMapOf<String, Long>()
        for ((k, v) in int64Obj.entrySet()) {
            if (v.isJsonPrimitive) {
                v.asString.toLongOrNull()?.let { map[k] = it }
            }
        }
        return map
    }

    fun parseNetworkNativeTxFee(json: String): BigInteger {
        val obj = JsonParser.parseString(json).asJsonObject
        return obj.str("native_tx_fee_rune").toBigIntegerOrNull()
            ?: ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE
    }

    fun parseLastBlockHeight(json: String): Long {
        val root = JsonParser.parseString(json)
        if (!root.isJsonArray) return 0L
        var maxHeight = 0L
        for (el in root.asJsonArray) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val h = obj.longVal("thorchain")
            if (h > maxHeight) maxHeight = h
        }
        return maxHeight
    }

    private fun JsonObject.str(key: String): String {
        val el: JsonElement = get(key) ?: return ""
        if (el.isJsonNull || !el.isJsonPrimitive) return ""
        return el.asString
    }

    private fun JsonObject.longVal(key: String): Long {
        val el: JsonElement = get(key) ?: return 0L
        if (el.isJsonNull || !el.isJsonPrimitive) return 0L
        return el.asString.toLongOrNull() ?: 0L
    }

    private fun JsonObject.boolVal(key: String): Boolean {
        val el: JsonElement = get(key) ?: return false
        if (el.isJsonNull || !el.isJsonPrimitive) return false
        return try {
            el.asBoolean
        } catch (_: Throwable) {
            el.asString.equals("true", ignoreCase = true)
        }
    }
}

interface IThorchainBondLocalStore {
    fun getWatchedNodes(walletAddress: String): Set<String>
    fun addWatchedNode(walletAddress: String, nodeAddress: String)
    fun removeWatchedNode(walletAddress: String, nodeAddress: String)
    fun getOptimisticWhitelistRequests(walletAddress: String): List<RunebondWhitelistRequest>
    fun recordOptimisticWhitelistRequest(walletAddress: String, request: RunebondWhitelistRequest)
}

class SharedPrefsThorchainBondStore(
    context: Context = App.instance,
) : IThorchainBondLocalStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getWatchedNodes(walletAddress: String): Set<String> {
        val key = watchedKey(walletAddress)
        return prefs.getStringSet(key, emptySet()).orEmpty()
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    override fun addWatchedNode(walletAddress: String, nodeAddress: String) {
        val normalized = nodeAddress.trim().lowercase(Locale.US)
        val updated = getWatchedNodes(walletAddress) + normalized
        prefs.edit().putStringSet(watchedKey(walletAddress), updated).apply()
    }

    override fun removeWatchedNode(walletAddress: String, nodeAddress: String) {
        val normalized = nodeAddress.trim().lowercase(Locale.US)
        val updated = getWatchedNodes(walletAddress) - normalized
        prefs.edit().putStringSet(watchedKey(walletAddress), updated).apply()
    }

    override fun getOptimisticWhitelistRequests(walletAddress: String): List<RunebondWhitelistRequest> {
        val rawSet = prefs.getStringSet(optimisticKey(walletAddress), emptySet()).orEmpty()
        val nowSeconds = System.currentTimeMillis() / 1000L
        return rawSet.mapNotNull { entry ->
            val parts = entry.split("|")
            if (parts.size < 5) return@mapNotNull null
            val ts = parts[4].toLongOrNull() ?: return@mapNotNull null
            // Expire optimistic entries after 72h so stale failed txs don't linger forever
            if (nowSeconds - ts > 72L * 3600L) return@mapNotNull null
            val intended = parts[2].toBigIntegerOrNull() ?: return@mapNotNull null
            RunebondWhitelistRequest(
                nodeAddress = parts[0],
                providerAddress = parts[1],
                intendedBondBase = intended,
                txHash = parts[3],
                timestampSeconds = ts,
                status = WhitelistRequestStatus.Pending,
                isOptimistic = true,
            )
        }
    }

    override fun recordOptimisticWhitelistRequest(walletAddress: String, request: RunebondWhitelistRequest) {
        val existing = getOptimisticWhitelistRequests(walletAddress)
            .filterNot {
                it.nodeAddress.equals(request.nodeAddress, ignoreCase = true) &&
                    it.providerAddress.equals(request.providerAddress, ignoreCase = true)
            }
        val encoded = (existing + request).map { r ->
            "${r.nodeAddress.lowercase(Locale.US)}|${r.providerAddress.lowercase(Locale.US)}|${r.intendedBondBase}|${r.txHash}|${r.timestampSeconds}"
        }.toSet()
        prefs.edit().putStringSet(optimisticKey(walletAddress), encoded).apply()
    }

    private fun watchedKey(walletAddress: String) = "watched_${walletAddress.lowercase(Locale.US)}"
    private fun optimisticKey(walletAddress: String) = "opt_wht_${walletAddress.lowercase(Locale.US)}"

    companion object {
        private const val PREFS_NAME = "thorchain_bond_store"
    }
}

class ThorchainBondRepository(
    private val thornodeUrlsProvider: () -> List<URL>,
    private val runebondClient: RunebondClient = RunebondClient(),
    private val localStore: IThorchainBondLocalStore = SharedPrefsThorchainBondStore(),
    private val httpClient: OkHttpClient = RunebondClient.defaultHttpClient,
) {
    constructor(rpcSourceManager: ThorchainRpcSourceManager) : this(
        thornodeUrlsProvider = { rpcSourceManager.thornodeUrls() },
    )

    fun addWatchedNode(walletAddress: String, nodeAddress: String) {
        val normalized = ThorchainBondMemoBuilder.normalizeAndValidateAddress(nodeAddress, "node address")
        localStore.addWatchedNode(walletAddress, normalized)
    }

    fun removeWatchedNode(walletAddress: String, nodeAddress: String) {
        localStore.removeWatchedNode(walletAddress, nodeAddress)
    }

    fun recordOptimisticWhitelistRequest(
        walletAddress: String,
        nodeAddress: String,
        intendedBondBase: BigInteger,
        txHash: String,
    ) {
        localStore.recordOptimisticWhitelistRequest(
            walletAddress,
            RunebondWhitelistRequest(
                nodeAddress = nodeAddress.lowercase(Locale.US),
                providerAddress = walletAddress.lowercase(Locale.US),
                intendedBondBase = intendedBondBase,
                txHash = txHash,
                timestampSeconds = System.currentTimeMillis() / 1000L,
                status = WhitelistRequestStatus.Pending,
                isOptimistic = true,
            ),
        )
    }

    suspend fun loadOverview(
        walletAddress: String,
        availableRuneBase: BigInteger,
        fallbackFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
    ): ThorchainBondOverview = coroutineScope {
        val normalizedWallet = walletAddress.trim().lowercase(Locale.US)
        val urls = thornodeUrlsProvider()

        val nodesDeferred = async(Dispatchers.IO) {
            ThornodeBondParser.parseNodes(getWithFailover(urls, "thorchain/nodes"))
        }
        val mimirDeferred = async(Dispatchers.IO) {
            runCatching { ThornodeBondParser.parseMimir(getWithFailover(urls, "thorchain/mimir")) }.getOrNull()
        }
        val constantsDeferred = async(Dispatchers.IO) {
            runCatching { ThornodeBondParser.parseConstantsInt64(getWithFailover(urls, "thorchain/constants")) }.getOrNull()
        }
        val networkFeeDeferred = async(Dispatchers.IO) {
            runCatching { ThornodeBondParser.parseNetworkNativeTxFee(getWithFailover(urls, "thorchain/network")) }.getOrNull()
        }
        val lastBlockDeferred = async(Dispatchers.IO) {
            runCatching { ThornodeBondParser.parseLastBlockHeight(getWithFailover(urls, "thorchain/lastblock")) }.getOrNull()
        }
        val midgardNetworkDeferred = async(Dispatchers.IO) {
            runebondClient.fetchMidgardNetwork()
        }

        val nodes = nodesDeferred.await()
        val mimir = mimirDeferred.await()
        val constants = constantsDeferred.await()
        val networkFeeBase = networkFeeDeferred.await() ?: fallbackFeeBase
        val currentBlock = lastBlockDeferred.await() ?: 0L
        val midgardNetwork = midgardNetworkDeferred.await()

        val maxBondProviders = (
            mimir?.get("MAXBONDPROVIDERS")?.takeIf { it > 0L }
                ?: constants?.get("MaxBondProviders")?.takeIf { it > 0L }
                ?: ThorchainBondConstants.DEFAULT_MAX_BOND_PROVIDERS.toLong()
            ).toInt()

        val churnInterval = mimir?.get("CHURNINTERVAL")?.takeIf { it > 0L }
            ?: constants?.get("ChurnInterval")?.takeIf { it > 0L }
            ?: ThorchainBondConstants.DEFAULT_CHURN_INTERVAL_BLOCKS

        val minBond = BigInteger.valueOf(
            mimir?.get("MINIMUMBONDINRUNE")?.takeIf { it > 0L }
                ?: constants?.get("MinimumBondInRune")?.takeIf { it > 0L }
                ?: 300_000_000_000_00L
        )

        val pauseState = ThorchainBondPolicy.evaluatePauseState(mimir)
        val nextChurnHeight = midgardNetwork?.nextChurnHeight?.takeIf { it > 0L } ?: 0L

        val networkParams = ThorchainNetworkParams(
            currentBlockHeight = currentBlock,
            nextChurnHeight = nextChurnHeight,
            nativeTxFeeBase = networkFeeBase,
            maxBondProviders = maxBondProviders,
            churnIntervalBlocks = churnInterval,
            minimumBondBase = minBond,
            bondPauseState = pauseState,
        )

        val nodesByAddress = nodes.associateBy { it.nodeAddress }
        val optimisticRequests = localStore.getOptimisticWhitelistRequests(normalizedWallet)

        val runebondResult = runCatching {
            runebondClient.fetchIndexSnapshot(
                nodesByAddress = nodesByAddress,
                optimisticRequests = optimisticRequests,
            )
        }
        val runebondSnapshot = runebondResult.getOrNull()
        val listingsByNode = runebondSnapshot?.listingsByNode.orEmpty()
        val allRequests = runebondSnapshot?.whitelistRequests ?: optimisticRequests
        val vaultTopUps = runebondSnapshot?.vaultTopUps.orEmpty()

        val operatedNodeAddrs = nodes
            .filter { it.isOperator(normalizedWallet) }
            .map { it.nodeAddress }
            .toSet()

        val incomingOperatorRequests = allRequests.filter { req ->
            req.nodeAddress in operatedNodeAddrs && req.status == WhitelistRequestStatus.Pending
        }
        val incomingCountByNode = incomingOperatorRequests.groupingBy { it.nodeAddress }.eachCount()

        val myWhitelistRequests = allRequests.filter { req ->
            req.providerAddress.equals(normalizedWallet, ignoreCase = true)
        }
        val myRequestByNode = myWhitelistRequests.associateBy { it.nodeAddress }

        fun toPosition(node: ThorchainNodeInfo): BondProviderPosition {
            val myBond = node.providerEntry(normalizedWallet)?.bondBase ?: BigInteger.ZERO
            val share = if (node.totalBondBase > BigInteger.ZERO && myBond > BigInteger.ZERO) {
                (myBond.toDouble() / node.totalBondBase.toDouble()) * 100.0
            } else {
                0.0
            }
            val netApy = ThorchainBondPolicy.estimateNetApyPercent(
                node = node,
                currentBlockHeight = currentBlock,
                nextChurnHeight = nextChurnHeight,
                churnIntervalBlocks = churnInterval,
                networkBondingApyFraction = midgardNetwork?.bondingApyFraction,
            )
            val estAward = if (node.totalBondBase > BigInteger.ZERO && myBond > BigInteger.ZERO && node.currentAwardBase > BigInteger.ZERO) {
                val feeFactor = (ThorchainBondConstants.MAX_FEE_BPS - node.operatorFeeBps.coerceIn(0, ThorchainBondConstants.MAX_FEE_BPS)).toBigInteger()
                node.currentAwardBase.multiply(myBond).multiply(feeFactor)
                    .divide(node.totalBondBase.multiply(BigInteger.valueOf(10_000L)))
            } else {
                BigInteger.ZERO
            }
            return BondProviderPosition(
                node = node,
                myBondBase = myBond,
                sharePercent = share,
                netApyPercent = netApy,
                estimatedNextAwardBase = estAward,
                isOperator = node.isOperator(normalizedWallet),
                listing = listingsByNode[node.nodeAddress],
                pendingIncomingRequestsCount = incomingCountByNode[node.nodeAddress] ?: 0,
            )
        }

        val providerPositions = nodes
            .filter { it.isWhitelisted(normalizedWallet) }
            .map(::toPosition)
            .sortedWith(compareByDescending<BondProviderPosition> { it.myBondBase }.thenBy { it.node.status.ordinal })

        val operatedPositions = nodes
            .filter { it.isOperator(normalizedWallet) }
            .map(::toPosition)
            .sortedByDescending { it.node.totalBondBase }

        val knownSet = (providerPositions.map { it.node.nodeAddress } + operatedPositions.map { it.node.nodeAddress }).toSet()
        val watchedAddrs = localStore.getWatchedNodes(normalizedWallet)
        val watchedPositions = watchedAddrs
            .filter { it !in knownSet }
            .mapNotNull { nodesByAddress[it] }
            .map(::toPosition)

        val listedNodes = listingsByNode.values.mapNotNull { listing ->
            val node = nodesByAddress[listing.nodeAddress] ?: return@mapNotNull null
            val roomLeft = (listing.targetTotalBondBase - node.totalBondBase).coerceAtLeast(BigInteger.ZERO)
            val slotsLeft = (maxBondProviders - node.providers.size).coerceAtLeast(0)
            val netApy = ThorchainBondPolicy.estimateNetApyPercent(
                node = node,
                currentBlockHeight = currentBlock,
                nextChurnHeight = nextChurnHeight,
                churnIntervalBlocks = churnInterval,
                networkBondingApyFraction = midgardNetwork?.bondingApyFraction,
            )
            val myEntry = node.providerEntry(normalizedWallet)
            RunebondListedNodeView(
                listing = listing,
                node = node,
                roomLeftBase = roomLeft,
                slotsLeft = slotsLeft,
                maxBondProviders = maxBondProviders,
                netApyPercent = netApy,
                isUserWhitelisted = myEntry != null,
                userBondBase = myEntry?.bondBase ?: BigInteger.ZERO,
                userPendingRequest = myRequestByNode[listing.nodeAddress],
            )
        }.sortedWith(
            compareByDescending<RunebondListedNodeView> { it.roomLeftBase > BigInteger.ZERO && it.slotsLeft > 0 }
                .thenBy { it.node.operatorFeeBps }
                .thenByDescending { it.roomLeftBase }
        )

        val totalBonded = providerPositions.fold(BigInteger.ZERO) { acc, pos -> acc + pos.myBondBase }

        ThorchainBondOverview(
            walletAddress = normalizedWallet,
            availableRuneBase = availableRuneBase,
            networkFeeBase = networkFeeBase,
            network = networkParams,
            providerPositions = providerPositions,
            operatedNodes = operatedPositions,
            watchedNodes = watchedPositions,
            allNodesByAddress = nodesByAddress,
            listedNodes = listedNodes,
            listingsByNodeAddress = listingsByNode,
            myWhitelistRequests = myWhitelistRequests,
            incomingOperatorRequests = incomingOperatorRequests,
            vaultTopUps = vaultTopUps.filter {
                it.operatorAddress.equals(normalizedWallet, ignoreCase = true) ||
                    it.senderAddress.equals(normalizedWallet, ignoreCase = true)
            },
            totalBondedBase = totalBonded,
            runebondIndexed = runebondResult.isSuccess,
            runebondError = runebondResult.exceptionOrNull()?.message,
        )
    }

    private fun getWithFailover(urls: List<URL>, relativePath: String): String {
        var lastError: Throwable? = null
        for (base in urls) {
            val cleanBase = base.toString().trimEnd('/')
            val url = "$cleanBase/$relativePath"
            try {
                val request = Request.Builder().url(url).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} for $relativePath")
                    }
                    return response.body.string()
                }
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw lastError ?: IOException("No THORNode endpoints configured")
    }
}
