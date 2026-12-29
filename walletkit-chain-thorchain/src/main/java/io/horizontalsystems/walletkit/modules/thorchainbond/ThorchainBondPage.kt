package io.horizontalsystems.walletkit.modules.thorchainbond

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.modules.nav3.HSPage
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.ui.compose.TranslatableString
import io.horizontalsystems.walletkit.ui.compose.components.FormsInput
import io.horizontalsystems.walletkit.ui.compose.components.HSpacer
import io.horizontalsystems.walletkit.ui.compose.components.MenuItem
import io.horizontalsystems.walletkit.ui.compose.components.VSpacer
import io.horizontalsystems.walletkit.ui.compose.components.body_leah
import io.horizontalsystems.walletkit.ui.compose.components.caption_grey
import io.horizontalsystems.walletkit.ui.compose.components.headline2_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead1_grey
import io.horizontalsystems.walletkit.ui.compose.components.subhead1_leah
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_grey
import io.horizontalsystems.walletkit.ui.compose.components.subhead2_leah
import io.horizontalsystems.walletkit.uiv3.components.AlertCard
import io.horizontalsystems.walletkit.uiv3.components.AlertFormat
import io.horizontalsystems.walletkit.uiv3.components.AlertType
import io.horizontalsystems.walletkit.uiv3.components.HSScaffold
import io.horizontalsystems.walletkit.uiv3.components.bottombars.ButtonsGroupHorizontal
import io.horizontalsystems.walletkit.uiv3.components.bottomsheet.BottomSheetContent
import io.horizontalsystems.walletkit.uiv3.components.bottomsheet.BottomSheetHeaderV3
import io.horizontalsystems.walletkit.uiv3.components.cell.CellMiddleInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellPrimary
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightNavigation
import io.horizontalsystems.walletkit.uiv3.components.cell.CellSecondary
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import io.horizontalsystems.walletkit.uiv3.components.controls.ButtonSize
import io.horizontalsystems.walletkit.uiv3.components.controls.ButtonVariant
import io.horizontalsystems.walletkit.uiv3.components.controls.HSBadge
import io.horizontalsystems.walletkit.uiv3.components.controls.HSBadgeOutline
import io.horizontalsystems.walletkit.uiv3.components.controls.HSButton
import io.horizontalsystems.walletkit.uiv3.components.section.SectionHeader
import io.horizontalsystems.walletkit.uiv3.components.tabs.TabItem
import io.horizontalsystems.walletkit.uiv3.components.tabs.TabsTop
import io.horizontalsystems.walletkit.uiv3.components.tabs.TabsTopType
import kotlinx.serialization.Serializable
import java.math.BigInteger
import java.util.Locale

@Serializable
data class ThorchainBondPage(val wallet: Wallet) : HSPage() {
    override fun contentKey(): String = "ThorchainBondPage_${wallet.account.id}_${wallet.token.tokenQuery.id}"

