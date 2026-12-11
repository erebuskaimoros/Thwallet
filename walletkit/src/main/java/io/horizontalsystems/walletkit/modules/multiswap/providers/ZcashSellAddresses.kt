package io.horizontalsystems.walletkit.modules.multiswap.providers

/**
 * The addresses a ZEC sell names to an aggregator provider in `/v3/preview`.
 *
 * Route-level `addressRules` from `/v3/rate` (or a `400 { message, field, addressRules }`
 * refusal) takes precedence whenever present. When absent, falls back to the static provider
 * policy ([UProvider.acceptsUnifiedZcashRefund]): transparent refund with no source address,
 * or the shielded-only unified address as both refund and source.
 */
internal data class ZcashSellAddresses(val refund: String, val source: String?) {

    companion object {
        /**
         * [shieldedOnlyAddress] is asked only when the route or provider accepts a unified
         * address; it must not fall back to an address with a transparent receiver.
         */
        suspend fun resolve(
            provider: UProvider,
            transparentAddress: suspend () -> String,
            shieldedOnlyAddress: suspend () -> String,
            addressRules: UnstoppableAPI.Response.AddressRules? = null,
        ): ZcashSellAddresses {
            // THORChain Memoless is a transfer provider that refunds ZEC to transparent/TEX only
            // and never needs `sourceAddress` on `/v3/preview` (Zodl spends from the shielded
            // pool, and live `/v3/preview` succeeds with transparent `refundAddress` and no
            // `sourceAddress` even when `/v3/rate` includes `addressRules.source`).
            if (provider == UProvider.ThorChainMemoless) {
                return ZcashSellAddresses(refund = transparentAddress(), source = null)
            }

            if (addressRules != null && (addressRules.refund != null || addressRules.source != null)) {
                var cachedTransparent: String? = null
                var cachedShielded: String? = null

                suspend fun getTransparent(): String = cachedTransparent ?: transparentAddress().also { cachedTransparent = it }
                suspend fun getShielded(): String = cachedShielded ?: shieldedOnlyAddress().also { cachedShielded = it }

                val refundRule = addressRules.refund
                val refundAllowsUnified = refundRule?.allowsUnified ?: provider.acceptsUnifiedZcashRefund
                val refund = if (refundAllowsUnified) getShielded() else getTransparent()

                val sourceRule = addressRules.source
                val source = when {
                    sourceRule == null -> if (refundAllowsUnified) refund else null
                    sourceRule.sameAsRefund == true -> refund
                    sourceRule.allowsUnified -> getShielded()
                    sourceRule.transparent == true || sourceRule.tex == true -> getTransparent()
                    else -> null
                }

                return ZcashSellAddresses(refund = refund, source = source)
            }

            if (!provider.acceptsUnifiedZcashRefund) {
                return ZcashSellAddresses(refund = transparentAddress(), source = null)
            }
            val address = shieldedOnlyAddress()
            return ZcashSellAddresses(refund = address, source = address)
        }

        private val TRANSPARENT_OR_TEX_RULE = UnstoppableAPI.Response.AddressRule(
            unified = null,
            transparent = true,
            tex = true,
        )

        /**
         * Resolves the effective ZEC destination rule for [provider] when a route may omit
         * `addressRules.destination`:
         * - [UProvider.ThorChain] and [UProvider.ThorChainMemoless] NEVER deliver shielded/unified
         *   ZEC: even if [serverRule] is omitted (or claims `unified`), enforce transparent
         *   (`t1`/`t3`) / TEX (`tex1`), while still honoring stricter non-unified server
         *   constraints (e.g. `tex = false`).
         * - For other providers, [serverRule] takes precedence when present; when absent and
         *   [fallbackAllowsUnified] is `false`, enforce transparent/TEX (`t1`/`t3`/`tex1`).
         */
        fun effectiveDestinationRule(
            provider: UProvider,
            serverRule: UnstoppableAPI.Response.AddressRule?,
            fallbackAllowsUnified: Boolean,
        ): UnstoppableAPI.Response.AddressRule? {
            if (provider == UProvider.ThorChain || provider == UProvider.ThorChainMemoless) {
                return if (serverRule != null && !serverRule.allowsUnified) {
                    serverRule
                } else {
                    TRANSPARENT_OR_TEX_RULE
                }
            }
            if (serverRule != null) return serverRule
            return if (fallbackAllowsUnified) null else TRANSPARENT_OR_TEX_RULE
        }

        /**
         * Returns whether [destination] satisfies a route's `addressRules.destination`.
         * When the rule forbids unified addresses, only transparent (`t1`/`t3`) — and `tex1`
         * when `rule.tex == true` — are admitted.
         */
        fun isAllowedDestination(
            destination: String,
            rule: UnstoppableAPI.Response.AddressRule?,
        ): Boolean {
            if (rule == null || rule.allowsUnified) return true

            val isTransparent = destination.startsWith("t1") || destination.startsWith("t3")
            // ZIP-320 TEX addresses use bech32m: all-lowercase (`tex1...`) and all-uppercase
            // (`TEX1...`, e.g. QR codes) are valid; mixed case (`Tex1...`) is invalid.
            val isSingleCase = destination == destination.lowercase() || destination == destination.uppercase()
            val isTex = rule.tex == true && destination.startsWith("tex1", ignoreCase = true) && isSingleCase
            return isTransparent || isTex
        }

        /**
         * Validates a ZEC destination address against a route's `addressRules.destination`,
         * throwing [SwapError.TransparentZcashRequired] when the rule forbids unified addresses
         * and [destination] is neither transparent (`t1`/`t3`) nor an allowed `tex1` address.
         */
        fun validateDestination(
            destination: String,
            rule: UnstoppableAPI.Response.AddressRule?,
        ) {
            if (!isAllowedDestination(destination, rule)) {
                throw SwapError.TransparentZcashRequired()
            }
        }
    }
}
