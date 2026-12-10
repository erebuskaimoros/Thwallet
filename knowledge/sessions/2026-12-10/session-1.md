# Session 1 - THORChain Swap API v3 Migration & Upstream 0.54.0 Mining

> Date: 2026-12-10
> Focus: Migrate Android and iOS swap backends to `https://api.thorchain.org/v3`, route active THORChain swaps through `/v3`, import local v3 API key blindly, and mine high-value `upstream/develop` & kit fixes across all 8 repos.

## Summary

Migrated both Android (`Wallet`) and iOS (`Wallet-iOS`) from Unstoppable's `swap-api.unstoppable.money/v3` backend to THORChain's official Swap API v3 (`https://api.thorchain.org/v3`, `thorchain/client/aggregator!4`), switched all 13 active swap providers (including `THORCHAIN`) onto `/v3`, and added direct THORNode `GET /thorchain/tx/status/{hash}` tracking for pre-migration direct THORChain records. In the same pass, blindly imported the BooneTools v3 `X-API-Key` into gitignored local configs and mined high-value `upstream/develop` (`0.54.0` line) and upstream kit bugfixes across both apps and all 6 forked kit repositories (`ethereum-kit-android`, `bitcoin-kit-android`, `market-kit-android`, `EvmKit.Swift`, `BitcoinCore.Swift`, `MarketKit.Swift`).

## Papercuts

- Resolved (Wallet, 8):
  - `pc-20260817-235149-347c75` (verified `bitcoin-kit-android` `upstream` push URL is `DISABLED`)
  - `pc-20260819-003640-112589`, `pc-20260817-234204-0e908a`, `pc-20260817-212212-2687f3`, `pc-20260817-180214-ae04f2` (documented explicit `JAVA_HOME=/opt/homebrew/opt/openjdk@17` in `Wallet/AGENTS.md`)
  - `pc-20260817-233731-ef3326` (documented `:app:testBaseDebugUnitTest` / `:app:testFdroidDebugUnitTest` in `Wallet/AGENTS.md`)
  - `pc-20260817-182426-5e0fb6`, `pc-20260817-164236-14bb6d` (documented `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools` for isolated worktrees/forks in `Wallet/AGENTS.md`)
- Resolved (Wallet-iOS, 3):
  - `pc-20260819-011953-159c76` (documented explicit `-R erebuskaimoros/Thwallet-iOS` for `gh workflow run` in `Wallet-iOS/AGENTS.md`)
  - `pc-20260819-003723-50829f`, `pc-20260817-204043-aee9cd` (documented CI-backed Xcode verification path and removed stale `swift test --package-path packages/WalletCore` in `Wallet-iOS/AGENTS.md`)
- Deferred: Remaining toolchain/infrastructure entries (19 in `Wallet`, 13 in `Wallet-iOS`, 10 across kits — missing local `Xcode.app`, SwiftPM macOS 10.13 manifests, Kotlin incremental compilation, AGP lint UAST hang, parallel Gradle isolation, JitPack 429, xcresult upload, etc.).
- Remaining open: 19 (`Wallet`), 13 (`Wallet-iOS`), 10 (forked kits).

## Work Done

- **TC Aggregator v3 migration (`Wallet` & `Wallet-iOS`):**
  - Defaulted debug/dev and release/prod swap base URLs to `https://api.thorchain.org/v3` with untracked local `X-API-Key` configuration (`THORCHAIN_AGGREGATOR_API_KEY` in `Wallet/local.properties`, `USWAP_API_KEY` in `Wallet-iOS/.../Config.xcconfig`), removing hardcoded upstream Unstoppable API keys.
  - Shared API clients, batched `POST /v3/rate` by `(sellAsset, buyAsset, chainId)`, removed 20s quote-screen `/v3/rate` polling (keeping confirmation `/v3/preview` refresh), propagated `X-Session-Id`, added `429 Retry-After` + `502`/`503`/`504` backoff, idempotent `/v3/commit` retry (`409 in_progress` / `502`), and cache versioning / GRDB migration.
  - Enabled all 13 active providers (`THORCHAIN`, `MAYACHAIN`, `NEAR`, `LIFI`, `CIRCLE`, `JUPITER`, `ONEINCH`, `BARTER`, `UNISWAP`, `PANCAKESWAP_API`, `STELLAR_DEX`, `AXELAR_ITS`, `HOUDINI_PRIVATE`), retired removed Unstoppable providers into history maps, disabled `NEAR_CONFIDENTIAL` PrivateSend gracefully until an exact-output `privacy: "basic"` provider exists, removed `/v3/check-addresses` & `/v3/track/{thorchain,evm}`, wired `403 addressBlacklisted`, enforced strict `POST /v3/track { uuid, inboundTxHash? }` + `"committing"`/`action_required` + 6 `PauseReason`s + 60s poll interval, enforced route-level ZEC `addressRules` & transparent/TEX fallback, honored transfer `execution.amount`, fixed `execution.chain` code mapping, and enforced DOGE P2PKH-only UTXO filtering.
  - Hardened `thorchain_deposit` with sell-chain allowlists, `requireVaultDeposit`, memo-destination validation (incl. `tex1`/`TEX1`), iOS EVM `depositWithExpiry` calldata validation, and `ThorNodeSwapTracker` (`GET /thorchain/tx/status/{hash}`) for pre-migration direct THORChain swaps; kept `ThorChainProvider`/`ThorChainMultiSwapProvider` and `ThorChainAffiliatePolicyTest(s)` intact.
