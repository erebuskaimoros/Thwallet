# Session 1 - Cosmos Hub (GAIA / ATOM) Support & Cross-Platform Security Hardening

> Date: 2026-12-11
> Focus: Add native Cosmos Hub (`cosmoshub-4`, `GAIA.ATOM`) wallet and THORChain v3 swap support across Android (`Wallet`) and iOS (`Wallet-iOS`) by forking `thorchain-kit-android` and `ThorChainKit.Swift` alongside `MarketKit` forks, then harden both platforms based on independent internal + `gpt-6.2-astra` (`high`) code reviews.

## Summary

Forked `horizontalsystems/thorchain-kit-android` and `horizontalsystems/ThorChainKit.Swift` under `erebuskaimoros`, added `BlockchainType.Cosmos` (`uid = "cosmos"`, `decimals = 6`) to `market-kit-android` and `MarketKit.Swift`, and wired full Cosmos Hub (`GAIA.ATOM`) wallet and THORChain v3 swap (buy, sell, and `.transfer`) parity across both Android (`Wallet`) and iOS (`Wallet-iOS`). Followed implementation with independent security audits and two parallel read-only `codex exec` reviews on `gpt-6.2-astra` (`high`), fixing all agreed security, confirmation, fee-pinning, multisig, `MaybeSent`, and CI compile findings across all 6 repos. Thwallet now covers all 13 external THORChain chains (`BTC`, `ETH`, `BSC`, `AVAX`, `BASE`, `BCH`, `LTC`, `DOGE`, `TRON`, `SOL`, `XRP`, `ZEC`, `GAIA`) plus native `THOR` (`RUNE` + secured assets) and `XMR` on both Android and iOS.

## Papercuts

