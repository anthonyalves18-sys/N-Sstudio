package org.paw.app.model

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.paw.app.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class EngineerTest {
    private val dir=kotlin.io.path.createTempDirectory().toFile()
    private val song=Song("fixture",tracks=listOf(Track(1,"Lead",clips=listOf(Clip(7,"voice.wav",0,96000,0)))))
    private val plugin=PluginInfo("builtin:test","Test",true,listOf(PluginPort("dB",0f,-6f,6f,false,false,false)))
    private val catalog=listOf(plugin,tuningPlugin)
    @After fun cleanup(){dir.deleteRecursively()}
    private fun tone(file:File,gain:Float=1f) {
        val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
        data.put(wavHeader(96000*4,48000,2))
        repeat(96000) {i->
            val v=(sin(2*PI*i/48)*8000*gain).roundToInt().coerceIn(-32767,32767).toShort()
            data.putShort(v);data.putShort(v)
        }
        file.writeBytes(data.array())
    }
    private fun edit(op:String,value:Double,id:Int=1,plugin:String="")=obj("op" to op,"track" to id,
        "value" to value,"port" to 0,"slot" to 0,"plugin" to plugin,"reason" to "Balance")
    private fun response(verdict:String="keep",vararg edits:JSONObject)=Answer(obj("verdict" to verdict,
        "strategy" to "Listen","remaining" to "Check","assessment" to "Vocal","edits" to JSONArray(edits.toList()),
        "regions" to JSONArray()),300,40)
    private val bounce=Bounce {s,f,_->tone(f,s.tracks.first().gain*s.master.gain)}
    private fun runner(provider:Provider,mode:Mission=Mission.Mix,render:Bounce=bounce)=SessionRunner(song,catalog,
        Brief(mode,"natural",null,true),Budget(Limits(),provider),dir,render,{})
    @Test fun meterAndAudio()=runBlocking {
        val f=File(dir,"signal.wav")
        tone(f)
        val m=measure(f)
        assertEquals(-12.3,m.lufs,.3)
        assertEquals(0L,m.clipped)
        assertEquals(32044,excerpt(f,Span(0,48000)).size)
        tone(f,5f)
        assertTrue(measure(f).clipped>0)
        tone(f,0f)
        assertEquals(-120.0,measure(f).lufs,0.0)
    }
    @Test fun actualFeedbackAndSeparateMaster()=runBlocking {
        var n=0
        val provider=Provider {_,audio,_->
            assertTrue(audio.all {it.bytes.size>44})
            when(++n) {
                1->response("keep",edit("gain",.8))
                3->response("keep",edit("gain",.9,-1))
                else->{
                    assertEquals(2,audio.size)
                    assertFalse(audio.first().bytes.contentEquals(audio.last().bytes))
                    response("accept")
                }
            }
        }
        val s=runner(provider,Mission.Both).run()
        assertEquals(4,n)
        assertEquals(3,s.versions.size)
        val mix=s.versions[1].song
        val master=s.versions.last().song
        assertEquals(.8f,mix.tracks.first().gain)
        assertEquals(1f,mix.master.gain)
        assertEquals(.9f,master.master.gain)
        assertEquals(song,restoreMix(master,song,catalog))
        val archive=EngineerStore(ApplicationProvider.getApplicationContext(),dir)
        val folder=archive.work()
        archive.save(s,folder)
        val recovered=archive.read(archive.sessions().first())
        assertEquals(song.tracks.first().clips,recovered.versions.first().song.tracks.first().clips)
        assertEquals(song,restoreMix(master,recovered.versions.first().song,catalog))
    }
    @Test fun invalidToolsAndPitchLock() {
        val add=edit("add",0.0,plugin=plugin.id)
        val ok=propose(song,JSONArray(listOf(add,edit("set",-3.0,plugin=plugin.id))),catalog,false,true)
        assertEquals(-3f,ok.song.tracks.single().effects.single().values.single())
        for(e in listOf(edit("pan",1.01),edit("gain",0.0),edit("gain",.9,-1),edit("gain",.8,999),
            edit("add",0.0,plugin="fake"),edit("delete",1.0),edit("set",7.0,plugin=plugin.id),
            edit("set",2.0,plugin=plugin.id).put("port",.3),edit("add",0.0,plugin=TUNE))) {
            assertTrue(runCatching {propose(ok.song,JSONArray().put(e),catalog,false,true)}.isFailure)
        }
        val tuned=song.withTrack(song.tracks.single().copy(effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def}))))
        assertTrue(runCatching {propose(tuned,JSONArray().put(edit("wet",.5,plugin=TUNE)),catalog,false,true)}.isFailure)
    }
    @Test fun rejectFailureAndCancel()=runBlocking {
        var n=0
        val provider=Provider {_,_,_->if(++n==1) response("keep",edit("gain",.75)) else response("reject")}
        assertEquals(song,runner(provider).run().versions.last().song)
        val failure=Provider {_,_,_->error("network")}
        assertTrue(runCatching {runner(failure).run()}.isFailure)
        assertTrue(runCatching {runner(provider,render=Bounce {_,_,_->error("disk")}).run()}.isFailure)
        val entered=CompletableDeferred<Unit>()
        val work=launch {runner(Provider {_,_,_->entered.complete(Unit);awaitCancellation()}).run()}
        entered.await()
        work.cancelAndJoin()
        assertTrue(work.isCancelled)
        assertEquals(1f,song.tracks.first().gain)
    }
    @Test fun strictRegionAndBudget()=runBlocking {
        val row=obj("track" to 1,"clip" to 7,"start" to .5,"end" to 1,"issue" to "timing","advice" to "slow",
            "category" to categories[3],"solution" to "punch","confidence" to .7,"severity" to "high","evidence" to "late")
        val heard=mapOf(1 to listOf(Span(12000,48000)))
        assertEquals(Span(24000,48000),advice(song,row,heard)?.span)
        assertNull(advice(song,row.put("end",1.5),heard))
        val b=Budget(Limits(requests=1),Provider {_,_,_->response()})
        b.call("test",emptyList(),connectionSchema)
        assertTrue(runCatching {b.call("test",emptyList(),connectionSchema)}.isFailure)
        val low=Budget(Limits(usd=.0001),Provider {_,_,_->response()})
        assertTrue(runCatching {low.call("test",emptyList(),connectionSchema)}.isFailure)
        assertEquals(0,low.count)
    }
    @Test fun parseGoogleEnvelope() {
        val c=obj("finishReason" to "STOP","content" to obj("parts" to JSONArray().put(obj("text" to obj("ok" to true).toString()))))
        val a=Gemini.decode(obj("candidates" to JSONArray().put(c),"usageMetadata" to obj("promptTokenCount" to 3,"totalTokenCount" to 19)))
        assertTrue(a.json.getBoolean("ok"))
        assertEquals(16,a.output)
    }

    @Test fun reviewSpansCoverEveryFrameAndUseActualStems()=runBlocking {
        val focus=Span(137,48000L*275)
        val parts=reviewRanges(focus,3)
        assertEquals(focus.from,parts.first().from)
        assertEquals(focus.until,parts.last().until)
        assertTrue(parts.zipWithNext().all {(a,b)->a.until==b.from})
        assertTrue(parts.all { it.size*4<=330L*RATE })
        val provider=Provider {_,audio,_->
            assertEquals(2,audio.size)
            assertTrue(audio.last().label.contains("Dry Vocal"))
            assertTrue(audio.last().bytes.size>44)
            response()
        }
        assertEquals(song,runner(provider,Mission.Review).run().versions.single().song)
    }

    @Test fun selectiveRollbackPreservesManualChanges() {
        val original=song.withTrack(song.tracks.first().copy(effects=listOf(Effect(plugin.id,listOf(0f)))))
        val accepted=original.withTrack(original.tracks.first().copy(gain=.7f,effects=listOf(Effect(plugin.id,listOf(-3f)))))
        val manual=accepted.withTrack(accepted.tracks.first().copy(gain=.85f))
        val undo=rejections(original,accepted,manual,catalog).single().second
        assertEquals(.85f,undo.tracks.first().gain)
        assertEquals(original.tracks.first().effects,undo.tracks.first().effects)
        assertTrue(rejections(original,accepted,undo,catalog).isEmpty())
    }

    @Test fun streamRoundTrip() {
        val bytes=ByteArray(53002) {it.toByte()}
        for(sounds in listOf(emptyList(),listOf(Sound("音",bytes),Sound("B",byteArrayOf(1))))) {
            val request=AudioRequest("quote \" and slash /",sounds,decisionSchema)
            val data=okio.Buffer()
            request.writeTo(data)
            assertEquals(data.size,request.contentLength())
            val root=JSONObject(data.readUtf8())
            val parts=root.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals(1+2*sounds.size,parts.length())
            sounds.forEachIndexed {i,s ->
                val content=parts.getJSONObject(2*i+2).getJSONObject("inlineData")
                assertEquals("audio/wav",content.getString("mimeType"))
                assertArrayEquals(s.bytes,android.util.Base64.decode(content.getString("data"),android.util.Base64.DEFAULT))
            }
        }
    }
}
