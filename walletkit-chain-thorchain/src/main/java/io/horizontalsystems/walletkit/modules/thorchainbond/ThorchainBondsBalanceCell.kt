package io.horizontalsystems.walletkit.modules.thorchainbond

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.chain.thorchain.ThorchainChainPlugin
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.adapters.ThorchainAdapter
import io.horizontalsystems.walletkit.core.chain.ChainRegistry
import io.horizontalsystems.walletkit.entities.Wallet
import io.horizontalsystems.walletkit.modules.nav3.HSNavigation
import io.horizontalsystems.walletkit.ui.compose.ComposeAppTheme
import io.horizontalsystems.walletkit.uiv3.components.BoxBordered
import io.horizontalsystems.walletkit.uiv3.components.cell.CellMiddleInfo
import io.horizontalsystems.walletkit.uiv3.components.cell.CellPrimary
import io.horizontalsystems.walletkit.uiv3.components.cell.CellRightNavigation
import io.horizontalsystems.walletkit.uiv3.components.cell.hs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigInteger

@Composable
internal fun ThorchainBondsBalanceCell(
    wallet: Wallet,
    navigation: HSNavigation,
) {
    if (wallet.token.blockchainType != BlockchainType.Thorchain || wallet.token.type != TokenType.Native) {
        return
    }

    var subtitle by remember(wallet.account.id) { mutableStateOf("Manage") }

    LaunchedEffect(wallet.account.id) {
        val adapter = App.adapterManager.getAdapterForWallet<ThorchainAdapter>(wallet) ?: return@LaunchedEffect
        val plugin = ChainRegistry[BlockchainType.Thorchain] as? ThorchainChainPlugin ?: return@LaunchedEffect
        val summary = withContext(Dispatchers.IO) {
            runCatching {
                val repo = ThorchainBondRepository(plugin.rpcSourceManager)
                val overview = repo.loadOverview(
                    walletAddress = adapter.receiveAddress,
                    availableRuneBase = ThorchainAdapter.toBaseUnits(
                        adapter.availableBalance,
                        ThorchainBondConstants.RUNE_DECIMALS,
                    ),
                )
                when {
                    overview.totalBondedBase > BigInteger.ZERO ->
                        ThorchainBondFormatter.formatRune(overview.totalBondedBase, maxDecimals = 2)
                    overview.providerPositions.isNotEmpty() ->
                        "${overview.providerPositions.size} whitelisted"
                    overview.operatedNodes.isNotEmpty() ->
                        "${overview.operatedNodes.size} operated"
                    else -> "Manage"
                }
            }.getOrNull()
        }
        if (summary != null) {
            subtitle = summary
        }
    }

    BoxBordered(bottom = true) {
        CellPrimary(
            middle = {
                CellMiddleInfo(eyebrow = "RUNE Bonds & RUNEBond".hs)
            },
            right = {
                CellRightNavigation(
                    subtitle = subtitle.hs(color = ComposeAppTheme.colors.leah),
                )
            },
            backgroundColor = ComposeAppTheme.colors.lawrence,
            onClick = {
                navigation.slideFromRight(ThorchainBondPage(wallet))
            },
        )
    }
}
