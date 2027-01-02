package io.horizontalsystems.walletkit.entities

import io.horizontalsystems.ethereumkit.models.Address
import io.horizontalsystems.ethereumkit.core.signer.Signer
import io.horizontalsystems.ethereumkit.models.Chain

fun AccountType.evmAddress(chain: Chain) = when (this) {
    // Metadata backups omit the share and imported chain overrides. A root-only
    // derivation could yield the wrong address, so wait for the verified local index.
    is AccountType.MpcVault -> if (isFastVault) null else runCatching {
        Address(vault().address("ETH"))
    }.getOrNull()
    is AccountType.Mnemonic -> Signer.address(seed, chain)
    is AccountType.EvmPrivateKey -> Signer.address(key)
    else -> null
}

