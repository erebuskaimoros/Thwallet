package io.horizontalsystems.walletkit.mpc

/** Public account metadata only. A signing share is always a separate encrypted .thvault. */
data class MpcVaultRecord(
    val vaultId: String,
    val ecdsaPubKeyHex: String,
    val eddsaPubKeyHex: String,
    val chainCodeHex: String,
    val threshold: Int,
    val signerCount: Int,
    val isFastVault: Boolean = false
)

object MpcVaultBackupCodec {
    private val key = Regex("[0-9a-fA-F]{64}")

    fun encode(record: MpcVaultRecord): String = with(record) {
        require(vaultId.isNotBlank() && vaultId.none { it == '|' || it.isISOControl() })
        require(ecdsaPubKeyHex.take(2) in listOf("02", "03") && key.matches(ecdsaPubKeyHex.drop(2)))
        require(key.matches(eddsaPubKeyHex) && key.matches(chainCodeHex))
        require(threshold in 2..signerCount)
        "$vaultId|$ecdsaPubKeyHex|$eddsaPubKeyHex|$chainCodeHex|$threshold|$signerCount|${if (isFastVault) "1" else "0"}"
    }

    fun decode(value: String): MpcVaultRecord {
        val parts = value.split('|')
        require(parts.size == 7)
        val record = MpcVaultRecord(
            parts[0], parts[1], parts[2], parts[3], parts[4].toInt(), parts[5].toInt(), parts[6] == "1"
        )
        require(encode(record) == value)
        return record
    }
}

// A rotation changes the quorum and epoch, never the account's public identity.
fun MpcVaultRecord.sameVaultAs(other: MpcVaultRecord): Boolean =
    copy(threshold = other.threshold, signerCount = other.signerCount) == other
