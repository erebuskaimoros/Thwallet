package io.horizontalsystems.walletkit.modules.thorchainbond

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.chain.thorchain.ThorchainChainPlugin
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import io.horizontalsystems.walletkit.core.chain.ChainRegistry
import io.horizontalsystems.walletkit.entities.Wallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.math.BigInteger
import java.util.Locale

enum class ThorchainBondTab(val title: String) {
    MyBonds("My Bonds"),
    Runebond("RUNEBond"),
}

sealed interface ActiveBondSheet {
    data object WatchNode : ActiveBondSheet
    data class Bond(val node: ThorchainNodeInfo) : ActiveBondSheet
    data class Unbond(val node: ThorchainNodeInfo, val myBondBase: BigInteger) : ActiveBondSheet
    data class RequestWhitelist(val node: ThorchainNodeInfo, val listing: RunebondListing?) : ActiveBondSheet
    data class AddProvider(val node: ThorchainNodeInfo) : ActiveBondSheet
    data class ChangeOperatorFee(val node: ThorchainNodeInfo) : ActiveBondSheet
    data class RunebondList(val node: ThorchainNodeInfo, val existingListing: RunebondListing?) : ActiveBondSheet
    data class RunebondVaultTopUp(val defaultOperatorAddress: String) : ActiveBondSheet
}

data class BondConfirmationState(
    val transaction: PreparedBondTransaction,
    val description: String,
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val optimisticRequestNodeAddress: String? = null,
    val optimisticRequestIntendedBondBase: BigInteger? = null,
)

data class BondBroadcastSuccess(
    val actionTitle: String,
    val txHash: String,
    val memo: String,
)

data class ThorchainBondUiState(
    val walletAddress: String = "",
    val isWatchOnly: Boolean = false,
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val selectedTab: ThorchainBondTab = ThorchainBondTab.MyBonds,
    val searchQuery: String = "",
    val directoryFilter: RunebondDirectoryFilter = RunebondDirectoryFilter.All,
    val overview: ThorchainBondOverview? = null,
    val selectedNodeAddress: String? = null,
    val activeSheet: ActiveBondSheet? = null,
    val confirmation: BondConfirmationState? = null,
    val broadcastSuccess: BondBroadcastSuccess? = null,
    val transientMessage: String? = null,
) {
    val selectedNode: ThorchainNodeInfo?
        get() = selectedNodeAddress?.let { overview?.allNodesByAddress?.get(it.lowercase(Locale.US)) }

    val filteredListedNodes: List<RunebondListedNodeView>
        get() {
            val base = overview?.listedNodes.orEmpty()
            val q = searchQuery.trim().lowercase(Locale.US)
            val searched = if (q.isEmpty()) {
                base
            } else {
                base.filter { item ->
                    item.node.nodeAddress.contains(q) ||
                        item.node.operatorAddress.contains(q) ||
                        item.node.status.raw.lowercase(Locale.US).contains(q)
                }
            }
            return when (directoryFilter) {
                RunebondDirectoryFilter.All -> searched
                RunebondDirectoryFilter.OpenRoom -> searched.filter {
                    it.roomLeftBase > BigInteger.ZERO && it.slotsLeft > 0
                }
                RunebondDirectoryFilter.LowestFee -> searched.sortedBy { it.node.operatorFeeBps }
                RunebondDirectoryFilter.HighestApy -> searched.sortedByDescending { it.netApyPercent ?: -1.0 }
            }
        }
}

