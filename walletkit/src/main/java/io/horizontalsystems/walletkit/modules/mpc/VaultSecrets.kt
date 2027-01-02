package io.horizontalsystems.walletkit.modules.mpc

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/** Closed until network monitoring is installed and the initial offline check succeeds. */
internal class OfflineEntryGate(private val clear: () -> Unit) {
    var allowed by mutableStateOf(false)
        private set

    fun update(offline: Boolean) {
        val wasAllowed = allowed
        allowed = offline
        if (wasAllowed && !offline) clear()
    }
}

/** Keep ownership of every buffer even when the next read or the return to main is cancelled. */
internal suspend fun <T> withVaultDocuments(
    documents: List<T>,
    read: (T) -> ByteArray,
    consume: suspend (List<ByteArray>) -> Unit,
) {
    val files = ArrayList<ByteArray>(documents.size)
    try {
        for (document in documents) {
            runInterruptible(Dispatchers.IO) { files.add(read(document)) }
        }
        consume(files)
    } finally {
        files.forEach { it.fill(0) }
    }
}

/** Read into wipeable chunks. Growing a ByteArrayOutputStream leaves copies after each resize. */
internal fun readVaultBytes(stream: InputStream, limit: Int = 17 * 1024 * 1024): ByteArray {
    val chunks = mutableListOf<ByteArray>()
    val chunkSize = 8192
    var total = 0
    try {
        stream.use {
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val offset = total % chunkSize
                if (offset == 0) chunks.add(ByteArray(chunkSize))
                val read = it.read(chunks.last(), offset, chunkSize - offset)
                if (read < 0) break
                if (read == 0) throw IOException("Empty document read")
                require(read <= limit - total)
                total += read
            }
        }
        val result = ByteArray(total)
        chunks.forEachIndexed { index, chunk ->
            val start = index * chunkSize
            chunk.copyInto(result, start, endIndex = minOf(chunkSize, total - start))
        }
        return result
    } finally {
        chunks.forEach { it.fill(0) }
    }
}
