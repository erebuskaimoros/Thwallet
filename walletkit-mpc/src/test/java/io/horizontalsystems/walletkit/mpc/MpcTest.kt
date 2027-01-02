package io.horizontalsystems.walletkit.mpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import uniffi.thwallet_mpc_uniffi.VaultFile

class MpcTest {
    @Test fun transportIsPrivateByDefault() {
        assertSame(MpcTransportConfig.LocalLan, MpcTransportConfig.default)
        assertEquals("https://relay.test:443/", MpcTransportConfig.Relay("https://relay.test:443/").baseUrl)
        listOf("", "relay.test", "http://relay.test", "https://user@relay.test", "https://relay.test#key",
            "https://relay.test?data", "https://relay.test:0", "https://relay.test:65536", "https://relay.test:",
            "https://relay.test/other", "https://relay.test/%2e", "https:///bad", "https://a..b").forEach {
            assertThrows(IllegalArgumentException::class.java) { MpcTransportConfig.Relay(it) }
        }
    }

    @Test fun fastVaultsCannotStart() {
        assertFalse(MpcFeatureFlags.fastVaultsEnabled)
        assertThrows(FastVaultDisabledException::class.java) { runBlocking { MpcFastVaultClient().start() } }
    }

    @Test fun backupCodec() {
        val record = MpcVaultRecord("a", "03" + "ff".repeat(32), "aa".repeat(32), "bb".repeat(32), 2, 3)
        val encoded = MpcVaultBackupCodec.encode(record)
        assertEquals(record, MpcVaultBackupCodec.decode(encoded))
        assertTrue(MpcVaultBackupCodec.decode(encoded.dropLast(1) + "1").isFastVault)
        listOf(encoded + "|", encoded.drop(1), encoded.replace("|03", "|04"), encoded.replace("2|3", "4|3"),
            encoded.replace("2|3", "02|3"), encoded.dropLast(1) + "true").forEach {
            assertThrows(IllegalArgumentException::class.java) { MpcVaultBackupCodec.decode(it) }
        }
    }

    @Test fun signingIsExclusiveAndUsesSnapshot() = runBlocking {
        val bus = MpcSigningBus()
        val bytes = byteArrayOf(5)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { bus.requestSignature("a", "SOL", bytes) }
        bytes.fill(0)
        val request = checkNotNull(bus.active.value)
        assertEquals(5, request.unsignedTxBytes.single().toInt())
        assertTrue(runCatching { bus.requestSignature("b", "SOL", bytes) }.exceptionOrNull() is IllegalStateException)
        val signature = MpcSignature(ByteArray(64), null, null)
        assertTrue(request.complete(listOf(signature)))
        assertSame(signature, pending.await().single())
        assertNull(bus.active.value)
        assertFalse(request.complete(listOf(signature)))
    }

    @Test fun cancellationClearsBothDirections() = runBlocking {
        val bus = MpcSigningBus()
        fun submit() = async(start = CoroutineStart.UNDISPATCHED) { bus.requestSignature("a", "BTC", byteArrayOf(2)) }
        val first = submit()
        val stale = checkNotNull(bus.active.value)
        first.cancelAndJoin()
        assertNull(bus.active.value)
        val second = submit()
        assertFalse(stale.cancel())
        assertTrue(checkNotNull(bus.active.value).cancel())
        assertTrue(runCatching { second.await() }.exceptionOrNull() is CancellationException)
        assertNull(bus.active.value)
    }

    @Test fun verifiedInputsMustMatchInOrderAndChangeMustBeAuthenticated() {
        val response = """
            {"sighashes":[[1,2],[3,255]],"summary":{"chain_id":"BTC","to":"recipient","amount":"42",
             "asset":"BTC","action":"transfer","memo":"","fee":"5","change_verified":true,
             "change_amount":"23","change_address":"change","details":[["recipientOutput","1"]],
             "additional_outputs":[]}}
        """.trimIndent()
        val inputs = listOf(byteArrayOf(1, 2), byteArrayOf(3, -1))
        val summary = verifiedSummary(response, inputs)
        assertEquals("recipient", summary.to)
        assertEquals("change", summary.changeAddress)
        assertTrue(summary.changeVerified)
        assertThrows(IllegalArgumentException::class.java) { verifiedSummary(response, inputs.reversed()) }
        assertThrows(IllegalArgumentException::class.java) { verifiedSummary(response, inputs.take(1)) }
        assertThrows(IllegalArgumentException::class.java) { verifiedSummary(response.replace("true", "false"), inputs) }
        assertThrows(IllegalArgumentException::class.java) { verifiedSummary(response.replace("255", "511"), inputs) }
    }

