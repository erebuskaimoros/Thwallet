package io.horizontalsystems.walletkit.mpc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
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
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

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

    private fun invitation(
        id: String = sid, peers: List<String> = listOf(host, peer), relay: Boolean = false
    ): MpcInvitation {
        val context = invitationData(peers, peers.size, "Sign").apply {
            add("signers", JsonArray().apply { peers.indices.forEach { add(it) } })
            addProperty("vaultId", vaultId)
            addProperty("payloadHash", digest)
        }
        val endpoint = if (relay) "https://relay.test" else "http://192.168.1.2:9000"
        return MpcInvitation("invitation", "sign", id, endpoint, context, relay)
    }

    private fun request() = MpcSigningRequest(vaultId, "SOL", byteArrayOf(1), emptyList())

    // Use UniFFI's no-pointer test constructor. Only explicitly stubbed operations are available.
    private inner class Engine(val invite: MpcInvitation = invitation()) : ThwalletMpcEngine(NoPointer) {
        val session = Session(invite.qr.encodeToByteArray(), ByteArray(32), invite.peers)
        val payloads = ConcurrentHashMap<String, ByteArray>()
        val missing = CompletableDeferred<String>()
        val events = mutableListOf<String>()
        var joined = invite.peers
        var failure = "Transport"
        var beforeSigning: () -> Unit = {}
        var inputs = "[[1]]"
        var compact = "ff".repeat(64)
        var rejectReceipt = false

        override suspend fun invitation(qr: ByteArray): String {
            events.add(qr.decodeToString())
            return JsonObject().apply {
                addProperty("operation", invite.operation)
                addProperty("session", invite.sessionId)
                addProperty("mode", if (invite.isRelay) "Relay" else "LocalLan")
                addProperty("endpoint", invite.endpoint)
                add("context", JsonArray().apply {
                    invite.data.toString().encodeToByteArray().forEach { add(it.toInt() and 255) }
                })
            }.toString()
        }

        override suspend fun join(session: Session): List<String> {
            events.add("join")
            return joined
        }

        override suspend fun putPayload(session: Session, id: String, body: ByteArray) {
            events.add("put $id")
            if (rejectReceipt && id == invite.signatureId) throw EngineException.Rejected("Transport")
            payloads[id] = body.copyOf()
        }

        override suspend fun getPayload(session: Session, id: String): ByteArray {
            events.add("get $id")
            payloads[id]?.let { return it }
            missing.complete(id)
            throw EngineException.Rejected(failure)
        }

        override suspend fun verify(envelope: String, vault: VaultFile?): String {
            events.add("verify")
            return """{"sighashes":$inputs,"summary":{"chain_id":"SOL","to":"recipient","amount":"2",
                "asset":"SOL","action":"transfer","memo":"","fee":"","change_verified":false,
                "change_amount":"","change_address":"","details":[],"additional_outputs":[]}}"""
        }

        override suspend fun keysign(session: Session, vault: VaultFile, signers: List<UShort>, envelope: String): String {
            beforeSigning()
            events.add("keysign")
            return """[{"compact":"$compact","recovery_id":null,"der":null}]"""
        }

        suspend fun reviewAs(device: String): MpcApproval {
            val protocol = MpcSigningProtocol(this, invite, device)
            val (message, summary) = protocol.review(session, vault)
            return MpcApproval(summary, VaultFile(vault.file, vault.password.copyOf()),
                returnsRelayReceipt = protocol.isRelayLead) { local, _ ->
                protocol.approveAndSign(session, local, message)
            }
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

    @Test fun bothSigningQrFormsKeepTheNativeEncodingForSessionsAndEnforceTheConfiguredRelay() = runBlocking {
        val engine = Engine(invitation(relay = true))
        val config = MpcTransportConfig.Relay(engine.invite.endpoint)
        val query = "type=sign&session=$sid&key=test&mode=relay&endpoint=https%3A%2F%2Frelay.test&payload=abc-_"
        val canonical = "thwallet://mpc?&$query"
        for (input in listOf("thwallet://mpc?$query", canonical)) {
            assertTrue(MpcInvitation.isSigningQr(input))
            val parsed = MpcInvitation.decode(input, engine, config)
            assertEquals(canonical, engine.events.last())
            assertEquals(canonical, parsed.qr)
            assertEquals(listOf(host, peer), parsed.peers)
            assertTrue(parsed.canCosign(host))
            assertFalse(parsed.canCosign(third))
            assertEquals(digest, parsed.fingerprint)
            assertEquals("$sid-signature", parsed.signatureId)
        }
        assertFalse(MpcInvitation.isSigningQr("thwallet://mpc?&type=keygen&session=$sid"))
        for (other in listOf(MpcTransportConfig.LocalLan, MpcTransportConfig.Relay("https://other.test"))) {
            assertTrue(runCatching { MpcInvitation.decode(canonical, engine, other) }.isFailure)
        }
        val lan = Engine()
        assertTrue(runCatching { lan.reviewAs(host) }.isFailure)
        assertTrue(lan.events.isEmpty())
    }

    @Test fun scanningLeadOnlyPublishesAfterApprovalAndReturnsOneCompactReceiptAfterQuorum() = runBlocking {
        val engine = Engine(invitation(peers = listOf(host, peer, third), relay = true))
        engine.payloads["$sid:envelope"] = envelope.encodeToByteArray()
        val declined = engine.reviewAs(host)
        assertTrue(declined.returnsRelayReceipt)
        assertEquals("recipient", declined.summary.to)
        assertEquals(listOf("join", "get $sid:envelope", "verify"), engine.events)
        declined.close()
        assertTrue(runCatching { declined.approve() }.isFailure)
        assertEquals(setOf("$sid:envelope"), engine.payloads.keys)

        val approval = engine.reviewAs(host)
        engine.payloads["$sid:approve:$peer"] = digest.encodeToByteArray()
        val attempted = CompletableDeferred<Unit>()
        engine.beforeSigning = { attempted.complete(Unit) }
        // Observe the missing third vote deterministically before allowing the native round.
        val signing = async { approval.approve() }
        try {
            assertEquals("$sid:approve:$third", withTimeout(3000) { engine.missing.await() })
            assertFalse(attempted.isCompleted)
            assertArrayEquals(digest.encodeToByteArray(), engine.payloads["$sid:approve:$host"])
        } finally {
            engine.payloads["$sid:approve:$third"] = digest.encodeToByteArray()
        }
        val signature = withTimeout(3000) { signing.await().single() }
        assertEquals(listOf("keysign", "put $sid-signature"), engine.events.takeLast(2))
        val receipt = engine.payloads.getValue("$sid-signature").decodeToString().json()
        assertEquals(setOf("payloadHash", "signatureBase64"), receipt.keySet())
        assertEquals(digest, receipt.str("payloadHash"))
        assertArrayEquals(signature.compact, Base64.getDecoder().decode(receipt.str("signatureBase64")))
        assertEquals(88, receipt.str("signatureBase64").length)
        assertTrue(runCatching { approval.approve() }.isFailure)
        assertEquals(1, engine.events.count { it == "keysign" })
    }

    @Test fun relayGuestChecksEveryVoteIncludingTheLeadAndNeverWritesAReceipt() = runBlocking {
        val engine = Engine(invitation(relay = true))
        engine.payloads["$sid:envelope"] = envelope.encodeToByteArray()
        val approval = engine.reviewAs(peer)
        assertFalse(approval.returnsRelayReceipt)
        assertFalse(engine.payloads.containsKey("$sid:approve:$peer"))
        engine.payloads["$sid:approve:$host"] = (digest + "\n").encodeToByteArray()
        assertTrue(runCatching { approval.approve() }.exceptionOrNull() is IllegalArgumentException)
        assertFalse("keysign" in engine.events)
        assertArrayEquals(digest.encodeToByteArray(), engine.payloads["$sid:approve:$peer"])

        val matching = Engine(invitation(relay = true))
        matching.payloads["$sid:envelope"] = envelope.encodeToByteArray()
        matching.payloads["$sid:approve:$host"] = digest.encodeToByteArray()
        matching.reviewAs(peer).approve()
        assertEquals(listOf("get $sid:approve:$host", "get $sid:approve:$peer", "keysign"), matching.events.takeLast(3))
        assertFalse(matching.payloads.containsKey("$sid-signature"))
    }

    @Test fun walletInitiatedRelayAlsoVotesButKeepsTheResultLocal() = runBlocking {
        val engine = Engine(invitation(relay = true))
        engine.payloads["$sid:approve:$peer"] = digest.encodeToByteArray()
        assertEquals(1, engine.start(request()).size)
        assertArrayEquals(digest.encodeToByteArray(), engine.payloads["$sid:approve:$host"])
        assertEquals("keysign", engine.events.last())
        assertFalse(engine.payloads.containsKey("$sid-signature"))
    }

    @Test fun relayLeadRejectsUnrepresentableReviewsAndNeverPostsAnInvalidSignature() = runBlocking {
        val engine = Engine(invitation(relay = true))
        engine.payloads["$sid:envelope"] = envelope.encodeToByteArray()
        engine.inputs = "[[1],[2]]"
        assertTrue(runCatching { engine.reviewAs(host) }.isFailure)
        assertEquals(setOf("$sid:envelope"), engine.payloads.keys)
        val tooLong = Engine(invitation(id = "a".repeat(87), relay = true))
        assertTrue(runCatching { tooLong.reviewAs(host) }.isFailure)
        assertTrue(tooLong.events.isEmpty())

        engine.inputs = "[[1]]"
        engine.payloads["$sid:approve:$peer"] = digest.encodeToByteArray()
        engine.compact = "ff".repeat(63)
        assertTrue(runCatching { engine.reviewAs(host).approve() }.isFailure)
        assertFalse("put $sid-signature" in engine.events)
        engine.compact = "ff".repeat(64)
        engine.rejectReceipt = true
        assertTrue(runCatching { engine.reviewAs(host).approve() }.exceptionOrNull() is MpcReceiptDeliveryException)
        assertEquals("put $sid-signature", engine.events.last())
        assertFalse(engine.payloads.containsKey("$sid-signature"))
    }
}
