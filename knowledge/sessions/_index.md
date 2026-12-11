# Session Index

## Recent Sessions

| Session | Focus | Summary | Record |
|---------|-------|---------|--------|
| 2026-12-10 #2 | TRON/SOL/XRP & ZEC memoless sells | Closed TRON, SOL, and XRP `THORCHAIN` sell gaps and enabled ZEC-only `THORCHAIN_MEMOLESS` with exact zatoshi & protobuf/tx security validation on Android and iOS. | [Session 2](2026-12-10/session-2.md) |
| 2026-12-10 #1 | THORChain v3 aggregator & upstream mining | Migrated Android & iOS to `api.thorchain.org/v3` (incl. active THORChain swaps), imported local v3 key, and mined high-value 0.54.0 fixes across apps and 6 forked kits. | [Session 1](2026-12-10/session-1.md) |
| 2026-11-14 #1 | November upstream synchronization | Merged 557 upstream commits on `upstream-sync`, keeping the native THORChain provider and adopting upstream XRP. | [Session 1](2026-11-14/session-1.md) |
| 2026-08-15 #1 | Six-chain EVM expansion | Added and verified six EVM mainnets across wallet, signing, fee, and provider paths. | [Session 1](2026-08-15/session-1.md) |

## Current Work In Progress

- Both `Wallet` and `Wallet-iOS` `upstream-sync` branches plus all 6 forked kit
  branches carry the THORChain Swap API v3 migration and mined upstream 0.54.0
  fixes. Remaining before bumping kit pins and merging into `master`: run iOS
  Xcode 26.4 CI (`ci.yml`), verify JitPack builds for the updated Android kits,
  bump `libs.versions.toml` / `Package.resolved` + deferred kit-dependent
  follow-ups, smoke-test live `/v3` swaps, and complete clean/release/device
  verification.
- Pre-existing native THORChain ZEC-destination guard edits on
  `BaseThorChainProvider.kt` / `ThorChainZcashDestinationTest.kt` remain
  unstaged locally; Android also still needs comparing against iOS's
  WalletConnect EVM parsing rules.
