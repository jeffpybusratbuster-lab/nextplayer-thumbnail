package dev.anilbeesetti.nextplayer.core.media.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The thumbnail fetcher downloads nothing: the decoder reads the frame by seeking through the
 * client, so these tests pin down the disk cache key (which must change when the file changes,
 * and must carry the `v2` marker that invalidates thumbnails decoded from the old sparse
 * temp files) and the mime type mapping.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkVideoFetcherTest {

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
            "network-video-thumb:v2:3:Movies/ep.mkv:1234:5678",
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
}
