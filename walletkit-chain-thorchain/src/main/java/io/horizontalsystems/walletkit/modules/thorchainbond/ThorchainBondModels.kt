package io.horizontalsystems.walletkit.modules.thorchainbond

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Locale

object ThorchainBondConstants {
    const val RUNE_ASSET = "THOR.RUNE"
    const val RUNE_DECIMALS = 8
    val RUNE_SCALE: BigInteger = BigInteger.TEN.pow(RUNE_DECIMALS)

    /** Standard THORChain native tx fee fallback (0.02 RUNE). */
    val DEFAULT_NETWORK_FEE_BASE: BigInteger = BigInteger.valueOf(2_000_000L)

    /** Keep 1 RUNE reserved on max-bond so the provider always has gas to unbond. */
    val BOND_GAS_RESERVE_BASE: BigInteger = BigInteger.valueOf(100_000_000L)

    /** Attached amount for operator BOND memos (add provider / change fee): 0.01 RUNE. */
    val OPERATOR_BOND_ACTION_AMOUNT_BASE: BigInteger = BigInteger.valueOf(1_000_000L)

    /**
     * Pinned RUNEBond protocol recipient address.
     * Security-critical: never override this destination from any external API response.
     */
    const val RUNEBOND_LISTING_ADDRESS = "thor1xazgmh7sv0p393t9ntj6q9p52ahycc8jjlaap9"

    /** Minimum RUNE amount required for RUNEBond protocol MsgSend memos (0.1 RUNE). */
    val RUNEBOND_MIN_AMOUNT_BASE: BigInteger = BigInteger.valueOf(10_000_000L)

    /** Thwallet zero-affiliate policy: never attach an affiliate segment to TB:WHT memos. */
    val RUNEBOND_AFFILIATE_ADDRESS: String? = null

    const val MAX_FEE_BPS = 10_000
    const val DEFAULT_MAX_BOND_PROVIDERS = 10
    const val DEFAULT_CHURN_INTERVAL_BLOCKS = 43_200L
    const val APPROX_BLOCK_TIME_SECONDS = 6L
    const val BLOCKS_PER_YEAR = 5_256_000.0

    val DEFAULT_MIDGARD_URLS = listOf(
        "https://gateway.liquify.com/chain/thorchain_midgard/",
    )
}

enum class ThorchainNodeStatus(val raw: String) {
    Active("Active"),
    Standby("Standby"),
    Ready("Ready"),
    Whitelisted("Whitelisted"),
    Disabled("Disabled"),
    Unknown("Unknown");

    companion object {
        fun fromRaw(raw: String?): ThorchainNodeStatus {
            val normalized = raw?.trim().orEmpty()
            return entries.firstOrNull { it.raw.equals(normalized, ignoreCase = true) } ?: Unknown
        }
    }
}

enum class BondPauseState {
    Active,
    Paused,
    Unknown,
}

enum class WhitelistRequestStatus(val label: String) {
    Pending("Pending"),
    Approved("Approved"),
    Bonded("Bonded"),
}

data class BondProviderEntry(
    val address: String,
    val bondBase: BigInteger,
)

data class ThorchainNodeInfo(
    val nodeAddress: String,
    val status: ThorchainNodeStatus,
    val totalBondBase: BigInteger,
    val currentAwardBase: BigInteger,
    val slashPoints: Long,
    val statusSinceHeight: Long,
    val activeBlockHeight: Long,
    val operatorAddress: String,
    val requestedToLeave: Boolean,
    val forcedToLeave: Boolean,
    val maintenance: Boolean,
    val signMembership: List<String>,
    val operatorFeeBps: Int,
    val providers: List<BondProviderEntry>,
) {
    val isSigningVault: Boolean get() = signMembership.isNotEmpty()

    fun providerEntry(address: String): BondProviderEntry? =
        providers.firstOrNull { it.address.equals(address, ignoreCase = true) }

    fun isOperator(address: String): Boolean =
        operatorAddress.equals(address, ignoreCase = true)

    fun isWhitelisted(address: String): Boolean =
        providerEntry(address) != null
}

data class ThorchainNetworkParams(
    val currentBlockHeight: Long,
    val nextChurnHeight: Long,
    val nativeTxFeeBase: BigInteger,
    val maxBondProviders: Int,
    val churnIntervalBlocks: Long,
    val minimumBondBase: BigInteger,
    val bondPauseState: BondPauseState,
) {
    val blocksUntilChurn: Long
        get() = (nextChurnHeight - currentBlockHeight).coerceAtLeast(0L)

    val secondsUntilChurn: Long
        get() = blocksUntilChurn * ThorchainBondConstants.APPROX_BLOCK_TIME_SECONDS
}

data class RunebondListing(
    val nodeAddress: String,
    val operatorAddress: String,
    val minBondBase: BigInteger,
    val targetTotalBondBase: BigInteger,
    val feeBps: Int,
    val txHash: String,
    val timestampSeconds: Long,
    val description: String? = null,
)

data class RunebondWhitelistRequest(
    val nodeAddress: String,
    val providerAddress: String,
    val intendedBondBase: BigInteger,
    val txHash: String,
    val timestampSeconds: Long,
    val status: WhitelistRequestStatus,
    val isOptimistic: Boolean = false,
)

