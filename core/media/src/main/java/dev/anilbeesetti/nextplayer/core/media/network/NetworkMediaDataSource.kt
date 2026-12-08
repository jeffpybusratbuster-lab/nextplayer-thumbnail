package dev.anilbeesetti.nextplayer.core.media.network

import android.media.MediaDataSource
import dev.anilbeesetti.nextplayer.core.common.Logger
import java.io.InputStream
import kotlinx.coroutines.runBlocking

/**
 * [MediaDataSource] that reads a remote video through a [NetworkClient] by seeking.
 *
 * Instead of downloading the file (or sparse windows of it) into a temp file, the retriever
 * asks for exactly the bytes it needs: [readAt] opens a stream at the requested [position]
 * through [NetworkClient.openStream] and reads only that range. Seeks reopen the stream at the
 * new position; sequential reads reuse the open stream. Nothing is ever written to disk, so
 * thumbnails no longer grow the app cache with temp files.
 *
 * `readAt` is a blocking call made by the framework on its own threads, while
 * [NetworkClient.openStream] is a suspend function: the bridge is [runBlocking], which is safe
 * here because the framework never calls `readAt` on the main thread and the client runs its
 * I/O on `Dispatchers.IO`. `readAt` may be called from several retriever threads, so the
 * stream and its position are guarded by [lock].
 */
class NetworkMediaDataSource(
    private val client: NetworkClient,
    private val path: String,
    private val size: Long,
) : MediaDataSource() {

    private val lock = Any()
    private var stream: InputStream? = null
    private var streamPosition: Long = -1
    private var closed: Boolean = false

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        if (position < 0) return -1
        synchronized(lock) {
            if (closed) return -1
            if (this.size > 0 && position >= this.size) return -1
            if (stream == null || streamPosition != position) {
                runCatching { stream?.close() }
                stream = try {
                    runBlocking {
                        client.openStream(
                            path,
                            position,
                        )
                    }
                } catch (e: Exception) {
                    Logger.logError(
                        TAG,
                        "Seek read failed for $path at $position: ${e.message}",
                    )
                    stream = null
                    streamPosition = -1
                    return -1
                }
                streamPosition = position
            }
            val input = stream ?: return -1
            var totalRead = 0
            while (totalRead < size) {
                val read = try {
                    input.read(
                        buffer,
                        offset + totalRead,
                        size - totalRead,
                    )
                } catch (e: Exception) {
                    Logger.logError(
                        TAG,
                        "Read failed for $path at ${position + totalRead}: ${e.message}",
                    )
                    runCatching { stream?.close() }
                    stream = null
                    streamPosition = -1
                    break
                }
                // -1 is EOF. A 0 must end the read too: the loop would spin forever on it.
                if (read <= 0) break
                totalRead += read
                streamPosition += read
            }
            return if (totalRead == 0) -1 else totalRead
        }
    }

    override fun getSize(): Long = if (size > 0) size else -1

    override fun close() {
        synchronized(lock) {
            closed = true
            runCatching { stream?.close() }
            stream = null
            streamPosition = -1
        }
    }

    private companion object {
        const val TAG = "NetworkMediaDataSource"
    }
}
