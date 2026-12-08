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
import kotlinx.coroutines.CancellationException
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
    /**
     * Stable across browses; changes when the file is replaced or its size changes.
     *
     * The `v2` marker invalidates thumbnails decoded from the old sparse temp files: those
     * decodes stored green garbage frames under `v1` keys, and they must never be served again.
     */
    fun diskCacheKey(): String =
        "network-video-thumb:v2:$connectionId:$filePath:$sizeBytes:${modifiedMillis ?: 0}"
}

/**
 * Metadata carried with the fetched source.
 *
 * The decoder reads the video by seeking through the network client
 * ([NetworkMediaDataSource]) instead of reading the file path: the source file is an empty
 * placeholder, present only because Coil's [ImageSource] is file-based.
 */
class NetworkVideoMetadata(
    val connectionId: Long,
    val filePath: String,
    val sizeBytes: Long,
    val modifiedMillis: Long?,
) : ImageSource.Metadata()

/**
 * Coil [Fetcher] for thumbnails of videos reached over SMB/FTP/SFTP/WebDAV.
 *
 * The fetcher only resolves the connection and verifies the file exists with a known size. It
 * downloads nothing: the [VideoThumbnailDecoder] reads the frame by seeking through a
 * [NetworkMediaDataSource] backed by the same client, so no temp file is ever materialized and
 * the app cache no longer grows with thumbnail downloads. The decoded JPEG lives on in Coil's
 * disk cache under the request's disk cache key, so a folder is only ever read once per video.
 *
 * A fresh client is created per fetch and disconnected afterwards; the browse/playback client is
 * never touched. At most [MAX_CONCURRENT_FETCHES] fetches run at once, and scrolling away
 * cancels the fetch.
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
        val placeholder = createTempFile(options.context)
        try {
            val connectResult = client.connect()
            if (connectResult.isFailure) {
                Logger.logError(
                    TAG,
                    "Connect failed for ${data.filePath}: " +
                        "${connectResult.exceptionOrNull()?.message}",
                )
                placeholder.delete()
                return@withPermit null
            }
            val fileSize = data.sizeBytes.takeIf { it > 0 }
                ?: client.fileSize(data.filePath)
            if (fileSize <= 0) {
                Logger.logError(
                    TAG,
                    "Cannot determine the size of ${data.filePath}; " +
                        "seek reads need a known size",
                )
                placeholder.delete()
                return@withPermit null
            }
            Logger.logDebug(
                TAG,
                "Thumbnail for ${data.filePath} will be read by seeking " +
                    "(${fileSize} bytes, no temp file)",
            )
            SourceFetchResult(
                source = ImageSource(
                    file = placeholder.toOkioPath(),
                    fileSystem = FileSystem.SYSTEM,
                    diskCacheKey = options.diskCacheKey,
                    closeable = DeleteTempFile(placeholder),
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
            placeholder.delete()
            throw e
        } catch (e: Exception) {
            Logger.logError(
                TAG,
                "Fetch failed for ${data.filePath}: ${e.message}",
            )
            placeholder.delete()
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

/**
 * An empty placeholder file: Coil's [ImageSource] is file-based, so the fetch result needs a
 * file even though the decoder never reads it — the frame comes from
 * [NetworkMediaDataSource] instead. Zero bytes, deleted when Coil closes the image source.
 */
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
