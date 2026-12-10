# Thwallet Agent Notes

## Project identity

- This checkout owns the Android Thwallet product line.
- It is a public GitHub fork of `horizontalsystems/unstoppable-wallet-android`.
- `origin` is `https://github.com/erebuskaimoros/Thwallet.git` and is the only
  push target.
- `upstream` is fetch-only. Never push to Horizontal Systems.
- Preserve the MIT license, upstream Git history, and attribution.
- Thwallet is independent and must not claim official THORChain, Nine Realms,
  or Horizontal Systems endorsement.

## Cross-platform parity

- Thwallet has two first-class products: this Android repository and the iOS
  repository at `https://github.com/erebuskaimoros/Thwallet-iOS`.
- Scope blockchain, protocol, swap, and wallet-format changes for both Android
  and iOS by default. "Complete" means both implementations are tested and
  pushed, unless an intentional platform exception is recorded in both
  repositories.
- Keep persisted chain/token identifiers, derivation paths, address policies,
  quote validation, fee rules, and user-visible safety behavior equivalent
  across platforms. Platform-native implementations do not need identical
  internal structure.
- Review upstream changes for cross-platform impact and record temporary parity
  gaps explicitly; do not let one platform silently become the reference
  implementation for the other.

## Product policy

- Direct THORChain swaps must not charge a wallet affiliate fee.
- `walletkit-chain-thorchain`'s `ThorChainProvider` must supply null values for
  both `affiliate` and `affiliateBps`; Retrofit then omits both quote parameters
  and THORChain builds a fee-free memo.
- Keep `ThorChainAffiliatePolicyTest` green. Treat any upstream change that
  reintroduces either parameter as a release blocker.
- Do not describe swaps as entirely fee-free: network, liquidity, outbound,
  slip, and gas costs still apply.
- Other swap providers are outside this narrow policy until they are audited
  and explicitly brought into scope.

## Security and releases

- Treat changes to key derivation, seed storage, signing, transaction assembly,
  destination addresses, quote validation, and dependency sources as
  security-critical.
- Never commit mnemonics, private keys, signing stores, credentials, or live
  service secrets.
- Inherited GitHub release and deployment workflows target upstream-owned
  services. Keep GitHub Actions disabled until Thwallet-owned CI and secrets are
  configured.
- Do not publish an APK or app-store bundle before the package ID, deep links,
  service endpoints, branding, signing identity, privacy policy, and
  reproducible-build process are independently reviewed.

## Build and test

Use JDK 17 and the checked-in Gradle wrapper. On macOS where
`/usr/libexec/java_home -v 17` falls back to Java 8, set Homebrew OpenJDK 17
explicitly; in isolated worktrees or kit forks without `local.properties`, also
set `ANDROID_HOME`.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
./gradlew :app:assembleBaseDebug
./gradlew :app:testBaseDebugUnitTest
./gradlew test
./gradlew lint
```

- Prefer `:app:testBaseDebugUnitTest` (or `:app:testFdroidDebugUnitTest`) over
  ambiguous `:app:testDebugUnitTest` across build flavors.
- Serialize Gradle invocations per worktree (do not run overlapping Gradle
  builds against the same module build directories).
- Unit tests live under each module's `src/test/` tree.
- Instrumentation tests live under each Android module's `src/androidTest/` tree.
- Prefer Kotlin coroutines and Flow for new reactive code.
- Prefer `uiv3/` for new Compose components.
- Use imperative commit messages without type prefixes; keep the summary at or
  below 60 characters.

## Shell safety

- In zsh snippets, do not use `path` or `status` as local variable names. They
  are special shell parameters; use task-specific names such as `target_path`
  or `http_code` instead.

## Upstream synchronization

1. Fetch `upstream` and inspect its changes before merging or rebasing.
2. Re-run the affiliate-policy test and inspect every THORChain quote/memo path.
3. Review wallet/security changes separately from UI or translation changes.
4. Record material architecture or policy changes in `knowledge/README.md` and
   the shared THORChain workspace wiki.
