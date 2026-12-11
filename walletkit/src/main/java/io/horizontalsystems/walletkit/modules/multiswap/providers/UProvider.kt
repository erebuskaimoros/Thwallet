package io.horizontalsystems.walletkit.modules.multiswap.providers

/**
 * THORChain Swap Aggregator v3 providers (`https://api.thorchain.org/v3/`).
 *
 * Legacy Unstoppable-only providers (`QUICKEX`, `LETSEXCHANGE`, `STEALTHEX`, `EXOLIX`, `CCE`,
 * `SWAPUZ`, `LIZEX`, `BITANIA`, `XSWAP`, `PEGASUS`, `SOROSWAP`, `AQUARIUS`, `STELLARBROKER`,
 * `NEAR_CONFIDENTIAL`) are retired in [MultiSwapProviderRegistry] for historical SwapRecord
 * rendering and are never requested on `/v3/rate` or `/v3/tokens`.
 */
enum class UProvider(
    val id: String,
    val title: String,
    val type: SwapProviderType,
    val aml: Boolean,
    val amlPrecheck: Boolean,
    val requireTerms: Boolean,
    val isEvm: Boolean,
    val isSingleTransactionSwap: Boolean,
    // Provider accepts plain sends to its deposit address (any output type) on UTXO
    // chains (Bitcoin-family, Zcash, Monero, Zano). Providers with special tx
    // requirements (e.g. thorchain memos) must be false and handled separately.
    val supportsSimpleUtxoTransactions: Boolean,
    // Fallback ZEC refund policy when route-level `addressRules` is absent: takes a unified
    // ZEC address as the refund target of a ZEC sell. When `addressRules` is present on a
    // route from `/v3/rate` or `/v3/preview`, it takes precedence over this static default.
    val acceptsUnifiedZcashRefund: Boolean = false,
) {
    Near(
        id = "NEAR",
        title = "Near",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = true,
        acceptsUnifiedZcashRefund = true,
    ),
    Barter(
        id = "BARTER",
        title = "Barter",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = true,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    Circle(
        id = "CIRCLE",
        title = "Circle CCTP",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = true,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = false,
    ),
    Jupiter(
        id = "JUPITER",
        title = "Jupiter",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    Lifi(
        id = "LIFI",
        title = "LI.FI",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        // Cross-chain default; a same-chain LI.FI pair IS a single tx —
        // USwapProvider.isSingleTransactionSwap resolves that per pair.
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = false,
    ),
    // Same-token 1:1 bridge (not a swap) for XLM and classic SHX between Stellar and
    // Ethereum via Axelar's Interchain Token Service. Both legs are server-built signed
    // transactions (EVM contract call / Stellar XDR envelope).
    AxelarIts(
        id = "AXELAR_ITS",
        title = "Axelar ITS",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        // Cross-chain: the signed inbound tx is followed by Axelar's GMP delivery leg.
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = false,
    ),
    // Active THORChain Aggregator v3 provider (`u_THORCHAIN`); pays and refunds ZEC to
    // transparent/TEX addresses only (`acceptsUnifiedZcashRefund = false`).
    ThorChain(
        id = "THORCHAIN",
        title = "THORChain",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = false,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = false,
        acceptsUnifiedZcashRefund = false,
    ),
    // THORChain Memoless (`u_THORCHAIN_MEMOLESS`): transfer-execution THORChain swap where
    // the last 5 1e-8 digits of the committed deposit amount encode the swap reference.
    // Scoped in [MultiSwapProviderRegistry] to native ZEC sells only (where transparent
    // OP_RETURN is unavailable); pays and refunds ZEC to transparent/TEX addresses only.
    ThorChainMemoless(
        id = "THORCHAIN_MEMOLESS",
        title = "THORChain Memoless",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = false,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = true,
        acceptsUnifiedZcashRefund = false,
    ),
    Maya(
        id = "MAYACHAIN",
        title = "Maya Protocol",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = false,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = false,
        acceptsUnifiedZcashRefund = true,
    ),
    // Same-chain EVM aggregator routes as server-built signed transactions. No token list:
    // assets are raw contract addresses on the sell token's chain.
    OneInch(
        id = "ONEINCH",
        title = "1inch",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = true,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    Uniswap(
        id = "UNISWAP",
        title = "Uniswap",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = true,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    PancakeSwap(
        id = "PANCAKESWAP_API",
        title = "PancakeSwap",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = false,
        isEvm = true,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    // Stellar-native DEX routes served directly by STELLAR_DEX as server-built XDR envelopes.
    StellarDex(
        id = "STELLAR_DEX",
        title = "Stellar DEX",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        isSingleTransactionSwap = true,
        supportsSimpleUtxoTransactions = false,
    ),
    // Private 2-hop / same-asset routing aggregator (`privacy: "basic"`, `exactOutput: false`).
    // Offered on the ordinary swap screen; not eligible for exact-output PrivateSend.
    HoudiniPrivate(
        id = "HOUDINI_PRIVATE",
        title = "Houdini Swap",
        type = SwapProviderType.DEX,
        aml = false,
        amlPrecheck = false,
        requireTerms = true,
        isEvm = false,
        isSingleTransactionSwap = false,
        supportsSimpleUtxoTransactions = true,
        acceptsUnifiedZcashRefund = false,
    );
}
