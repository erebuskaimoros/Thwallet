package io.horizontalsystems.walletkit.mpc

import com.google.gson.JsonArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import uniffi.thwallet_mpc_uniffi.EngineException
import uniffi.thwallet_mpc_uniffi.NoPointer
import uniffi.thwallet_mpc_uniffi.Session
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngine
import uniffi.thwallet_mpc_uniffi.VaultFile

class MpcWireTest {
    private val summary = DisplaySummary("SOL", "recipient", "2", "", "", "", "transfer", false, "", "", emptyList())

    @Test fun showingAnInvitationStillAllowsTheInitiatorToCancel() = runBlocking {
        val request = MpcSigningRequest("vault", "SOL", byteArrayOf(1), emptyList())
        val shown = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val password = byteArrayOf(2)
        val approval = MpcApproval(summary, VaultFile(byteArrayOf(3), password), request) { _, showQr ->
            showQr("invitation")
            shown.complete(Unit)
            release.await()
            error("No peer approval")
        }
        val task = async { runCatching { approval.approve() } }
        try {
            withTimeout(3000) { shown.await() }
            assertTrue(request.cancel())
            assertNull(request.signing.value)
        } finally {
            release.complete(Unit)
            task.await()
        }
        assertArrayEquals(ByteArray(1), password)
    }

    private val sid = "ab".repeat(16)
    private val host = "1".repeat(64)
    private val peer = "2".repeat(64)
    private val third = "3".repeat(64)
    private val vaultId = "4".repeat(64)
    private val envelope = "verified transaction"
    private val digest = envelope.encodeToByteArray().sha256().toHexString()
    private val vault = VaultFile(byteArrayOf(1), byteArrayOf(2))

    private fun invitation(id: String = sid, peers: List<String> = listOf(host, peer)): MpcInvitation {
        val context = invitationData(peers, peers.size, "Sign").apply {
            add("signers", JsonArray().apply { peers.indices.forEach { add(it) } })
            addProperty("vaultId", vaultId)
            addProperty("payloadHash", digest)
        }
        return MpcInvitation("invitation", "sign", id, "http://192.168.1.2:9000", context)
    }

    private fun request() = MpcSigningRequest(vaultId, "SOL", byteArrayOf(1), emptyList())

    // Use UniFFI's no-pointer test constructor. Only explicitly stubbed operations are available.
    private inner class Engine(val invite: MpcInvitation = invitation()) : ThwalletMpcEngine(NoPointer) {
        val session = Session(invite.qr.encodeToByteArray(), ByteArray(32), invite.peers)
        val payloads = mutableMapOf<String, ByteArray>()
        val events = mutableListOf<String>()
        var joined = invite.peers
        var failure = "Transport"
        var beforeSigning: () -> Unit = {}

        override suspend fun join(session: Session): List<String> {
            events.add("join")
            return joined
        }

        override suspend fun putPayload(session: Session, id: String, body: ByteArray) {
            events.add("put $id")
            payloads[id] = body.copyOf()
        }

        override suspend fun getPayload(session: Session, id: String): ByteArray {
            events.add("get $id")
            return payloads[id] ?: throw EngineException.Rejected(failure)
        }

        override suspend fun verify(envelope: String, vault: VaultFile?): String {
            events.add("verify")
            return """{"sighashes":[[1]],"summary":{"chain_id":"SOL","to":"recipient","amount":"2",
                "asset":"SOL","action":"transfer","memo":"","fee":"","change_verified":false,
                "change_amount":"","change_address":"","details":[],"additional_outputs":[]}}"""
        }

        override suspend fun keysign(session: Session, vault: VaultFile, signers: List<UShort>, envelope: String): String {
            beforeSigning()
            events.add("keysign")
            return """[{"compact":"${"00".repeat(64)}","recovery_id":null,"der":null}]"""
        }

        suspend fun start(request: MpcSigningRequest) = MpcSigningProtocol(this, invite, host).initiate(
            session, request, vault, envelope, { events.add("qr") }, {}
        )
    }

    @Test fun payloadKeysAreScopedToTheParsedSession() {
        val first = invitation()
        val second = invitation("cd".repeat(16))
        assertEquals(sid, first.sessionId)
        assertEquals("$sid:envelope", first.envelopeId)
        assertEquals("$sid:epoch", first.epochId)
        assertEquals("$sid:approve:$peer", first.approvalId(peer))
        assertNotEquals(first.envelopeId, second.envelopeId)
        assertNotEquals(first.epochId, second.epochId)
        assertNotEquals(first.approvalId(peer), second.approvalId(peer))
        assertThrows(IllegalArgumentException::class.java) { first.approvalId(third) }
        assertThrows(IllegalArgumentException::class.java) { invitation("x:epoch") }
    }

