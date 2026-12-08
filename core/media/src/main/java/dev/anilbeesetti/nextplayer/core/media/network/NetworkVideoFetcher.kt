package dev.anilbeesetti.nextplayer.core.media.network

import android.content.Context
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import dev.anilbeesetti.nextplayer.core.common.Logger
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.FileSystem
import okio.Path.Companion.toOkioPath

/**
 * Coil data for one network video's thumbnail.
 *
 * The fetcher resolves the connection itself, so the UI only passes the identity of the file it
 * already listed. [sizeBytes] and [modifiedMillis] come from that listing and make the disk cache
 * key change when the file is replaced.
 */
data class NetworkVideoSource(
    val connectionId: Long,
    val filePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val modifiedMillis: Long?,
) {
    /** Stable across browses; changes when the file is replaced or its size changes. */
    fun diskCacheKey(): String =
        "network-video-thumb:$connectionId:$filePath:$sizeBytes:${modifiedMillis ?: 0}"
}

/** Metadata carried with the fetched source; the retrievers ignore it and read the file path. */
class NetworkVideoMetadata(
    val connectionId: Long,
    val filePath: String,
    val sizeBytes: Long,
    val modifiedMillis: Long?,
) : ImageSource.Metadata()

/**
 * Coil [Fetcher] that extracts a thumbnail from a video reached over SMB/FTP/SFTP/WebDAV.
 *
 * The video itself is never streamed to the player for this: a bounded, sparse copy is
 * materialized in the app cache directory ([materialize]) and handed to the existing
 * `VideoThumbnailDecoder` as a plain file, so the framework and ffmpeg retrievers work exactly
 * like they do for local files. The copy is deleted when Coil closes the image source, and the
 * decoded JPEG lives on in Coil's disk cache under the request's disk cache key, so a folder is
 * only ever fetched once per video.
 *
 * A fresh client is created per fetch and disconnected afterwards; the browse/playback client is
 * never touched. At most [MAX_CONCURRENT_FETCHES] downloads run at once, and scrolling away
 * cancels the copy.
 */
