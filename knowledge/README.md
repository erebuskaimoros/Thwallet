# Thwallet Knowledge Index

## Identity

- Local path: `/Users/boonewheeler/Desktop/Projects/THORChain/Wallet`
- Origin: `https://github.com/erebuskaimoros/Thwallet.git`
- Upstream: `https://github.com/horizontalsystems/unstoppable-wallet-android.git`
- Stack: Kotlin, Android, Jetpack Compose, Gradle, JDK 17

## Cross-platform product policy

Thwallet is maintained as a two-platform product. This Android repository is
paired with the Swift iOS fork at
`https://github.com/erebuskaimoros/Thwallet-iOS`. New blockchain, protocol,
swap, persistence, and wallet-format work is cross-platform by default. A
feature is not considered complete until equivalent security and user behavior
is tested and pushed on both platforms, unless an intentional exception is
recorded in both repositories.

Parity means matching persisted identifiers, derivation paths, address and fee
policies, quote validation, transaction safety, and user-visible capabilities;
it does not require Kotlin and Swift to share internal structure. During
upstream synchronization, audit whether either platform gained or lost a
capability and record temporary divergence explicitly.

## Current product policy

The direct THORChain provider (`ThorChainProvider`) sends neither `affiliate`
nor `affiliate_bps` in quote requests, so THORChain returns a swap memo without
a wallet affiliate fee (`ThorChainAffiliatePolicyTest` guards this invariant).
Active THORChain swaps now route through THORChain's official Swap API v3
(`https://api.thorchain.org/v3`, `u_THORCHAIN`), while `ThorChainProvider` and
its zero-affiliate test remain intact in `walletkit-chain-thorchain`. Network
and protocol costs remain on all swaps.

This checkout includes upstream's native THORChain and Maya wallet support:
RUNE and CACAO address derivation, balance synchronization, send/receive,
native swap deposits, transaction history, THORChain secured assets, and
automatic discovery of held THORChain-family assets. Maya remains outside the
narrow zero-affiliate policy and retains its independent provider configuration.

## Architecture

The August 2026 upstream synchronization moved shared wallet behavior from the
Android app module into `walletkit` and chain-specific plugin modules. THORChain
and Maya behavior now lives in `walletkit-chain-thorchain`, backed by
`horizontalsystems/thorchain-kit-android`. The Android `app` module is primarily
the product composition root.

## THORChain RUNE bond management & RUNEBond

Both Android (`walletkit-chain-thorchain/modules/thorchainbond/`) and iOS
(`WalletCore/Modules/ThorChainBond/`) ship full native THORChain RUNE bonding
and RUNEBond marketplace support, accessible directly from the native RUNE token
balance screen (`ThorchainBondsBalanceCell` / `ThorChainWalletTokenView`):

- **Native THORChain bond actions (`MsgDeposit`, `THOR.RUNE`):** Bond
  (`BOND:<node>`), Unbond (`UNBOND:<node>:<amount>`, 0 RUNE deposit), Add /
  Approve Provider (`BOND:<node>:<provider>[:<feeBps>]`, 0.01 RUNE), Change
  Operator Fee (`BOND:<node>::<feeBps>`, 0.01 RUNE), Remove Provider
  (`UNBOND:<node>:0:<provider>`, 0 RUNE), Leave / Retire (`LEAVE:<node>`, 0
  RUNE), and Toggle Maintenance (`MAINT:<node>`, 0 RUNE).
- **iOS kit prerequisite:** `ThorChainKit.Swift` (`origin/upstream-sync`
  `f121351`) was updated to allow zero-amount `MsgDeposit` while keeping
  `amount > 0` strictly required for all bank `MsgSend` transactions and
  keeping `MsgDeposit` rejected on Cosmos Hub.
- **RUNEBond marketplace (`MsgSend` to pinned `thor1xazgmh7sv0p393t9ntj6q9p52ahycc8jjlaap9`):**
  Request Whitelist Slot (`TB:WHT:<node>:<provider>:<intendedBond>`, 0.1 RUNE,
  strictly 5 segments — zero wallet affiliate fee), List / Update Node
  (`TB:V2:LIST:<node>:<minBond>:<targetBond>:<feeBps>`, 0.1 RUNE), Delist Node
  (`TB:DELIST:<node>`, 0.1 RUNE), and Finder Fee Vault Top-Up
  (`TB:FFV:<operator>`, >= 0.1 RUNE).