    @Test fun twoOfTwoPreviewWithoutApprovalNeverEntersKeysign() = runBlocking {
        val engine = Engine()
        val request = request()
        val other = invitation("cd".repeat(16))
        engine.payloads[other.approvalId(peer)] = digest.encodeToByteArray()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { engine.start(request) }
        try {
            assertTrue(waiting.isActive)
            assertNull(request.signing.value)
            assertEquals(listOf("join", "put $sid:envelope", "qr", "join", "get $sid:approve:$peer"), engine.events)
            val guest = MpcSigningProtocol(engine, engine.invite, peer)
            val (bytes, verified) = guest.review(engine.session, vault)
            assertEquals(envelope, bytes)
            assertEquals("recipient", verified.to)
            assertEquals(listOf("join", "get $sid:envelope", "verify"), engine.events.takeLast(3))
            val review = MpcApproval(verified, VaultFile(vault.file, vault.password.copyOf())) { local, _ ->
                guest.approveAndSign(engine.session, local, bytes)
            }
            review.close()
            assertTrue(runCatching { review.approve() }.isFailure)
            assertTrue(request.cancel())
            assertFalse(engine.payloads.containsKey(engine.invite.approvalId(peer)))
            assertFalse("keysign" in engine.events)
        } finally {
            waiting.cancelAndJoin()
        }
    }

    @Test fun approvalPublishesExactUtf8HashAndCommitsOnlyAfterAllPeersJoin() = runBlocking {
        val engine = Engine()
        engine.joined = listOf(host)
        val request = request()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { engine.start(request) }
        try {
            val guest = MpcSigningProtocol(engine, engine.invite, peer)
            val (bytes, verified) = guest.review(engine.session, vault)
            assertNull(request.signing.value)
            assertFalse(engine.payloads.containsKey(engine.invite.approvalId(peer)))
            val review = MpcApproval(verified, VaultFile(vault.file, vault.password.copyOf())) { local, _ ->
                guest.approveAndSign(engine.session, local, bytes)
            }
            review.approve()
            assertArrayEquals(digest.encodeToByteArray(), engine.payloads["$sid:approve:$peer"])
            assertEquals(listOf("put $sid:approve:$peer", "keysign"), engine.events.takeLast(2))
            assertNull(request.signing.value)
            engine.beforeSigning = {
                assertEquals(engine.invite.qr, request.signing.value?.qr)
                assertFalse(request.cancel())
            }
            engine.joined = engine.invite.peers
            assertEquals(1, withTimeout(3_000) { waiting.await() }.size)
            assertEquals(2, engine.events.count { it == "keysign" })
            assertEquals(1, request.await().size)
        } finally {
            waiting.cancelAndJoin()
        }
    }

    @Test fun eachPeerMustApproveAndMalformedOrUnauthenticatedVotesFailClosed() = runBlocking {
        val engine = Engine(invitation(peers = listOf(host, peer, third)))
        val request = request()
        engine.payloads[engine.invite.approvalId(peer)] = digest.encodeToByteArray()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { engine.start(request) }
        try {
            assertTrue(waiting.isActive)
            assertNull(request.signing.value)
            assertFalse("keysign" in engine.events)
        } finally {
            waiting.cancelAndJoin()
        }
        val last = engine.invite.approvalId(third)
        engine.payloads[last] = (digest + "\n").encodeToByteArray()
        assertTrue(runCatching { engine.start(request()) }.exceptionOrNull() is IllegalArgumentException)
        engine.payloads.remove(last)
        engine.failure = "AuthenticationFailed"
        assertTrue(runCatching { engine.start(request()) }.exceptionOrNull() is EngineException.Rejected)
        assertFalse("keysign" in engine.events)
    }

    @Test fun modifiedEnvelopeCannotReachReviewOrApproval() = runBlocking {
        val engine = Engine()
        val guest = MpcSigningProtocol(engine, engine.invite, peer)
        engine.payloads[engine.invite.envelopeId] = "changed".encodeToByteArray()
        assertTrue(runCatching { guest.review(engine.session, vault) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf("join", "get $sid:envelope"), engine.events)
    }
}
