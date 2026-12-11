package io.horizontalsystems.walletkit.modules.thorchainnetwork

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.walletkit.chain.thorchain.CosmosChainPlugin
import io.horizontalsystems.walletkit.chain.thorchain.MayachainChainPlugin
import io.horizontalsystems.walletkit.chain.thorchain.ThorchainChainPlugin
import io.horizontalsystems.walletkit.core.chain.ChainRegistry

object ThorchainNetworkModule {

    class Factory(
        private val blockchainType: BlockchainType = BlockchainType.Thorchain,
    ) : ViewModelProvider.Factory {

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val rpcSourceManager = when (val plugin = ChainRegistry[blockchainType]) {
                is ThorchainChainPlugin -> plugin.rpcSourceManager
                is MayachainChainPlugin -> plugin.rpcSourceManager
                is CosmosChainPlugin -> plugin.rpcSourceManager
                else -> throw IllegalStateException("${blockchainType.uid} plugin is not registered")
            }

            val service = ThorchainNetworkService(rpcSourceManager)

            return ThorchainNetworkViewModel(service, blockchainType) as T
        }
    }

}
