package io.horizontalsystems.walletkit.mpc

import uniffi.thwallet_mpc_uniffi.VaultFile

/** Both entries use the store's authenticated, atomic writes. A pending entry contains the
 * complete encrypted share and its public epoch. It remains authoritative until Room has
 * accepted that epoch and the promoted file has been read back. The store serializes access.
 */
internal class MpcShareJournal(
    private val read: (String) -> ByteArray?,
    private val write: (String, ByteArray) -> Unit,
    private val remove: (String) -> Unit
) {
    private fun active(id: String): String {
        require(id.matches(Regex("[0-9a-f]{64}")))
        return "$id.thvault"
    }

    private fun pending(id: String) = active(id) + ".pending"

    fun awaitingAccount(id: String): ByteArray? = read(pending(id))

    fun latest(id: String): ByteArray? = awaitingAccount(id) ?: read(active(id))

    private fun writeVerified(name: String, bytes: ByteArray) {
        write(name, bytes)
        check(read(name).contentEquals(bytes)) { "Vault write could not be verified" }
    }

    fun install(id: String, bytes: ByteArray) = writeVerified(active(id), bytes)

    fun stage(id: String, bytes: ByteArray) {
        check(read(pending(id)) == null) { "Finish the previous rotation before rotating again" }
        writeVerified(pending(id), bytes)
    }

    fun reconcile(id: String, persist: (ByteArray) -> Unit) {
        val staged = read(pending(id)) ?: return
        persist(staged)
        writeVerified(active(id), staged)
        remove(pending(id))
    }

    fun delete(id: String) {
        remove(pending(id))
        remove(active(id))
    }
}

/** Roster membership alone does not prove ownership of a particular share. */
internal suspend fun verifyShareOwner(
    vaultFile: VaultFile,
    expectedDeviceId: String,
    authenticatedOwner: suspend (VaultFile) -> String
) {
    require(authenticatedOwner(vaultFile) == expectedDeviceId) { "This share belongs to another device" }
}
