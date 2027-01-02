package io.horizontalsystems.walletkit.mpc

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngine
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import uniffi.thwallet_mpc_uniffi.VaultFile
import java.util.concurrent.atomic.AtomicBoolean

data class DisplaySummary(
    val chainId: String,
    val to: String,
    val amount: String,
    val asset: String,
    val memo: String,
    val fee: String,
    val action: String,
    val changeVerified: Boolean,
    val changeAmount: String,
    val changeAddress: String,
    val details: List<Pair<String, String>>,
    val additionalOutputs: List<Pair<String, String>> = emptyList()
) {
    val cosmosReview = CosmosReview.from(this)
}

internal suspend fun ThwalletMpcEngineInterface.verifyEnvelope(
    envelope: String,
    vault: VaultFile,
    expected: List<ByteArray> = emptyList(),
    singleSignature: Boolean = false
): DisplaySummary = verifiedSummary(verify(envelope, vault), expected, singleSignature)

internal fun verifiedSummary(verified: String, expected: List<ByteArray>, singleSignature: Boolean = false): DisplaySummary {
    val review = verified.json()
    val inputs = review.getAsJsonArray("sighashes")
    require(inputs.size() > 0 && (!singleSignature || inputs.size() == 1))
    if (expected.isNotEmpty()) {
        require(expected.size == inputs.size() && expected.indices.all { i ->
            val bytes = inputs[i].asJsonArray.map { it.asInt.also { b -> require(b in 0..255) }.toByte() }.toByteArray()
            expected[i].contentEquals(bytes)
        }) { "Signing inputs differ from the transaction" }
    }
    return with(review.getAsJsonObject("summary")) {
        require(get("change_verified").asBoolean || (str("change_amount").isEmpty() && str("change_address").isEmpty())) {
            "The change output could not be verified"
        }
        fun rows(field: String) = getAsJsonArray(field).map {
            val pair = it.asJsonArray
            require(pair.size() == 2)
            pair[0].asString to pair[1].asString
        }
        DisplaySummary(str("chain_id"), str("to"), str("amount"), str("asset"), str("memo"),
            str("fee"), str("action"), get("change_verified").asBoolean, str("change_amount"),
            str("change_address"), rows("details"), rows("additional_outputs"))
    }
}

internal fun signatures(json: String) = JsonParser.parseString(json).asJsonArray.map {
    with(it.asJsonObject) {
        MpcSignature(str("compact").hexToByteArray(),
            get("recovery_id").takeUnless { it.isJsonNull }?.asInt,
            get("der").takeUnless { it.isJsonNull }?.asString?.hexToByteArray())
    }
}.also { require(it.isNotEmpty()) }

// Rotation changes the roster and encrypted share together. Review a single generation.
private suspend fun MpcVaultStore.signingSnapshot(record: MpcVaultRecord, password: ByteArray) =
    withContext(Dispatchers.IO) {
        synchronized(this@signingSnapshot) {
            lookup(record) to VaultFile(export(record.vaultId), password)
        }
    }

/** A single, short-lived approval bound to the exact bytes that were locally verified. */
class MpcApproval internal constructor(
    val summary: DisplaySummary,
    private val vault: VaultFile,
    private val request: MpcSigningRequest? = null,
    val returnsRelayReceipt: Boolean = false,
    private val sign: suspend (VaultFile, (String) -> Unit) -> List<MpcSignature>
) : AutoCloseable {
    private val consumed = AtomicBoolean()
    suspend fun approve(showQr: (String) -> Unit = {}): List<MpcSignature> {
        check(consumed.compareAndSet(false, true))
        return try {
            currentCoroutineContext().ensureActive()
            if (request == null) {
                // The guest's tap authorizes publishing its vote and entering the native round.
                withContext(NonCancellable + Dispatchers.IO) { sign(vault, showQr) }
            } else {
                // The host remains cancellable until every invited peer has explicitly approved.
                request.ensurePending()
                withContext(Dispatchers.IO) { sign(vault, showQr) }
            }
        } catch (error: Throwable) {
            request?.fail(error)
            throw error
        } finally {
            vault.password.fill(0)
        }
    }

    override fun close() {
        if (consumed.compareAndSet(false, true)) vault.password.fill(0)
    }
}

class MpcCoordinator(context: Context, onShareStaged: (MpcVaultRecord) -> Unit = {}) {
    private val engine by lazy { ThwalletMpcEngine() }
    val store by lazy { MpcVaultStore(context.applicationContext, engine, onShareStaged) }
    private val ceremony by lazy { MpcCeremony(context.applicationContext, engine, store) }
    val signingBus = MpcSigningBus()
    val migration by lazy { MpcMigrationController(engine, store, ceremony) }
    val cosigner by lazy { MpcCosignController(engine, store, ceremony) }