    @Test fun finishedRequestsWipeOnlyTheirOwnBuffers() = runBlocking {
        val bus = MpcSigningBus()
        for (approve in listOf(true, false)) {
            val raw = byteArrayOf(1, 2, 3)
            val hash = byteArrayOf(4, 5)
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { bus.requestSignature("vault", "BTC", raw, listOf(hash)) }
            }
            val request = checkNotNull(bus.active.value)
            if (approve) request.complete(listOf(MpcSignature(ByteArray(64), null, null))) else request.cancel()
            assertEquals(approve, pending.await().isSuccess)
            assertArrayEquals(ByteArray(raw.size), request.unsignedTxBytes)
            assertArrayEquals(ByteArray(hash.size), request.inputs.single())
            assertArrayEquals(byteArrayOf(1, 2, 3), raw)
            assertArrayEquals(byteArrayOf(4, 5), hash)
        }
    }

    @Test fun committedRequestCannotBeRejectedOrReplacedDuringNativeSigning() = runBlocking {
        val bus = MpcSigningBus()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            bus.requestSignature("vault", "SOL", byteArrayOf(8))
        }
        val active = checkNotNull(bus.active.value)
        val password = byteArrayOf(4)
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val summary = DisplaySummary("SOL", "recipient", "2", "", "", "", "transfer", false, "", "", emptyList())
        val approval = MpcApproval(summary, VaultFile(byteArrayOf(3), password), active) { _, showQr ->
            showQr("invitation")
            active.commit("invitation") {
                running.complete(Unit)
                release.await()
                listOf(MpcSignature(ByteArray(64), null, null))
            }
        }
        val signing = async(start = CoroutineStart.UNDISPATCHED) { approval.approve() }
        running.await()
        try {
            assertFalse(active.cancel())
            pending.cancelAndJoin()
            signing.cancel()
            assertSame(active, bus.active.value)
            assertEquals("invitation", active.signing.value?.qr)
            assertTrue(runCatching { bus.requestSignature("other", "SOL", byteArrayOf(7)) }.isFailure)
        } finally {
            release.complete(Unit)
            signing.join()
        }
        assertNull(bus.active.value)
        assertNull(active.signing.value)
        assertArrayEquals(byteArrayOf(0), active.unsignedTxBytes)
        assertArrayEquals(byteArrayOf(0), password)
    }

    @Test fun staleReviewCannotEnterSigning() = runBlocking {
        val request = MpcSigningRequest("vault", "SOL", byteArrayOf(1), emptyList())
        val summary = DisplaySummary("SOL", "recipient", "2", "", "", "", "transfer", false, "", "", emptyList())
        val password = byteArrayOf(4)
        var called = false
        val approval = MpcApproval(summary, VaultFile(byteArrayOf(3), password), request) { _, _ ->
            called = true
            listOf(MpcSignature(ByteArray(64), null, null))
        }
        assertTrue(request.cancel())
        assertTrue(runCatching { approval.approve() }.isFailure)
        assertFalse(called)
        assertArrayEquals(byteArrayOf(0), password)
    }

    @Test fun signingFailureAllowsAFreshRequest() = runBlocking {
        val bus = MpcSigningBus()
        val failure = IllegalStateException("Failed verification")
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { bus.requestSignature("vault", "BTC", byteArrayOf(1)) }
        }
        assertTrue(checkNotNull(bus.active.value).fail(failure))
        val reported = pending.await().exceptionOrNull()
        assertTrue(reported is IllegalStateException)
        assertEquals(failure.message, reported?.message)
        assertNull(bus.active.value)
        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            bus.requestSignature("vault", "BTC", byteArrayOf(2))
        }
        assertTrue(checkNotNull(bus.active.value).complete(listOf(MpcSignature(ByteArray(64), null, null))))
        assertEquals(1, retry.await().size)
    }

    @Test fun approvalIsSingleUseAndWipesPassword() = runBlocking {
        var calls = 0
        val password = byteArrayOf(4)
        val summary = DisplaySummary("SOL", "recipient", "2", "", "", "", "transfer", false, "", "", emptyList())
        fun approval() = MpcApproval(summary, VaultFile(byteArrayOf(1), password)) { _, _ ->
            calls++
            listOf(MpcSignature(ByteArray(64), null, null))
        }
        val declined = approval()
        declined.close()
        assertTrue(runCatching { declined.approve() }.isFailure)
        assertEquals(0, calls)
        assertEquals(0, password.single().toInt())
        password[0] = 4
        val accepted = approval()
        accepted.approve()
        assertTrue(runCatching { accepted.approve() }.isFailure)
        assertEquals(1, calls)
        assertEquals(0, password.single().toInt())
    }
}