- **Blind API key import:** Loaded BooneTools' key over SSH without printing it, confirmed `200 OK` with all 14 providers on `https://api.thorchain.org/v3/providers`, and wrote it to gitignored `Wallet/local.properties` and `Wallet-iOS/.../Config.xcconfig` (`0600`).
- **Upstream `0.54.0` (`develop`) & 6-kit mining:**
  - Android `Wallet`: deep-link amount/traversal/opaque-URI guards, uncertain-broadcast swap/send lock & strict txid confirmation, Zcash multi-tx transfer safety & server failover, priority swap fees + EIP-1559 `baseFee * 1.25 + tip`, targeted v3 swap hygiene (`expectedSellAmount`, `quotationGeneration`, lowercase EVM catalog keys, tolerant `/v3/providers` parsing, preview 400 address error surfacing, `X-Session-Id` rotation), launch privacy fix #10014 (`isInUseAtStartup`), eager `EthereumKit.init()`, crash/race fixes, Zcash endpoint URL/pinger & `LocalNetworkAccess`, app-side `HsApiKey` `X-API-Key`.
  - iOS `Wallet-iOS`: `ThorChainKitManager` `queue.sync` deadlock fix, account-scoped temporary swap destination cache, `ZanoNodeUrlValidator`, Android deep-link parity guards, `FeePriority` + legacy/BTC priority fees, `quoteGeneration` fence, strict preview execution parsing, `SwapLegsBuilder` `action_required` tx links, `SwapHistoryManager` account-switch/serialized sync, `freshCoinPrice`, Copy Raw Data, `@MainActor` sync race fixes, `ThorChainEndpointManager.hasEndpointChoice`, app/Widget/Intents `X-API-Key`, `Eip20AddressValidator`, and 5-file Merkle syncer hardening.
  - 6 Forked Kits: `ethereum-kit-android` (7 commits incl. `57bd0be`, `838f055`, per-endpoint RPC auth/`X-API-Key`, `UriFailover`), `bitcoin-kit-android` (Blockchair silent-404 + restore-robustness + cancellation/interrupt hardening + `HsApi` `X-API-Key`), `market-kit-android` (`X-API-Key`), `EvmKit.Swift` (7 commits incl. `2.10.2` poll/sync fixes, `Priority`, `RpcNode` pool, `X-API-Key`, Sepolia V2, `57bd0be` regex parity), `BitcoinCore.Swift` (Blockchair silent-404, `BlockchairRequestScheduler`, `BlockchairApiSyncer` lock/generation/re-entrant-retry fixes, initial-restore `stopHeight: nil`, fail-loud missing hashes, `HsToolKit 2.0.7`), `MarketKit.Swift` (`X-API-Key`).
- **Verification:**
  - Android `Wallet` (`--rerun-tasks`): **95 suites, 788 tests, 0 failures** + `compileBaseDebugKotlin` + `compileFdroidDebugKotlin` + `assembleBaseDebug` (`app-base-debug.apk`).
  - Android kits: `ethereum-kit-android` (`assembleDebug` + 43/43), `bitcoin-kit-android` (`assembleDebug` + `dogecoinkit` 93/93 + `litecoinkit` 2/2), `market-kit-android` (`assembleDebug test` 20/20).
  - iOS `Wallet-iOS`: **116/116** `.swift` files `swiftc -parse` clean, `plutil -lint` OK across `Info.plist` + 9 locales, compiler-grade static audit clean.
  - Swift kits: **35/35** `.swift` files `swiftc -parse` clean + static concurrency/availability audit clean.

