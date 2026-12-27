package org.paw.app.model

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class VocalPocketTest {
    @Test fun routingSurvivesReopenAndOldSongsStayDry() {
        val song = Song("test", tracks = listOf(
            Track(1, "beat", pocketSource = 2, pocketDepth = -6), Track(2, "voice")
        ), nextTrackId = 3)
        val loaded = songFromJson(song.toJson())
        assertEquals(2, loaded.tracks.first().pocketSource)
        assertEquals(-6, loaded.tracks.first().pocketDepth)
        assertEquals(0, loaded.tracks.last().pocketSource)
        assertEquals(3, loaded.tracks.last().pocketDepth)
    }
}