    @Composable
    override fun GetContent(navigation: HSNavigation) {
        val viewModel = viewModel<ThorchainBondViewModel>(
            key = contentKey(),
            factory = ThorchainBondViewModel.Factory(wallet),
        )
        ThorchainBondRootScreen(viewModel = viewModel, navigation = navigation)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThorchainBondRootScreen(
    viewModel: ThorchainBondViewModel,
    navigation: HSNavigation,
) {
    val state by viewModel.uiState.collectAsState()
    val selectedNode = state.selectedNode

    if (selectedNode != null && state.overview != null) {
        ThorchainBondNodeDetailScreen(
            node = selectedNode,
            overview = state.overview!!,
            isWatchOnly = state.isWatchOnly,
            onBack = viewModel::closeNodeDetail,
            onRefresh = { viewModel.refresh() },
            viewModel = viewModel,
        )
    } else {
        ThorchainBondOverviewScreen(
            state = state,
            onBack = navigation::removeLastOrNull,
            viewModel = viewModel,
        )
    }

    // Active form bottom sheet
    state.activeSheet?.let { sheet ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        BondActionFormSheet(
            sheet = sheet,
            overview = state.overview,
            sheetState = sheetState,
            onDismiss = viewModel::dismissSheet,
            viewModel = viewModel,
        )
    }

    // Confirmation bottom sheet (with full memo + fee preview before signing)
    state.confirmation?.let { confirmation ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        BondConfirmationBottomSheet(
            confirmation = confirmation,
            sheetState = sheetState,
            onDismiss = viewModel::dismissConfirmation,
            onConfirm = viewModel::confirmAndBroadcast,
        )
    }

    // Broadcast success bottom sheet
    state.broadcastSuccess?.let { success ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        BondBroadcastSuccessSheet(
            success = success,
            sheetState = sheetState,
            onDismiss = viewModel::dismissBroadcastSuccess,
        )
    }
}

@Composable
private fun ThorchainBondOverviewScreen(
    state: ThorchainBondUiState,
    onBack: () -> Unit,
    viewModel: ThorchainBondViewModel,
) {
    HSScaffold(
        title = "RUNE Bonds",
        onBack = onBack,
        menuItems = listOf(
            MenuItem(
                title = TranslatableString.PlainString("Watch Node"),
                icon = R.drawable.ic_plus_20,
                onClick = { viewModel.openSheet(ActiveBondSheet.WatchNode) },
            ),
            MenuItem(
                title = TranslatableString.PlainString("Refresh"),
                icon = R.drawable.ic_refresh,
                onClick = { viewModel.refresh() },
            ),
        ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TabsTop(
                type = TabsTopType.Fitted,
                tabs = ThorchainBondTab.entries.map { tab ->
                    TabItem(
                        title = tab.title,
                        selected = state.selectedTab == tab,
                        item = tab,
                    )
                },
                onClick = viewModel::selectTab,
            )

            when {
                state.isLoading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(32.dp),
                                color = ComposeAppTheme.colors.jacob,
                                strokeWidth = 2.5.dp,
                            )
                            VSpacer(12.dp)
                            subhead2_grey(text = "Loading THORChain nodes & RUNEBond directory...")
                        }
                    }
                }

                state.overview == null && state.errorMessage != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            AlertCard(
                                format = AlertFormat.Structured,
                                type = AlertType.Critical,
                                titleCustom = "Unable to Load Bonds",
                                text = state.errorMessage,
                            )
                            VSpacer(16.dp)
                            HSButton(
                                title = "Retry",
                                variant = ButtonVariant.Primary,
                                onClick = { viewModel.refresh(initial = true) },
                            )
                        }
                    }
                }

                state.overview != null -> {
                    when (state.selectedTab) {
                        ThorchainBondTab.MyBonds -> MyBondsTabContent(
                            state = state,
                            overview = state.overview,
                            viewModel = viewModel,
                        )

                        ThorchainBondTab.Runebond -> RunebondDirectoryTabContent(
                            state = state,
                            overview = state.overview,
                            viewModel = viewModel,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MyBondsTabContent(
    state: ThorchainBondUiState,
    overview: ThorchainBondOverview,
    viewModel: ThorchainBondViewModel,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
    ) {
        item {
            VSpacer(12.dp)
            BondSummaryCard(overview = overview, isRefreshing = state.isRefreshing)
        }

        if (state.isWatchOnly) {
            item {
                VSpacer(12.dp)
                AlertCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    format = AlertFormat.Inline,
                    type = AlertType.Caution,
                    text = "Watch-only wallet: bond positions and RUNEBond listings are visible, but signing is disabled.",
                )
            }
        }

        if (overview.network.bondPauseState != BondPauseState.Active) {
            item {
                VSpacer(12.dp)
                AlertCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    format = AlertFormat.Inline,
                    type = AlertType.Critical,
                    text = if (overview.network.bondPauseState == BondPauseState.Paused) {
                        "THORChain bonding is currently paused by network mimir (PAUSEBOND)."
                    } else {
                        "Could not verify PAUSEBOND mimir status. Bonding actions are temporarily locked."
                    },
                )
            }
        }

        // 1. Bond Provider Positions
        item {
            SectionHeader(title = "Bond Positions (${overview.providerPositions.size})")
        }
        if (overview.providerPositions.isEmpty()) {
            item {
                EmptyBondCard(
                    title = "No Active Bond Positions",
                    subtitle = "Browse open nodes in the RUNEBond tab to request a whitelist slot, or watch a node address to inspect and bond.",
                    primaryLabel = "Browse RUNEBond",
                    onPrimaryClick = { viewModel.selectTab(ThorchainBondTab.Runebond) },
                    secondaryLabel = "Watch Node",
                    onSecondaryClick = { viewModel.openSheet(ActiveBondSheet.WatchNode) },
                )
            }
        } else {
            items(overview.providerPositions, key = { "pos_${it.node.nodeAddress}" }) { pos ->
                BondPositionCard(
                    position = pos,
                    overview = overview,
                    isWatchOnly = state.isWatchOnly,
                    onClick = { viewModel.openNodeDetail(pos.node.nodeAddress) },
                    onBondClick = { viewModel.openSheet(ActiveBondSheet.Bond(pos.node)) },
                    onUnbondClick = { viewModel.openSheet(ActiveBondSheet.Unbond(pos.node, pos.myBondBase)) },
                )
                VSpacer(10.dp)
            }
        }

        // 2. Operated Nodes (when user is node_operator_address)
        if (overview.operatedNodes.isNotEmpty()) {
            item {
                SectionHeader(title = "Operated Nodes (${overview.operatedNodes.size})")
            }
            items(overview.operatedNodes, key = { "op_${it.node.nodeAddress}" }) { op ->
                OperatedNodeCard(
                    position = op,
                    maxProviders = overview.network.maxBondProviders,
                    onClick = { viewModel.openNodeDetail(op.node.nodeAddress) },
                )
                VSpacer(10.dp)
            }
            item {
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    HSButton(
                        modifier = Modifier.fillMaxWidth(),
                        title = "Top Up RUNEBond Finder Fee Vault",
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                        enabled = !state.isWatchOnly,
                        onClick = { viewModel.openSheet(ActiveBondSheet.RunebondVaultTopUp(overview.walletAddress)) },
                    )
                }
            }
        }

        // 3. My RUNEBond Whitelist Requests
        if (overview.myWhitelistRequests.isNotEmpty()) {
            item {
                SectionHeader(title = "My RUNEBond Requests (${overview.myWhitelistRequests.size})")
            }
            items(
                overview.myWhitelistRequests,
                key = { "req_${it.nodeAddress}_${it.txHash}" },
            ) { req ->
                val node = overview.allNodesByAddress[req.nodeAddress]
                WhitelistRequestCard(
                    request = req,
                    isWatchOnly = state.isWatchOnly,
                    onOpenNode = {
                        if (node != null) viewModel.openNodeDetail(req.nodeAddress)
                    },
                    onBondNow = if (req.status == WhitelistRequestStatus.Approved && node != null && !state.isWatchOnly) {
                        { viewModel.openSheet(ActiveBondSheet.Bond(node)) }
                    } else {
                        null
                    },
                )
                VSpacer(8.dp)
            }
        }

        // 4. Watched Nodes
        if (overview.watchedNodes.isNotEmpty()) {
            item {
                SectionHeader(title = "Watched Nodes (${overview.watchedNodes.size})")
            }
            items(overview.watchedNodes, key = { "watch_${it.node.nodeAddress}" }) { watched ->
                WatchedNodeCard(
                    position = watched,
                    onClick = { viewModel.openNodeDetail(watched.node.nodeAddress) },
                    onRemove = { viewModel.removeWatchedNode(watched.node.nodeAddress) },
                )
                VSpacer(8.dp)
            }
        }
    }
}

