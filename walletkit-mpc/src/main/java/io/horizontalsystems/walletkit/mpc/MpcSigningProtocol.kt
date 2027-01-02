package io.horizontalsystems.walletkit.mpc

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import uniffi.thwallet_mpc_uniffi.EngineException
import uniffi.thwallet_mpc_uniffi.Session
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import uniffi.thwallet_mpc_uniffi.VaultFile

/** Each QR selects exactly one signing quorum. Registering to inspect a proposal
 * never counts as approval. Native keysign authenticates the actual participants.
 */
internal class MpcSigningProtocol(
    private val engine: ThwalletMpcEngineInterface,
    private val invite: MpcInvitation,
    private val deviceId: String
) {
    private val fingerprint = requireNotNull(invite.fingerprint)
    private val signers = invite.signers.map { it.toUShort() }
    private val host = invite.peers.first()

    init {
        require(invite.operation == "sign" && deviceId in invite.peers)
        require(signers.size == invite.peers.size)
    }

    private suspend fun join(session: Session): Set<String> {
        require(session.peers == invite.peers)
        val joined = engine.join(session).toSet()
        require(joined.all { it in invite.peers }) { "Unexpected participant" }
        return joined
    }

    suspend fun initiate(
        session: Session,
        request: MpcSigningRequest,
        vault: VaultFile,
        envelope: String,
        showQr: (String) -> Unit,
        checkShare: () -> Unit
    ): List<MpcSignature> {
        require(deviceId == host && invite.vaultId == request.vaultId)
        val bytes = envelope.encodeToByteArray()
        require(bytes.sha256().toHexString() == fingerprint)
        request.ensurePending()
        checkShare()
        join(session)
        engine.putPayload(session, invite.envelopeId, bytes)
        request.ensurePending()
        showQr(invite.qr)
        awaitApprovals(session, request)
        checkShare()
        return request.commit(invite.qr) {
            signatures(engine.keysign(session, vault, signers, envelope))
        }
    }

    private suspend fun awaitApprovals(session: Session, request: MpcSigningRequest) {
        val pending = invite.peers.filter { it != deviceId }.toMutableSet()
        val expected = fingerprint.encodeToByteArray()
        while (true) {
            currentCoroutineContext().ensureActive()
            request.ensurePending()
            val joined = join(session)
            if (joined.containsAll(invite.peers)) {
                val peers = pending.iterator()
                while (peers.hasNext()) {
                    request.ensurePending()
                    val id = invite.approvalId(peers.next())
                    val body = try {
                        engine.getPayload(session, id)
                    } catch (error: EngineException.Rejected) {
                        // The native mediator reports a missing payload (HTTP 404) as Transport.
                        // Authentication and decoding errors must fail the ceremony immediately.
                        if (error.code != "Transport") throw error
                        continue
                    }
                    require(body.contentEquals(expected)) { "Approval does not match the transaction" }
                    peers.remove()
                }
                if (pending.isEmpty()) return
            }
            delay(500)
        }
    }

    suspend fun review(session: Session, vault: VaultFile): Pair<String, DisplaySummary> {
        require(deviceId != host)
        join(session)
        val bytes = engine.getPayload(session, invite.envelopeId)
        require(bytes.sha256().toHexString() == fingerprint)
        val envelope = bytes.decodeToString(throwOnInvalidSequence = true)
        return envelope to engine.verifyEnvelope(envelope, vault)
    }

    // Called only by the single-use MpcApproval returned after independent verification.
    suspend fun approveAndSign(session: Session, vault: VaultFile, envelope: String): List<MpcSignature> {
        require(deviceId != host && session.peers == invite.peers)
        require(envelope.encodeToByteArray().sha256().toHexString() == fingerprint)
        engine.putPayload(session, invite.approvalId(deviceId), fingerprint.encodeToByteArray())
        return signatures(engine.keysign(session, vault, signers, envelope))
    }
}