- **Zero-key on-chain RUNEBond indexer:** Reconstructs active listings,
  pending/approved/bonded whitelist requests, and vault top-ups directly from
  Midgard `/v2/actions` joined with live `/thorchain/nodes`, verifying operator
  address ownership on every `TB:V2:LIST`/`TB:LIST`/`TB:DELIST` memo so
  third-party spoofing is ignored. Supports optional RUNEBond Integrators API
  enrichment when configured.
- **Safety invariants:** Fail-closed `PAUSEBOND` mimir gating, `Ready` /
  `Active` / `signer_membership` lock checks, 1 RUNE + fee reserve on max-bond,
  watch-only signing guards, full on-chain memo/fee confirmation preview before
  signing, and hardcoded `RUNEBOND_LISTING_ADDRESS` re-verified at broadcast.

## Six-chain EVM expansion

Thwallet's local EVM catalog adds Cronos (25), Blast (81457), Mantle (5000),
Sei EVM (1329), and HyperEVM (999). Robinhood Chain (4663) left the catalog in
the November 2026 synchronization: upstream market-kit and ethereum-kit now
model it as a first-class chain under the same persisted `robinhood` UID, so
existing wallets resolve to upstream's type without a migration. The catalog owns
the chain metadata and native-token fallbacks, while `MarketKitWrapper`
normalizes compatible remote token rows and rejects legacy contract rows whose
decimals are unknown. This keeps EVM-specific catalog and normalization logic
out of the MarketKit fork.

The persisted platform identifiers are deliberate: HyperEVM uses `hyperevm`
while its HYPE coin uses `hyperliquid`; Sei EVM retains MarketKit's current
`sei-network` identifier even though newer CoinGecko data calls the platform
`sei-v2`. Do not rename either stored chain UID without an alias/migration layer,
because enabled-wallet and backup records embed it in `TokenQuery.id`.

MarketKit is no longer entirely upstream. The build pins the Thwallet-owned
MarketKit fork at `9ef0357d62a9a54c2f945f873529dc6202137274` (adding
first-class Dogecoin and Cosmos Hub metadata/decimals normalization, plus
`X-API-Key` header support). The EVM catalog and its data normalization remain
a local Thwallet overlay rather than MarketKit fork changes.

EthereumKit's chain model is a closed enum used by signing and transaction
assembly, so the build pins the Thwallet-owned `ethereum-kit-android` fork at
`8048cb1569fd89bd7c84123b10c4c08d6ba3cbeb` (upstream `a887150` plus two
commits). The fork adds the five catalog chain IDs,
RPC-only history support, Mantle's additional L1-data/operator fee model, and
receipt reconciliation for locally submitted RPC-only transactions. The app
supplies its own RPC and history-provider configuration.

All five catalog networks support EVM derivation, balances, native and EIP-20 wallets,
send/receive, WalletConnect chain recognition, and explorer links. Cronos is
currently RPC-only because its current explorer API requires credentials, so
incoming indexed history is unavailable there. Locally submitted Cronos
transactions are polled by hash and promoted from pending when a receipt is
mined; unknown or dropped hashes deliberately remain pending rather than being
guessed failed. Indexed history and swap routes on every new network still
depend on the configured third-party provider or swap backend advertising that
chain. Current Android builds inherit publicly embedded explorer client keys
from upstream; those are not Thwallet-owned release credentials and must be
replaced or explicitly reviewed. Canary simultaneous multi-chain history sync,
because per-network throttling can still burst a shared provider key. This
expansion is not by itself a release security review.

## Native Dogecoin implementation

Dogecoin is implemented as a native-only chain through the Thwallet-owned
`bitcoin-kit-android` fork pinned at
`a3db60f4ff09d06929f7b32bebfae3a37b5f5529` (upstream `1f581d1` plus two
commits). This fork commit adds
native DOGE consensus, persistence, signing, and transport support. Wallet
derivation uses BIP44 coin type 3 and P2PKH receive/change addresses. A valid
Dogecoin P2SH address is accepted
as a send destination, but single-address watch wallets deliberately accept
P2PKH only. Extended public keys retain Bitcoin `xpub` version bytes while
using the coin-type-3 path; there is no first-class `dpub` export, so callers
must verify interoperability instead of assuming every Dogecoin tool will
import the exported key.

The native kit validates Dogecoin's Scrypt proof of work, merged-mining AuxPoW
commitments, DigiShield and legacy difficulty rules, contextual median-time and
activation rules, cumulative chainwork, and pinned checkpoints. Full sync uses
different safe starting points by wallet origin: newly created wallets use the
`RecentPinned` checkpoint, while restored and watch wallets use the older
`Bip44` checkpoint so historical funds are discoverable. Blockchair and other
API-assisted sync modes trust an external indexer for history and can misreport
balances or confirmations; they do not provide the same verification model as
peer-backed full sync.

