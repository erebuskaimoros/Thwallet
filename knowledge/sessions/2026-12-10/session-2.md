# Session 2 - TRON, SOL, XRP & ZEC Memoless THORChain Sell Parity

> Date: 2026-12-10
> Focus: Close all remaining THORChain `/v3` sell-side gaps (`TRON`, `SOL`, `XRP` on `THORCHAIN`, plus native `ZEC` via `THORCHAIN_MEMOLESS`) across Android (`Wallet`) and iOS (`Wallet-iOS`) with zero kit forks and independent security verification.

## Summary

Probed live `api.thorchain.org/v3/preview` payloads for `TRON`, `SOL`, `XRP`, and `ZEC` and implemented full cross-platform sell-side parity across both Android (`Wallet`) and iOS (`Wallet-iOS`) without any kit forks. All 12 supported external THORChain chains plus `THOR` (`THOR`, `BTC`, `ETH`, `BSC`, `AVAX`, `BASE`, `BCH`, `LTC`, `DOGE`, `TRON`, `SOL`, `XRP`, and `ZEC`) plus `XMR` now have full wallet and swap buy/sell coverage on both platforms, leaving only Cosmos Hub (`GAIA`) unsupported.

## Papercuts

- Resolved: None (all actionable documentation/setup entries were resolved in Session 1).
- Deferred: Existing 19 (`Wallet`) and 13 (`Wallet-iOS`) toolchain/infrastructure entries remain open (missing local Xcode.app, SwiftPM macOS 10.13 manifests, Kotlin incremental cache, AGP lint UAST hang, parallel Gradle isolation, JitPack 429, CI xcresult upload).
- Remaining open: 19 (`Wallet`), 13 (`Wallet-iOS`).

## Work Done

- **Live `api.thorchain.org/v3/preview` probe & Unstoppable ZEC audit:**
  - Confirmed live `TRON.TRX` (`TransferContract`) and `TRON.USDT` (direct TRC-20 `transfer()` `a9059cbb`, omitting `call_value`) carry the THORChain swap memo in top-level `raw_data.data` hex; `SOL.SOL` returns `delivery: { kind: "cosmos_memo" }` with **no `unsignedTx`**; `XRP.XRP` works without `sourceAddress`; `THORCHAIN_MEMOLESS` returns `200 OK` for `ZEC.ZEC -> BTC.BTC` with `stubDepositAddress` + `meta.thorchain.memoless`.
  - Confirmed upstream Unstoppable Wallet (`0.53.2` and `0.54.0`) supports ZEC wallet, ZEC buys, MayaChain ZEC sells (`shieldedMemoAddress`), and transfer-venue ZEC sells, and also lacks direct `THORCHAIN` ZEC sells (`OP_RETURN`/PSBT).
- **XRP `THORCHAIN` sells (Android & iOS, zero kit fork):**
  - Wired local `XrpKit.sendXrp(..., memo)` XRPL `Memos` (`SendTransactionData.Xrp.memo` + `SendTransactionServiceXrp` on Android; `ISendXrpAdapter` + `XrpAdapter`/`XrpTokenAdapter`/`XrpExecutable`/`XrpSwapFinalQuote`/`XrpSwapBroadcaster` on iOS).
  - Enforced native XRP only, classic untrimmed `r...` address check (refusing X-addresses with hidden tags), exact 1024-byte XRPL serialized `Memos` budget (`<= 999` UTF-8 bytes), and kept `transfer` strictly `destinationTag`-only.
- **SOL `THORCHAIN` sells (Android & iOS, zero kit fork):**
  - Added `ThorChainSolanaDeposit` on both platforms: local Legacy wire transaction builder (`SystemProgram.Transfer` + SPL Memo v2 `<= 566` UTF-8 bytes, refreshed with live blockhash by `SolanaKit` pre-signing) plus strict Legacy/V0 validator enforcing zero ALTs, single signer = `sourceAddress`, strict `accountKeys` allowlist, exact UTF-8 memo bytes (closing NFC/NFD smuggling), and `ComputeBudget` priority-fee cap (`<= 0.1 SOL`, paired `SetComputeUnitLimit` + `SetComputeUnitPrice`, closing `sol4k` fee-spoofing/drain vectors).
  - Added SOL/SPL balance + fee checks on Android `SendTransactionServiceSolana` for `WithRawTransaction`.
