package dev.anilbeesetti.nextplayer.core.media.network

import dev.anilbeesetti.nextplayer.core.model.NetworkFile
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The thumbnail fetcher only ever downloads bounded windows of a remote video, so the plan that
 * decides which bytes to fetch — and the sparse file it is written into — is where the feature
 * lives or dies. These tests pin that behaviour down with a fake client.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkVideoFetcherTest {

    private val mb = 1024L * 1024

    @Test
    fun `small file is copied whole`() {
        val plan = materializationPlan(fileSize = 10 * mb)
        assertEquals(
            listOf(
                ByteWindow(
                    offset = 0,
                    length = 10 * mb,
                ),
            ),
            plan,
        )
    }

    @Test
    fun `file at the full-download limit is copied whole`() {
        val plan = materializationPlan(fileSize = FULL_DOWNLOAD_MAX_BYTES)
        assertEquals(
            listOf(
                ByteWindow(
                    offset = 0,
                    length = FULL_DOWNLOAD_MAX_BYTES,
                ),
            ),
            plan,
        )
    }

    @Test
    fun `large file gets head mid and tail windows`() {
        val fileSize = 100 * mb
        val plan = materializationPlan(fileSize = fileSize)

        assertEquals(
            3,
            plan.size,
        )
        assertEquals(
            ByteWindow(
                offset = 0,
                length = HEAD_WINDOW_BYTES,
            ),
            plan[0],
        )
        assertEquals(
            ByteWindow(
                offset = fileSize - TAIL_WINDOW_BYTES,
                length = TAIL_WINDOW_BYTES,
            ),
            plan[2],
        )
        // Mid window: 8 MB around the 33% frame position, after the head, before the tail.
        assertEquals(
            WINDOW_BYTES,
            plan[1].length,
        )
        assertTrue(plan[1].offset >= HEAD_WINDOW_BYTES)
        assertTrue(plan[1].offset + plan[1].length <= fileSize - TAIL_WINDOW_BYTES)
        val expectedMid = ((fileSize * FRAME_POSITION_FRACTION).toLong() - WINDOW_BYTES / 2)
            .coerceAtLeast(HEAD_WINDOW_BYTES)
        assertEquals(
            expectedMid,
            plan[1].offset,
        )
    }

    @Test
    fun `unknown size can only offer the head`() {
        assertEquals(
            listOf(
                ByteWindow(
                    offset = 0,
                    length = FULL_DOWNLOAD_MAX_BYTES,
                ),
            ),
            materializationPlan(fileSize = 0),
        )
        assertEquals(
            listOf(
                ByteWindow(
                    offset = 0,
                    length = FULL_DOWNLOAD_MAX_BYTES,
                ),
            ),
            materializationPlan(fileSize = -1),
        )
    }

    @Test
    fun `cache key changes when the file changes`() {
        val source = NetworkVideoSource(
            connectionId = 3,
            filePath = "Movies/ep.mkv",
            fileName = "ep.mkv",
            sizeBytes = 1234,
            modifiedMillis = 5678,
        )
        assertEquals(
            "network-video-thumb:3:Movies/ep.mkv:1234:5678",
            source.diskCacheKey(),
        )
        assertEquals(
            source.diskCacheKey(),
            source.copy().diskCacheKey(),
        )
        assertTrue(source.copy(sizeBytes = 1235).diskCacheKey() != source.diskCacheKey())
        assertTrue(source.copy(modifiedMillis = null).diskCacheKey() != source.diskCacheKey())
        assertTrue(source.copy(connectionId = 4).diskCacheKey() != source.diskCacheKey())
    }

    @Test
    fun `materialize writes windows at their true offsets and leaves holes zero`() = runTest {
        val fileSize = 100 * mb
        val bytes = ByteArray(fileSize.toInt()) { index -> (index % 251).toByte() }
        val tempFile = File.createTempFile(
            "nvt-test-",
            ".tmp",
        )

        try {
            materialize(
                client = FakeNetworkClient(bytes),
                path = "Movies/ep.mkv",
                fileSize = fileSize,
                tempFile = tempFile,
            )

            assertEquals(
                fileSize,
                tempFile.length(),
            )
            val actual = tempFile.readBytes()
            val plan = materializationPlan(fileSize)
            for (window in plan) {
                for (offset in window.offset until window.offset + window.length step 997) {
                    assertEquals(
                        "byte at $offset should come from the remote file",
                        bytes[offset.toInt()],
                        actual[offset.toInt()],
                    )
                }
            }
            // A hole between the mid window and the tail reads as zero.
            val holeOffset = (50 * mb).toInt()
            assertEquals(
                0.toByte(),
                actual[holeOffset],
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `materialize terminates when the stream returns zero`() = runTest {
        val fileSize = 100 * mb
        val tempFile = File.createTempFile(
            "nvt-test-",
            ".tmp",
        )

        try {
            // A stream that answers 0 once and then EOF must end the window copy,
            // not spin the read loop forever (remaining never decreases on a 0 read).
            materialize(
                client = ZeroReadNetworkClient(),
                path = "Movies/ep.mkv",
                fileSize = fileSize,
                tempFile = tempFile,
            )

            assertEquals(
                fileSize,
                tempFile.length(),
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `mime type follows the file extension`() {
        assertEquals(
            "video/mp4",
            networkVideoMimeType("clip.mp4"),
        )
        assertEquals(
            "video/x-matroska",
            networkVideoMimeType("clip.mkv"),
        )
        assertEquals(
            "video/*",
            networkVideoMimeType("clip.unknown"),
        )
    }

    private class FakeNetworkClient(private val bytes: ByteArray) : NetworkClient {
        override val rootPath: String = "/"

        override suspend fun connect(): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect() {}

        override fun isConnected(): Boolean = true

        override suspend fun listFiles(path: String): Result<List<NetworkFile>> =
            Result.success(emptyList())

        override suspend fun fileSize(path: String): Long = bytes.size.toLong()

        override suspend fun openStream(path: String, offset: Long): InputStream =
            ByteArrayInputStream(
                bytes,
                offset.toInt(),
                bytes.size - offset.toInt(),
            )
    }

    /** A client whose streams answer 0 once and then EOF on every read. */
    private class ZeroReadNetworkClient : NetworkClient {
        override val rootPath: String = "/"

        override suspend fun connect(): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect() {}

        override fun isConnected(): Boolean = true

        override suspend fun listFiles(path: String): Result<List<NetworkFile>> =
            Result.success(emptyList())

        override suspend fun fileSize(path: String): Long = -1

        override suspend fun openStream(path: String, offset: Long): InputStream =
            object : InputStream() {
                private var zeroReturned = false

                override fun read(): Int = -1

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    return if (!zeroReturned) {
                        zeroReturned = true
                        0
                    } else {
                        -1
                    }
                }
            }
    }
}
