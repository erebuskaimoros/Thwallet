package io.horizontalsystems.walletkit.modules.thorchainbond

import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.Network
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

sealed interface PreparedBondTransaction {
    val action: BondActionType
    val amountBase: BigInteger
    val memo: String
    val networkFeeBase: BigInteger
    val targetNodeAddress: String?
    val warningMessage: String?

    /** Total RUNE debited from wallet balance (attached amount + native network fee). */
    val totalDebitBase: BigInteger
        get() = amountBase + networkFeeBase

    /** Native THORChain MsgDeposit (asset = THOR.RUNE, no recipient). */
    data class Deposit(
        override val action: BondActionType,
        val asset: String = ThorchainBondConstants.RUNE_ASSET,
        override val amountBase: BigInteger,
        override val memo: String,
        override val networkFeeBase: BigInteger,
        override val targetNodeAddress: String,
        override val warningMessage: String? = null,
    ) : PreparedBondTransaction

    /** RUNEBond protocol MsgSend to the pinned RUNEBOND_LISTING_ADDRESS. */
    data class RunebondSend(
        override val action: BondActionType,
        val recipient: String = ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS,
        override val amountBase: BigInteger,
        override val memo: String,
        override val networkFeeBase: BigInteger,
        override val targetNodeAddress: String?,
        override val warningMessage: String? = null,
    ) : PreparedBondTransaction {
        init {
            require(recipient == ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS) {
                "RUNEBond sends must target the pinned RUNEBond listing address"
            }
        }
    }
}

sealed interface PolicyCheckResult {
    data object Allowed : PolicyCheckResult
    data class Blocked(val reason: String) : PolicyCheckResult

    val isAllowed: Boolean get() = this is Allowed
    val reasonOrNull: String? get() = (this as? Blocked)?.reason
}

object ThorchainBondMemoBuilder {

