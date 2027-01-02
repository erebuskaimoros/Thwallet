package io.horizontalsystems.walletkit.mpc

import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.thwallet_mpc_uniffi.EngineException
import uniffi.thwallet_mpc_uniffi.Session
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import uniffi.thwallet_mpc_uniffi.VaultFile
import java.util.Base64

class MpcReceiptDeliveryException internal constructor(cause: EngineException) :
    Exception("Could not confirm delivery of the signed relay receipt", cause)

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
    private val expected = fingerprint.encodeToByteArray()
    val isRelayLead = invite.isRelay && deviceId == host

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
        // Relay invitations do not distinguish a wallet host from a watch-only proposer.
        // A wallet host has already tapped Approve and invite and must vote too.
        if (invite.isRelay) engine.putPayload(session, invite.approvalId(deviceId), expected)
        request.ensurePending()
        showQr(invite.qr)
        awaitApprovals(session, request)
        checkShare()
        return request.commit(invite.qr) {
            signatures(engine.keysign(session, vault, signers, envelope))
        }
    }

    private suspend fun awaitApprovals(session: Session, request: MpcSigningRequest? = null) {
        // LAN hosts approve locally. Every relay signer reads back the whole selected roster.
        val pending = invite.peers.drop(if (invite.isRelay) 0 else 1).toMutableSet()
        while (true) {
            currentCoroutineContext().ensureActive()
            request?.ensurePending()
            val joined = join(session)
            if (joined.containsAll(invite.peers)) {
                val peers = pending.iterator()
                while (peers.hasNext()) {
                    request?.ensurePending()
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
        require(invite.canCosign(deviceId))
        // Only a scanning lead returns a receipt. The native payload ID limit is 96 ASCII bytes.
        if (isRelayLead) require(invite.signatureId.length <= 96)
        join(session)
        val bytes = engine.getPayload(session, invite.envelopeId)
        require(bytes.sha256().toHexString() == fingerprint)
        val envelope = bytes.decodeToString(throwOnInvalidSequence = true)
        return envelope to engine.verifyEnvelope(envelope, vault, singleSignature = isRelayLead)
    }

    // Called only by the single-use MpcApproval returned after independent verification.
    suspend fun approveAndSign(
        session: Session, vault: VaultFile, envelope: String, checkShare: () -> Unit = {}
    ): List<MpcSignature> {
        require(invite.canCosign(deviceId) && session.peers == invite.peers)
        require(envelope.encodeToByteArray().sha256().toHexString() == fingerprint)
        checkShare()
        engine.putPayload(session, invite.approvalId(deviceId), expected)
        if (invite.isRelay) {
            // Approval is non-cancellable. Bound a missing peer by the extension's session lifetime.
            withTimeoutOrNull(150_000L) { awaitApprovals(session) } ?: error("Relay approval timed out")
            checkShare()
        }
        val signed = signatures(engine.keysign(session, vault, signers, envelope))
        if (isRelayLead) {
            // UniFFI encrypts and binds the receipt to this exact session and payload ID.
            val receipt = JsonObject().apply {
                addProperty("payloadHash", fingerprint)
                addProperty("signatureBase64", Base64.getEncoder().encodeToString(signed.single().compact))
            }
            try {
                engine.putPayload(session, invite.signatureId, receipt.toString().encodeToByteArray())
            } catch (error: EngineException) {
                throw MpcReceiptDeliveryException(error)
            }
        }
        return signed
    }
}
