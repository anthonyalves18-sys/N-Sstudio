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

    @Test fun decisionSchemaOmitsArrayBoundsForGeminiCompatibility() {
        val text=decisionSchema.toString()
        assertFalse("Schema must omit maxItems to avoid Gemini FSM state-limit HTTP 400",text.contains("\"maxItems\""))
        assertFalse(text.contains("\"minItems\""))
        val props=decisionSchema.getJSONObject("properties")
        assertEquals("array",props.getJSONObject("edits").getString("type"))
        assertEquals("array",props.getJSONObject("regions").getString("type"))
        val wav=testToneWav()
        assertEquals(44+8000*2,wav.size)
        assertArrayEquals(wavHeader(8000*2,16000,1),wav.copyOfRange(0,44))
    }

    @Test fun httpErrorDiagnosticsAndSanitization() {
        val fakeKey="AIzaSySecretTestKey1234567890"
        val bigBlob="A".repeat(120)
        fun err(code:Int,status:String,msg:String,reason:String=""):String {
            val details=if(reason.isEmpty()) JSONArray() else JSONArray().put(obj("reason" to reason))
            return obj("error" to obj("code" to code,"status" to status,"message" to msg,"details" to details)).toString()
        }
        val badKey=Gemini.classifyHttpError(400,err(400,"INVALID_ARGUMENT","API key $fakeKey not valid.","API_KEY_INVALID"),Model.Lite.code,fakeKey)
        assertTrue(badKey.startsWith("Invalid credentials"))
        assertFalse(badKey.contains(fakeKey))
        assertTrue(badKey.contains("[redacted]"))

        val schemaErr=Gemini.classifyHttpError(400,err(400,"INVALID_ARGUMENT","The specified schema produces a constraint that has too many states for serving."),Model.Lite.code)
        assertTrue(schemaErr.startsWith("Unsupported schema"))
        assertTrue(schemaErr.contains("too many states"))

        val audioErr=Gemini.classifyHttpError(400,err(400,"INVALID_ARGUMENT","Unable to process input audio WAV $bigBlob"),Model.Lite.code)
        assertTrue(audioErr.startsWith("Invalid audio input"))
        assertFalse(audioErr.contains(bigBlob))

        val payloadErr=Gemini.classifyHttpError(413,err(413,"INVALID_ARGUMENT","Request payload size exceeds the limit."),Model.Lite.code)
        assertTrue(payloadErr.startsWith("Payload or context limit"))

        val modelErr=Gemini.classifyHttpError(404,err(404,"NOT_FOUND","models/gemini-3.5-flash-lite is not found."),Model.Lite.code)
        assertTrue(modelErr.startsWith("Unsupported model"))

        val rateErr=Gemini.classifyHttpError(429,err(429,"RESOURCE_EXHAUSTED","Quota exceeded for quota metric."),Model.Lite.code)
        assertTrue(rateErr.startsWith("Rate limit or quota reached"))

        val malformedErr=Gemini.classifyHttpError(400,err(400,"INVALID_ARGUMENT","Invalid JSON payload received at contents[0]."),Model.Lite.code)
        assertTrue(malformedErr.startsWith("Malformed request"))

        assertTrue(Gemini.classifyNetworkError(java.net.SocketTimeoutException("read timed out")).contains("timeout"))
        assertTrue(Gemini.classifyNetworkError(java.net.UnknownHostException("host")).contains("DNS"))
        assertTrue(Gemini.classifyNetworkError(javax.net.ssl.SSLException("tls")).contains("TLS/SSL"))
        assertTrue(Gemini.classifyNetworkError(java.net.ConnectException("refused")).contains("connect"))
    }

    @Test fun geminiWireProtocolAudioAndNoRetryOn400()=runBlocking {
        val requests=java.util.concurrent.atomic.AtomicInteger(0)
        val bodies=mutableListOf<String>()
        val headers=mutableListOf<String>()
        val replies=ArrayDeque<Pair<Int,String>>()
        fun okReply(inner:JSONObject):Pair<Int,String> = 200 to obj(
            "candidates" to JSONArray().put(obj(
                "finishReason" to "STOP",
                "content" to obj("parts" to JSONArray().put(obj("text" to inner.toString())))
            )),
            "usageMetadata" to obj("promptTokenCount" to 120,"totalTokenCount" to 165)
        ).toString()
        replies.addLast(okReply(obj("ok" to true)))
        replies.addLast(okReply(obj("verdict" to "keep","assessment" to "Clean 440 Hz tone","strategy" to "None",
            "remaining" to "","edits" to JSONArray(),"regions" to JSONArray())))
        replies.addLast(400 to obj("error" to obj("code" to 400,"status" to "INVALID_ARGUMENT",
            "message" to "The specified schema produces a constraint that has too many states for serving.")).toString())

        val server=java.net.ServerSocket(0,8,java.net.InetAddress.getByName("127.0.0.1"))
        val worker=Thread {
            while(!server.isClosed && replies.isNotEmpty()) {
                val sock=try { server.accept() } catch(_:Exception) { break }
                sock.use { s ->
                    val input=s.getInputStream().buffered()
                    val headerLines=StringBuilder()
                    var len=0
                    while(true) {
                        val line=StringBuilder()
                        var prev=0
                        while(true) {
                            val b=input.read()
                            if(b==-1) break
                            if(prev=='\r'.code && b=='\n'.code) { line.setLength(line.length-1); break }
                            line.append(b.toChar())
                            prev=b
                        }
                        if(line.isEmpty()) break
                        headerLines.appendLine(line)
                        if(line.toString().lowercase().startsWith("content-length:")) {
                            len=line.toString().substringAfter(":").trim().toInt()
                        }
                    }
                    val payload=ByteArray(len)
                    var read=0
                    while(read<len) {
                        val n=input.read(payload,read,len-read)
                        if(n<=0) break
                        read+=n
                    }
                    requests.incrementAndGet()
                    headers.add(headerLines.toString())
                    bodies.add(String(payload,Charsets.UTF_8))
                    val (code,resp)=replies.removeFirst()
                    val respBytes=resp.toByteArray(Charsets.UTF_8)
                    val out=s.getOutputStream()
                    out.write(("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(respBytes)
                    out.flush()
                }
            }
        }
        worker.start()
        try {
            val client=Gemini("test-secret-token",Model.Lite,"http://127.0.0.1:"+server.localPort)
            // Stage 1: structured text probe
            val textAns=client.ask("Return ok true.",emptyList(),connectionSchema)
            assertTrue(textAns.json.getBoolean("ok"))
            assertEquals(120,textAns.input)
            assertEquals(45,textAns.output)

            // Stage 2: WAV audio + complete decisionSchema probe
            val wav=testToneWav()
            val audioAns=client.ask("Audio check",listOf(Sound("Tone",wav)),decisionSchema)
            assertEquals("keep",audioAns.json.getString("verdict"))
            val wireAudio=JSONObject(bodies[1])
            val parts=wireAudio.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            val inline=parts.getJSONObject(2).getJSONObject("inlineData")
            assertEquals("audio/wav",inline.getString("mimeType"))
            assertArrayEquals(wav,android.util.Base64.decode(inline.getString("data"),android.util.Base64.DEFAULT))
            assertTrue(headers[1].contains("/models/gemini-3.5-flash-lite:generateContent"))
            assertTrue(headers[1].lowercase().contains("x-goog-api-key: test-secret-token"))

            // Stage 3: HTTP 400 returns clear sanitized schema error and does NOT retry
            val err=runCatching { client.ask("Fail",emptyList(),decisionSchema) }.exceptionOrNull()
            assertTrue(err is EngineerError)
            assertTrue(err!!.message!!.startsWith("Unsupported schema (HTTP 400 INVALID_ARGUMENT)"))
            assertEquals(3,requests.get())
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    @Test fun autonomousFxCatalogHeadroomAndResilience()=runBlocking {
        val eq7Ports=List(35) { i ->
            when(i%5) {
                0 -> PluginPort("Enabled",1f,0f,1f,false,true,false)
                1 -> PluginPort("Type",0f,0f,4f,false,true,false)
                2 -> PluginPort("Frequency (Hz)",440f,20f,20000f,true,false,false)
                3 -> PluginPort("Gain (dB)",0f,-18f,18f,false,false,false)
                else -> PluginPort("Q",1f,.3f,10f,true,false,false)
            }
        }
        val eq7=PluginInfo("builtin:nos_eq7","7-band Parametric EQ",true,eq7Ports)
        val info=catalogInfo(listOf(eq7)).getJSONObject(0).getJSONArray("ports")
        assertEquals(0,info.getJSONObject(0).getInt("index"))
        assertEquals("B1 Enabled",info.getJSONObject(0).getString("name"))
        assertTrue(info.getJSONObject(1).getString("name").contains("3=HP"))
        assertEquals(6,info.getJSONObject(6).getInt("index"))
        assertTrue(info.getJSONObject(6).getString("name").startsWith("B2 Type"))

        // Evaluation pass with stray edits + empty remaining + one out-of-range region does not abort session.
        var calls=0
        val provider=Provider { _, _, _ ->
            when(++calls) {
                1 -> Answer(obj("verdict" to "keep","assessment" to "Warm vocal","strategy" to "High-pass and trim",
                    "remaining" to "","edits" to JSONArray().put(edit("add",0.0,plugin=eq7.id))
                        .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to eq7.id,"port" to 1,"value" to 3,"reason" to "HPF"))
                        .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to eq7.id,"port" to 2,"value" to 85,"reason" to "Roll off rumble")),
                    "regions" to JSONArray()
                        .put(obj("track" to 1,"clip" to 7,"start" to 0.2,"end" to 1.0,"issue" to "strain","evidence" to "tight throat",
                            "severity" to "medium","confidence" to 0.8,"category" to categories[3],"solution" to "retake","advice" to "relax jaw"))
                        .put(obj("track" to 1,"clip" to 7,"start" to 99.0,"end" to 105.0,"issue" to "invented","evidence" to "none",
                            "severity" to "low","confidence" to 0.2,"category" to categories[0],"solution" to "none","advice" to "none"))),300,50)
                else -> Answer(obj("verdict" to "accept","assessment" to "Cleaner low end","strategy" to "Done",
                    "remaining" to "","edits" to JSONArray().put(edit("gain",.95)),"regions" to JSONArray()),300,40)
            }
        }
        val session=SessionRunner(song,listOf(eq7,plugin,tuningPlugin),Brief(Mission.Mix,"natural",null,true),
            Budget(Limits(),provider),dir,bounce,{}).run()
        assertEquals(2,calls)
        val appliedFx=session.versions.last().song.tracks.single().effects.single()
        assertEquals(eq7.id,appliedFx.pluginId)
        assertEquals(3f,appliedFx.values[1])
        assertEquals(85f,appliedFx.values[2])
        assertEquals(1f,session.versions.last().song.tracks.single().gain) // stray edit in read-only eval was NOT applied
        assertEquals(1,session.regions.size)
        assertEquals(Span((0.2*RATE).roundToLong(),(1.0*RATE).roundToLong()),session.regions.single().span)

        // Master headroom failure rejects locally without wasting a second API call.
        var masterCalls=0
        val hotMasterProvider=Provider { _, _, _ ->
            masterCalls++
            response("keep",edit("gain",1.9,-1))
        }
        val loudBounce=Bounce { s, f, _ -> tone(f,2.2f*s.master.gain) }
        val masterSession=SessionRunner(song,catalog,Brief(Mission.Master,"loud",null,true),
            Budget(Limits(),hotMasterProvider),dir,loudBounce,{}).run()
        assertEquals(1,masterCalls)
        assertEquals(song,masterSession.versions.last().song)
        assertTrue(masterSession.notes.any { it.contains("Rejected Master pass 1 by local headroom") })
    }
}