- **TRON `THORCHAIN` sells (Android & iOS, zero kit fork):**
  - Unblocked `.tron` on iOS `SwapProviderResolver.supportsThorChainDeposit`; added `ThorChainTronDeposit` on both platforms enforcing `SHA256(raw_data_hex) == txID`, explicit `visible == false`, 32-bit-tag-bounded zero-dep protobuf decoding + full JSON-vs-protobuf cross-checks (`ref_block_*`, `expiration`, `timestamp`, `fee_limit`, `Permission_id == 0`, empty `auths`/`scripts`, `raw_data.data` exact UTF-8 memo) across native TRX (`TransferContract`), live TRC-20 direct `transfer()` (`a9059cbb`), and router `depositWithExpiry` (`44bc937b`).
  - Android: added `TronRawTransactionBroadcaster` preserving `raw_data.data` on broadcast (`tron-kit-android` `RawData` DTO omits `data`) with HTTP redirects disabled (preventing `TRON-PRO-API-KEY` leak) and added TRC-20 balance check in `SendTransactionServiceTron`.
  - iOS: normalized omitted `call_value` to `0` on a fee-estimation copy only (preserving verbatim broadcast JSON), added TRC-20 balance check in `USwapTronFinalQuoteBuilder`, and cleared `transferIntent` on `.thorchainDeposit`.
- **ZEC-only `THORCHAIN_MEMOLESS` sells (Android & iOS):**
  - Registered `THORCHAIN_MEMOLESS` (`u_THORCHAIN_MEMOLESS` / `USwapProviderInfo.thorChainMemoless`, `"THORChain Memoless"`, `acceptsUnifiedZcashRefund = false`) strictly for native ZEC sells so it never duplicates `THORCHAIN` on non-ZEC swaps; removed from retired lists; wired transparent `t1...` `refundAddress` + `sourceAddress = null` and `thorchain.net` explorer links.
  - Hardened exact `1e-8` zatoshi precision on both platforms: refuses any preview `execution`, unconditionally requires `commit.execution` with explicit `execution.amount`, matching `execution.chain == "ZEC"`, `attachment == nil` (rejecting malformed non-null JSON attachments), accepts harmless trailing zeros (`"5.000000000"`, `"4.999123450"`), and rejects genuine sub-zatoshi dust (`> 8` significant decimals).
  - Android: replaced Zodl's 6-decimal default `convertZatoshiToZec()` in `SendTransactionServiceZcash` with explicit 8 decimals and added `ZcashAdapter.exactZatoshi` + plain `<= 8`-decimal ZIP-321 formatting.
  - iOS: hardened `parseDecimal` / `decimalTransform` (rejecting `CFBoolean` and trailing junk), added 128-bit `ZcashSendService.exactZatoshi(from:)` and direct `sendProposal(zatoshi:address:memo:)` calling `synchronizer.proposeTransfer` with exact `Zatoshi(Int64)`.
- **Independent Verification:**
  - Android (`--rerun-tasks`): **644 unit tests** across `:walletkit`, `:walletkit-chain-thorchain`, `:walletkit-chain-tron`, `:walletkit-chain-solana`, `:walletkit-chain-xrp`, `:app` + `:app:assembleBaseDebug` for TRON/SOL/XRP, followed by **84 suites, 757 unit tests (0 failures)** across `:walletkit`, `:walletkit-chain-thorchain`, `:walletkit-chain-zcash`, `:app` + `baseDebug`/`fdroidDebug` Kotlin compile for `THORCHAIN_MEMOLESS`.
  - iOS: `swiftc -parse` **0 errors** across all **28** modified/new `.swift` files, `MemberImportVisibility` typecheck + pinned SDK signature verification (`TronKit@1.5.2`, `SolanaKit@1.1.0`, `XrpKit@1.0.1`, `zodl-swift-wallet-sdk@7.0.0-hs.2`), and standalone Swift 6.3 adversarial runtime verification (including 32-bit tag truncation PoCs, SOL `ComputeBudget` cap, NFC/NFD memo bytes, and an exhaustive 100,000/100,000 5-digit memoless reference sweep).