@Composable
private fun RunebondDirectoryTabContent(
    state: ThorchainBondUiState,
    overview: ThorchainBondOverview,
    viewModel: ThorchainBondViewModel,
) {
    val listed = state.filteredListedNodes

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
    ) {
        item {
            VSpacer(12.dp)
            FormsInput(
                modifier = Modifier.padding(horizontal = 16.dp),
                initial = state.searchQuery,
                hint = "Search node or operator thor1...",
                singleLine = true,
                pasteEnabled = true,
                onValueChange = viewModel::updateSearchQuery,
            )
            VSpacer(10.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RunebondDirectoryFilter.entries.forEach { filter ->
                    val selected = state.directoryFilter == filter
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (selected) ComposeAppTheme.colors.jacob else ComposeAppTheme.colors.lawrence)
                            .border(
                                width = 1.dp,
                                color = if (selected) ComposeAppTheme.colors.jacob else ComposeAppTheme.colors.blade,
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable { viewModel.selectDirectoryFilter(filter) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = filter.label,
                            style = ComposeAppTheme.typography.captionSB,
                            color = if (selected) ComposeAppTheme.colors.dark else ComposeAppTheme.colors.leah,
                        )
                    }
                }
            }
            VSpacer(8.dp)
        }

        if (!overview.runebondIndexed) {
            item {
                AlertCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    format = AlertFormat.Inline,
                    type = AlertType.Caution,
                    text = "RUNEBond on-chain indexer temporarily unavailable (${overview.runebondError ?: "network error"}). You can still watch any node address directly.",
                )
            }
        }

        item {
            SectionHeader(title = "Listed Nodes (${listed.size})")
        }

        if (listed.isEmpty()) {
            item {
                EmptyBondCard(
                    title = "No Matching RUNEBond Listings",
                    subtitle = "No listed nodes matched your filter, or add any THORChain node address manually to inspect and request a whitelist slot.",
                    primaryLabel = "Watch Node by Address",
                    onPrimaryClick = { viewModel.openSheet(ActiveBondSheet.WatchNode) },
                )
            }
        } else {
            items(listed, key = { "rb_${it.listing.nodeAddress}" }) { item ->
                RunebondDirectoryCard(
                    item = item,
                    onClick = { viewModel.openNodeDetail(item.listing.nodeAddress) },
                )
                VSpacer(10.dp)
            }
        }

        item {
            VSpacer(8.dp)
            caption_grey(
                modifier = Modifier.padding(horizontal = 20.dp),
                text = "RUNEBond requests send 0.1 RUNE on-chain to ${ThorchainBondFormatter.shortenAddress(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS)} plus the THORChain network fee (${ThorchainBondFormatter.formatRune(overview.networkFeeBase)}). Thwallet adds zero affiliate fee.",
            )
        }
    }
}

