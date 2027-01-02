package io.horizontalsystems.walletkit.mpc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.thwallet_mpc_uniffi.ImportSettings
import uniffi.thwallet_mpc_uniffi.Session
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import uniffi.thwallet_mpc_uniffi.VaultFile

// A blocking native round can finish after the screen closes. Observe the result
// and persist it before allowing the caller to release its password and session.
internal suspend fun <T> finishRotation(block: suspend () -> T): T {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable + Dispatchers.IO) { block() }
}

class MpcMigrationController internal constructor(
    private val engine: ThwalletMpcEngineInterface,
    private val store: MpcVaultStore,
    private val ceremony: MpcCeremony
) {
    private val rotationLock = Mutex()

    suspend fun create(name: String, peers: List<String>, threshold: Int, password: ByteArray,
                       showQr: (String) -> Unit, joined: (Int) -> Unit): MpcVaultInfo = try {
        require(name.isNotBlank() && password.isNotEmpty() && peers.first() == store.deviceId())
        ceremony.host("keygen", invitationData(peers, threshold, name)) { session, invite ->
            showQr(invite.qr)
            ceremony.awaitPeers(session, joined)
            val file = engine.keygen(session, name, threshold.toUShort(), password)
            store.importVault(file, password)
        }
    } finally {
        password.fill(0)
    }

    suspend fun join(invite: MpcInvitation, password: ByteArray): MpcVaultInfo? = try {
        require(password.isNotEmpty() && invite.peers.first() != store.deviceId())
        ceremony.session(invite) { session ->
            require(invite.operation == "keygen" || invite.operation == "reshare")
            engine.join(session)
            when (invite.operation) {
                "keygen" -> store.importVault(
                    engine.keygen(session, invite.name, invite.threshold.toUShort(), password), password
                )
                "reshare" -> {
                    val epoch = engine.getPayload(session, invite.epochId).decodeToString(throwOnInvalidSequence = true)
                    require(epoch.encodeToByteArray().sha256().toHexString() == invite.fingerprint)
                    val id = publicRecord(epoch.json()).vaultId
                    require(id == invite.vaultId)
                    val plan = invite.data.getAsJsonObject("rotation")
                    val dealer = session.peers.indexOf(store.deviceId()) < plan.getAsJsonArray("dealers").size()
                    val old = if (dealer) VaultFile(store.export(id), password) else null
                    reshare(session, old, epoch, plan, invite.name, password)
                }
                else -> error("Expected a vault invitation")
            }
        }
    } finally {
        password.fill(0)
    }

    suspend fun vaultAddress(symbol: String, files: List<ByteArray>, password: ByteArray): String = try {
        require(files.size >= 2)
        engine.publicQuery(listOf("vult".encodeToByteArray(), symbol.encodeToByteArray(), files[0], files[1], password))
    } finally {
        password.fill(0)
    }

    suspend fun importVult(settings: ImportSettings, files: List<VaultFile>,
                           saltLen: UInt? = null, iterations: UInt? = null): List<ByteArray> = try {
        require(files.size >= 2)
        engine.importVult(settings, files, saltLen, iterations)
    } finally {
        settings.passwords.forEach { it.fill(0) }
        files.forEach { it.password.fill(0) }
    }

    suspend fun importMnemonic(settings: ImportSettings, words: ByteArray, passphrase: ByteArray): List<ByteArray> = try {
        engine.importMnemonic(settings, words, passphrase, vaultChains.keys.toList())
    } finally {
        settings.passwords.forEach { it.fill(0) }
        words.fill(0)
        passphrase.fill(0)
    }

    suspend fun importVault(bytes: ByteArray, password: ByteArray) = store.importVault(bytes, password)
    suspend fun export(vaultId: String) = withContext(Dispatchers.IO) { store.export(vaultId) }

    /** Rotate the old quorum into the specified new ordered device roster. */
    suspend fun rotate(record: MpcVaultRecord, name: String, dealers: List<Int>, recipients: List<String>,
                       threshold: Int, password: ByteArray, showQr: (String) -> Unit): MpcVaultInfo? = try {
        val info = store.lookup(record)
        require(dealers.first() == info.localIndex && dealers.size == info.record.threshold)
        val old = VaultFile(store.export(record.vaultId), password)
        val epoch = engine.epoch(old)
        val peers = dealers.map { info.parties[it] } + recipients.filter { it !in dealers.map { index -> info.parties[index] } }
        require(recipients.distinct().size == recipients.size && peers.containsAll(recipients))
        require(threshold in 2..recipients.size)
        val plan = JsonObject().apply {
            add("dealers", JsonArray().apply { dealers.forEach { add(it) } })
            add("recipients", JsonArray().apply { recipients.forEach { add(peers.indexOf(it)) } })
            addProperty("threshold", threshold)
        }
        val data = invitationData(peers, threshold, name).apply {
            addProperty("payloadHash", epoch.encodeToByteArray().sha256().toHexString())
            addProperty("vaultId", record.vaultId)
            add("rotation", plan)
        }
        ceremony.host("reshare", data) { session, invite ->
            engine.join(session)
            engine.putPayload(session, invite.epochId, epoch.encodeToByteArray())
            showQr(invite.qr)
            reshare(session, old, epoch, plan, name, password)
        }
    } finally {
        password.fill(0)
    }

    private suspend fun reshare(session: Session, old: VaultFile?, epoch: String, plan: JsonObject,
                                name: String, password: ByteArray): MpcVaultInfo? = rotationLock.withLock {
        val id = publicRecord(epoch.json()).vaultId
        store.requireRotationReady(id)
        // A retained recipient may be outside the old dealing quorum. Authenticate its
        // existing file locally without passing it to the engine as a dealer share.
        val previous = old?.file ?: store.currentShare(id)
        if (previous != null) require(engine.epoch(VaultFile(previous, password)).json() == epoch.json())
        finishRotation {
            val rotated = engine.reshare(session, old, epoch, plan.toString(), name, password)
                ?: return@finishRotation null
            require(publicRecord(engine.epoch(VaultFile(rotated, password)).json()).vaultId == id)
            store.install(rotated, password, previous, rotation = true)
        }
    }

    /** Keep recovered secrets scoped to the offline consumer. Never persist or send them. */
    suspend fun recover(files: List<VaultFile>, symbol: String? = null, consume: (List<ByteArray>) -> Unit) {
        try {
            require(files.size >= 2)
            val secrets = if (symbol == null) engine.recover(files) else {
                require(symbol in vaultChains)
                listOf(engine.recoverOverride(files, symbol))
            }
            try { consume(secrets) } finally { secrets.forEach { it.fill(0) } }
        } finally {
            files.forEach { it.password.fill(0) }
        }
    }
}
