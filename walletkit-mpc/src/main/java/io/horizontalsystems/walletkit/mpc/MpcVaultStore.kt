package io.horizontalsystems.walletkit.mpc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.ec.CustomNamedCurves
import uniffi.thwallet_mpc_uniffi.ThwalletMpcEngineInterface
import uniffi.thwallet_mpc_uniffi.VaultFile
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun String.json() = JsonParser.parseString(this).asJsonObject
internal fun JsonObject.str(key: String) = get(key).asString
internal fun JsonObject.strings(key: String) = getAsJsonArray(key).map { it.asString }
internal fun JsonObject.bytes(key: String) =
    getAsJsonArray(key).map { it.asInt.also { n -> require(n in 0..255) }.toByte() }.toByteArray()

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)

class MpcVaultInfo internal constructor(
    val record: MpcVaultRecord,
    val parties: List<String>,
    val localIndex: Int,
    private val keys: Map<String, ByteArray>,
    private val addresses: Map<String, String>
) {
    fun publicKey(symbol: String) = keys.getValue(symbol).copyOf()
    fun address(symbol: String): String {
        // TON's engine result is an Ed25519 key. The TON kit chooses the wallet contract.
        require(symbol != "TON") { "Derive the TON wallet from the public key" }
        return addresses.getValue(symbol)
    }
}

// The native engine exposes addresses and the authenticated public epoch. Kits also need
// the compressed child key. Check this public BIP-32 derivation against native derive().
internal fun publicChild(ec: ByteArray, chainCode: ByteArray, purpose: Int, coin: Int): ByteArray {
    val curve = CustomNamedCurves.getByName("secp256k1")
    var point = curve.curve.decodePoint(ec)
    var code = chainCode
    for (index in intArrayOf(purpose, coin, 0, 0, 0)) {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(code, "HmacSHA512"))
        val bytes = mac.doFinal(ByteBuffer.allocate(37).put(point.getEncoded(true)).putInt(index).array())
        val tweak = BigInteger(1, bytes.copyOfRange(0, 32))
        require(tweak < curve.n)
        point = point.add(curve.g.multiply(tweak)).normalize()
        require(!point.isInfinity)
        code = bytes.copyOfRange(32, 64)
    }
    return point.getEncoded(true)
}

internal val vaultChains = mapOf(
    "BTC" to 0, "LTC" to 2, "BCH" to 145, "DOGE" to 3, "DASH" to 5, "ECASH" to 899,
    "ZEC" to 133, "ETH" to 60, "THOR" to 931, "MAYA" to 931, "GAIA" to 118,
    "TRON" to 195, "XRP" to 144, "SOL" to null, "NEAR" to null, "STELLAR" to null, "TON" to null
)

internal fun publicRecord(epoch: JsonObject): MpcVaultRecord {
    val ec = epoch.getAsJsonObject("ecdsa")
    val root = ec.bytes("root")
    val ed = epoch.getAsJsonObject("eddsa").bytes("root")
    val code = ec.bytes("chain_code")
    return MpcVaultRecord(
        (root + ed + code).sha256().toHexString(), root.toHexString(), ed.toHexString(),
        code.toHexString(), ec.get("threshold").asInt, epoch.getAsJsonArray("parties").size()
    ).also { MpcVaultBackupCodec.encode(it) }
}

/** The Android Keystore protects the transport identity and the locally cached public index.
 * Share bytes remain in their original password-encrypted native format, including on export.
 */
