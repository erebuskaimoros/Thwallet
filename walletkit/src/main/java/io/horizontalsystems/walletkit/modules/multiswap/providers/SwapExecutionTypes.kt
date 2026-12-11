package io.horizontalsystems.walletkit.modules.multiswap.providers

/**
 * `executionType` per server provider id, as published by `/v3/providers`. Route capabilities
 * that depend on how a provider settles are read from here when route-level `addressRules` is
 * absent, and stored as JSON beside the suspensions and restored on launch.
 */
data class SwapExecutionTypes(
    val byProvider: Map<String, String> = mapOf(),
) {
    /**
     * Fallback check for whether a provider can pay a ZEC output to a shielded / unified
     * receiver when route-level `addressRules` is unavailable.
     *
     * Only Maya (`MAYACHAIN`) among vault-settled (`thorchain_deposit`) providers pays unified
     * ZEC receivers; THORChain (`THORCHAIN`, `THORCHAIN_MEMOLESS`) pays transparent/TEX ZEC
     * addresses only and MUST NEVER be treated as shielded-capable.
     */
    fun deliversShieldedZcash(providerId: String): Boolean {
        val serverId = SwapSuspensionIndex.serverId(providerId)
        if (serverId == UProvider.ThorChain.id || serverId == UProvider.ThorChainMemoless.id) return false
        return byProvider[serverId] == ThorChainDepositRoute.METHOD
    }

    companion object {
        fun from(responses: List<UnstoppableAPI.Response.Provider>) = SwapExecutionTypes(
            responses
                .filter { it.quotes && !it.executionType.isNullOrEmpty() }
                .associate { SwapSuspensionIndex.serverId(it.provider) to it.executionType!! },
        )
    }
}