class ThorchainBondViewModel(
    private val walletAddressProvider: () -> String,
    private val availableRuneBaseProvider: () -> BigInteger,
    private val fallbackFeeBaseProvider: () -> BigInteger,
    private val isWatchOnly: Boolean,
    private val repository: ThorchainBondRepository,
    private val executor: IThorchainBondExecutor,
    private val onRefreshAdapter: () -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ThorchainBondUiState(
            walletAddress = runCatching { walletAddressProvider() }.getOrDefault(""),
            isWatchOnly = isWatchOnly,
        )
    )
    val uiState: StateFlow<ThorchainBondUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null

    init {
        refresh(initial = true)
    }

    fun refresh(initial: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    isLoading = initial && state.overview == null,
                    isRefreshing = !initial,
                    errorMessage = if (initial) null else state.errorMessage,
                )
            }
            try {
                val address = walletAddressProvider()
                val available = availableRuneBaseProvider()
                val feeFallback = fallbackFeeBaseProvider()
                val overview = repository.loadOverview(
                    walletAddress = address,
                    availableRuneBase = available,
                    fallbackFeeBase = feeFallback,
                )
                _uiState.update { state ->
                    state.copy(
                        walletAddress = overview.walletAddress,
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = null,
                        overview = overview,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _uiState.update { state ->
                    state.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = error.message ?: "Failed to load THORChain bond data",
                    )
                }
            }
        }
    }

    fun selectTab(tab: ThorchainBondTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun selectDirectoryFilter(filter: RunebondDirectoryFilter) {
        _uiState.update { it.copy(directoryFilter = filter) }
    }

    fun openNodeDetail(nodeAddress: String) {
        _uiState.update { it.copy(selectedNodeAddress = nodeAddress.lowercase(Locale.US)) }
    }

    fun closeNodeDetail() {
        _uiState.update { it.copy(selectedNodeAddress = null) }
    }

    fun openSheet(sheet: ActiveBondSheet) {
        _uiState.update { it.copy(activeSheet = sheet) }
    }

    fun dismissSheet() {
        _uiState.update { it.copy(activeSheet = null) }
    }

    fun dismissConfirmation() {
        _uiState.update { state ->
            if (state.confirmation?.isSubmitting == true) state else state.copy(confirmation = null)
        }
    }

    fun dismissBroadcastSuccess() {
        _uiState.update { it.copy(broadcastSuccess = null) }
    }

    fun clearTransientMessage() {
        _uiState.update { it.copy(transientMessage = null) }
    }

    fun watchNode(rawNodeAddress: String): String? {
        val overview = _uiState.value.overview
        val normalized = try {
            ThorchainBondMemoBuilder.normalizeAndValidateAddress(rawNodeAddress, "node address")
        } catch (error: IllegalArgumentException) {
            return error.message ?: "Invalid THORChain node address"
        }
        val existsOnChain = overview?.allNodesByAddress?.containsKey(normalized) == true
        if (!existsOnChain) {
            return "Node address not found in THORChain /thorchain/nodes"
        }
        repository.addWatchedNode(_uiState.value.walletAddress, normalized)
        _uiState.update { it.copy(activeSheet = null, selectedNodeAddress = normalized) }
        refresh()
        return null
    }

    fun removeWatchedNode(nodeAddress: String) {
        repository.removeWatchedNode(_uiState.value.walletAddress, nodeAddress)
        refresh()
    }

    // --- Prepare Transactions & Open Confirmation ---

    fun prepareBond(node: ThorchainNodeInfo, rawAmountRune: String): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val policyCheck = ThorchainBondPolicy.canBond(node, overview.network.bondPauseState, overview.walletAddress)
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val amountBase = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawAmountRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareBond(node.nodeAddress, amountBase, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Bond ${ThorchainBondFormatter.formatRune(amountBase)} to node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)}.",
        )
        return null
    }

    fun prepareUnbond(node: ThorchainNodeInfo, rawAmountRune: String): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val policyCheck = ThorchainBondPolicy.canUnbond(node, overview.walletAddress)
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val myBond = node.providerEntry(overview.walletAddress)?.bondBase ?: BigInteger.ZERO
        val amountBase = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawAmountRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        if (amountBase > myBond) {
            return "Unbond amount exceeds your bonded balance (${ThorchainBondFormatter.formatRune(myBond)})"
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareUnbond(node.nodeAddress, amountBase, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Unbond ${ThorchainBondFormatter.formatRune(amountBase)} from node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)}. Attached deposit amount is 0 RUNE; only the network fee applies.",
        )
        return null
    }

    fun prepareRequestWhitelist(node: ThorchainNodeInfo, listing: RunebondListing?, rawIntendedRune: String): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        if (node.isWhitelisted(overview.walletAddress)) {
            return "Your wallet is already whitelisted on this node"
        }
        val intendedBase = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawIntendedRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        if (listing != null && intendedBase < listing.minBondBase) {
            return "Intended bond must be at least ${ThorchainBondFormatter.formatRune(listing.minBondBase)}"
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareRunebondWhitelistRequest(
                nodeAddress = node.nodeAddress,
                providerAddress = overview.walletAddress,
                intendedBondBase = intendedBase,
                networkFeeBase = overview.networkFeeBase,
            )
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Request a RUNEBond whitelist slot on ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} for ${ThorchainBondFormatter.formatRune(intendedBase)}. Sends 0.1 RUNE to the RUNEBond protocol address with zero wallet affiliate fee.",
            optimisticNode = node.nodeAddress,
            optimisticIntendedBond = intendedBase,
        )
        return null
    }

    fun prepareAddProvider(
        node: ThorchainNodeInfo,
        rawProviderAddress: String,
        rawFeePercent: String,
        action: BondActionType = BondActionType.AddProvider,
    ): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val normalizedProvider = try {
            ThorchainBondMemoBuilder.normalizeAndValidateAddress(rawProviderAddress, "provider address")
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val policyCheck = ThorchainBondPolicy.canAddProvider(
            node = node,
            pauseState = overview.network.bondPauseState,
            maxBondProviders = overview.network.maxBondProviders,
            providerAddress = normalizedProvider,
        )
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val feeBps = if (rawFeePercent.trim().isEmpty()) {
            null
        } else {
            try {
                ThorchainBondMemoBuilder.parseFeePercentToBps(rawFeePercent)
            } catch (error: IllegalArgumentException) {
                return error.message
            }
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareAddProvider(
                nodeAddress = node.nodeAddress,
                providerAddress = normalizedProvider,
                operatorFeeBps = feeBps,
                action = action,
                networkFeeBase = overview.networkFeeBase,
            )
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Whitelist provider ${ThorchainBondFormatter.shortenAddress(normalizedProvider)} on node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)}. Attaches 0.01 RUNE to operator bond plus network fee.",
        )
        return null
    }

    fun prepareChangeOperatorFee(node: ThorchainNodeInfo, rawFeePercent: String): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val policyCheck = ThorchainBondPolicy.canChangeOperatorFee(node, overview.network.bondPauseState)
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val feeBps = try {
            ThorchainBondMemoBuilder.parseFeePercentToBps(rawFeePercent)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareChangeOperatorFee(node.nodeAddress, feeBps, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Update operator fee on ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} to ${ThorchainBondFormatter.formatBpsAsPercent(feeBps)} ($feeBps bps). Attaches 0.01 RUNE plus network fee.",
        )
        return null
    }

    fun prepareRemoveProvider(node: ThorchainNodeInfo, provider: BondProviderEntry): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val policyCheck = ThorchainBondPolicy.canRemoveProvider(node, provider)
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val tx = try {
            ThorchainBondMemoBuilder.prepareRemoveProvider(node.nodeAddress, provider.address, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Remove bond provider ${ThorchainBondFormatter.shortenAddress(provider.address)} from node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)}.",
        )
        return null
    }

    fun prepareLeave(node: ThorchainNodeInfo): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val policyCheck = ThorchainBondPolicy.canLeave(node)
        if (!policyCheck.isAllowed) return policyCheck.reasonOrNull

        val tx = try {
            ThorchainBondMemoBuilder.prepareLeave(node.nodeAddress, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Send LEAVE for node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} (0 RUNE deposit + network fee).",
        )
        return null
    }

    fun prepareToggleMaintenance(node: ThorchainNodeInfo): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val tx = try {
            ThorchainBondMemoBuilder.prepareToggleMaintenance(node.nodeAddress, node.maintenance, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Toggle maintenance mode on ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} (currently ${if (node.maintenance) "ON" else "OFF"}).",
        )
        return null
    }

    fun prepareRunebondListNode(
        node: ThorchainNodeInfo,
        rawMinBondRune: String,
        rawTargetTotalBondRune: String,
        rawFeePercent: String,
    ): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val minBond = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawMinBondRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val targetTotal = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawTargetTotalBondRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val feeBps = try {
            ThorchainBondMemoBuilder.parseFeePercentToBps(rawFeePercent)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareRunebondListNode(
                nodeAddress = node.nodeAddress,
                minBondBase = minBond,
                targetTotalBondBase = targetTotal,
                feeBps = feeBps,
                networkFeeBase = overview.networkFeeBase,
            )
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "List node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} on RUNEBond (min ${ThorchainBondFormatter.formatRune(minBond)}, target ${ThorchainBondFormatter.formatRune(targetTotal)}, fee ${ThorchainBondFormatter.formatBpsAsPercent(feeBps)}). Sends 0.1 RUNE to RUNEBond plus network fee.",
        )
        return null
    }

    fun prepareRunebondDelistNode(node: ThorchainNodeInfo): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val tx = try {
            ThorchainBondMemoBuilder.prepareRunebondDelistNode(node.nodeAddress, overview.networkFeeBase)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Delist node ${ThorchainBondFormatter.shortenAddress(node.nodeAddress)} from the RUNEBond directory (0.1 RUNE + network fee).",
        )
        return null
    }

    fun prepareRunebondVaultTopUp(rawOperatorAddress: String, rawAmountRune: String): String? {
        val overview = _uiState.value.overview ?: return "Bond data not loaded yet"
        if (isWatchOnly) return "Watch-only wallet cannot sign transactions"
        val amountBase = try {
            ThorchainBondMemoBuilder.parseRuneInputToBaseUnits(rawAmountRune)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val tx = try {
            ThorchainBondMemoBuilder.prepareRunebondVaultTopUp(
                operatorAddress = rawOperatorAddress,
                amountBase = amountBase,
                networkFeeBase = overview.networkFeeBase,
            )
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        val afford = ThorchainBondPolicy.checkAffordability(tx, overview.availableRuneBase)
        if (!afford.isAllowed) return afford.reasonOrNull

        stageConfirmation(
            tx = tx,
            description = "Top up RUNEBond Finder Fee Vault for ${ThorchainBondFormatter.shortenAddress(rawOperatorAddress.trim().lowercase(Locale.US))} with ${ThorchainBondFormatter.formatRune(amountBase)} plus network fee.",
        )
        return null
    }

    private fun stageConfirmation(
        tx: PreparedBondTransaction,
        description: String,
        optimisticNode: String? = null,
        optimisticIntendedBond: BigInteger? = null,
    ) {
        _uiState.update { state ->
            state.copy(
                activeSheet = null,
                confirmation = BondConfirmationState(
                    transaction = tx,
                    description = description,
                    optimisticRequestNodeAddress = optimisticNode,
                    optimisticRequestIntendedBondBase = optimisticIntendedBond,
                ),
            )
        }
    }

    fun confirmAndBroadcast() {
        val current = _uiState.value.confirmation ?: return
        if (current.isSubmitting) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(confirmation = current.copy(isSubmitting = true, errorMessage = null))
            }
            try {
                val txHash = executor.execute(current.transaction)
                if (current.optimisticRequestNodeAddress != null && current.optimisticRequestIntendedBondBase != null) {
                    repository.recordOptimisticWhitelistRequest(
                        walletAddress = _uiState.value.walletAddress,
                        nodeAddress = current.optimisticRequestNodeAddress,
                        intendedBondBase = current.optimisticRequestIntendedBondBase,
                        txHash = txHash,
                    )
                }
                onRefreshAdapter()
                _uiState.update { state ->
                    state.copy(
                        confirmation = null,
                        broadcastSuccess = BondBroadcastSuccess(
                            actionTitle = current.transaction.action.title,
                            txHash = txHash,
                            memo = current.transaction.memo,
                        ),
                    )
                }
                refresh()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _uiState.update { state ->
                    state.copy(
                        confirmation = state.confirmation?.copy(
                            isSubmitting = false,
                            errorMessage = error.message ?: "Transaction broadcast failed",
                        )
                    )
                }
            }
        }
    }

    class Factory(private val wallet: Wallet) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val adapter = App.adapterManager.getAdapterForWallet<ThorchainAdapter>(wallet)
                ?: throw IllegalStateException("ThorchainAdapter not found for wallet")
            val plugin = ChainRegistry[BlockchainType.Thorchain] as? ThorchainChainPlugin
                ?: throw IllegalStateException("ThorchainChainPlugin not registered")

            return ThorchainBondViewModel(
                walletAddressProvider = { adapter.receiveAddress },
                availableRuneBaseProvider = {
                    ThorchainAdapter.toBaseUnits(adapter.availableBalance, ThorchainBondConstants.RUNE_DECIMALS)
                },
                fallbackFeeBaseProvider = {
                    ThorchainAdapter.toBaseUnits(adapter.fee, ThorchainBondConstants.RUNE_DECIMALS)
                },
                isWatchOnly = wallet.account.isWatchAccount,
                repository = ThorchainBondRepository(plugin.rpcSourceManager),
                executor = ThorchainBondExecutor(adapter, wallet.account.isWatchAccount),
                onRefreshAdapter = { adapter.refresh() },
            ) as T
        }
    }
}