@Composable
private fun ThorchainBondNodeDetailScreen(
    node: ThorchainNodeInfo,
    overview: ThorchainBondOverview,
    isWatchOnly: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    viewModel: ThorchainBondViewModel,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val myBond = node.providerEntry(overview.walletAddress)?.bondBase ?: BigInteger.ZERO
    val isOperator = node.isOperator(overview.walletAddress)
    val isWhitelisted = node.isWhitelisted(overview.walletAddress)
    val listing = overview.listingsByNodeAddress[node.nodeAddress]
    val incomingRequests = overview.incomingOperatorRequests.filter { it.nodeAddress == node.nodeAddress }
    val myRequest = overview.myWhitelistRequests.firstOrNull { it.nodeAddress == node.nodeAddress }
    val bondCheck = ThorchainBondPolicy.canBond(node, overview.network.bondPauseState, overview.walletAddress)
    val unbondCheck = ThorchainBondPolicy.canUnbond(node, overview.walletAddress)
    val addProviderCheck = ThorchainBondPolicy.canAddProvider(node, overview.network.bondPauseState, overview.network.maxBondProviders)
    val changeFeeCheck = ThorchainBondPolicy.canChangeOperatorFee(node, overview.network.bondPauseState)
    val leaveCheck = ThorchainBondPolicy.canLeave(node)
    val netApy = ThorchainBondPolicy.estimateNetApyPercent(
        node = node,
        currentBlockHeight = overview.network.currentBlockHeight,
        nextChurnHeight = overview.network.nextChurnHeight,
        churnIntervalBlocks = overview.network.churnIntervalBlocks,
    )

    HSScaffold(
        title = "Node Details",
        onBack = onBack,
        menuItems = listOf(
            MenuItem(
                title = TranslatableString.PlainString("Refresh"),
                icon = R.drawable.ic_refresh,
                onClick = onRefresh,
            ),
        ),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            // Node header + status badges
            item {
                VSpacer(12.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(ComposeAppTheme.colors.lawrence)
                        .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NodeStatusBadge(status = node.status)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (isOperator) {
                                HSBadgeOutline(text = "Operator", color = ComposeAppTheme.colors.jacob)
                            }
                            if (listing != null) {
                                HSBadgeOutline(text = "RUNEBond", color = ComposeAppTheme.colors.remus)
                            }
                            if (node.maintenance) {
                                HSBadgeOutline(text = "Maint", color = ComposeAppTheme.colors.jacob)
                            }
                            if (node.requestedToLeave || node.forcedToLeave) {
                                HSBadgeOutline(text = "Leaving", color = ComposeAppTheme.colors.lucian)
                            }
                        }
                    }
                    VSpacer(10.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                clipboard.setText(AnnotatedString(node.nodeAddress))
                                Toast.makeText(context, "Node address copied", Toast.LENGTH_SHORT).show()
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            modifier = Modifier.weight(1f),
                            text = node.nodeAddress,
                            style = ComposeAppTheme.typography.caption,
                            fontFamily = FontFamily.Monospace,
                            color = ComposeAppTheme.colors.leah,
                        )
                        HSpacer(8.dp)
                        Icon(
                            modifier = Modifier.size(18.dp),
                            painter = painterResource(R.drawable.ic_copy_20),
                            contentDescription = "Copy address",
                            tint = ComposeAppTheme.colors.grey,
                        )
                    }
                    VSpacer(12.dp)
                    MetricRow("Total Node Bond", ThorchainBondFormatter.formatRune(node.totalBondBase))
                    MetricRow("Your Bond", ThorchainBondFormatter.formatRune(myBond))
                    MetricRow("Operator Fee", ThorchainBondFormatter.formatBpsAsPercent(node.operatorFeeBps))
                    MetricRow("Est. Net APY", ThorchainBondFormatter.formatApy(netApy))
                    MetricRow("Providers", "${node.providers.size} / ${overview.network.maxBondProviders}")
                    MetricRow("Current Award", ThorchainBondFormatter.formatRune(node.currentAwardBase))
                    MetricRow("Slash Points", node.slashPoints.toString())
                    MetricRow("Operator", ThorchainBondFormatter.shortenAddress(node.operatorAddress))
                    if (node.isSigningVault) {
                        MetricRow("Vault Signing", "Active (${node.signMembership.size} vaults)")
                    }
                }
            }

            // RUNEBond listing info if listed
            if (listing != null) {
                val roomLeft = (listing.targetTotalBondBase - node.totalBondBase).coerceAtLeast(BigInteger.ZERO)
                item {
                    SectionHeader(title = "RUNEBond Listing")
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(ComposeAppTheme.colors.lawrence)
                            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
                            .padding(16.dp),
                    ) {
                        MetricRow("Minimum Bond", ThorchainBondFormatter.formatRune(listing.minBondBase))
                        MetricRow("Target Total Bond", ThorchainBondFormatter.formatRune(listing.targetTotalBondBase))
                        MetricRow("Available Room", ThorchainBondFormatter.formatRune(roomLeft))
                        MetricRow("Listed Fee", ThorchainBondFormatter.formatBpsAsPercent(listing.feeBps))
                    }
                }
            }

            // Provider Actions
            item {
                SectionHeader(title = "Provider Actions")
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (isWhitelisted || isOperator) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = if (myBond > BigInteger.ZERO) "Bond More" else "Bond RUNE",
                                variant = ButtonVariant.Primary,
                                enabled = !isWatchOnly && bondCheck.isAllowed,
                                onClick = { viewModel.openSheet(ActiveBondSheet.Bond(node)) },
                            )
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = "Unbond",
                                variant = ButtonVariant.Secondary,
                                enabled = !isWatchOnly && unbondCheck.isAllowed,
                                onClick = { viewModel.openSheet(ActiveBondSheet.Unbond(node, myBond)) },
                            )
                        }
                        if (!bondCheck.isAllowed) {
                            caption_grey(text = "Bond locked: ${bondCheck.reasonOrNull}")
                        }
                        if (myBond > BigInteger.ZERO && !unbondCheck.isAllowed) {
                            caption_grey(text = "Unbond locked: ${unbondCheck.reasonOrNull}")
                        }
                    } else {
                        if (myRequest != null) {
                            AlertCard(
                                modifier = Modifier.fillMaxWidth(),
                                format = AlertFormat.Inline,
                                type = AlertType.Caution,
                                text = "RUNEBond whitelist request (${myRequest.status.label}) for ${ThorchainBondFormatter.formatRune(myRequest.intendedBondBase)} sent.",
                            )
                        }
                        HSButton(
                            modifier = Modifier.fillMaxWidth(),
                            title = "Request Whitelist via RUNEBond",
                            variant = ButtonVariant.Primary,
                            enabled = !isWatchOnly,
                            onClick = { viewModel.openSheet(ActiveBondSheet.RequestWhitelist(node, listing)) },
                        )
                        caption_grey(
                            text = "Sends 0.1 RUNE to RUNEBond (${ThorchainBondFormatter.shortenAddress(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS)}) with zero wallet affiliate fee so the operator can whitelist your address.",
                        )
                    }
                }
            }

            // Node Operator Controls
            if (isOperator) {
                item {
                    SectionHeader(title = "Node Operator Controls")
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = "Add Provider",
                                variant = ButtonVariant.Secondary,
                                size = ButtonSize.Small,
                                enabled = !isWatchOnly && addProviderCheck.isAllowed,
                                onClick = { viewModel.openSheet(ActiveBondSheet.AddProvider(node)) },
                            )
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = "Change Fee",
                                variant = ButtonVariant.Secondary,
                                size = ButtonSize.Small,
                                enabled = !isWatchOnly && changeFeeCheck.isAllowed,
                                onClick = { viewModel.openSheet(ActiveBondSheet.ChangeOperatorFee(node)) },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = if (node.maintenance) "Exit Maint" else "Maintenance",
                                variant = ButtonVariant.Secondary,
                                size = ButtonSize.Small,
                                enabled = !isWatchOnly,
                                onClick = {
                                    viewModel.prepareToggleMaintenance(node)?.let { err ->
                                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                    }
                                },
                            )
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = "Leave Node",
                                variant = ButtonVariant.Destructive,
                                size = ButtonSize.Small,
                                enabled = !isWatchOnly && leaveCheck.isAllowed,
                                onClick = {
                                    viewModel.prepareLeave(node)?.let { err ->
                                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                    }
                                },
                            )
                        }

                        VSpacer(4.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HSButton(
                                modifier = Modifier.weight(1f),
                                title = if (listing != null) "Update RUNEBond" else "List on RUNEBond",
                                variant = ButtonVariant.Secondary,
                                size = ButtonSize.Small,
                                enabled = !isWatchOnly,
                                onClick = { viewModel.openSheet(ActiveBondSheet.RunebondList(node, listing)) },
                            )
                            if (listing != null) {
                                HSButton(
                                    modifier = Modifier.weight(1f),
                                    title = "Delist",
                                    variant = ButtonVariant.Destructive,
                                    size = ButtonSize.Small,
                                    enabled = !isWatchOnly,
                                    onClick = {
                                        viewModel.prepareRunebondDelistNode(node)?.let { err ->
                                            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                        }
                                    },
                                )
                            }
                        }
                        HSButton(
                            modifier = Modifier.fillMaxWidth(),
                            title = "Top Up Finder Fee Vault (TB:FFV)",
                            variant = ButtonVariant.Secondary,
                            size = ButtonSize.Small,
                            enabled = !isWatchOnly,
                            onClick = { viewModel.openSheet(ActiveBondSheet.RunebondVaultTopUp(node.operatorAddress)) },
                        )
                    }
                }

                // Incoming pending RUNEBond whitelist requests for this operator's node
                if (incomingRequests.isNotEmpty()) {
                    item {
                        SectionHeader(title = "Pending RUNEBond Requests (${incomingRequests.size})")
                    }
                    items(incomingRequests, key = { "inreq_${it.providerAddress}_${it.txHash}" }) { req ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(ComposeAppTheme.colors.lawrence)
                                .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(14.dp))
                                .padding(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    subhead1_leah(text = ThorchainBondFormatter.shortenAddress(req.providerAddress))
                                    caption_grey(text = "Intended: ${ThorchainBondFormatter.formatRune(req.intendedBondBase)}")
                                }
                                HSButton(
                                    title = "Approve",
                                    variant = ButtonVariant.Primary,
                                    size = ButtonSize.Small,
                                    enabled = !isWatchOnly && addProviderCheck.isAllowed,
                                    onClick = {
                                        viewModel.prepareAddProvider(
                                            node = node,
                                            rawProviderAddress = req.providerAddress,
                                            rawFeePercent = "",
                                            action = BondActionType.ApproveWhitelistRequest,
                                        )?.let { err ->
                                            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // All Bond Providers on this node
            item {
                SectionHeader(title = "Bond Providers (${node.providers.size})")
            }
            items(node.providers, key = { "prov_${it.address}" }) { provider ->
                val isOp = provider.address.equals(node.operatorAddress, ignoreCase = true)
                val isMe = provider.address.equals(overview.walletAddress, ignoreCase = true)
                val share = if (node.totalBondBase > BigInteger.ZERO) {
                    (provider.bondBase.toDouble() / node.totalBondBase.toDouble()) * 100.0
                } else {
                    0.0
                }
                val removeCheck = ThorchainBondPolicy.canRemoveProvider(node, provider)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(ComposeAppTheme.colors.lawrence)
                        .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            subhead1_leah(text = ThorchainBondFormatter.shortenAddress(provider.address))
                            if (isOp) HSBadgeOutline(text = "Op", color = ComposeAppTheme.colors.jacob)
                            if (isMe) HSBadgeOutline(text = "You", color = ComposeAppTheme.colors.remus)
                        }
                        caption_grey(
                            text = "${ThorchainBondFormatter.formatRune(provider.bondBase)} (${String.format(Locale.US, "%.1f%%", share)})",
                        )
                    }
                    if (isOperator && !isOp) {
                        HSButton(
                            title = "Remove",
                            variant = ButtonVariant.Destructive,
                            size = ButtonSize.Small,
                            enabled = !isWatchOnly && removeCheck.isAllowed,
                            onClick = {
                                viewModel.prepareRemoveProvider(node, provider)?.let { err ->
                                    Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

// --- Reusable Cards & Rows ---

@Composable
private fun BondSummaryCard(overview: ThorchainBondOverview, isRefreshing: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            subhead2_grey(text = "Total Bonded")
            if (isRefreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = ComposeAppTheme.colors.jacob,
                    strokeWidth = 2.dp,
                )
            }
        }
        VSpacer(4.dp)
        headline2_leah(text = ThorchainBondFormatter.formatRune(overview.totalBondedBase))
        VSpacer(12.dp)
        MetricRow("Available RUNE", ThorchainBondFormatter.formatRune(overview.availableRuneBase))
        MetricRow(
            "Next Churn",
            if (overview.network.nextChurnHeight > 0L) {
                "${ThorchainBondFormatter.formatDurationSeconds(overview.network.secondsUntilChurn)} (${overview.network.blocksUntilChurn} blocks)"
            } else {
                "—"
            },
        )
        MetricRow("Network Fee", ThorchainBondFormatter.formatRune(overview.networkFeeBase))
    }
}

@Composable
private fun BondPositionCard(
    position: BondProviderPosition,
    overview: ThorchainBondOverview,
    isWatchOnly: Boolean,
    onClick: () -> Unit,
    onBondClick: () -> Unit,
    onUnbondClick: () -> Unit,
) {
    val bondAllowed = !isWatchOnly && ThorchainBondPolicy.canBond(position.node, overview.network.bondPauseState, overview.walletAddress).isAllowed
    val unbondAllowed = !isWatchOnly && ThorchainBondPolicy.canUnbond(position.node, overview.walletAddress).isAllowed

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            body_leah(text = ThorchainBondFormatter.shortenAddress(position.node.nodeAddress))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (position.isOperator) {
                    HSBadgeOutline(text = "Op", color = ComposeAppTheme.colors.jacob)
                }
                NodeStatusBadge(status = position.node.status)
            }
        }
        VSpacer(8.dp)
        MetricRow("My Bond", ThorchainBondFormatter.formatRune(position.myBondBase))
        MetricRow("Node Total Bond", ThorchainBondFormatter.formatRune(position.node.totalBondBase))
        MetricRow(
            "Fee / Est. Net APY",
            "${ThorchainBondFormatter.formatBpsAsPercent(position.node.operatorFeeBps)} · ${ThorchainBondFormatter.formatApy(position.netApyPercent)}",
        )
        if (position.estimatedNextAwardBase > BigInteger.ZERO) {
            MetricRow("Accrued Award (Est.)", ThorchainBondFormatter.formatRune(position.estimatedNextAwardBase))
        }
        VSpacer(10.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HSButton(
                modifier = Modifier.weight(1f),
                title = if (position.myBondBase > BigInteger.ZERO) "Bond More" else "Bond",
                variant = ButtonVariant.Primary,
                size = ButtonSize.Small,
                enabled = bondAllowed,
                onClick = onBondClick,
            )
            HSButton(
                modifier = Modifier.weight(1f),
                title = "Unbond",
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
                enabled = unbondAllowed,
                onClick = onUnbondClick,
            )
        }
    }
}

@Composable
private fun OperatedNodeCard(
    position: BondProviderPosition,
    maxProviders: Int,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            body_leah(text = ThorchainBondFormatter.shortenAddress(position.node.nodeAddress))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (position.pendingIncomingRequestsCount > 0) {
                    HSBadge(
                        text = "${position.pendingIncomingRequestsCount} req",
                        background = ComposeAppTheme.colors.jacob,
                        textColor = ComposeAppTheme.colors.dark,
                    )
                }
                if (position.listing != null) {
                    HSBadgeOutline(text = "Listed", color = ComposeAppTheme.colors.remus)
                }
                NodeStatusBadge(status = position.node.status)
            }
        }
        VSpacer(8.dp)
        MetricRow("Total Bond", ThorchainBondFormatter.formatRune(position.node.totalBondBase))
        MetricRow("Providers", "${position.node.providers.size} / $maxProviders")
        MetricRow("Operator Fee", ThorchainBondFormatter.formatBpsAsPercent(position.node.operatorFeeBps))
    }
}