class MpcVaultStore internal constructor(
    context: Context,
    private val engine: ThwalletMpcEngineInterface,
    private val onShareStaged: (MpcVaultRecord) -> Unit = {}
) {
    private val root = File(context.noBackupFilesDir, "mpc").apply { check(isDirectory || mkdir()) }
    private val cache = ConcurrentHashMap<String, MpcVaultInfo>()
    private val key by lazy {
        val alias = "thwallet-mpc-device-v1"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keys.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private fun file(name: String) = AtomicFile(File(root, name))

    @Synchronized
    private fun write(name: String, data: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.encodeToByteArray())
        val target = file(name)
        val stream = target.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(cipher.doFinal(data))
            target.finishWrite(stream)
        } catch (error: Throwable) {
            target.failWrite(stream)
            throw error
        }
    }

    @Synchronized
    private fun read(name: String): ByteArray {
        val bytes = file(name).readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(name.encodeToByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    @Synchronized
    internal fun deviceSecret(): ByteArray {
        val name = "identity"
        val base = file(name).baseFile
        if (!base.exists() && !File(base.path + ".bak").exists()) {
            val secret = ByteArray(32).also(SecureRandom()::nextBytes)
            try { write(name, secret) } finally { secret.fill(0) }
        }
        return read(name)
    }

    suspend fun deviceId(): String = withContext(Dispatchers.IO) {
        val secret = deviceSecret()
        try { engine.deviceId(secret) } finally { secret.fill(0) }
    }

    private val journal = MpcShareJournal(
        read = { name ->
            val base = file(name).baseFile
            if (base.exists() || File(base.path + ".bak").exists()) read(name) else null
        },
        write = ::write,
        remove = { name -> file(name).delete() }
    )

    private fun unpack(data: ByteArray): Pair<JsonObject, ByteArray> {
        val buffer = ByteBuffer.wrap(data)
        val length = buffer.int
        require(length in 1..buffer.remaining())
        val meta = ByteArray(length).also { buffer.get(it) }.decodeToString().json()
        return meta to ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun info(meta: JsonObject): MpcVaultInfo {
        val epoch = meta.getAsJsonObject("epoch")
        val parties = epoch.strings("parties")
        val overrides = epoch.getAsJsonObject("overrides").entrySet().associate {
            it.key.uppercase() to it.value.asJsonObject.bytes("root")
        }
        val record = publicRecord(epoch)
        val keys = vaultChains.mapValues { (symbol, coin) ->
            overrides[symbol] ?: if (coin == null) record.eddsaPubKeyHex.hexToByteArray()
            else publicChild(record.ecdsaPubKeyHex.hexToByteArray(), record.chainCodeHex.hexToByteArray(),
                if (symbol == "BTC" || symbol == "LTC") 84 else 44, coin)
        }
        return MpcVaultInfo(record, parties, parties.indexOf(meta.str("device")).also { require(it >= 0) },
            keys, meta.getAsJsonObject("addresses").entrySet().associate { it.key to it.value.asString })
    }

    @Synchronized
    fun lookup(record: MpcVaultRecord): MpcVaultInfo {
        if (record.isFastVault) throw FastVaultDisabledException()
        val info = cache.computeIfAbsent(record.vaultId) { info(unpack(requireNotNull(journal.latest(it))).first) }
        require(record.sameVaultAs(info.record)) { "Vault identity does not match this device" }
        return info
    }

    @Synchronized
    fun export(vaultId: String): ByteArray = requireNotNull(currentShare(vaultId))

    /** Replayable after termination at any point between installation and account persistence. */
    @Synchronized
    fun reconcile(record: MpcVaultRecord, persist: (MpcVaultRecord) -> Unit) {
        if (record.isFastVault) throw FastVaultDisabledException()
        journal.reconcile(record.vaultId) { bytes ->
            val current = info(unpack(bytes).first)
            require(record.sameVaultAs(current.record))
            cache[record.vaultId] = current
            persist(current.record)
        }
    }

    @Synchronized
    fun delete(vaultId: String) {
        journal.delete(vaultId)
        cache.remove(vaultId)
    }

    @Synchronized
    internal fun reset() {
        cache.clear()
        root.listFiles()?.forEach { it.delete() }
    }

    @Synchronized
    internal fun requireRotationReady(id: String) {
        check(journal.awaitingAccount(id) == null) { "Finish the previous rotation before rotating again" }
    }

    @Synchronized
    internal fun currentShare(id: String): ByteArray? =
        journal.latest(id)?.let { unpack(it).second }

    /** An ordinary restore can reopen the same file, but cannot roll back a rotation. */
    suspend fun importVault(file: ByteArray, password: ByteArray): MpcVaultInfo =
        install(file, password, null, rotation = false)

    /** A new rotation recipient may have no account yet when the app is interrupted.
     * Require both the vault ID and the share password. Never enumerate other PIN levels.
     */
    suspend fun resumeRotation(vaultId: String, password: ByteArray): MpcVaultInfo = try {
        withContext(Dispatchers.IO) {
            val file = synchronized(this@MpcVaultStore) {
                unpack(requireNotNull(journal.awaitingAccount(vaultId))).second
            }
            importVault(file, password)
        }
    } finally {
        password.fill(0)
    }

    internal suspend fun install(
        file: ByteArray, password: ByteArray, previous: ByteArray?, rotation: Boolean
    ): MpcVaultInfo = try {
        withContext(Dispatchers.IO) {
            require(password.isNotEmpty() && file.size in 1..17 * 1024 * 1024)
            val vault = VaultFile(file.copyOf(), password)
            val localId = deviceId()
            verifyShareOwner(vault, localId, engine::sharePartyId)
            val epoch = engine.epoch(vault).json()
            val addresses = JsonObject()
            val meta = JsonObject().apply {
                add("epoch", epoch)
                addProperty("device", localId)
                add("addresses", addresses)
            }
            val pending = info(meta)
            val id = pending.record.vaultId
            val record = pending.record
            // epoch() authenticated the public roots and any imported per-chain overrides.
            // Derive public addresses without decrypting the password-protected file 17 more times.
            val roots = listOf(record.ecdsaPubKeyHex, record.eddsaPubKeyHex, record.chainCodeHex).map { it.hexToByteArray() }
            val overrides = epoch.getAsJsonObject("overrides").keySet().map { it.uppercase() }
            for (symbol in vaultChains.keys) {
                val chain = symbol.encodeToByteArray()
                val address = engine.publicQuery(listOf("address".encodeToByteArray(), chain, pending.publicKey(symbol)))
                if (symbol !in overrides) {
                    require(address == engine.publicQuery(listOf("derive".encodeToByteArray(), chain) + roots))
                }
                addresses.addProperty(symbol, address)
            }
            require(addresses.str("ETH") == engine.derive(vault, "ETH"))
            val result = info(meta)
            val bytes = meta.toString().encodeToByteArray()
            synchronized(this@MpcVaultStore) {
                val current = currentShare(id)
                require(current.contentEquals(previous) || current.contentEquals(vault.file)) {
                    "The installed share changed or belongs to a different epoch"
                }
                val packed = ByteBuffer.allocate(4 + bytes.size + vault.file.size)
                    .putInt(bytes.size).put(bytes).put(vault.file).array()
                if (rotation) journal.stage(id, packed)
                else if (current == null) journal.install(id, packed)
                cache[id] = result
            }
            // Notify outside the store lock. If the process dies here, account load replays it.
            if (rotation) withContext(Dispatchers.Main.immediate) { onShareStaged(result.record) }
            result
        }
    } finally {
        password.fill(0)
    }
}
