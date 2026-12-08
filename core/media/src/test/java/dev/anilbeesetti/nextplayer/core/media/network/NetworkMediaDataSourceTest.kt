package dev.anilbeesetti.nextplayer.core.media.network

import dev.anilbeesetti.nextplayer.core.model.NetworkFile
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The seek-based thumbnail reader must return exactly the bytes at the requested offsets —
 * the retriever trusts them to parse the container — and must never spin on a stream that
 * answers 0. These tests pin that down with a fake client.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkMediaDataSourceTest {

    private val bytes = ByteArray(1000) { index -> (index % 251).toByte() }

    @Test
    fun `sequential reads return the file bytes in order and reuse the stream`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )

        val first = ByteArray(10)
        assertEquals(
            10,
            source.readAt(
                0,
                first,
                0,
                10,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                0,
                10,
            ),
            first,
        )

        val second = ByteArray(10)
        assertEquals(
            10,
            source.readAt(
                10,
                second,
                0,
                10,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                10,
                20,
            ),
            second,
        )

        assertEquals(
            listOf(0L),
            client.openedOffsets,
        )
        source.close()
    }

    @Test
    fun `seeking reopens the stream at the new position`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )

        val head = ByteArray(4)
        assertEquals(
            4,
            source.readAt(
                0,
                head,
                0,
                4,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                0,
                4,
            ),
            head,
        )

        val mid = ByteArray(4)
        assertEquals(
            4,
            source.readAt(
                500,
                mid,
                0,
                4,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                500,
                504,
            ),
            mid,
        )

        val headAgain = ByteArray(4)
        assertEquals(
            4,
            source.readAt(
                0,
                headAgain,
                0,
                4,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                0,
                4,
            ),
            headAgain,
        )

        assertEquals(
            listOf(
                0L,
                500L,
                0L,
            ),
            client.openedOffsets,
        )
        source.close()
    }

    @Test
    fun `read at or past the end returns minus one`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )

        assertEquals(
            -1,
            source.readAt(
                bytes.size.toLong(),
                ByteArray(4),
                0,
                4,
            ),
        )
        assertEquals(
            -1,
            source.readAt(
                bytes.size + 100L,
                ByteArray(4),
                0,
                4,
            ),
        )
        assertEquals(
            emptyList<Long>(),
            client.openedOffsets,
        )
        source.close()
    }

    @Test
    fun `short read at the end returns only the remaining bytes`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )

        val tail = ByteArray(10)
        assertEquals(
            5,
            source.readAt(
                (bytes.size - 5).toLong(),
                tail,
                0,
                10,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                bytes.size - 5,
                bytes.size,
            ),
            tail.copyOfRange(
                0,
                5,
            ),
        )
        source.close()
    }

    @Test
    fun `unknown size reads until the stream ends`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = -1,
        )

        val head = ByteArray(10)
        assertEquals(
            10,
            source.readAt(
                0,
                head,
                0,
                10,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                0,
                10,
            ),
            head,
        )

        assertEquals(
            -1,
            source.readAt(
                bytes.size.toLong(),
                ByteArray(4),
                0,
                4,
            ),
        )
        assertEquals(
            -1,
            source.getSize(),
        )
        source.close()
    }

    @Test
    fun `short reads are filled up to the requested size`() {
        val client = FakeNetworkClient(
            bytes,
            chunked = true,
        )
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )

        val buffer = ByteArray(10)
        assertEquals(
            10,
            source.readAt(
                0,
                buffer,
                0,
                10,
            ),
        )
        assertArrayEquals(
            bytes.copyOfRange(
                0,
                10,
            ),
            buffer,
        )
        source.close()
    }

    @Test
    fun `zero read ends the read instead of spinning`() {
        val client = ZeroReadNetworkClient()
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = 1000,
        )

        assertEquals(
            -1,
            source.readAt(
                0,
                ByteArray(10),
                0,
                10,
            ),
        )
        source.close()
    }

    @Test
    fun `reads after close return minus one`() {
        val client = FakeNetworkClient(bytes)
        val source = NetworkMediaDataSource(
            client = client,
            path = "Movies/ep.mkv",
            size = bytes.size.toLong(),
        )
        source.close()

        assertEquals(
            -1,
            source.readAt(
                0,
                ByteArray(10),
                0,
                10,
            ),
        )
        assertEquals(
            emptyList<Long>(),
            client.openedOffsets,
        )
    }

    @Test
    fun `getSize returns the known size`() {
        val source = NetworkMediaDataSource(
            client = FakeNetworkClient(bytes),
            path = "Movies/ep.mkv",
            size = 1234,
        )

        assertEquals(
            1234,
            source.getSize(),
        )
        source.close()
    }

    private class FakeNetworkClient(
        private val bytes: ByteArray,
        private val chunked: Boolean = false,
    ) : NetworkClient {
        val openedOffsets = mutableListOf<Long>()

        override val rootPath: String = "/"

        override suspend fun connect(): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect() {}

        override fun isConnected(): Boolean = true

        override suspend fun listFiles(path: String): Result<List<NetworkFile>> =
            Result.success(emptyList())

        override suspend fun fileSize(path: String): Long = bytes.size.toLong()

        override suspend fun openStream(path: String, offset: Long): InputStream {
            openedOffsets += offset
            val stream = if (offset >= bytes.size) {
                ByteArrayInputStream(ByteArray(0))
            } else {
                ByteArrayInputStream(
                    bytes,
                    offset.toInt(),
                    bytes.size - offset.toInt(),
                )
            }
            return if (chunked) OneByteAtATimeStream(stream) else stream
        }
    }

    /** A stream that answers at most one byte per read call. */
    private class OneByteAtATimeStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            delegate.read(
                b,
                off,
                minOf(
                    len,
                    1,
                ),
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

                override fun read(b: ByteArray, off: Int, len: Int): Int = if (!zeroReturned) {
                    zeroReturned = true
                    0
                } else {
                    -1
                }
            }
    }
}
