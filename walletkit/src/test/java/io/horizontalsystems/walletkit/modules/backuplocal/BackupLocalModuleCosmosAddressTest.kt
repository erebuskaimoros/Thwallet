package io.horizontalsystems.walletkit.modules.backuplocal

import io.horizontalsystems.walletkit.entities.AccountType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupLocalModuleCosmosAddressTest {

    private val validCosmos = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"

    @Test
    fun cosmosAddress_validLowercaseAndUppercaseCanonicalizeToLowercase() {
        val restoredLower = BackupLocalModule.getAccountTypeFromData(
            "cosmos_address",
            validCosmos.toByteArray(Charsets.UTF_8),
        )
        assertEquals(AccountType.CosmosAddress(validCosmos), restoredLower)

        val restoredUpper = BackupLocalModule.getAccountTypeFromData(
            "cosmos_address",
            validCosmos.uppercase().toByteArray(Charsets.UTF_8),
        )
        assertEquals(AccountType.CosmosAddress(validCosmos), restoredUpper)
    }

    @Test
    fun cosmosAddress_rejectsCrossChainWhitespaceMixedCaseBadChecksumAndWrongPayloadLength() {
        val invalidInputs = listOf(
            // Wrong HRP (THORChain, MayaChain, Osmosis, validator operator)
            "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0",
            "maya1gm00vwsfcp48enm4uv9e5dhm37jtd0ye2fs0sl",
            "osmo19rl4cm2hmr8afy4kldpxz3fka4jguq0a44u3l0",
            // Leading / trailing / embedded whitespace
            " $validCosmos",
            "$validCosmos ",
            "$validCosmos\n",
            "cosmos1 9rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4",
            // Mixed case (invalid BIP-173)
            "Cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4",
            // Invalid checksum (last character flipped)
            "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal5",
            // Empty / non-bech32 / EVM address
            "",
            "   ",
            "cosmos1",
            "0x052ce41952bf6e8ff229d5e589932a56d4ac04ba",
            // Valid BIP-173 cosmos HRP + checksum, but non-20-byte payload (32-byte and 19-byte)
            "cosmos1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq0fr2sh",
            "cosmos1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqe9qc7s",
        )

        for (bad in invalidInputs) {
            assertThrows("Expected rejection for: [$bad]", IllegalStateException::class.java) {
                BackupLocalModule.getAccountTypeFromData("cosmos_address", bad.toByteArray(Charsets.UTF_8))
            }
        }
    }
}
