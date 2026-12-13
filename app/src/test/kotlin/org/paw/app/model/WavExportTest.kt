package org.paw.app.model

import android.provider.MediaStore.Audio.Media
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.exportName
import org.paw.app.wavMetadata
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WavExportTest {
    @Test fun safeNames() {
        assertEquals("Guitars.wav", exportName(" Guitars.WAV "))
        assertEquals("Vox 2.wav", exportName("Vox 2"))
        for (bad in listOf("", ".wav", "../take", "mix/track", "a:b", "x".repeat(201))) {
            assertNull(exportName(bad))
        }
    }

    @Test fun pendingMusicEntry() {
        val data = wavMetadata("Vox.wav")
        assertEquals("Music/NôS Studio/", data.getAsString(Media.RELATIVE_PATH))
        assertEquals("audio/wav", data.getAsString(Media.MIME_TYPE))
        assertEquals("Vox.wav", data.getAsString(Media.DISPLAY_NAME))
        assertEquals(1, data.getAsInteger(Media.IS_PENDING))
    }
}