    fun isValidThorchainAddress(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed != trimmed.lowercase(Locale.US) || !trimmed.startsWith("thor1")) {
            return false
        }
        return try {
            Address.fromString(trimmed, Network.Mainnet)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun normalizeAndValidateAddress(
        raw: String,
        fieldName: String = "THORChain address",
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): String {
        val normalized = raw.trim().lowercase(Locale.US)
        require(validator(normalized)) { "Invalid $fieldName: must be a valid thor1... address" }
        return normalized
    }

    fun parseRuneInputToBaseUnits(raw: String): BigInteger {
        val trimmed = raw.trim().replace(",", "")
        require(trimmed.isNotEmpty()) { "Enter a RUNE amount" }
        val decimal = try {
            BigDecimal(trimmed)
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("Invalid RUNE amount")
        }
        require(decimal.signum() >= 0) { "Amount cannot be negative" }
        val normalized = decimal.stripTrailingZeros()
        require(normalized.scale() <= ThorchainBondConstants.RUNE_DECIMALS) {
            "Amount cannot have more than ${ThorchainBondConstants.RUNE_DECIMALS} decimal places"
        }
        return try {
            normalized.movePointRight(ThorchainBondConstants.RUNE_DECIMALS).toBigIntegerExact()
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("Invalid RUNE precision", error)
        }
    }

    fun parseFeePercentToBps(rawPercent: String): Int {
        val trimmed = rawPercent.trim().replace("%", "")
        require(trimmed.isNotEmpty()) { "Enter an operator fee percentage (0-100)" }
        val decimal = try {
            BigDecimal(trimmed)
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("Invalid fee percentage")
        }
        require(decimal >= BigDecimal.ZERO && decimal <= BigDecimal(100)) {
            "Fee must be between 0% and 100%"
        }
        val scaled = decimal.movePointRight(2).stripTrailingZeros()
        require(scaled.scale() <= 0) { "Fee supports at most 2 decimal places (basis points)" }
        val bps = scaled.intValueExact()
        require(bps in 0..ThorchainBondConstants.MAX_FEE_BPS) {
            "Fee basis points must be between 0 and ${ThorchainBondConstants.MAX_FEE_BPS}"
        }
        return bps
    }

    // --- Native THORChain Bond Transactions (MsgDeposit) ---

    fun prepareBond(
        nodeAddress: String,
        amountBase: BigInteger,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        require(amountBase > BigInteger.ZERO) { "Bond amount must be greater than 0 RUNE" }
        return PreparedBondTransaction.Deposit(
            action = BondActionType.Bond,
            amountBase = amountBase,
            memo = "BOND:$node",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareUnbond(
        nodeAddress: String,
        unbondAmountBase: BigInteger,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        require(unbondAmountBase > BigInteger.ZERO) { "Unbond amount must be greater than 0 RUNE" }
        return PreparedBondTransaction.Deposit(
            action = BondActionType.Unbond,
            amountBase = BigInteger.ZERO,
            memo = "UNBOND:$node:$unbondAmountBase",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareAddProvider(
        nodeAddress: String,
        providerAddress: String,
        operatorFeeBps: Int? = null,
        action: BondActionType = BondActionType.AddProvider,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        val provider = normalizeAndValidateAddress(providerAddress, "provider address", validator)
        val memo = if (operatorFeeBps != null) {
            require(operatorFeeBps in 0..ThorchainBondConstants.MAX_FEE_BPS) {
                "Operator fee must be between 0 and ${ThorchainBondConstants.MAX_FEE_BPS} bps"
            }
            "BOND:$node:$provider:$operatorFeeBps"
        } else {
            "BOND:$node:$provider"
        }
        return PreparedBondTransaction.Deposit(
            action = action,
            amountBase = ThorchainBondConstants.OPERATOR_BOND_ACTION_AMOUNT_BASE,
            memo = memo,
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareChangeOperatorFee(
        nodeAddress: String,
        feeBps: Int,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        require(feeBps in 0..ThorchainBondConstants.MAX_FEE_BPS) {
            "Operator fee must be between 0 and ${ThorchainBondConstants.MAX_FEE_BPS} bps"
        }
        return PreparedBondTransaction.Deposit(
            action = BondActionType.ChangeOperatorFee,
            amountBase = ThorchainBondConstants.OPERATOR_BOND_ACTION_AMOUNT_BASE,
            memo = "BOND:$node::$feeBps",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareRemoveProvider(
        nodeAddress: String,
        providerAddress: String,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        val provider = normalizeAndValidateAddress(providerAddress, "provider address", validator)
        return PreparedBondTransaction.Deposit(
            action = BondActionType.RemoveProvider,
            amountBase = BigInteger.ZERO,
            memo = "UNBOND:$node:0:$provider",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
            warningMessage = "Removing a bond provider returns any remaining bonded RUNE to the provider address when unlocked.",
        )
    }

    fun prepareLeave(
        nodeAddress: String,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        return PreparedBondTransaction.Deposit(
            action = BondActionType.Leave,
            amountBase = BigInteger.ZERO,
            memo = "LEAVE:$node",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
            warningMessage = "Requesting LEAVE schedules this node to churn out and permanently retire from the active set.",
        )
    }

    fun prepareToggleMaintenance(
        nodeAddress: String,
        currentlyInMaintenance: Boolean,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.Deposit {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        return PreparedBondTransaction.Deposit(
            action = BondActionType.ToggleMaintenance,
            amountBase = BigInteger.ZERO,
            memo = "MAINT:$node",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
            warningMessage = if (currentlyInMaintenance) {
                "Disabling maintenance mode allows the node to rejoin future churns."
            } else {
                "Enabling maintenance mode prevents the node from churning in until toggled off."
            },
        )
    }

    // --- RUNEBond Transactions (MsgSend to RUNEBOND_LISTING_ADDRESS, zero affiliate) ---

    /**
     * Builds a RUNEBond whitelist request memo:
     * `TB:WHT:<nodeAddress>:<providerAddress>:<intendedBondBase>`
     *
     * Product policy: strictly omits the 6th affiliate segment (zero affiliate fee).
     */
    fun prepareRunebondWhitelistRequest(
        nodeAddress: String,
        providerAddress: String,
        intendedBondBase: BigInteger,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.RunebondSend {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        val provider = normalizeAndValidateAddress(providerAddress, "provider address", validator)
        require(intendedBondBase > BigInteger.ZERO) { "Intended bond amount must be greater than 0 RUNE" }
        val memo = "TB:WHT:$node:$provider:$intendedBondBase"
        check(memo.split(":").size == 5) { "TB:WHT memo must omit affiliate parameter" }
        return PreparedBondTransaction.RunebondSend(
            action = BondActionType.RequestWhitelist,
            amountBase = ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE,
            memo = memo,
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareRunebondListNode(
        nodeAddress: String,
        minBondBase: BigInteger,
        targetTotalBondBase: BigInteger,
        feeBps: Int,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.RunebondSend {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        require(minBondBase > BigInteger.ZERO) { "Minimum bond must be greater than 0 RUNE" }
        require(targetTotalBondBase > minBondBase) { "Target total bond must exceed minimum bond" }
        require(feeBps in 0..ThorchainBondConstants.MAX_FEE_BPS) {
            "Fee must be between 0 and ${ThorchainBondConstants.MAX_FEE_BPS} bps"
        }
        return PreparedBondTransaction.RunebondSend(
            action = BondActionType.RunebondListNode,
            amountBase = ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE,
            memo = "TB:V2:LIST:$node:$minBondBase:$targetTotalBondBase:$feeBps",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
        )
    }

    fun prepareRunebondDelistNode(
        nodeAddress: String,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.RunebondSend {
        val node = normalizeAndValidateAddress(nodeAddress, "node address", validator)
        return PreparedBondTransaction.RunebondSend(
            action = BondActionType.RunebondDelistNode,
            amountBase = ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE,
            memo = "TB:DELIST:$node",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = node,
            warningMessage = "Delisting removes this node from the RUNEBond directory. Existing bond providers are not affected.",
        )
    }

    fun prepareRunebondVaultTopUp(
        operatorAddress: String,
        amountBase: BigInteger,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
        validator: (String) -> Boolean = ::isValidThorchainAddress,
    ): PreparedBondTransaction.RunebondSend {
        val operator = normalizeAndValidateAddress(operatorAddress, "operator address", validator)
        require(amountBase >= ThorchainBondConstants.RUNEBOND_MIN_AMOUNT_BASE) {
            "Minimum vault top-up is 0.1 RUNE"
        }
        return PreparedBondTransaction.RunebondSend(
            action = BondActionType.RunebondVaultTopUp,
            amountBase = amountBase,
            memo = "TB:FFV:$operator",
            networkFeeBase = networkFeeBase,
            targetNodeAddress = null,
        )
    }
}

object ThorchainBondPolicy {

    fun evaluatePauseState(mimir: Map<String, Long>?): BondPauseState {
        if (mimir == null) return BondPauseState.Unknown
        val pauseBond = mimir.entries.firstOrNull { it.key.equals("PAUSEBOND", ignoreCase = true) }?.value ?: 0L
        return if (pauseBond > 0L) BondPauseState.Paused else BondPauseState.Active
    }

    fun canBond(node: ThorchainNodeInfo, pauseState: BondPauseState, userAddress: String): PolicyCheckResult {
        if (pauseState == BondPauseState.Paused) {
            return PolicyCheckResult.Blocked("Bonding is currently paused by THORChain network mimir (PAUSEBOND).")
        }
        if (pauseState == BondPauseState.Unknown) {
            return PolicyCheckResult.Blocked("Unable to verify THORChain PAUSEBOND mimir status. Refresh and try again.")
        }
        if (node.status == ThorchainNodeStatus.Ready) {
            return PolicyCheckResult.Blocked("Bonding is locked while the node is Ready and preparing to churn in.")
        }
        if (!node.isWhitelisted(userAddress) && !node.isOperator(userAddress)) {
            return PolicyCheckResult.Blocked("Your address is not whitelisted on this node. Request a whitelist slot via RUNEBond or ask the operator.")
        }
        return PolicyCheckResult.Allowed
    }

    fun canUnbond(node: ThorchainNodeInfo, userAddress: String): PolicyCheckResult {
        val myBond = node.providerEntry(userAddress)?.bondBase ?: BigInteger.ZERO
        if (myBond <= BigInteger.ZERO) {
            return PolicyCheckResult.Blocked("You have no bonded RUNE on this node.")
        }
        if (node.status == ThorchainNodeStatus.Active) {
            return PolicyCheckResult.Blocked("Unbonding is disabled while the node is Active. Wait until it churns out to Standby or Disabled.")
        }
        if (node.isSigningVault) {
            return PolicyCheckResult.Blocked("Unbonding is locked while this node is still signing for an active or retiring vault.")
        }
        return PolicyCheckResult.Allowed
    }

    fun canAddProvider(
        node: ThorchainNodeInfo,
        pauseState: BondPauseState,
        maxBondProviders: Int,
        providerAddress: String? = null,
    ): PolicyCheckResult {
        if (pauseState == BondPauseState.Paused) {
            return PolicyCheckResult.Blocked("Adding providers is disabled while PAUSEBOND is active.")
        }
        if (pauseState == BondPauseState.Unknown) {
            return PolicyCheckResult.Blocked("Unable to verify PAUSEBOND mimir status.")
        }
        if (node.status == ThorchainNodeStatus.Ready) {
            return PolicyCheckResult.Blocked("Operator bond actions are locked while the node status is Ready.")
        }
        if (providerAddress != null && node.isWhitelisted(providerAddress)) {
            return PolicyCheckResult.Blocked("This address is already whitelisted on this node.")
        }
        if (node.providers.size >= maxBondProviders) {
            return PolicyCheckResult.Blocked("Node has reached the maximum of $maxBondProviders bond providers.")
        }
        return PolicyCheckResult.Allowed
    }

    fun canChangeOperatorFee(node: ThorchainNodeInfo, pauseState: BondPauseState): PolicyCheckResult {
        if (pauseState == BondPauseState.Paused) {
            return PolicyCheckResult.Blocked("Changing operator fee is disabled while PAUSEBOND is active.")
        }
        if (pauseState == BondPauseState.Unknown) {
            return PolicyCheckResult.Blocked("Unable to verify PAUSEBOND mimir status.")
        }
        if (node.status == ThorchainNodeStatus.Ready) {
            return PolicyCheckResult.Blocked("Changing operator fee is locked while the node status is Ready.")
        }
        return PolicyCheckResult.Allowed
    }

    fun canRemoveProvider(node: ThorchainNodeInfo, provider: BondProviderEntry): PolicyCheckResult {
        if (provider.address.equals(node.operatorAddress, ignoreCase = true)) {
            return PolicyCheckResult.Blocked("The node operator cannot be removed as a bond provider.")
        }
        if (provider.bondBase > BigInteger.ZERO &&
            (node.status == ThorchainNodeStatus.Active || node.status == ThorchainNodeStatus.Ready)
        ) {
            return PolicyCheckResult.Blocked("Providers with bonded RUNE can only be removed when the node is Standby or Disabled.")
        }
        return PolicyCheckResult.Allowed
    }

    fun canLeave(node: ThorchainNodeInfo): PolicyCheckResult {
        if (node.status == ThorchainNodeStatus.Ready) {
            return PolicyCheckResult.Blocked("Cannot request LEAVE while the node status is Ready.")
        }
        if (node.status == ThorchainNodeStatus.Active && (node.requestedToLeave || node.forcedToLeave)) {
            return PolicyCheckResult.Blocked("This node is already scheduled to leave on the next churn.")
        }
        return PolicyCheckResult.Allowed
    }

    fun maxBondableBase(
        availableRuneBase: BigInteger,
        networkFeeBase: BigInteger = ThorchainBondConstants.DEFAULT_NETWORK_FEE_BASE,
    ): BigInteger {
        val reserved = networkFeeBase + ThorchainBondConstants.BOND_GAS_RESERVE_BASE
        val result = availableRuneBase - reserved
        return if (result > BigInteger.ZERO) result else BigInteger.ZERO
    }

    fun checkAffordability(
        tx: PreparedBondTransaction,
        availableRuneBase: BigInteger,
    ): PolicyCheckResult {
        if (availableRuneBase < tx.totalDebitBase) {
            val required = ThorchainBondFormatter.formatRune(tx.totalDebitBase)
            val available = ThorchainBondFormatter.formatRune(availableRuneBase)
            return PolicyCheckResult.Blocked("Insufficient RUNE balance: requires $required (including fee), available $available.")
        }
        return PolicyCheckResult.Allowed
    }

    /**
     * Estimates annualized net APY % for a bond provider on an Active node,
     * after deducting the node operator fee (`operatorFeeBps`).
     *
     * Prefers Midgard's network `bondingAPY` (fractional, e.g. 0.085 = 8.5%) when available,
     * falling back to annualizing the node's current churn award over elapsed blocks in the
     * current churn cycle.
     */
    fun estimateNetApyPercent(
        node: ThorchainNodeInfo,
        currentBlockHeight: Long,
        nextChurnHeight: Long = 0L,
        churnIntervalBlocks: Long = ThorchainBondConstants.DEFAULT_CHURN_INTERVAL_BLOCKS,
        networkBondingApyFraction: Double? = null,
    ): Double? {
        if (node.status != ThorchainNodeStatus.Active) return null
        val feeFactor = (ThorchainBondConstants.MAX_FEE_BPS - node.operatorFeeBps.coerceIn(0, ThorchainBondConstants.MAX_FEE_BPS)) / 10_000.0
        if (networkBondingApyFraction != null && networkBondingApyFraction.isFinite() && networkBondingApyFraction > 0.0) {
            val netPercent = networkBondingApyFraction * feeFactor * 100.0
            if (netPercent.isFinite() && netPercent >= 0.0) return netPercent
        }
        if (node.totalBondBase <= BigInteger.ZERO || node.currentAwardBase <= BigInteger.ZERO) return null
        val lastChurnHeight = if (nextChurnHeight > churnIntervalBlocks) {
            nextChurnHeight - churnIntervalBlocks
        } else {
            node.statusSinceHeight
        }
        val elapsedBlocks = (currentBlockHeight - lastChurnHeight).coerceAtLeast(1L)
        val effectiveElapsed = elapsedBlocks.coerceAtLeast((churnIntervalBlocks / 24L).coerceAtLeast(100L))
        val grossPeriodReturn = node.currentAwardBase.toDouble() / node.totalBondBase.toDouble()
        val annualizedGross = grossPeriodReturn * (ThorchainBondConstants.BLOCKS_PER_YEAR / effectiveElapsed.toDouble())
        val netPercent = annualizedGross * feeFactor * 100.0
        return if (netPercent.isFinite() && netPercent >= 0.0) netPercent else null
    }
}