The future-timestamp ceiling currently uses the Android device clock. The
shared Bitcoin core has no bounded, median peer-time service equivalent to
Dogecoin Core's adjusted network time, so a device clock more than roughly two
hours behind can stall otherwise valid peer sync. Peer timestamps cannot loosen
the ceiling, but releases should still test clock-skew behavior explicitly.

Spend selection applies Dogecoin's height-aware coinbase maturity: 30 blocks
before the DigiShield activation height and 240 blocks from that activation
onward, based on the source coinbase height. Network parsing enforces
Dogecoin's 4 MB serialized-block limit and rejects negative or oversized peer
payload lengths before allocation. Transaction policy also enforces a hard
100-koinu-per-byte fee floor, a 1,000-koinu-per-byte recommendation, a
100,000-koinu hard dust floor, and a 1,000,000-koinu soft dust threshold.
Ambiguous API or peer broadcast outcomes do not invalidate the local
transaction or release its inputs, and retry loops are bounded.

UTXO selection uses checked, fail-closed arithmetic for input aggregation,
value and fee calculations, transaction-size and change-size fee products,
and remainder calculations. Dust equality is spendable, while change dust is
evaluated against the actual change script type, including change returned to
the first input's script type.

Direct THORChain DOGE swaps preserve Thwallet's zero-wallet-affiliate policy:
the quote request omits both affiliate fields. They are not cost-free; normal
network, liquidity, outbound, slip, and gas costs remain. UTXO quotes fail
closed unless `gas_rate_units` is exactly `satsperbyte` (case-insensitive) and
the recommended rate is in the validated 1...1,000,000 range. The quote must
also provide a positive `dust_threshold` no greater than 1,000,000,000 base
units. OpenCryptoPay DOGE is
intentionally disabled until that protocol documents Dogecoin transaction
support. uSwap exposes the Dogecoin chain mapping, but an executable route still
depends on the provider advertising availability.

This implementation is not ready for production distribution. Before release,
validate live mainnet tip sync, testnet sync, and full historical restoration;
exercise adversarial reorg behavior; run Android instrumentation coverage;
establish reproducible builds; and obtain an independent security review of
derivation, parsing, consensus validation, transaction construction, signing,
and broadcasting.

## Native Cosmos Hub (GAIA / ATOM) implementation

Cosmos Hub (`cosmoshub-4`, native `ATOM` / `uatom`, 6 decimals) is implemented
with cross-platform parity on both Android and iOS by extending the forked
Cosmos-SDK kits (`erebuskaimoros/thorchain-kit-android` pinned at
`5ba4d5a32c1e1cfa4f6eec8411a2e0b28f82411a`, and
`erebuskaimoros/ThorChainKit.Swift` pinned at
`5d9bbc79ccd6916f549376d148d907d0a941094c`) alongside `BlockchainType.Cosmos`
(persisted UID `cosmos`, native query `cosmos|native`, watch account
`cosmos_address`) in the forked `market-kit-android` (`9ef0357d62a9a54c2f945f873529dc6202137274`)
and `MarketKit.Swift` (`a91a596dd09930d3b3aa61b881d3734bb3d51247`).

- **Derivation, addressing & endpoints:** BIP-44 coin type `118` at
  `m/44'/118'/0'/0/0`, canonical lowercase `cosmos` Bech32 HRP (golden vector
  `"abandon ... about"` → `cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4`),
  pinned `chainId = "cosmoshub-4"` (verified on block/probe reads and never
  sourced from an untrusted node), and 4 live-verified public `cosmoshub-4`
  REST/RPC providers (`PublicNode`, `Polkachu`, `Keplr`, `LavenderFive`) with
  Mintscan tx explorer links (`https://www.mintscan.io/cosmos/tx/<hash>`).
  Native `ATOM` only; IBC/factory denoms are never auto-enabled as
  `ThorchainAsset`.
- **Signing, fee pinning & security hardening:** Standard
  `/cosmos.bank.v1beta1.MsgSend` protobuf with canonical Bech32 string
  addresses, `gas_limit = 200_000`, and `AuthInfo.fee.amount` in `uatom`.
  `MsgDeposit` is rejected across every kit and app layer. Dynamic fees query
  `/feemarket/v1/gas_prices` (`ceil(price * 1.5 * 200_000)` with floor
  `1_500 uatom`, default fallback `5_000 uatom`, and hard ceiling
  `500_000 uatom` where absurd/higher gas prices are rejected to trigger
  failover/fallback instead of clamping to `0.5 ATOM`). Both platforms pin the
  displayed confirmation fee through signing so a dynamic fee spike cannot be
  silently overpaid. Account parsing allowlists only `BaseAccount` and the 5
  standard Cosmos SDK vesting types with strict canonical unsigned integers and
  exact address verification; history uses Cosmos LCD `/cosmos/tx/v1beta1/txs`
  (`transfer.recipient` + `message.sender`) with independent per-direction
  pagination, HTTP 429/malformed failover, Bech32 query validation, and
  `epoch > 0` timestamp checks.