## Discoveries

- `tron-kit-android:4033245`'s `RawData` DTO drops `raw_data.data` on broadcast while `Signer.sign` signs `raw_data_hex` (which holds protobuf field 10 `data`), and live `api.thorchain.org/v3` puts THORChain's swap memo in `raw_data.data` for both `TRON.TRX` and `TRON.USDT`.
- Java-Tron fullnodes run Java protobuf `CodedInputStream.readRawVarint32()`, which truncates >32-bit varint tags — protobuf validators must enforce `tag <= UInt32.max` to prevent tag-truncation smuggling.
- `sol4k:0.5.16`'s `computeBudget()` returns `BigDecimal.ZERO` when `computeBudgetInstructions.size != 2` and decodes `SetComputeUnitPrice` as signed `Long`; pairing `SetComputeUnitLimit` with `SetComputeUnitPrice` and capping total priority fee `<= 0.1 SOL` closes priority-fee spoofing/drain vectors.
- Swift `String ==` treats Unicode NFD and NFC as equal even when signed UTF-8 bytes differ; memo validators must compare exact UTF-8 byte sequences.
- Zodl Android SDK's default `convertZatoshiToZec()` formats to 6 decimals (`HALF_EVEN`), and `BigDecimal.scale()` without `stripTrailingZeros()` rejects harmless `"5.000000000"` while ZIP-321 rejects >8 decimal digits; normalizing via `stripTrailingZeros().toPlainString()` satisfies both exact zatoshi safety and ZIP-321 grammar.

## Files Changed

| File | Change |
|------|--------|
| `Wallet/` (`walletkit/`, `walletkit-chain-tron/`, `walletkit-chain-solana/`, `walletkit-chain-xrp/`, `walletkit-chain-zcash/`, `knowledge/README.md`, `knowledge/sessions/`) | TRON/SOL/XRP `THORCHAIN` sells, ZEC-only `THORCHAIN_MEMOLESS`, exact zatoshi & security hardening, tests, docs |
| `Wallet-iOS/` (`packages/WalletCore/`, `Unstoppable/Tests/`, `docs/UPSTREAM_SYNC.md`) | Cross-platform TRON/SOL/XRP `THORCHAIN` sells, ZEC-only `THORCHAIN_MEMOLESS`, exact zatoshi & security hardening, tests, docs |
| `../knowledge/projects/thwallet.md` | Shared THORChain workspace wiki updated (left uncommitted on root's unrelated `applayer-refactor` branch) |

## In Progress

- Pre-existing uncommitted native THORChain ZEC destination guard in `Wallet` (`BaseThorChainProvider.kt`, `ThorChainZcashDestinationTest.kt`) remains unstaged locally.
- Full iOS Xcode 26.4 build and `AppTests` execution awaits GitHub Actions CI (`ci.yml`) on `origin/upstream-sync`.
- Kit pin bumps (`Wallet/gradle/libs.versions.toml` and `Wallet-iOS` `Package.resolved`) to Session 1's pushed kit commits remain queued with the deferred kit-dependent follow-ups.

## Next Steps

- [ ] Trigger/verify iOS GitHub Actions CI (`gh workflow run ci.yml -R erebuskaimoros/Thwallet-iOS --ref upstream-sync`) to execute the Xcode 26.4 build and `AppTests` suite (including `ThorChainSellChainsTests` and `ThorChainAggregatorV3Tests`).
- [ ] Bump `Wallet/gradle/libs.versions.toml` and `Wallet-iOS` `Package.resolved` (via CI `refresh_package_resolved`) to the pushed Session 1 kit commits and wire deferred kit-dependent follow-ups.
- [ ] Smoke-test live `TRON`, `SOL`, `XRP`, and ZEC `THORCHAIN_MEMOLESS` swaps on device once ready.
