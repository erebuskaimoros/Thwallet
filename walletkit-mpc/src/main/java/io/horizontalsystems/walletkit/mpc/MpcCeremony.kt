package io.horizontalsystems.walletkit.mpc

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.thwallet_mpc_uniffi.Session
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import java.net.InetAddress
import java.net.URI

class MpcInvitation internal constructor(
    internal val qr: String,
    val operation: String,
    val sessionId: String,
    val endpoint: String,
    internal val data: JsonObject,
    internal val isRelay: Boolean
) {
    companion object {
        const val PREFIX = "thwallet://mpc?"
        private const val SIGN = "type=sign&"

        fun isSigningQr(qr: String) = qr.startsWith(PREFIX + SIGN) || qr.startsWith(PREFIX + "&" + SIGN)

        internal suspend fun decode(
            input: String, engine: ThwalletMpcEngineInterface, transport: MpcTransportConfig
        ): MpcInvitation {
            require(input.length <= 8192 && input.startsWith(PREFIX))
            // Native code compares against its exact re-encoding on every session call.
            // Only insert its leading separator. Never decode or reorder query fields.
            val qr = if (input.startsWith(PREFIX + SIGN)) PREFIX + "&" + input.drop(PREFIX.length) else input
            val bytes = qr.encodeToByteArray()
            require(bytes.size <= 8192)
            val parsed = engine.invitation(bytes).json()
            val endpoint = parsed.str("endpoint")
            when (transport) {
                is MpcTransportConfig.Relay -> require(parsed.str("mode") == "Relay" && endpoint == transport.baseUrl)
                MpcTransportConfig.LocalLan -> {
                    val uri = URI(endpoint)
                    require(parsed.str("mode") == "LocalLan" && uri.scheme == "http" &&
                        uri.port in 1..65535 && uri.rawPath.isEmpty() && uri.rawUserInfo == null &&
                        uri.rawFragment == null && uri.rawQuery == null &&
                        uri.host?.matches(Regex("""(\d{1,3}\.){3}\d{1,3}""")) == true &&
                        InetAddress.getByName(uri.host).let { it.isSiteLocalAddress && it.hostAddress == uri.host })
                }
            }
            return MpcInvitation(qr, parsed.str("operation"), parsed.str("session"), endpoint,
                parsed.bytes("context").decodeToString(throwOnInvalidSequence = true).json(),
                isRelay = transport is MpcTransportConfig.Relay)
        }
    }

    internal val envelopeId get() = "$sessionId:envelope"
    internal val epochId get() = "$sessionId:epoch"
    internal val signatureId get() = "$sessionId-signature"
    internal fun canCosign(deviceId: String) =
        operation == "sign" && deviceId in peers && (isRelay || deviceId != peers.first())

    internal fun approvalId(deviceId: String): String {
        require(canCosign(deviceId))
        return "$sessionId:approve:$deviceId"
    }

    val peers = data.strings("peers")
    val threshold = data.get("threshold").asInt
    val name = data.get("name")?.asString.orEmpty()
    val vaultId = data.get("vaultId")?.asString
    internal val signers = data.getAsJsonArray("signers")?.map { it.asInt } ?: emptyList()
    val recipients = data.getAsJsonObject("rotation")?.getAsJsonArray("recipients")?.map { peers[it.asInt] } ?: peers
    val fingerprint: String? = data.get("payloadHash")?.asString
    init {
        require(sessionId.matches(Regex("[a-zA-Z0-9_-]{1,96}")))
        when (operation) {
            "keygen" -> require(vaultId == null && signers.isEmpty() && !data.has("rotation") && fingerprint == null)
            "sign" -> require(vaultId != null && signers.size == threshold && peers.size == threshold &&
                !data.has("rotation") && fingerprint != null)
            "reshare" -> {
                val plan = data.getAsJsonObject("rotation")
                require(vaultId != null && signers.isEmpty() && fingerprint != null)
                require(plan.get("threshold").asInt == threshold && recipients.size >= threshold &&
                    recipients.distinct().size == recipients.size && plan.getAsJsonArray("dealers").size() in 2..peers.size)
            }
            else -> error("Unsupported operation")
        }
        val hex = Regex("[a-f0-9]{64}")
        require(vaultId == null || hex.matches(vaultId))
        require(fingerprint == null || hex.matches(fingerprint))
        require(signers.distinct().size == signers.size && signers.all { it in 0..7 })
        require(peers.size in 2..8 && peers.distinct().size == peers.size)
        require(peers.all { hex.matches(it) })
        require(threshold in 2..peers.size && name.isNotBlank() && name.encodeToByteArray().size <= 256)
    }
}

internal fun invitationData(peers: List<String>, threshold: Int, name: String = "") =
    JsonObject().apply {
        add("peers", JsonArray().apply { peers.forEach { add(it) } })
        addProperty("threshold", threshold)
        addProperty("name", name)
    }

internal class MpcCeremony(
    private val context: Context,
    private val engine: ThwalletMpcEngineInterface,
    private val store: MpcVaultStore
) {
    private val lock = Mutex()
    private val preferences = context.getSharedPreferences("mpc-transport", Context.MODE_PRIVATE)

    var transport: MpcTransportConfig
        get() = preferences.getString("relay", null)?.let { MpcTransportConfig.Relay(it) }
            ?: MpcTransportConfig.default
        set(value) {
            preferences.edit().putString("relay", (value as? MpcTransportConfig.Relay)?.baseUrl).apply()
        }

    suspend fun parse(qr: String): MpcInvitation = withContext(Dispatchers.IO) {
        MpcInvitation.decode(qr, engine, transport)
            .also { require(store.deviceId() in it.peers) { "This device is not on the roster" } }
    }

    suspend fun <T> host(operation: String, data: JsonObject, block: suspend (Session, MpcInvitation) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val config = transport
                val lan = if (config is MpcTransportConfig.LocalLan) MpcLanDiscovery(context) else null
                var started = false
                try {
                    val endpoint = if (config is MpcTransportConfig.Relay) config.baseUrl else {
                        val discovery = requireNotNull(lan)
                        val url = withContext(NonCancellable) {
                            engine.startLan(discovery.bindAddress()).also { started = true }
                        }
                        runCatching { discovery.advertise(url) }
                        url
                    }
                    val qr = engine.createInvitation(operation, endpoint, lan == null, data.toString().encodeToByteArray())
                    val invite = parse(qr.decodeToString())
                    val result = session(invite) { block(it, invite) }
                    // Keep the local mediator alive while peers collect their final round.
                    if (started) withContext(NonCancellable) { delay(1000) }
                    result
                } finally {
                    lan?.close()
                    if (started) withContext(NonCancellable) { engine.stopLan() }
                }
            }
        }

    suspend fun <T> session(invitation: MpcInvitation, block: suspend (Session) -> T): T {
        val session = Session(invitation.qr.encodeToByteArray(), store.deviceSecret(), invitation.peers)
        return try {
            block(session)
        } finally {
            session.deviceSecret.fill(0)
            session.invitation.fill(0)
        }
    }

    suspend fun awaitPeers(session: Session, progress: (Int) -> Unit) {
        while (true) {
            val joined = engine.join(session).toSet()
            require(session.peers.containsAll(joined))
            progress(joined.size)
            if (joined.size == session.peers.size) return
            delay(500)
        }
    }
}