- **THORChain swaps (`GAIA.ATOM`):** Both buy and sell sides are active on
  `THORCHAIN` (excluded from `MAYACHAIN` and `THORCHAIN_MEMOLESS`). Sells route
  through `delivery.kind == "cosmos_memo"` with strict canonical `cosmos1...`
  `inboundAddress` + `execution.chain` validation into `/cosmos.bank.v1beta1.MsgSend`
  with the swap memo in `TxBody.memo` (250-byte public memo limit). Transfer
  routes (`NEAR` / `HOUDINI_PRIVATE`) are also supported via strict `cosmos1...`
  deposit validation. With `GAIA` added, Thwallet now supports all 13 external
  THORChain chains plus native `THOR` (`RUNE` + secured assets) and `XMR` on
  both Android and iOS.

## THORChain Swap API v3 migration

On 2026-12-10 both Android (`Wallet`) and iOS (`Wallet-iOS`) migrated their
swap aggregator backend from Unstoppable's `swap-api.unstoppable.money/v3` to
THORChain's Swap API v3 (`https://api.thorchain.org/v3`,
`thorchain/client/aggregator!4`) and switched active THORChain swaps onto the
same v3 pipeline.

- **All 13 active swap providers route through TC Aggregator v3.** Active
  THORChain swaps now route through `https://api.thorchain.org/v3`
  (`u_THORCHAIN` in `MultiSwapProviderRegistry` on Android; `THORCHAIN` via
  `thorChainUSwapEntry` on iOS), alongside `MAYACHAIN`, `NEAR`, `LIFI`,
  `CIRCLE`, `JUPITER`, `ONEINCH`, `BARTER`, `UNISWAP`, `PANCAKESWAP_API`,
  `STELLAR_DEX` (replacing `STELLARBROKER`/`SOROSWAP`/`AQUARIUS`), `AXELAR_ITS`,
  `HOUDINI_PRIVATE`, and **`THORCHAIN_MEMOLESS`** (scoped strictly to native ZEC
  sells so ZEC->THORChain swaps work without duplicating `u_THORCHAIN` on
  non-ZEC swaps). `THORCHAIN` and `THORCHAIN_MEMOLESS` participate in batched
  `POST /v3/rate` requests with the other eligible providers. Removed
  Unstoppable providers remain in retired history metadata so existing
  `SwapRecord` rows render without querying them, and `PrivateSend` disables
  cleanly without `NEAR_CONFIDENTIAL` until an exact-output `privacy: "basic"`
  provider exists. On iOS,
  `MultiSwapProviderManager.effectiveProviderIds(records:)` follows
  `/v3/providers` consistently for all 14 active providers (filtering
  `suspended: true` with no offline force-injection).