@Composable
private fun WhitelistRequestCard(
    request: RunebondWhitelistRequest,
    isWatchOnly: Boolean,
    onOpenNode: () -> Unit,
    onBondNow: (() -> Unit)?,
) {
    val badgeColor = when (request.status) {
        WhitelistRequestStatus.Pending -> ComposeAppTheme.colors.jacob
        WhitelistRequestStatus.Approved -> ComposeAppTheme.colors.remus
        WhitelistRequestStatus.Bonded -> ComposeAppTheme.colors.leah
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(14.dp))
            .clickable(onClick = onOpenNode)
            .padding(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            subhead1_leah(text = ThorchainBondFormatter.shortenAddress(request.nodeAddress))
            HSBadgeOutline(text = request.status.label, color = badgeColor)
        }
        VSpacer(4.dp)
        caption_grey(text = "Intended Bond: ${ThorchainBondFormatter.formatRune(request.intendedBondBase)}")
        if (onBondNow != null && !isWatchOnly) {
            VSpacer(8.dp)
            HSButton(
                modifier = Modifier.fillMaxWidth(),
                title = "Whitelisted — Bond Now",
                variant = ButtonVariant.Primary,
                size = ButtonSize.Small,
                onClick = onBondNow,
            )
        }
    }
}

@Composable
private fun WatchedNodeCard(
    position: BondProviderPosition,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                subhead1_leah(text = ThorchainBondFormatter.shortenAddress(position.node.nodeAddress))
                NodeStatusBadge(status = position.node.status)
            }
            VSpacer(2.dp)
            caption_grey(
                text = "Bond: ${ThorchainBondFormatter.formatRune(position.node.totalBondBase)} · Fee ${ThorchainBondFormatter.formatBpsAsPercent(position.node.operatorFeeBps)}",
            )
        }
        Icon(
            modifier = Modifier
                .size(20.dp)
                .clickable(onClick = onRemove),
            painter = painterResource(R.drawable.ic_delete_20),
            contentDescription = "Remove watched node",
            tint = ComposeAppTheme.colors.grey,
        )
    }
}

