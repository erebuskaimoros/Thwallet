package io.horizontalsystems.walletkit.mpc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import uniffi.thwallet_mpc_uniffi.VaultFile
import java.io.IOException

class MpcShareJournalTest {
    private val id = "a".repeat(64)
    private val old = byteArrayOf(1, 2)
    private val rotated = byteArrayOf(3, 4)
    private val files = mutableMapOf("$id.thvault" to old)
    private var refusePromotion = false
    private fun restart() = MpcShareJournal(
        read = { files[it] },
        write = { name, bytes ->
            if (refusePromotion && name == "$id.thvault") throw IOException("interrupted promotion")
            files[name] = bytes.copyOf()
        },
        remove = { files.remove(it) }
    )

    @Test fun dismissingTheScreenDuringANativeRoundStillStagesItsResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = CompletableDeferred<ByteArray>()
        val screen = launch {
            finishRotation {
                started.complete(Unit)
                restart().stage(id, result.await())
            }
        }
        started.await()
        screen.cancel()
        result.complete(rotated)
        screen.join()
        assertArrayEquals(rotated, restart().latest(id))
        assertArrayEquals(old, files["$id.thvault"])
    }

    @Test fun interruptionBeforeAccountSaveKeepsBothFilesAndReplaysOnLoad() {
        restart().stage(id, rotated)
        assertArrayEquals(old, files["$id.thvault"])
        assertThrows(IOException::class.java) {
            restart().reconcile(id) { throw IOException("Room update interrupted") }
        }
        assertArrayEquals(rotated, restart().latest(id))
        assertArrayEquals(old, files["$id.thvault"])
        var updates = 0
        restart().reconcile(id) {
            assertArrayEquals(rotated, it)
            updates++
        }
        restart().reconcile(id) { fail("Replaying a completed rotation") }
        assertEquals(1, updates)
        assertEquals(setOf("$id.thvault"), files.keys)
        assertArrayEquals(rotated, restart().latest(id))
    }

    @Test fun interruptionAfterAccountSaveRetriesPromotionEvenWithSameQuorum() {
        restart().stage(id, rotated)
        refusePromotion = true
        var current = old
        assertThrows(IOException::class.java) { restart().reconcile(id) { current = it } }
        assertArrayEquals(rotated, current)
        assertArrayEquals(rotated, restart().latest(id))
        refusePromotion = false
        restart().reconcile(id) { assertArrayEquals(current, it) }
        assertArrayEquals(rotated, files["$id.thvault"])
        assertEquals(1, files.size)
    }

    @Test fun newRecipientCanResumeBeforeAnAccountExistsButCannotReopenAnOlderShare() {
        files.clear()
        restart().stage(id, rotated)
        assertArrayEquals(rotated, restart().awaitingAccount(id))
        assertThrows(IllegalArgumentException::class.java) { restart().awaitingAccount("../abc") }
        assertThrows(IllegalStateException::class.java) { restart().stage(id, old) }
        restart().reconcile(id) { assertArrayEquals(rotated, it) }
        assertNull(restart().awaitingAccount(id))
        assertArrayEquals(rotated, restart().latest(id))
    }

    @Test fun wrongDeviceShareIsRejectedEvenForAnotherMemberOfTheRoster() = runBlocking {
        val file = VaultFile(byteArrayOf(3), byteArrayOf(4))
        val roster = listOf("a".repeat(64), "b".repeat(64))
        val wrongOwner = runCatching { verifyShareOwner(file, roster.first()) { roster.last() } }
        assertTrue(wrongOwner.exceptionOrNull() is IllegalArgumentException)
        verifyShareOwner(file, roster.first()) { roster.first() }
    }

    @Test fun onlyQuorumFieldsMayChangeOnAStaleSignerRecord() {
        val record = MpcVaultRecord(id, "02" + "ab".repeat(32), "cd".repeat(32), "ef".repeat(32), 2, 2)
        val latest = record.copy(threshold = 3, signerCount = 4)
        assertTrue(record.sameVaultAs(latest))
        assertFalse(record.sameVaultAs(latest.copy(ecdsaPubKeyHex = "03" + "ab".repeat(32))))
        assertFalse(record.sameVaultAs(latest.copy(isFastVault = true)))
        assertFalse(record.sameVaultAs(latest.copy(vaultId = "b".repeat(64))))
    }
}