- **Hardened `thorchain_deposit` across TRON, SOL, XRP & ZEC-memoless parity.**
  Both platforms enforce `thorchain_deposit` execution on `THORCHAIN`/`MAYACHAIN`
  (refusing missing or downgraded execution types), validate swap memo syntax
  and destination matching (including ZIP-320 single-case `tex1`/`TEX1`), handle
  settlement `cosmos_memo` send-vs-deposit paths (`MsgSend` vs `MsgDeposit`),
  and enforce EVM `depositWithExpiry` calldata validation on iOS
  (`USwapEvmFinalQuoteBuilder.validateThorChainDeposit`, selector `0x44bc937b`,
  vault/asset/exact amount/memo bounds & equality; Android validates and builds
  `evm_contract_call`). All 12 supported external THORChain chains + `THOR` now
  support buy and sell parity across Android and iOS (leaving only Cosmos Hub
  `GAIA`, which has no wallet module yet):
  - *XRP (`THORCHAIN` sell, zero kit fork):* local `XrpKit.sendXrp(..., memo)`
    with XRPL `Memos` (exact 1024-byte serialized budget `<= 999` UTF-8 bytes),
    native XRP only, classic untrimmed `r...` address check (rejecting tagged
    X-addresses), keeping `transfer` strictly `destinationTag`-only.
  - *SOL (`THORCHAIN` sell, zero kit fork):* local Legacy wire transaction
    builder (`SystemProgram.Transfer` + SPL Memo v2 `<= 566` UTF-8 bytes; live
    `api.thorchain.org/v3` returns no `unsignedTx` for SOL) plus strict
    Legacy/V0 validator (zero ALTs, single signer = `sourceAddress`, strict
    `accountKeys` allowlist, exact UTF-8 memo bytes, and `ComputeBudget`
    priority-fee cap `<= 0.1 SOL` paired with `SetComputeUnitLimit`).
  - *TRON (`THORCHAIN` sell, Android & iOS):* strict `SHA256(raw_data_hex) ==
    txID`, explicit `visible == false`, zero-dep 32-bit-tag-bounded protobuf
    decoder + JSON-vs-protobuf cross-checks (`ref_block_*`, `expiration`,
    `timestamp`, `fee_limit`, `Permission_id == 0`, empty `auths`/`scripts`,
    `raw_data.data` UTF-8 memo), supporting native TRX (`TransferContract`),
    live TRC-20 direct `transfer()` (`a9059cbb`), and router `depositWithExpiry`
    (`44bc937b`); Android `TronRawTransactionBroadcaster` preserves
    `raw_data.data` on broadcast with HTTP redirects disabled (`tron-kit-android`
    DTO omits `data`); iOS normalizes omitted `call_value` to `0` on a
    fee-estimation copy only while preserving verbatim broadcast JSON.
  - *ZEC (`THORCHAIN_MEMOLESS` sell + transparent buy guards):* direct
    `THORCHAIN` ZEC sells remain excluded (Zodl lacks transparent `OP_RETURN`),
    and native ZEC sells now route via `THORCHAIN_MEMOLESS` (`transfer`,
    transparent `t1...` `refundAddress`, `sourceAddress = null`, no preview
    `execution`, unconditional `commit.execution` with explicit `execution.amount`
    and exact `1e-8` zatoshi precision on Android `ZcashAdapter.exactZatoshi` /
    iOS `ZcashSendService.exactZatoshi` + `synchronizer.proposeTransfer`). Both
    platforms pin `acceptsUnifiedZcashRefund = false` and enforce
    transparent/TEX ZEC destinations for `THORCHAIN` and `THORCHAIN_MEMOLESS`
    even when `/v3/rate` or `/v3/preview` omits `addressRules`.
- **Legacy native THORChain continuity and zero-affiliate guard intact.**
  Android removed `ThorchainChainPlugin.swapProviders()` to prevent duplicate
  THORChain UI entries and registered legacy `"thorchain"` in
  `retiredProviders`; iOS routes legacy `"THORCHAIN"` rows with
  `providerSwapId == nil` through `USwapTracker.usesLegacyThorNodeTracker`.
  Pre-migration native THORChain swaps continue tracking directly via
  `ThorNodeSwapTracker` (`GET /thorchain/tx/status/{hash}`, stripping `0x`/`0X`,
  preserving Solana base58 case, dividing `Coin.amount` strictly by `1e8`,
  separating `REFUND:` outbounds from user payouts, and never persisting
  `BLANK_TX_ID`), while new aggregator THORChain swaps track via
  `POST /v3/track { uuid, inboundTxHash? }`. `ThorChainProvider` /
  `BaseThorChainProvider` (Android) and `ThorChainMultiSwapProvider` /
  `BaseThorChainMultiSwapProvider` (iOS) remain intact with `affiliate = null`
  and `affiliateBps = null`, and `ThorChainAffiliatePolicyTest(s)` remain green.
- **Untracked API key provisioning.** Hardcoded upstream keys are removed; git
  defaults to `""`. Android reads `THORCHAIN_AGGREGATOR_API_KEY` (fallback
  `USWAP_API_KEY`) and optional `THORCHAIN_AGGREGATOR_BASE_URL` from untracked
  `local.properties`, Gradle properties, or environment variables. iOS reads
  `USWAP_API_KEY` from local untracked `Config.xcconfig`. Keys are provisioned
  via the THORChain developer Discord.
- **Protocol, safety, and rate-limit compliance.** Both platforms use a shared
  API client, batch `POST /v3/rate` across eligible providers, remove the 20s
  quote-screen `/v3/rate` timer (keeping confirmation `/v3/preview` refresh),
  propagate `X-Session-Id` across `rate -> preview -> commit -> signed -> track`,
  handle `429 Retry-After` and `502`/`503`/`504` backoff, and retry `/v3/commit`
  idempotently with the same `previewToken` on `409 in_progress` and transient
  failures. Removed `GET /v3/check-addresses` is replaced by `403
  addressBlacklisted` handling; `POST /v3/track` sends strictly
  `{ uuid, inboundTxHash? }` on a 60s poll with `committing` and
  `action_required` polling plus all six `PauseReason` values; and Zcash swaps
  enforce route-level `addressRules` (`400` retry + `/v3/preview` validation).

