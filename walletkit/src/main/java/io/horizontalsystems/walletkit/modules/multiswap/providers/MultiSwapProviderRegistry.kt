package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.marketkit.models.BlockchainType
import io.horizontalsystems.marketkit.models.Token
import io.horizontalsystems.marketkit.models.TokenType
import io.horizontalsystems.walletkit.core.chain.ChainRegistry
import io.horizontalsystems.walletkit.core.isEvm
import io.horizontalsystems.walletkit.modules.multiswap.history.AllBridgeTracker

object MultiSwapProviderRegistry {
    /**
     * Sell chains whose `thorchain_deposit` transactions this app can build and sign for
     * [UProvider.ThorChain]:
     * - EVM (`evm_contract_call` -> router `depositWithExpiry` calldata validated locally)
     * - Bitcoin-family UTXO (`utxo_op_return` -> local OP_RETURN deposit with DOGE P2PKH filter)
     * - THORChain / Maya settlement chains (`cosmos_memo` -> local `MsgDeposit` / `MsgSend`,
     *   including THORChain Secured Assets)
     * - Native Cosmos Hub (`TokenType.Native` only -> `cosmos_memo` with `inboundAddress` ->
     *   local Cosmos bank `MsgSend` carrying `TxBody.memo`, never `MsgDeposit`)
     * - Tron (`unsignedTx` `kind == "tron"` -> strictly validated protobuf + `txID` ->
     *   `SendTransactionData.Tron.WithCreateTransaction` preserving `raw_data.data`)
     * - Native Solana (`TokenType.Native` only -> locally built Legacy wire tx with SystemProgram
     *   `Transfer` + SPL Memo v2, or validated server-built `kind == "solana"`)
     * - Native XRP (`TokenType.Native` only -> local `XrpKit.sendXrp` payment carrying XRPL `Memos`)
     *
     * Deliberately excludes sell sources that cannot sign a THORChain vault deposit locally:
     * - [BlockchainType.Zcash]: THORChain publishes no `shieldedMemoAddress` (unlike Maya) and
     *   `ZcashAdapter` cannot build transparent OP_RETURN deposits; native ZEC sells use
     *   [UProvider.ThorChainMemoless] instead, while ZEC remains supported on the buy side
     *   (transparent/TEX destination only).
     * - Non-native Solana SPL tokens and XRPL issued tokens (THORChain lists only `SOL.SOL` and `XRP.XRP`).
     * - Other non-vault-deposit chains (`Ton`, `Stellar`, `Near`, `Monero`, `Zano`).
     */
    internal fun supportsThorChainDepositSource(token: Token): Boolean {
        val chain = token.blockchainType
        return when {
            chain.isEvm -> true
            chain in thorChainDepositSourceChains -> true
            chain == BlockchainType.Solana -> token.type == TokenType.Native
            chain == BlockchainType.Xrp -> token.type == TokenType.Native
            chain == BlockchainType.Cosmos -> token.type == TokenType.Native
            else -> false
        }
    }

    /**
     * Scopes [UProvider.ThorChainMemoless] (`u_THORCHAIN_MEMOLESS`) to native ZEC sells only so
     * it fills the ZEC sell gap without duplicating [UProvider.ThorChain] on other chains.
     */
    internal fun supportsThorChainMemolessSource(token: Token): Boolean =
        token.blockchainType == BlockchainType.Zcash && token.type == TokenType.Native

    internal fun supportsMayaDepositSource(token: Token): Boolean =
        token.blockchainType != BlockchainType.Xrp && token.blockchainType != BlockchainType.Cosmos

    private val thorChainDepositSourceChains = setOf(
        BlockchainType.Bitcoin,
        BlockchainType.BitcoinCash,
        BlockchainType.Litecoin,
        BlockchainType.Dogecoin,
        BlockchainType.Dash,
        BlockchainType.ECash,
        BlockchainType.Thorchain,
        BlockchainType.Mayachain,
        BlockchainType.Tron,
    )