class NetworkVideoFetcher(
    private val data: NetworkVideoSource,
    private val options: Options,
    private val connectionResolver: NetworkConnectionResolver,
    private val clientFactory: NetworkClientFactory,
    private val semaphore: Semaphore,
) : Fetcher {

    override suspend fun fetch(): FetchResult? = semaphore.withPermit {
        Logger.logDebug(
            TAG,
            "Fetching thumbnail for ${data.filePath} (${data.sizeBytes} bytes)",
        )
        val connection = connectionResolver.connection(data.connectionId)
            ?: run {
                Logger.logError(
                    TAG,
                    "No saved connection for id ${data.connectionId}; " +
                        "cannot fetch ${data.filePath}",
                )
                return@withPermit null
            }
        val client = clientFactory.create(connection)
        val tempFile = createTempFile(options.context)
        try {
            val connectResult = client.connect()
            if (connectResult.isFailure) {
                Logger.logError(
                    TAG,
                    "Connect failed for ${data.filePath}: " +
                        "${connectResult.exceptionOrNull()?.message}",
                )
                return@withPermit null
            }
            val fileSize = data.sizeBytes.takeIf { it > 0 }
                ?: client.fileSize(data.filePath)
            materialize(
                client,
                data.filePath,
                fileSize,
                tempFile,
            )
            Logger.logDebug(
                TAG,
                "Materialized ${data.filePath} -> ${tempFile.length()} bytes",
            )
            SourceFetchResult(
                source = ImageSource(
                    file = tempFile.toOkioPath(),
                    fileSystem = FileSystem.SYSTEM,
                    diskCacheKey = options.diskCacheKey,
                    closeable = DeleteTempFile(tempFile),
                    metadata = NetworkVideoMetadata(
                        connectionId = data.connectionId,
                        filePath = data.filePath,
                        sizeBytes = fileSize,
                        modifiedMillis = data.modifiedMillis,
                    ),
                ),
                mimeType = networkVideoMimeType(data.fileName),
                dataSource = DataSource.NETWORK,
            )
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            Logger.logError(
                TAG,
                "Fetch failed for ${data.filePath}: ${e.message}",
            )
            tempFile.delete()
            null
        } finally {
            runCatching { client.disconnect() }
        }
    }

    class Factory(
        private val connectionResolver: NetworkConnectionResolver,
        private val clientFactory: NetworkClientFactory,
    ) : Fetcher.Factory<NetworkVideoSource> {
        private val semaphore = Semaphore(MAX_CONCURRENT_FETCHES)

        override fun create(
            data: NetworkVideoSource,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? = NetworkVideoFetcher(
            data = data,
            options = options,
            connectionResolver = connectionResolver,
            clientFactory = clientFactory,
            semaphore = semaphore,
        )
    }

    companion object {
        const val MAX_CONCURRENT_FETCHES = 2
        const val TAG = "NetworkVideoFetcher"
    }
}

/** Memory-cache key for [NetworkVideoSource]; the disk cache uses the request's disk cache key. */
class NetworkVideoKeyer : Keyer<NetworkVideoSource> {
    override fun key(data: NetworkVideoSource, options: Options): String? = data.diskCacheKey()
}

private class DeleteTempFile(private val file: File) : AutoCloseable {
    override fun close() {
        runCatching { file.delete() }
    }
}

private fun createTempFile(context: Context): File {
    val dir = File(
        context.cacheDir,
        "network-video-thumbnails",
    ).apply { mkdirs() }
    return File.createTempFile(
        "nvt-",
        ".tmp",
        dir,
    )
}

/**
 * A byte range to copy from the remote file into the sparse temp file.
 *
 * The temp file is created at the remote file's full length (when known) with unwritten regions
 * left as zeros, so a parser sees the right size and finds the container header wherever it is.
 */
internal data class ByteWindow(val offset: Long, val length: Long)

/** Whole files up to this size are downloaded as-is; larger ones are fetched as windows. */
internal const val FULL_DOWNLOAD_MAX_BYTES = 64L * 1024 * 1024

/**
 * Size of the head window fetched from a large file.
 *
 * The head must hold the container header, the `moov` atom when it sits first, and the first
 * video samples: real-world files can push the first keyframe past a small window with a large
 * header or leading metadata, and the retrievers cannot parse or decode anything without them.
 */
internal const val HEAD_WINDOW_BYTES = 32L * 1024 * 1024

/** Size of the window fetched around the 33% frame position of a large file. */
internal const val WINDOW_BYTES = 8L * 1024 * 1024

/**
 * Size of the tail window fetched from a large file.
 *
 * The tail must hold the `moov` atom when it sits last; long videos grow it past a small
 * window, and without a complete `moov` the retrievers cannot open the file at all.
 */
internal const val TAIL_WINDOW_BYTES = 16L * 1024 * 1024

/** Default thumbnail frame position (matches `ApplicationPreferences`); used as a byte fraction. */
internal const val FRAME_POSITION_FRACTION = 0.33f

/**
 * Which byte ranges of a remote file of [fileSize] bytes need to be present locally for the
 * thumbnail decoder to work.
 *
 * Small files are copied whole. Large files get a generous head (container header, `moov` when
 * it is first, plus the first frames), the tail (`moov` when it is last), and a window around
 * the default 33% frame position — the byte offset of a frame tracks its time offset closely
 * enough for roughly constant-bitrate video. Unknown size ([fileSize] <= 0) can only offer
 * the head.
 */
internal fun materializationPlan(fileSize: Long): List<ByteWindow> {
    if (fileSize <= 0) {
        return listOf(
            ByteWindow(
                offset = 0,
                length = FULL_DOWNLOAD_MAX_BYTES,
            ),
        )
    }
    if (fileSize <= FULL_DOWNLOAD_MAX_BYTES) {
        return listOf(
            ByteWindow(
                offset = 0,
                length = fileSize,
            ),
        )
    }
    val midOffset = (fileSize * FRAME_POSITION_FRACTION).toLong() - WINDOW_BYTES / 2
    return listOf(
        ByteWindow(
            offset = 0,
            length = HEAD_WINDOW_BYTES,
        ),
        ByteWindow(
            offset = midOffset.coerceAtLeast(HEAD_WINDOW_BYTES),
            length = WINDOW_BYTES,
        ),
        ByteWindow(
            offset = fileSize - TAIL_WINDOW_BYTES,
            length = TAIL_WINDOW_BYTES,
        ),
    ).sortedBy { it.offset }
}

/**
 * Writes the ranges from [materializationPlan] into [tempFile], each at its true offset.
 * The file is pre-sized to [fileSize] when known so parsers see the real length; gaps stay zero.
 * Throws on I/O failure; the caller deletes the temp file.
 */
internal suspend fun materialize(
    client: NetworkClient,
    path: String,
    fileSize: Long,
    tempFile: File,
) {
    RandomAccessFile(
        tempFile,
        "rw",
    ).use { raf ->
        if (fileSize > 0) raf.setLength(fileSize)
        for (window in materializationPlan(fileSize)) {
            client.openStream(
                path,
                window.offset,
            ).use { input ->
                raf.seek(window.offset)
                var remaining = window.length
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (remaining > 0) {
                    coroutineContext.ensureActive()
                    val toRead = minOf(
                        buffer.size.toLong(),
                        remaining,
                    ).toInt()
                    val read = input.read(
                        buffer,
                        0,
                        toRead,
                    )
                    // -1 is EOF. A 0 must end the window too: the loop would spin
                    // forever on it (remaining never decreases), and no bytes arrive.
                    if (read <= 0) break
                    raf.write(
                        buffer,
                        0,
                        read,
                    )
                    remaining -= read
                }
            }
        }
    }
}