## December 2026 upstream 0.54.0 and kit mining

High-value bugfixes, security hardening, and swap hygiene from upstream
`0.54.0` (`develop`) and upstream kit branches were mined onto `upstream-sync`
across both apps and all six forked kit repositories without bumping currently
pinned kit revisions yet.

- **Apps (`Wallet` & `Wallet-iOS`):**
  - *Deep-link security hardening:* reject negative and `> uint256` (`> 78`-digit)
    amounts in `AddressUri` plus fiat arithmetic overflow/NaN guards
    (`FiatService` / `BaseFiatService`); block `../` path traversal in
    market/coin deep links (`MarketDeepLinks` / `CoinDeepLinkMatcher` +
    `WidgetCoinEventHandler`); guard opaque URIs (e.g. `tc:x`) via
    `uri.isHierarchical` on Android (with iOS regression coverage).
  - *Android safety, privacy, and crash/race fixes:* uncertain-broadcast,
    swap-lock, double-tap, and max-send adjustment guards (`SendNodeFailover`,
    `DepositMaybeSentException`/`maybeSent`, `shownOnScreen`, `maySend()`,
    `!adjusting`); Zcash multi-tx transfer safety & server failover
    (`ZcashSendFlow`, `ZcashSendServers`, `ZcashNodeError`,
    `ZcashSubmitException`) and Monero daemon error classification
    (`MoneroNodeError`); launch privacy fix #10014
    (`ChainPlugin.isInUseAtStartup()` stopping cold-launch probes for
    Monero/Zcash/EVM when unused, plus `NodeAutoSelector`/`SourceRepick` and
    EVM Auto-Select); eager `EthereumKit.init()` in `EvmChainPlugin.init`;
    `ConnectivityManager` `registerNetworkCallback` guard; synchronized
    `TransactionViewItemFactory` cache; unknown `coinUid` UI fallback in
    `CoinPage`; transaction history load/pagination race fixes
    (`HistoryUpdate`, `PageLoads`, `TransactionAdapterWrapper`, etc.); Zcash
    endpoint URL normalization (`ZcashEndpointUrl`), lagging-vs-unreachable
    `PingState.NotSynced` (`ZcashEndpointPinger`), and `LocalNetworkAccess`
    permission handling.
  - *iOS deadlock, destination, and chain fixes:* `ThorChainKitManager`
    re-entrant endpoint-switch deadlock fix; account-scoped temporary swap
    destinations (`DestinationHelper` + `USwapTemporaryDestinationCache`);
    `ZanoNodeUrlValidator` (`http`/`https` only); Copy Raw Data (`SwapRawData`
    + 10-minute clipboard expiration in all 9 locales); `@MainActor` commit &
    cancellation checks in `EvmTransactionService.sync()` /
    `UtxoTransactionService.sync()`; `ThorChainEndpointManager.hasEndpointChoice`;
    `Eip20AddressValidator` 32-byte ABI guard; 5-file Merkle syncer hardening;
    Sepolia Etherscan V2 URL & testnet default transaction source.
  - *Priority swap fees and EIP-1559 fix:* `FeePriority` enabled for swaps,
    approvals/revokes, CrossPay, and PrivateSend; legacy gas `+20%` rounded up;
    `BitcoinFeeRateProvider.recommendedRate` (`max(fastest, halfHour)`); and
    Android EIP-1559 75th-percentile median tip with fixed
    `maxFeePerGas = baseFee * 125 / 100 + tip`.
  - *Targeted v3 swap hygiene & HS `X-API-Key`:* monotonic `quoteGeneration`
    fence, exact-output `expectedSellAmount` (`exactOutputCost`) ranking,
    lowercase EVM `.eip20` catalog keys with self-healing cache load, tolerant
    `/v3/providers` parsing dropping missing/blank IDs, single-read HTTP 400
    preview error surfacing (Android) / strict preview execution parsing (iOS),
    `X-Session-Id` rotation on pair change/swap completion, iOS
    `SwapLegsBuilder` / `SwapHistoryManager` / `freshCoinPrice` / pair-resolver
    hardening, and app-side Horizontal Systems `X-API-Key` header migration on
    both platforms.