@Composable
private fun RunebondDirectoryCard(
    item: RunebondListedNodeView,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            body_leah(text = ThorchainBondFormatter.shortenAddress(item.listing.nodeAddress))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (item.isUserWhitelisted) {
                    HSBadgeOutline(text = "Whitelisted", color = ComposeAppTheme.colors.remus)
                } else if (item.userPendingRequest != null) {
                    HSBadgeOutline(text = item.userPendingRequest.status.label, color = ComposeAppTheme.colors.jacob)
                }
                NodeStatusBadge(status = item.node.status)
            }
        }
        VSpacer(8.dp)
        MetricRow("Min Bond", ThorchainBondFormatter.formatRune(item.listing.minBondBase))
        MetricRow("Room Left", ThorchainBondFormatter.formatRune(item.roomLeftBase))
        MetricRow(
            "Fee / Est. Net APY",
            "${ThorchainBondFormatter.formatBpsAsPercent(item.node.operatorFeeBps)} · ${ThorchainBondFormatter.formatApy(item.netApyPercent)}",
        )
        MetricRow("Free Slots", "${item.slotsLeft} of ${item.maxBondProviders}")
    }
}

@Composable
private fun EmptyBondCard(
    title: String,
    subtitle: String,
    primaryLabel: String,
    onPrimaryClick: () -> Unit,
    secondaryLabel: String? = null,
    onSecondaryClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(ComposeAppTheme.colors.lawrence)
            .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(16.dp))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        body_leah(text = title, textAlign = TextAlign.Center)
        VSpacer(6.dp)
        subhead2_grey(text = subtitle, textAlign = TextAlign.Center)
        VSpacer(14.dp)
        HSButton(
            modifier = Modifier.fillMaxWidth(),
            title = primaryLabel,
            variant = ButtonVariant.Primary,
            size = ButtonSize.Small,
            onClick = onPrimaryClick,
        )
        if (secondaryLabel != null && onSecondaryClick != null) {
            VSpacer(8.dp)
            HSButton(
                modifier = Modifier.fillMaxWidth(),
                title = secondaryLabel,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
                onClick = onSecondaryClick,
            )
        }
    }
}

