package org.paw.app.model

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.math.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.paw.app.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun fixtureWave(file: File, hz: Double, inverse: Boolean = false, duration: Int = 4) {
    val frames = RATE*duration
    val data = ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
    data.put(wavHeader(frames*4,RATE,2))
    repeat(frames) { i ->
        val sample = (16384*sin(2*PI*hz*i/RATE)).roundToInt()
        data.putShort(sample.toShort())
        data.putShort((if (inverse) -sample else sample).toShort())
    }
    file.writeBytes(data.array())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class OfflineProductionTest {
    private val file = File.createTempFile("manual-", ".wav")
    @After fun cleanup() { file.delete() }

    @Test fun knownTonesAndStereoCancellation() = runBlocking {
        for (n in listOf(4096,8192)) {
            fixtureWave(file,1500.0,true)
            val s = spectrum(file,n)
            assertEquals(1500.0,s.dominantHz!!,.01)
            assertEquals(-6.02f,s.dominantDb!!,.02f)
            assertTrue(s.hold.max() > -6.1f)
            assertTrue(s.bands[3]>99.9)
            assertEquals(100.0,s.bands.sum(),.001)
            assertEquals(-1.0,JSONObject(measure(file).metrics).getDouble("correlation"),.001)
            assertTrue(smoothSpectrum(s.mean,6).max() < s.mean.max())
            fixtureWave(file,7200.0)
            assertTrue(spectrum(file,n).sibilantShare!! > 99.0)
        }
    }

    @Test fun integratedAndShortTermAgainstStereoOneKhz() = runBlocking {
        fixtureWave(file,1000.0)
        val reading = measure(file)
        val m = JSONObject(reading.metrics)
        assertEquals(-6.01,reading.lufs,.10)
        assertEquals(-6.01,m.getJSONArray("shortLUFS_3s_step1s").getDouble(0),.10)
        assertEquals(-9.03,m.getDouble("rmsDBFS"),.03)
        assertEquals(3.01,m.getDouble("crestDB"),.03)
        assertEquals(0.0,m.getDouble("monoCompatibilityLossDB"),.01)
        assertEquals(1.0,m.getDouble("correlation"),.01)
        assertEquals(0L,reading.clipped)
    }

    @Test fun stemsDoNotChangeSession() {
        val a = Clip(2,"test.wav",0,48000,4800,gainDb=-3f)
        val t = Track(1,"Voice",mute=true,clips=listOf(a,a.copy(id=3)),effects=listOf(Effect("x",listOf(1f))))
        val song = Song("session",tracks=listOf(t,Track(2,"Beat")))
        val stem = analysisSong(song,1,2,true).tracks.single()
        assertEquals(a,stem.clips.single())
        assertFalse(stem.mute)
        assertTrue(stem.effects.isEmpty())
        assertEquals(1,analysisSong(song,1,null,false).tracks.single().effects.size)
        assertTrue(song.tracks.first().mute)
        assertEquals(2,song.tracks.first().clips.size)
    }

    @Test fun disabledProducerNeverEnqueues() = runBlocking {
        val prefs = AppPrefs.of(ApplicationProvider.getApplicationContext())
        assertFalse(prefs.aiEnabled)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet()
            throw java.io.IOException("Unexpected call")
        }.build()
        val gemini = Gemini("unused",Model.Lite,http=client,maxRetries=0,sleep={},networkAllowed={ prefs.aiEnabled })
        assertTrue(runCatching { gemini.discover() }.isFailure)
        assertTrue(runCatching { gemini.ask("test",emptyList(),JSONObject()) }.isFailure)
        assertEquals(0,calls.get())
        prefs.enableAi(true)
        assertTrue(prefs.aiEnabled)
        prefs.enableAi(false)
        fixtureWave(file,1500.0)
        assertEquals(1500.0,spectrum(file,4096).dominantHz!!,.01)
        assertEquals(0,calls.get())
    }
}