- **Six forked kits (verified locally, ready to push & bump):**
  - `ethereum-kit-android` (`upstream-sync` atop pinned `8048cb1`): whole-phrase
    already-known regex (`57bd0be`, rejects `"unknown transaction type"`),
    cross-node `eth_getTransactionByHash` delivery check (`838f055`),
    per-endpoint `RpcSource.Endpoint` auth + `@HeaderMap`/`X-API-Key` isolation
    (`101d9d9`, `1540f38`), atomic `UriFailover` (`7988ff4`, `d42db62`), and
    JitPack build config (`1fd1ac3`); skips `Remove NftKit` (`8681bf8`); drop-in
    compatible with `Wallet`.
  - `bitcoin-kit-android` (`upstream-sync` atop pinned `a3db60f4`): Blockchair
    silent-404 fix (`a49a5a50`), cross-chain serialized 250ms spacing /
    4-attempt backoff / 2-part offset pagination / Coroutines concurrent-scan &
    cancellation-safe `BlockchairApiSyncer` (`baec79d5`), and `HsApi`
    `X-API-Key` isolated to `readManager` (`dce0ea11`); Dogecoin customizations
    intact; drop-in compatible with `Wallet`.
  - `market-kit-android` (`upstream-sync` atop pinned `c758774`): `X-API-Key` on
    both `HsProvider` and `HsNftProvider` (`3b12d2e`); skips
    `Remove NFT top collections` (`84f3706`); Dogecoin `BlockchainType` intact.
  - `EvmKit.Swift` (`upstream-sync` local `3171b64` -> `c447d04`): upstream
    `2.7.1`–`2.10.2` (Sepolia V2 / `coinType = 60` / stored `Chain.isMainNet` /
    10M gas limit, `EIP1559GasPriceProvider.Priority`, `RpcSource` custom
    headers / `X-API-Key`, `RpcNode` / `RpcSource.httpPool` failover +
    `isSafeToResend` + `HsToolKit 2.0.7`, `ApiRpcSyncer` poll/rate-limit/start
    fixes + `MonotonicClock`) plus Android `57bd0be` whole-phrase
    `RpcErrorClassifier.isAlreadyBroadcast` parity.
  - `BitcoinCore.Swift` (`dogecoin-support` local `74331848` -> `8c2c01b5`):
    Blockchair silent-404 fix, cross-chain `BlockchairRequestScheduler` actor,
    `BlockchairApiSyncer` lock/generation guard & initial-restore `stopHeight`
    preservation, fail-loud missing block hashes, and `HsToolKit 2.0.7` floor.
  - `MarketKit.Swift` (`upstream-sync` local `4270a46` -> `11524ca`):
    `X-API-Key` on both `HsProvider` and `HsNftProvider` (`758d155`).
- **Deferred until kit pin bumps:**
  - *Android (`gradle/libs.versions.toml` pins unchanged):* Tron
    (`tron-kit-android` `4033245`) failover, `BroadcastUnconfirmed`/`confirmSent`
    hooks, and endpoint headers; Monero (`monero-kit-android` `6035479`) sweep
    safety (`SEND_ALL`/`estimateSendAll`/`sendSweep`), in-place node switch /
    typed `SendResult`, and ping height; Zano (`zano-kit-android` `740513a`)
    auto-select pinger and send failover / uncertain-broadcast handling; plus
    kit-side HS `X-API-Key` headers (`BitcoinFamilyPlugin` `HsApi.apiKey`,
    `FeeRateProvider` `ethEvmHeaders`, `EvmSyncSourceKitMapping` /
    `TronSyncSourceKitMapping` per-endpoint headers, and `MarketKit` internal
    header).
  - *iOS (`Package.swift` / `Package.resolved` pins unchanged):* `EvmKit.Swift`
    `.high` EIP-1559 priority, `.httpPool(nodes:)` failover + `EvmSyncSource` /
    `TronKitManager` pattern-matching updates, `isSafeToResend = false` on
    `MerkleSendRawTransactionJsonRpc` and `CancelTransactionJsonRpc`, Sepolia
    `coinType: 60` / `gasLimit: 10_000_000` / `isMainNet: false`, `EvmKit` /
    `TronKit` `X-API-Key` headers, `TronKit.Swift` `1.7.0`/`1.8.0`, and
    `MarketKit.Swift` / `BitcoinCore.Swift` bumps with CI
    `refresh_package_resolved`.