    val allProviders: List<IMultiSwapProvider> = listOf(
        // THORChain Aggregator v3 providers (14 active; THORCHAIN_MEMOLESS scoped to native ZEC sells only).
        USwapProvider(UProvider.Near),
        USwapProvider(UProvider.Barter),
        USwapProvider(UProvider.Circle),
        USwapProvider(UProvider.Jupiter),
        USwapProvider(UProvider.Lifi),
        // Axelar ITS' Stellar leg is a server-built XDR envelope (signed_transaction), so
        // Stellar joins the default sourceAddress build signal (EVM covers the other leg).
        USwapProvider(
            UProvider.AxelarIts,
            shouldIncludeSourceAddress = { it.blockchainType.isEvm || it.blockchainType == BlockchainType.Stellar },
        ),
        USwapProvider(UProvider.ThorChain, supportsSourceToken = ::supportsThorChainDepositSource),
        USwapProvider(UProvider.ThorChainMemoless, supportsSourceToken = ::supportsThorChainMemolessSource),
        // An XRP payment carries no memo, and Maya Protocol does not support Cosmos Hub sells:
        // the vault-settled Maya card excludes both source chains.
        USwapProvider(UProvider.Maya, supportsSourceToken = ::supportsMayaDepositSource),
        USwapProvider(UProvider.OneInch),
        USwapProvider(UProvider.Uniswap),
        USwapProvider(UProvider.PancakeSwap),
        USwapProvider(UProvider.StellarDex),
        USwapProvider(UProvider.HoudiniPrivate),
    ) + ChainRegistry.all.flatMap { it.swapProviders() }

    /**
     * Providers no longer offered for swapping. They stay reachable by id so swaps already made
     * with them keep resolving their type and stage layout in history, but no quote or token list
     * is ever requested from them.
     */
    internal val retiredProviders: List<IMultiSwapProvider>
        get() = listOf(
            // Same-chain AllBridge swaps were one transaction; bridges were deposit and delivery.
            RetiredSwapProvider(AllBridgeTracker.PROVIDER_ID, "AllBridge", SwapProviderType.DEX) { tokenIn, tokenOut -> tokenIn == tokenOut },
            RetiredSwapProvider(THORCHAIN_PROVIDER_ID, "THORChain", SwapProviderType.DEX, singleTransactionSwap = false),
            RetiredSwapProvider(MAYA_PROVIDER_ID, "Maya Protocol", SwapProviderType.DEX, singleTransactionSwap = false),
            RetiredSwapProvider(ONEINCH_PROVIDER_ID, "1inch", SwapProviderType.DEX, singleTransactionSwap = true),
            RetiredSwapProvider(UNISWAP_V3_PROVIDER_ID, "Uniswap V3", SwapProviderType.DEX, singleTransactionSwap = true),
            RetiredSwapProvider(PANCAKE_V3_PROVIDER_ID, "PancakeSwap V3", SwapProviderType.DEX, singleTransactionSwap = true),
            // Retired Unstoppable USwap providers (absent from api.thorchain.org/v3).
            RetiredSwapProvider("u_QUICKEX", "QuickEx", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_LETSEXCHANGE", "LetsExchange", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_STEALTHEX", "StealthEX", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_EXOLIX", "Exolix", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_CCE", "CCE Cash", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_SWAPUZ", "Swapuz", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_LIZEX", "Lizex", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_BITANIA", "Bitania", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_XSWAP", "XSwap", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_PEGASUS", "PegasusSwap", SwapProviderType.CEX, singleTransactionSwap = false),
            RetiredSwapProvider("u_SOROSWAP", "Soroswap", SwapProviderType.DEX, singleTransactionSwap = true),
            RetiredSwapProvider("u_AQUARIUS", "Aquarius", SwapProviderType.DEX, singleTransactionSwap = true),
            RetiredSwapProvider("u_STELLARBROKER", "StellarBroker", SwapProviderType.DEX, singleTransactionSwap = true),
            RetiredSwapProvider("u_NEAR_CONFIDENTIAL", "Near Confidential", SwapProviderType.DEX, singleTransactionSwap = false),
        )

    /**
     * Confidential rails eligible for exact-output Private Send (`privacy == "basic"` AND
     * `exactOutput == true`). None of the current THORChain Aggregator v3 providers satisfy both
     * (`HOUDINI_PRIVATE` has `exactOutput: false`), so Private Send stays gracefully disabled
     * until a compatible exact-output private provider launches.
     */
    val confidentialProviders: List<USwapProvider> = emptyList()

    private val providersById: Map<String, IMultiSwapProvider> by lazy {
        (allProviders + retiredProviders).associateBy { it.id }
    }

    fun isSingleTransactionSwap(providerId: String, tokenInBlockchainTypeUid: String, tokenOutBlockchainTypeUid: String): Boolean {
        val provider = providersById[providerId] ?: return false
        return provider.isSingleTransactionSwap(tokenInBlockchainTypeUid, tokenOutBlockchainTypeUid)
    }

    fun providerType(providerId: String): SwapProviderType? {
        return providersById[providerId]?.type
    }
}