@Composable
private fun NodeStatusBadge(status: ThorchainNodeStatus) {
    val color = when (status) {
        ThorchainNodeStatus.Active -> ComposeAppTheme.colors.remus
        ThorchainNodeStatus.Ready -> ComposeAppTheme.colors.jacob
        ThorchainNodeStatus.Standby, ThorchainNodeStatus.Whitelisted -> ComposeAppTheme.colors.grey
        ThorchainNodeStatus.Disabled, ThorchainNodeStatus.Unknown -> ComposeAppTheme.colors.lucian
    }
    HSBadgeOutline(text = status.raw, color = color)
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        subhead2_grey(text = label)
        subhead2_leah(
            text = value,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// --- Action Input Sheets ---

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BondActionFormSheet(
    sheet: ActiveBondSheet,
    overview: ThorchainBondOverview?,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    viewModel: ThorchainBondViewModel,
) {
    var field1 by remember(sheet) {
        mutableStateOf(
            when (sheet) {
                is ActiveBondSheet.ChangeOperatorFee ->
                    String.format(Locale.US, "%.2f", sheet.node.operatorFeeBps / 100.0).trimEnd('0').trimEnd('.')
                is ActiveBondSheet.RunebondList ->
                    sheet.existingListing?.let { ThorchainBondFormatter.formatRune(it.minBondBase, maxDecimals = 8, includeSymbol = false).replace(",", "") }.orEmpty()
                is ActiveBondSheet.RequestWhitelist ->
                    sheet.listing?.let { ThorchainBondFormatter.formatRune(it.minBondBase, maxDecimals = 8, includeSymbol = false).replace(",", "") }.orEmpty()
                is ActiveBondSheet.RunebondVaultTopUp -> sheet.defaultOperatorAddress
                else -> ""
            }
        )
    }
    var field2 by remember(sheet) {
        mutableStateOf(
            when (sheet) {
                is ActiveBondSheet.RunebondList ->
                    sheet.existingListing?.let { ThorchainBondFormatter.formatRune(it.targetTotalBondBase, maxDecimals = 8, includeSymbol = false).replace(",", "") }.orEmpty()
                is ActiveBondSheet.RunebondVaultTopUp -> "1"
                else -> ""
            }
        )
    }
    var field3 by remember(sheet) {
        mutableStateOf(
            when (sheet) {
                is ActiveBondSheet.RunebondList -> {
                    val bps = sheet.existingListing?.feeBps ?: sheet.node.operatorFeeBps
                    String.format(Locale.US, "%.2f", bps / 100.0).trimEnd('0').trimEnd('.')
                }
                else -> ""
            }
        )
    }
    var validationError by remember(sheet) { mutableStateOf<String?>(null) }

    val title = when (sheet) {
        ActiveBondSheet.WatchNode -> "Watch THORChain Node"
        is ActiveBondSheet.Bond -> "Bond RUNE"
        is ActiveBondSheet.Unbond -> "Unbond RUNE"
        is ActiveBondSheet.RequestWhitelist -> "Request Whitelist Slot"
        is ActiveBondSheet.AddProvider -> "Add Bond Provider"
        is ActiveBondSheet.ChangeOperatorFee -> "Change Operator Fee"
        is ActiveBondSheet.RunebondList -> if (sheet.existingListing != null) "Update RUNEBond Listing" else "List Node on RUNEBond"
        is ActiveBondSheet.RunebondVaultTopUp -> "Top Up Finder Fee Vault"
    }

    BottomSheetContent(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        buttons = {
            ButtonsGroupHorizontal {
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = "Cancel",
                    variant = ButtonVariant.Secondary,
                    onClick = onDismiss,
                )
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = if (sheet is ActiveBondSheet.WatchNode) "Watch" else "Review",
                    variant = ButtonVariant.Primary,
                    onClick = {
                        validationError = when (sheet) {
                            ActiveBondSheet.WatchNode -> viewModel.watchNode(field1)
                            is ActiveBondSheet.Bond -> viewModel.prepareBond(sheet.node, field1)
                            is ActiveBondSheet.Unbond -> viewModel.prepareUnbond(sheet.node, field1)
                            is ActiveBondSheet.RequestWhitelist -> viewModel.prepareRequestWhitelist(sheet.node, sheet.listing, field1)
                            is ActiveBondSheet.AddProvider -> viewModel.prepareAddProvider(sheet.node, field1, field2)
                            is ActiveBondSheet.ChangeOperatorFee -> viewModel.prepareChangeOperatorFee(sheet.node, field1)
                            is ActiveBondSheet.RunebondList -> viewModel.prepareRunebondListNode(sheet.node, field1, field2, field3)
                            is ActiveBondSheet.RunebondVaultTopUp -> viewModel.prepareRunebondVaultTopUp(field1, field2)
                        }
                    },
                )
            }
        },
    ) {
        BottomSheetHeaderV3(title = title)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (sheet) {
                ActiveBondSheet.WatchNode -> {
                    caption_grey(text = "Enter a THORChain validator node address (thor1...) to monitor or interact with.")
                    FormsInput(
                        initial = field1,
                        hint = "Node address (thor1...)",
                        singleLine = true,
                        onValueChange = { field1 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.Bond -> {
                    val maxBondable = overview?.let {
                        ThorchainBondPolicy.maxBondableBase(it.availableRuneBase, it.networkFeeBase)
                    } ?: BigInteger.ZERO
                    caption_grey(
                        text = "Node: ${ThorchainBondFormatter.shortenAddress(sheet.node.nodeAddress)} · Max (keeps 1 RUNE + fee): ${ThorchainBondFormatter.formatRune(maxBondable)}",
                    )
                    FormsInput(
                        initial = field1,
                        hint = "Amount in RUNE",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field1 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.Unbond -> {
                    caption_grey(
                        text = "Bonded on ${ThorchainBondFormatter.shortenAddress(sheet.node.nodeAddress)}: ${ThorchainBondFormatter.formatRune(sheet.myBondBase)}",
                    )
                    FormsInput(
                        initial = field1,
                        hint = "Amount to unbond in RUNE",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field1 = it; validationError = null },
                    )
                    HSButton(
                        title = "Unbond Full Balance",
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                        onClick = {
                            field1 = ThorchainBondFormatter.baseToRune(sheet.myBondBase).stripTrailingZeros().toPlainString()
                            validationError = null
                        },
                    )
                }

                is ActiveBondSheet.RequestWhitelist -> {
                    val minText = sheet.listing?.let { "Minimum bond: ${ThorchainBondFormatter.formatRune(it.minBondBase)}. " }.orEmpty()
                    caption_grey(
                        text = "${minText}Sends 0.1 RUNE to RUNEBond (${ThorchainBondFormatter.shortenAddress(ThorchainBondConstants.RUNEBOND_LISTING_ADDRESS)}) with zero affiliate fee.",
                    )
                    FormsInput(
                        initial = field1,
                        hint = "Intended bond amount in RUNE",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field1 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.AddProvider -> {
                    caption_grey(text = "Whitelists a provider on ${ThorchainBondFormatter.shortenAddress(sheet.node.nodeAddress)}. Attaches 0.01 RUNE to operator bond.")
                    FormsInput(
                        initial = field1,
                        hint = "Provider address (thor1...)",
                        singleLine = true,
                        onValueChange = { field1 = it; validationError = null },
                    )
                    FormsInput(
                        initial = field2,
                        hint = "Optional operator fee % (0-100, blank to keep current)",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field2 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.ChangeOperatorFee -> {
                    caption_grey(text = "Current operator fee: ${ThorchainBondFormatter.formatBpsAsPercent(sheet.node.operatorFeeBps)}. Attaches 0.01 RUNE.")
                    FormsInput(
                        initial = field1,
                        hint = "New operator fee % (0 - 100)",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field1 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.RunebondList -> {
                    caption_grey(text = "Publishes a TB:V2:LIST memo on-chain (0.1 RUNE sent to RUNEBond).")
                    FormsInput(
                        initial = field1,
                        hint = "Minimum bond in RUNE",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field1 = it; validationError = null },
                    )
                    FormsInput(
                        initial = field2,
                        hint = "Target total node bond in RUNE",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field2 = it; validationError = null },
                    )
                    FormsInput(
                        initial = field3,
                        hint = "Listed operator fee % (0 - 100)",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field3 = it; validationError = null },
                    )
                }

                is ActiveBondSheet.RunebondVaultTopUp -> {
                    caption_grey(text = "Funds the operator's RUNEBond Finder Fee Vault (minimum 0.1 RUNE).")
                    FormsInput(
                        initial = field1,
                        hint = "Operator address (thor1...)",
                        singleLine = true,
                        onValueChange = { field1 = it; validationError = null },
                    )
                    FormsInput(
                        initial = field2,
                        hint = "Top-up amount in RUNE (min 0.1)",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        onValueChange = { field2 = it; validationError = null },
                    )
                }
            }

            validationError?.let { err ->
                AlertCard(
                    modifier = Modifier.fillMaxWidth(),
                    format = AlertFormat.Inline,
                    type = AlertType.Critical,
                    text = err,
                )
            }
            VSpacer(8.dp)
        }
    }
}

// --- Transaction Confirmation Sheet (Full Memo & Fee Preview) ---

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BondConfirmationBottomSheet(
    confirmation: BondConfirmationState,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tx = confirmation.transaction
    val txTypeLabel = when (tx) {
        is PreparedBondTransaction.Deposit -> "THORChain MsgDeposit"
        is PreparedBondTransaction.RunebondSend -> "RUNEBond MsgSend"
    }

    BottomSheetContent(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        buttons = {
            ButtonsGroupHorizontal {
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = "Cancel",
                    variant = ButtonVariant.Secondary,
                    enabled = !confirmation.isSubmitting,
                    onClick = onDismiss,
                )
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = if (confirmation.isSubmitting) "Broadcasting..." else "Confirm & Sign",
                    variant = if (tx.action.isDestructive) ButtonVariant.Destructive else ButtonVariant.Primary,
                    loadingIndicator = confirmation.isSubmitting,
                    enabled = !confirmation.isSubmitting,
                    onClick = onConfirm,
                )
            }
        },
    ) {
        BottomSheetHeaderV3(title = "Confirm ${tx.action.title}")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            subhead2_grey(text = confirmation.description)

            tx.warningMessage?.let { warn ->
                AlertCard(
                    modifier = Modifier.fillMaxWidth(),
                    format = AlertFormat.Inline,
                    type = AlertType.Critical,
                    text = warn,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(14.dp))
                    .padding(12.dp),
            ) {
                MetricRow("Type", txTypeLabel)
                if (tx is PreparedBondTransaction.RunebondSend) {
                    MetricRow("Recipient", ThorchainBondFormatter.shortenAddress(tx.recipient))
                }
                tx.targetNodeAddress?.let { nodeAddr ->
                    MetricRow("Node", ThorchainBondFormatter.shortenAddress(nodeAddr))
                }
                MetricRow("Attached Amount", ThorchainBondFormatter.formatRune(tx.amountBase))
                MetricRow("Network Fee", ThorchainBondFormatter.formatRune(tx.networkFeeBase))
                MetricRow("Total Debit", ThorchainBondFormatter.formatRune(tx.totalDebitBase))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ComposeAppTheme.colors.lawrence)
                    .border(1.dp, ComposeAppTheme.colors.blade, RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                caption_grey(text = "On-Chain Memo")
                VSpacer(4.dp)
                Text(
                    text = tx.memo,
                    style = ComposeAppTheme.typography.caption,
                    fontFamily = FontFamily.Monospace,
                    color = ComposeAppTheme.colors.leah,
                )
            }

            confirmation.errorMessage?.let { err ->
                AlertCard(
                    modifier = Modifier.fillMaxWidth(),
                    format = AlertFormat.Inline,
                    type = AlertType.Critical,
                    text = err,
                )
            }
            VSpacer(8.dp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BondBroadcastSuccessSheet(
    success: BondBroadcastSuccess,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    BottomSheetContent(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        buttons = {
            ButtonsGroupHorizontal {
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = "Copy TX Hash",
                    variant = ButtonVariant.Secondary,
                    onClick = {
                        clipboard.setText(AnnotatedString(success.txHash))
                        Toast.makeText(context, "Transaction hash copied", Toast.LENGTH_SHORT).show()
                    },
                )
                HSButton(
                    modifier = Modifier.weight(1f),
                    title = "Done",
                    variant = ButtonVariant.Primary,
                    onClick = onDismiss,
                )
            }
        },
    ) {
        BottomSheetHeaderV3(
            image72 = painterResource(R.drawable.ic_check_filled_20_no_padding),
            imageTint = ComposeAppTheme.colors.remus,
            title = "${success.actionTitle} Broadcasted",
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            caption_grey(text = "Transaction Hash")
            Text(
                text = success.txHash,
                style = ComposeAppTheme.typography.caption,
                fontFamily = FontFamily.Monospace,
                color = ComposeAppTheme.colors.leah,
            )
            caption_grey(text = "Memo")
            Text(
                text = success.memo,
                style = ComposeAppTheme.typography.caption,
                fontFamily = FontFamily.Monospace,
                color = ComposeAppTheme.colors.grey,
            )
            VSpacer(8.dp)
        }
    }
}
