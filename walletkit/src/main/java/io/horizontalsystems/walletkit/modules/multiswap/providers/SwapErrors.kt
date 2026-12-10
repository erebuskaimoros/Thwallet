package io.horizontalsystems.walletkit.modules.multiswap.providers

import io.horizontalsystems.walletkit.R
import io.horizontalsystems.walletkit.core.providers.Translator

sealed class SwapError : Exception() {
    class NoDestinationAddress : SwapError()

    // The route pays ZEC only to a transparent (t-) address and was given another kind.
    class TransparentZcashRequired : SwapError() {
        override val message: String
            get() = Translator.getString(R.string.Swap_RecipientAddress_TransparentZcashRequired)
    }

    // The server refused the source, destination, or refund address with `403 addressBlacklisted`.
    class AddressBlacklisted(val serverMessage: String? = null) : SwapError() {
        override val message: String
            get() = serverMessage?.takeIf { it.isNotBlank() }
                ?: Translator.getString(R.string.Send_Address_ErrorMessage_BlacklistDetected_Description)
    }
}
