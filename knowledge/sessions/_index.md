# Session Index

## Recent Sessions

| Session | Focus | Summary | Record |
|---------|-------|---------|--------|
| 2026-12-11 #1 | Cosmos Hub (GAIA) support & Astra review hardening | Forked `thorchain-kit-android` & `ThorChainKit.Swift`, added `BlockchainType.Cosmos` to MarketKit forks, wired full `GAIA.ATOM` wallet & THORChain v3 swap parity across Android & iOS, and fixed all agreed `gpt-6.2-astra` (`high`) review findings. | [Session 1](2026-12-11/session-1.md) |
| 2026-12-10 #2 | TRON/SOL/XRP & ZEC memoless sells | Closed TRON, SOL, and XRP `THORCHAIN` sell gaps and enabled ZEC-only `THORCHAIN_MEMOLESS` with exact zatoshi & protobuf/tx security validation on Android and iOS. | [Session 2](2026-12-10/session-2.md) |
| 2026-12-10 #1 | THORChain v3 aggregator & upstream mining | Migrated Android & iOS to `api.thorchain.org/v3` (incl. active THORChain swaps), imported local v3 key, and mined high-value 0.54.0 fixes across apps and 6 forked kits. | [Session 1](2026-12-10/session-1.md) |
| 2026-11-14 #1 | November upstream synchronization | Merged 557 upstream commits on `upstream-sync`, keeping the native THORChain provider and adopting upstream XRP. | [Session 1](2026-11-14/session-1.md) |
| 2026-08-15 #1 | Six-chain EVM expansion | Added and verified six EVM mainnets across wallet, signing, fee, and provider paths. | [Session 1](2026-08-15/session-1.md) |

## Current Work In Progress

- Both `Wallet` and `Wallet-iOS` `upstream-sync` branches now include the
  THORChain Swap API v3 migration, TRON/SOL/XRP/ZEC-memoless parity, and full
  Cosmos Hub (`GAIA.ATOM`) support backed by pinned `MarketKit` and
  `ThorChainKit` forks. Remaining before merging into `master`: run iOS Xcode
  26.4 CI (`ci.yml`, plus `refresh_package_resolved` if needed), verify JitPack
  builds for the newly pinned Android kits (`market-kit-android` `9ef0357`,
  `thorchain-kit-android` `5ba4d5a`), bump remaining Session 1 EVM/Bitcoin kit
  pins + deferred follow-ups, smoke-test live `/v3` swaps (incl. `GAIA.ATOM`,
  `TRON`, `SOL`, `XRP`, `ZEC`), and complete release/device verification.
- Pre-existing native THORChain ZEC-destination guard edits on
  `BaseThorChainProvider.kt` / `ThorChainZcashDestinationTest.kt` remain
  unstaged locally; Android also still needs comparing against iOS's
  WalletConnect EVM parsing rules.