    // The kit can submit signed XDR but does not expose its account-sequence provider.
    // A chain RPC endpoint must never be inferred from or shared with the signing relay.
    private val settings by lazy { context.applicationContext.getSharedPreferences("mpc-chain-settings", Context.MODE_PRIVATE) }
    var stellarHorizon: String?
        get() = settings.getString("stellar-horizon", null)
        set(value) {
            value?.let { requireHttpsOrigin(it) }
            settings.edit().putString("stellar-horizon", value).apply()
        }

    var transport: MpcTransportConfig
        get() = ceremony.transport
        set(value) { ceremony.transport = value }

    fun reset() {
        signingBus.active.value?.cancel()
        store.reset()
        transport = MpcTransportConfig.LocalLan
        settings.edit().clear().apply()
    }

    suspend fun invitation(qr: String) = ceremony.parse(qr)

    suspend fun signEnvelope(record: MpcVaultRecord, chainId: String, bytes: ByteArray,
                             expectedInputs: List<ByteArray> = emptyList()): List<MpcSignature> {
        store.lookup(record)
        return signingBus.requestSignature(record.vaultId, chainId, bytes, expectedInputs)
    }

    suspend fun review(request: MpcSigningRequest, record: MpcVaultRecord, signers: List<Int>,
                       password: ByteArray): MpcApproval = try {
        require(request.vaultId == record.vaultId && signingBus.active.value === request)
        val (info, vault) = store.signingSnapshot(record, password)
        val threshold = info.record.threshold
        val selected = signers.toList()
        require(selected.firstOrNull() == info.localIndex && selected.distinct().size == threshold &&
            selected.size == threshold)
        val peers = selected.map { info.parties[it] }
        val data = invitationData(peers, threshold, "Sign").apply {
            addProperty("vaultId", record.vaultId)
            add("signers", JsonArray().apply { selected.forEach { add(it) } })
        }
        val raw = request.unsignedTxBytes
        val envelope = try {
            engine.reviewForVault(request.chainId, raw, vault)
        } finally {
            raw.fill(0)
        }
        val summary = engine.verifyEnvelope(envelope, vault, request.inputs)
        require(summary.chainId == request.chainId && signingBus.active.value === request)
        data.addProperty("payloadHash", envelope.encodeToByteArray().sha256().toHexString())
        MpcApproval(summary, VaultFile(vault.file, password.copyOf()), request) { local, showQr ->
            check(signingBus.active.value === request)
            ceremony.host("sign", data) { session, invite ->
                val protocol = MpcSigningProtocol(engine, invite, info.parties[info.localIndex])
                protocol.initiate(session, request, local, envelope, showQr) {
                    check(store.export(record.vaultId).contentEquals(local.file)) { "Vault rotated after review" }
                }
            }
        }
    } finally {
        password.fill(0)
    }
}

class MpcCosignController internal constructor(
    private val engine: ThwalletMpcEngineInterface,
    private val store: MpcVaultStore,
    private val ceremony: MpcCeremony
) {
    private val committed = MutableStateFlow(false)
    val signing = committed.asStateFlow()

    suspend fun review(qr: String, record: MpcVaultRecord, password: ByteArray): MpcApproval = try {
        val invite = ceremony.parse(qr)
        require(invite.operation == "sign" && invite.vaultId == record.vaultId)
        val (info, vault) = store.signingSnapshot(record, password)
        val signers = invite.signers
        require(signers.size == info.record.threshold && invite.threshold == info.record.threshold &&
            signers.map { info.parties[it] } == invite.peers && info.localIndex in signers)
        val protocol = MpcSigningProtocol(engine, invite, info.parties[info.localIndex])
        val (envelope, summary) = ceremony.session(invite) { protocol.review(it, vault) }
        MpcApproval(summary, VaultFile(vault.file, password.copyOf()),
            returnsRelayReceipt = protocol.isRelayLead) { local, _ ->
            check(committed.compareAndSet(false, true)) { "A co-signing operation is already running" }
            try {
                ceremony.session(invite) {
                    protocol.approveAndSign(it, local, envelope) {
                        check(store.export(record.vaultId).contentEquals(local.file)) { "Vault rotated after review" }
                    }
                }
            } finally {
                committed.value = false
            }
        }
    } finally {
        password.fill(0)
    }
}