- Resolved: None (unchanged from 2026-12-10 #2; no new small/safe entries).
- Deferred: Existing 19 (`Wallet`) and 13 (`Wallet-iOS`) toolchain/infrastructure entries remain open (missing local Xcode.app, SwiftPM macOS 10.13 manifests, Kotlin incremental cache, AGP lint UAST hang, parallel Gradle isolation, JitPack 429, CI xcresult upload).
- Remaining open: 19 (`Wallet`), 13 (`Wallet-iOS`).

## Work Done

- **Live GAIA probes & kit forks:**
  - Verified live `api.thorchain.org/v3/preview` for `GAIA.ATOM -> BTC.BTC` (`execution.method = "thorchain_deposit"`, `chain = "GAIA"`, `inboundAddress = "cosmos1..."`, `delivery.kind = "cosmos_memo"`).
  - Live-probed public `cosmoshub-4` REST + CometBFT RPC nodes (`PublicNode`, `Polkachu`, `Keplr`, `LavenderFive`), `/feemarket/v1/gas_prices`, `/cosmos/tx/v1beta1/txs`, and 7 live-verified `/cosmos.auth.v1beta1.ModuleAccount` addresses.
  - Forked `horizontalsystems/thorchain-kit-android` and `horizontalsystems/ThorChainKit.Swift` under `erebuskaimoros` (`upstream` pushurl `DISABLED`).
- **MarketKit forks (`market-kit-android` `9ef0357`, `MarketKit.Swift` `a91a596`):**
  - Added `BlockchainType.Cosmos` (`uid = "cosmos"`), normalized native `ATOM` to `6` decimals across initial dumps (`MarketDatabase` v19 / `CoinSyncer` v5) and live syncs, and added unit tests (`BlockchainTypeCosmosTest`, `ThwalletCosmosCatalogTests`).
- **Cosmos SDK kit extensions (`thorchain-kit-android` `b5503d7` → `0152067` → `5ba4d5a`, `ThorChainKit.Swift` `89a3f77` → `7cadf18` → `5d9bbc7`):**
  - Added `Network.CosmosMainnet` / `Network.Chain.cosmos` + `Network.cosmosMainnet` (SLIP-44 coin type `118`, `m/44'/118'/0'/0/0`, HRP `"cosmos"`, pinned `chainId = "cosmoshub-4"`, denom `"uatom"`, 6 decimals; golden `"abandon ... about"` derives `cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4` identically on both platforms).
  - Implemented standard `/cosmos.bank.v1beta1.MsgSend` (canonical lowercase Bech32 string addresses, `gas_limit = 200_000`, `AuthInfo.fee.amount` in `uatom`), blocked `MsgDeposit` across every layer, and enforced exact `uatom` denom on Cosmos.
  - Added bounded `/feemarket/v1/gas_prices` calculation (`ceil(price * 1.5 * 200_000)`, floor `1_500 uatom`, fallback `5_000 uatom`, ceiling `500_000 uatom` rejecting oversized gas prices to trigger failover/fallback), strict `@type` allowlist for `BaseAccount` + 5 standard Cosmos vesting wrappers, canonical unsigned decimal parsing, per-endpoint wrong-`chain_id` exclusion (Android), multisig recipient allowance (`requireSecp256k1PublicKey: false` on recipient classification, iOS), 7 pinned module-account guards (iOS), and Cosmos LCD history sync (`/cosmos/tx/v1beta1/txs`, dual-stream pagination, HTTP 429 failover, Bech32 query validation, `epoch > 0` timestamps, and strict out-of-range HTTP 400 checks).
- **App wiring & security hardening (`Wallet` `47e7b6965` → `39fe5cb05`, `Wallet-iOS` `e86b33bc3` → `6fc76cc4f`):**
  - Android: `CosmosChainPlugin`, `AccountType.CosmosAddress` (`"cosmos_address"`) with BIP-173 Bech32 validation/canonicalization in `BackupLocalModule`, Mintscan explorer URLs, Blockchain Settings / `ThorchainNetworkPage(BlockchainType.Cosmos)`, `CosmosChainPlugin.clearAccountData` calling `ThorchainKit.clear(...)`, `PossiblyAccepted` / `BroadcastAmbiguousError` → `MaybeSent` error classification across `THOR`/`MAYA`/`COSMOS`, `SwapConfirmViewModel` + `SendTransactionServiceThorchain` silent-refresh stale-quote race fix, Cosmos preview fee ceiling preserved across confirm and transfer-swap rebuilds, exact `toBigIntegerExact()` + transfer `execution.chain` & attachment-type validation, and `GAIA.ATOM` `THORCHAIN` buy/sell (excluded from `MAYACHAIN` and `THORCHAIN_MEMOLESS`).
  - iOS: `CosmosEndpointConfigurationProvider`, `cosmosKitManager` (held-token auto-enable suppressed on `.cosmos`), `AccountType.cosmosAddress` (`"cosmos_address"`), Mintscan explorer links, `ThorChainEndpointManager` `blockchainTypeId` backup scoping, `ThorChainSwapBroadcaster` exact base-unit fee pinning (`maxApprovedFee`) + confirming-account wallet resolution & account-switch guard, transfer-swap preview→commit→submit fee-ceiling preservation, `ThorChainPreSendHandler` fee-adjusted balance emission + `ThorChainSendHandler` `BigUInt` affordability check, `USwapThorChainFinalQuoteBuilder` strict canonical lowercase `cosmos1...` / `execution.chain` / `.transfer` handling, and fixed `USwapMultiSwapApi.Delivery` in `CosmosSupportTests.swift` plus missing `sessionId` default in `USwapMultiSwapApi.swift`.
- **Verification:**
  - `market-kit-android`: `:marketkit:testDebugUnitTest --rerun-tasks` passed; published to `mavenLocal()` (`9ef0357`).
  - `thorchain-kit-android`: **106/106** executed unit tests passed (0 failures, 12 env-gated live integration skipped); published to `mavenLocal()` (`5ba4d5a`).
  - `Wallet`: **644/644** unit tests passed (`:walletkit` 513, `:walletkit-chain-thorchain` 26 incl. `ThorChainAffiliatePolicyTest`, `:app` 105 incl. `ChainBehaviorParityTest`) + `:app:compileBaseDebugKotlin`, `:app:compileFdroidDebugKotlin`, `:app:assembleBaseDebug` green.
  - `ThorChainKit.Swift`: `swift build --target ThorChainKit` (0 errors, 0 warnings) + **76/76** executed unit tests across 8 suites on Swift 6.3.3 (`5d9bbc7`).
  - `Wallet-iOS`: 32 real unmodified `WalletCore` source files compiled and executed against real `MarketKit` (`a91a596`) + `ThorChainKit` (`5d9bbc7`), and literal unmodified `CosmosSupportTests.swift` type-checked (**0 errors, 0 warnings**) against Swift `Testing.framework` and emitted `WalletCore.swiftmodule`.
  - Docs updated: `Wallet/knowledge/README.md`, `Wallet-iOS/docs/UPSTREAM_SYNC.md`, `../knowledge/projects/thwallet.md` (root wiki left uncommitted on `applayer-refactor`).

## Discoveries

- `ThorChainKit.Swift` and `thorchain-kit-android` already shared ~80% of Cosmos SDK infrastructure (Bech32, `SIGN_MODE_DIRECT`, Cosmos REST/CometBFT reads, vesting codecs, multi-chain `Network` dispatch), making `CosmosMainnet` a clean extension alongside `MayaMainnet`.
- `MarketKit`'s bundled `initial_coins_list` and `Dumps/tokens.json` already contain `cosmos` / `ATOM`, but omit `decimals` (`null`), requiring explicit `decimals = 6` normalization in both `market-kit-android` and `MarketKit.Swift`.
- Adding async `refreshFee()` in Android's `SendTransactionServiceThorchain.setSendTransactionData` exposed a silent-refresh race in `SwapConfirmViewModel` (and transfer-swap fee-ceiling overwrite on both platforms) — caught and closed via `preparedTransactionData` tracking and preview-ceiling carry-through.
- Parallel read-only `codex exec` reviews on `gpt-6.2-astra` (`high`) also caught an iOS `AppTests` typo (`USwapMultiSwapApi.Execution.Delivery` → `USwapMultiSwapApi.Delivery`), an account-switch signer bug in `ThorChainSwapBroadcaster`, a pre-existing max-send fee-reserve bug in `ThorChainPreSendHandler`, Cosmos multisig recipient rejection in `CosmosQueryCodec`, and a missing `sessionId` default in `USwapMultiSwapApi.swift`.

## Files Changed

| File | Change |
|---|---|
| `market-kit-android/` (`9ef0357`) | `BlockchainType.Cosmos`, `decimals = 6` normalization, DB v19, unit tests |
| `MarketKit.Swift/` (`a91a596`) | `BlockchainType.cosmos`, `ThwalletCosmosCatalog`, `CoinSyncer` v5, unit tests |
| `thorchain-kit-android/` (`5ba4d5a`) | `Network.CosmosMainnet`, `/cosmos.bank.v1beta1.MsgSend`, bounded feemarket + fee pinning, vesting allowlist, per-endpoint `chain_id` exclusion, Cosmos LCD history + strict 400 paging, tests |
| `ThorChainKit.Swift/` (`5d9bbc7`) | `Network.Chain.cosmos` / `.cosmosMainnet`, `CosmosBankMsgSend.pb.swift`, bounded feemarket, 7 module guards, multisig recipients, exact `uatom` enforcement, Cosmos LCD history + strict 400 paging, tests |
| `Wallet/` (`47e7b6965`, `39fe5cb05`) | `CosmosChainPlugin`, `cosmos_address` watch/backup, `MaybeSent` classification, stale-quote & transfer fee-ceiling fixes, exact `toBigIntegerExact()`, `GAIA.ATOM` v3 swaps, `knowledge/README.md`, tests |
| `Wallet-iOS/` (`e86b33bc3`, `6fc76cc4f`) | `cosmosKitManager`, `CosmosEndpointConfigurationProvider`, `cosmos_address`, broadcaster fee pinning & account-switch guard, max-send reserve fix, `GAIA.ATOM` v3 swaps, `docs/UPSTREAM_SYNC.md`, tests |
| `../knowledge/projects/thwallet.md` | Updated shared THORChain workspace wiki (left uncommitted on root's unrelated `applayer-refactor` branch) |

## In Progress

- Full iOS Xcode 26.4 build and `AppTests` execution awaits GitHub Actions CI (`ci.yml`) on `origin/upstream-sync` (plus `refresh_package_resolved` if Xcode requires an updated `originHash` in `Package.resolved`).
- Pre-existing uncommitted native THORChain ZEC-destination guard in `Wallet` (`BaseThorChainProvider.kt`, `ThorChainZcashDestinationTest.kt`) remains unstaged locally.
- Deferred earlier kit pin bumps (`ethereum-kit-android`, `bitcoin-kit-android`, `EvmKit.Swift`, `BitcoinCore.Swift`) and optional whole-v3 inbound-vault / full swap-memo field verification remain queued for future sessions.

## Next Steps

- [ ] Trigger iOS GitHub Actions CI (`gh workflow run ci.yml -R erebuskaimoros/Thwallet-iOS --ref upstream-sync`) to verify Xcode 26.4 compilation and `AppTests` (including `CosmosSupportTests`, `ThorChainSellChainsTests`, and `ThorChainAggregatorV3Tests`).
- [ ] Verify JitPack artifact resolution for `com.github.erebuskaimoros:market-kit-android:9ef0357d62a9a54c2f945f873529dc6202137274` and `com.github.erebuskaimoros:thorchain-kit-android:5ba4d5a32c1e1cfa4f6eec8411a2e0b28f82411a` on a clean runner without `mavenLocal()`.
- [ ] Live device smoke test for native `ATOM` send/receive, Mintscan links, and `GAIA.ATOM <-> BTC.BTC` (plus TRON/SOL/XRP/ZEC memoless) THORChain v3 swaps on both Android and iOS.