data class RunebondVaultTopUp(
    val operatorAddress: String,
    val senderAddress: String,
    val amountBase: BigInteger,
    val txHash: String,
    val timestampSeconds: Long,
)

data class RunebondListedNodeView(
    val listing: RunebondListing,
    val node: ThorchainNodeInfo,
    val roomLeftBase: BigInteger,
    val slotsLeft: Int,
    val maxBondProviders: Int,
    val netApyPercent: Double?,
    val isUserWhitelisted: Boolean,
    val userBondBase: BigInteger,
    val userPendingRequest: RunebondWhitelistRequest?,
)

data class BondProviderPosition(
    val node: ThorchainNodeInfo,
    val myBondBase: BigInteger,
    val sharePercent: Double,
    val netApyPercent: Double?,
    val estimatedNextAwardBase: BigInteger,
    val isOperator: Boolean,
    val listing: RunebondListing?,
    val pendingIncomingRequestsCount: Int,
)

data class ThorchainBondOverview(
    val walletAddress: String,
    val availableRuneBase: BigInteger,
    val networkFeeBase: BigInteger,
    val network: ThorchainNetworkParams,
    val providerPositions: List<BondProviderPosition>,
    val operatedNodes: List<BondProviderPosition>,
    val watchedNodes: List<BondProviderPosition>,
    val allNodesByAddress: Map<String, ThorchainNodeInfo>,
    val listedNodes: List<RunebondListedNodeView>,
    val listingsByNodeAddress: Map<String, RunebondListing>,
    val myWhitelistRequests: List<RunebondWhitelistRequest>,
    val incomingOperatorRequests: List<RunebondWhitelistRequest>,
    val vaultTopUps: List<RunebondVaultTopUp>,
    val totalBondedBase: BigInteger,
    val runebondIndexed: Boolean,
    val runebondError: String? = null,
)

enum class RunebondDirectoryFilter(val label: String) {
    All("All"),
    OpenRoom("Open Room"),
    LowestFee("Lowest Fee"),
    HighestApy("Highest APY"),
}

enum class BondActionType(val title: String, val isDestructive: Boolean = false) {
    Bond("Bond RUNE"),
    Unbond("Unbond RUNE"),
    RequestWhitelist("Request Whitelist (RUNEBond)"),
    AddProvider("Add Bond Provider"),
    ApproveWhitelistRequest("Approve Whitelist Request"),
    RemoveProvider("Remove Bond Provider", isDestructive = true),
    ChangeOperatorFee("Change Operator Fee"),
    Leave("Leave / Retire Node", isDestructive = true),
    ToggleMaintenance("Toggle Maintenance"),
    RunebondListNode("List on RUNEBond"),
    RunebondDelistNode("Delist from RUNEBond", isDestructive = true),
    RunebondVaultTopUp("Top Up Finder Fee Vault"),
}

object ThorchainBondFormatter {
    fun baseToRune(base: BigInteger): BigDecimal =
        base.toBigDecimal().movePointLeft(ThorchainBondConstants.RUNE_DECIMALS)

    fun formatRune(base: BigInteger, maxDecimals: Int = 4, includeSymbol: Boolean = true): String {
        val value = baseToRune(base)
        val scaled = value.setScale(maxDecimals, RoundingMode.DOWN).stripTrailingZeros()
        val plain = if (scaled.compareTo(BigDecimal.ZERO) == 0) "0" else scaled.toPlainString()
        val formatted = addThousandsSeparators(plain)
        return if (includeSymbol) "$formatted RUNE" else formatted
    }

    fun formatBpsAsPercent(bps: Int): String {
        val pct = bps / 100.0
        return if (bps % 100 == 0) {
            String.format(Locale.US, "%d%%", bps / 100)
        } else {
            String.format(Locale.US, "%.2f%%", pct)
        }
    }

    fun formatApy(apyPercent: Double?): String {
        if (apyPercent == null || !apyPercent.isFinite() || apyPercent <= 0.0) return "—"
        return String.format(Locale.US, "%.2f%%", apyPercent)
    }

    fun shortenAddress(address: String, prefix: Int = 8, suffix: Int = 6): String {
        if (address.length <= prefix + suffix + 3) return address
        return "${address.take(prefix)}...${address.takeLast(suffix)}"
    }

    fun formatDurationSeconds(seconds: Long): String {
        if (seconds <= 0L) return "Imminent"
        val days = seconds / 86_400L
        val hours = (seconds % 86_400L) / 3_600L
        val minutes = (seconds % 3_600L) / 60L
        return when {
            days > 0L -> "${days}d ${hours}h"
            hours > 0L -> "${hours}h ${minutes}m"
            else -> "${minutes.coerceAtLeast(1L)}m"
        }
    }

    private fun addThousandsSeparators(plain: String): String {
        val parts = plain.split(".")
        val intPart = parts[0]
        val negative = intPart.startsWith("-")
        val digits = if (negative) intPart.substring(1) else intPart
        val grouped = buildString {
            for (i in digits.indices) {
                if (i > 0 && (digits.length - i) % 3 == 0) append(',')
                append(digits[i])
            }
        }
        val signedInt = if (negative) "-$grouped" else grouped
        return if (parts.size > 1) "$signedInt.${parts[1]}" else signedInt
    }
}