## Discoveries

- `api.thorchain.org/v3` is built on the same `/v3` engine as Unstoppable's USwap, but removes `/v3/check-addresses`, `/v3/track/thorchain`, and `/v3/track/evm`, enforces a strict `{ uuid, inboundTxHash? }` `/v3/track` schema, enforces 60 req/min per-IP on `POST /v3/rate`, and uses `privacy: string[]` (`["none","basic"]`).
- Live THORNode probe confirmed `GET /thorchain/tx/status/0x<64hex>` silently returns `200 OK` with `inbound_observed.started: false`; clients must strip leading `0x`/`0X` (while preserving base58 case for Solana), always divide `Coin.amount` by `1e8` (ignoring `coin.decimals`), and never persist `BLANK_TX_ID` (`0000...0000`).
- Upstream `EvmKit.Swift` still had the `"unknown transaction type"` matching `"known transaction"` substring bug (`57bd0be`), and `BitcoinCore.Swift`'s `BlockchairApiSyncer.sync()` never set `syncing = true`; both were fixed in our Swift kit forks.
- Wholesale merges of `upstream/develop` should be avoided due to Unstoppable's 0.54 rebrand and iOS's pluggable-blockchains SPM extraction; targeted cherry-picking preserves Thwallet's structure cleanly.

## Files Changed

| File | Change |
|------|--------|
| `Wallet/` (`app/build.gradle.kts`, `walletkit/`, `walletkit-chain-*`, `AGENTS.md`, `knowledge/README.md`) | TC Aggregator v3 migration, active `u_THORCHAIN` routing, `ThorNodeSwapTracker`, mined upstream 0.54.0 fixes, tests, docs |
| `Wallet-iOS/` (`packages/WalletCore/`, `Unstoppable/`, `AGENTS.md`, `docs/UPSTREAM_SYNC.md`) | Cross-platform TC Aggregator v3 migration, active `THORCHAIN` routing, `ThorNodeSwapTracker`, mined upstream 0.54.0 fixes, tests, docs |
| `ethereum-kit-android/`, `bitcoin-kit-android/`, `market-kit-android/` | Upstream send failover, RPC auth/`X-API-Key`, and Blockchair silent-404/restore-robustness fixes + tests |
| `EvmKit.Swift/`, `BitcoinCore.Swift/`, `MarketKit.Swift/` | Upstream 2.10.2 sync/poll/priority-fee/RPC-pool/`X-API-Key` and Blockchair silent-404/restore-robustness fixes + tests |
| `../knowledge/projects/thwallet.md` | Shared THORChain workspace wiki updated with v3 migration and upstream mining summary (left uncommitted on root's unrelated `applayer-refactor` branch) |

## In Progress

- Pre-existing uncommitted native THORChain ZEC destination guard in `Wallet` (`BaseThorChainProvider.kt`, `ThorChainZcashDestinationTest.kt`) was preserved unstaged so this commit contains only session-owned paths.
- `Wallet/gradle/libs.versions.toml` and `Wallet-iOS` `Package.resolved` remain pinned to prior kit commits until the pushed kit SHAs are built/verified on JitPack & SwiftPM and the deferred kit-dependent app follow-ups are wired.
- Full iOS Xcode 26.4 build and `AppTests` execution awaits GitHub Actions CI (`ci.yml`) on `origin/upstream-sync`.

## Next Steps

- [ ] Trigger/verify iOS GitHub Actions CI (`gh workflow run ci.yml -R erebuskaimoros/Thwallet-iOS --ref upstream-sync`) and confirm `AppTests` pass.
- [ ] Bump `Wallet/gradle/libs.versions.toml` and `Wallet-iOS` `Package.resolved` (via CI `refresh_package_resolved`) to the newly pushed kit fork commits, then wire the deferred kit-dependent follow-ups (EIP-1559 `.high` priority, `.httpPool` `EvmSyncSource`/`TronKitManager`, `HsApi.apiKey`, Tron/Monero/Zano kit updates).
- [ ] Decide whether to commit or drop the pre-existing unstaged native `BaseThorChainProvider.kt` ZEC guard in `Wallet`, and smoke-test a live `api.thorchain.org/v3` swap once THORChain trading is unhalted.