- **Final verification:**
  - *Android (`Wallet`):* **95 suites, 788 tests, 0 failures** (`--rerun-tasks`,
    including `ThorChainAffiliatePolicyTest`, `ThorChainDogecoinSwapTest`,
    `ThorChainZcashDestinationTest`, `ThorchainChainPluginTest`,
    `ThorNodeSwapTrackerTest`, and `ThorChainAggregatorV3ClientTest`), plus
    `baseDebug`/`fdroidDebug` Kotlin compilation and `app-base-debug.apk`
    built via `:app:assembleBaseDebug`.
  - *Android kits:* `ethereum-kit-android` **43/43** (9 suites) +
    `assembleDebug`, `bitcoin-kit-android` `dogecoinkit` **93/93** (22 suites)
    + `litecoinkit` **2/2** (2 suites) + `assembleDebug`, and
    `market-kit-android` **20/20** (7 suites) + `assembleDebug`.
  - *iOS (`Wallet-iOS`):* **116/116** modified/new `.swift` files
    `swiftc -parse` clean + `plutil -lint` OK (`Intents/Info.plist` and all 9
    `Localizable.strings`) + static compiler/visibility/pinned-kit/parity audit
    clean (GitHub Actions Xcode 26.4 CI build & test run pending push).
  - *Swift kits:* **35/35** modified/new `.swift` files `swiftc -parse` clean
    (`EvmKit.Swift` 26, `BitcoinCore.Swift` 6, `MarketKit.Swift` 3) plus
    standalone Swift 6.3.3 runtime checks.

## November 2026 synchronization

Thwallet merged upstream `master` through `be15af281` (557 commits) on the
`upstream-sync` branch. Upstream removed RxJava throughout, so all three
Thwallet kit forks were rebased onto the coroutine-based upstream kits and
re-pinned (see the sections above).

Decisions recorded by the maintainer on 2026-11-14:

- **Native THORChain swaps stay.** Upstream deleted its native THORChain and
  Maya providers and now quotes both through its own USwap backend. Thwallet
  keeps `ThorChainProvider`/`BaseThorChainProvider` (with upstream's last
  memo-destination validation merged in), restores the `ChainPlugin.swapProviders()`
  hook upstream removed, and omits the `USwapProvider(UProvider.ThorChain)`
  registry entry so THORChain is quoted only directly, with no wallet
  affiliate. Maya, 1inch, Uniswap and Stellar follow upstream through USwap.
  A THORkit backend is expected to replace this path later.
- **XRP follows upstream.** Upstream's `walletkit-chain-xrp` (persisted UID
  `xrp`, `xrpKit`, issued-token support) is adopted. Thwallet's own
  `xrp-support` branch (`ripple|native`, hand-written codec) is superseded and
  must not be merged. iOS adopted the same upstream `xrp` identifier on its
  own `upstream-sync` branch on 2026-11-15, so the identifier is equal on both
  platforms.
- **Open parity items from the iOS synchronization** (see the iOS repository's
  `docs/UPSTREAM_SYNC.md`): iOS applies strict WalletConnect EVM request
  parsing; Android has not been compared rule by rule.
- **ZEC destination guard (parity with iOS).** The native THORChain provider
  refuses a ZEC output whose destination is not transparent (`t1`/`t3`) before
  requesting the confirmation quote (`BaseThorChainProvider.validateDestination`,
  `SwapError.TransparentZcashRequired`, `ThorChainZcashDestinationTest`).
- **Upstream's `AGENTS.md` is not adopted**; Thwallet's own file is kept.

Upstream's server-published route score is keyed by provider id, so the native
`thorchain` provider shows no route score unless the backend lists that id.

## August 2026 synchronization baseline

Thwallet merged upstream `master` through `1f50b1fb8`. Debug assembly and the
complete unit-test suite pass, including the zero-affiliate guard. App lint and
the THORChain plugin lint also pass. Root `lint` still fails in unchanged
upstream code: `components:chartview` has eight API-level findings and the new
standalone `walletkit` module reports inherited permission/resource findings.
Do not describe the repository as fully lint-green until upstream's module
baseline is repaired or intentionally baselined.

Relevant source:

- `walletkit-chain-thorchain/src/main/java/io/horizontalsystems/walletkit/modules/multiswap/providers/ThorChainProvider.kt`
- `walletkit-chain-thorchain/src/main/java/io/horizontalsystems/walletkit/modules/multiswap/providers/BaseThorChainProvider.kt`
- `walletkit-chain-thorchain/src/main/java/io/horizontalsystems/walletkit/core/adapters/ThorchainAdapter.kt`
- `walletkit-chain-thorchain/src/test/java/io/horizontalsystems/walletkit/modules/multiswap/providers/ThorChainAffiliatePolicyTest.kt`

## Progressive disclosure

Start with the shared THORChain workspace [project page](../../knowledge/projects/thwallet.md),
then the [frontend/app-layer workstream](../../knowledge/workstreams/frontends-and-app-layer.md).
Open only the relevant section of the [shared reference base](../../knowledge/reference-base.md)
when a cross-project source or API reference is needed.
