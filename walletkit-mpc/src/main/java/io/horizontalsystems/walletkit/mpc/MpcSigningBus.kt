package io.horizontalsystems.walletkit.mpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class MpcSignature(val compact: ByteArray, val recoveryId: Int?, val der: ByteArray?) {
    init {
        require(compact.size == 64)
    }
}

/** Held only while the approved operation is running, including across a screen lock. */
class MpcSigningProgress internal constructor(val qr: String? = null)

class MpcSigningRequest internal constructor(
    val vaultId: String,
    val chainId: String,
    unsignedTxBytes: ByteArray,
    expectedInputs: List<ByteArray>,
    onFinished: (MpcSigningRequest) -> Unit = {}
) {
    private val result = CompletableDeferred<List<MpcSignature>>()
    private val bytes = unsignedTxBytes.copyOf()
    internal val inputs = expectedInputs.map { it.copyOf() }
    internal val unsignedTxBytes get() = bytes.copyOf()
    private val progress = MutableStateFlow<MpcSigningProgress?>(null)
    val signing = progress.asStateFlow()

    init {
        result.invokeOnCompletion {
            wipeInputs()
            progress.value = null
            onFinished(this)
        }
    }

    private fun wipeInputs() {
        bytes.fill(0)
        inputs.forEach { it.fill(0) }
    }

    @Synchronized
    internal fun ensurePending() {
        if (result.isCompleted || progress.value != null) {
            throw CancellationException("This request is no longer awaiting approval")
        }
    }

    // This transition races atomically with cancel(). No QR display or peer registration
    // commits a request. Once all approvals match, native signing owns completion.
    internal suspend fun commit(qr: String, sign: suspend () -> List<MpcSignature>): List<MpcSignature> {
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            ensurePending()
            progress.value = MpcSigningProgress(qr)
            wipeInputs()
        }
        return withContext(NonCancellable) {
            try {
                sign().also { check(complete(it)) }
            } catch (error: Throwable) {
                fail(error)
                throw error
            }
        }
    }

    internal suspend fun await() = result.await()

    @Synchronized
    internal fun complete(signatures: List<MpcSignature>): Boolean {
        require(signatures.isNotEmpty() && (inputs.isEmpty() || signatures.size == inputs.size))
        return result.complete(signatures)
    }

    @Synchronized
    internal fun fail(error: Throwable) = result.completeExceptionally(error)

    @Synchronized
    fun cancel() = progress.value == null && fail(CancellationException("Vault signing cancelled"))
}

/** There can only be one approval sheet. Never overwrite a pending request or reuse its result. */
class MpcSigningBus {
    private val current = MutableStateFlow<MpcSigningRequest?>(null)
    val active = current.asStateFlow()

    suspend fun requestSignature(
        vaultId: String,
        chainId: String,
        unsignedTxBytes: ByteArray,
        expectedInputs: List<ByteArray> = emptyList()
    ): List<MpcSignature> {
        require(vaultId.isNotBlank() && chainId.isNotBlank() && unsignedTxBytes.isNotEmpty())
        val request = MpcSigningRequest(vaultId, chainId, unsignedTxBytes, expectedInputs) { finished ->
            current.compareAndSet(finished, null)
        }
        return try {
            check(current.compareAndSet(null, request)) { "Another vault signing request is pending" }
            withTimeout(15 * 60_000L) { request.await() }
        } finally {
            request.cancel()
        }
    }
}
