package ru.tbcarus.photo_cloud_client.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoCaptureTimeTest {
    private fun video(taken: Long?) = MediaFile(1, uri = "content://video/1", displayName = "v.mp4",
        relativePath = "DCIM/Camera/", mimeType = "video/mp4", size = 1,
        createdAt = 10, lastModified = 10, checksum = null,
        collection = MediaCollection.VIDEO, dateTaken = taken)

    @Test fun millisecondsBecomeUtcInstantIndependentOfLocalZone() {
        assertEquals("2023-12-31T21:30:00.123Z",
            video(1_704_058_200_123L).videoCapturedAt(1_800_000_000_000L))
    }

    @Test fun missingZeroNegativeAndFutureDatesAreOmitted() {
        assertNull(video(null).videoCapturedAt(1000))
        assertNull(video(0).videoCapturedAt(1000))
        assertNull(video(-1).videoCapturedAt(1000))
        assertNull(video(1001).videoCapturedAt(1000))
        assertNull(video(100).copy(collection = MediaCollection.IMAGE).videoCapturedAt(1000))
    }
}
