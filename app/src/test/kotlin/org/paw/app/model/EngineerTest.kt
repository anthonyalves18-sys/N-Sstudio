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

        val rateErr=Gemini.classifyHttpErrorInfo(429,err(429,"RESOURCE_EXHAUSTED","Rate limit exceeded, retry shortly."),Model.Lite.code)
        assertTrue(rateErr.safe.startsWith("Temporary rate limit reached"))
        assertEquals(ErrorKind.RateLimit,rateErr.kind)
        assertTrue(rateErr.retryable)

        val quotaErr=Gemini.classifyHttpErrorInfo(429,err(429,"RESOURCE_EXHAUSTED","You exceeded your current quota, limit: 0 per day."),Model.Lite.code)
        assertTrue(quotaErr.safe.startsWith("Quota exhausted"))
        assertEquals(ErrorKind.Quota,quotaErr.kind)
        assertFalse(quotaErr.retryable)

        val unavailableErr=Gemini.classifyHttpErrorInfo(503,err(503,"UNAVAILABLE","This model is currently experiencing high demand."),Model.Lite.code,retryAfterHeader="3")
        assertTrue(unavailableErr.safe.startsWith("Temporary service unavailable"))
        assertFalse(unavailableErr.safe.startsWith("Unsupported model"))
        assertEquals(ErrorKind.TransientService,unavailableErr.kind)
        assertTrue(unavailableErr.retryable)
        assertEquals(3000L,unavailableErr.retryAfterMs)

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

            // Stage 2: WAV audio + complete decisionSchema probe (includes MEDIUM thinkingConfig)
            val wav=testToneWav()
            val audioAns=client.ask("Audio check",listOf(Sound("Tone",wav)),decisionSchema)
            assertEquals("keep",audioAns.json.getString("verdict"))
            val wireAudio=JSONObject(bodies[1])
            assertEquals("MEDIUM",wireAudio.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"))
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

        // Master headroom failure rejects locally without wasting a second API call when baseline is already safe.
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

    // --- v0.9.5 Required Regression Scenarios (1..12) ---

    private val limiterPlugin=PluginInfo("builtin:paw_limiter","PAW Limiter",true,listOf(
        PluginPort("Threshold (dB)",-1f,-24f,0f,false,false,false),
        PluginPort("Ceiling (dB)",-1f,-24f,0f,false,false,false),
        PluginPort("Release (ms)",50f,1f,1000f,true,false,false),
    ))

    private fun limiterAwareBounce(baseGain:Float=1f):Bounce = Bounce { s, f, dry ->
        val rawGain=if(dry) baseGain else baseGain*s.tracks.first().gain*s.master.gain
        val lim=if(dry) null else s.master.effects.lastOrNull { it.pluginId==limiterPlugin.id && !it.bypass && it.mix>0f }
        val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
        data.put(wavHeader(96000*4,48000,2))
        val ceilLin=if(lim!=null) 10.0.pow(lim.values[1].toDouble()/20.0) else 1.0
        val threshLin=if(lim!=null) 10.0.pow(lim.values[0].toDouble()/20.0) else 1.0
        val makeup=if(lim!=null) ceilLin/threshLin else 1.0
        repeat(96000) { i ->
            var x=sin(2*PI*i/48)*(8000.0/32768.0)*rawGain
            if(lim!=null) {
                x*=makeup
                x=x.coerceIn(-ceilLin,ceilLin)
            }
            val sample=(x*32767.0).roundToInt().coerceIn(-32767,32767).toShort()
            data.putShort(sample);data.putShort(sample)
        }
        f.writeBytes(data.array())
    }

    @Test fun scenario1_actionableProblemsWithEmptyEditsTriggersFollowUp()=runBlocking {
        var calls=0
        val prompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                1 -> Answer(obj("verdict" to "keep","assessment" to "Upper-mid harshness and dry vocal",
                    "strategy" to "Apply EQ and subtle delay to sit in the dark alt-rock mix",
                    "remaining" to "Harshness unresolved","edits" to JSONArray(),"regions" to JSONArray()),300,50)
                2 -> Answer(obj("verdict" to "keep","assessment" to "Applying concrete balance cut",
                    "strategy" to "Trim vocal gain and add plugin","remaining" to "",
                    "edits" to JSONArray().put(edit("gain",0.75)),"regions" to JSONArray()),300,50)
                else -> Answer(obj("verdict" to "accept","assessment" to "Smoother vocal balance",
                    "strategy" to "Done","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),300,40)
            }
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Mix,"Dark textured alt-rock vocals",null,true),
            Budget(Limits(requests=6,passes=1),provider),dir,bounce,{}).run()
        assertEquals(3,calls)
        assertTrue(prompts[1].contains("empty edits array"))
        assertEquals(0.75f,session.versions.last().song.tracks.first().gain)
        assertTrue(session.versions.last().reading.lufs < session.versions.first().reading.lufs - 1.5)
        assertTrue(session.notes.any { it.contains("Mix outcome · Improvements applied and verified") })
    }

    @Test fun scenario2And3_invalidTuneEditWhenLockedRecoversWithoutCrashing()=runBlocking {
        val tuned=song.withTrack(song.tracks.single().copy(effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def}))))
        var calls=0
        val prompts=mutableListOf<String>()
        // Scenario 2: ONLY an invalid Tune edit -> triggers repair turn and succeeds without throwing.
        val repairProvider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                1 -> Answer(obj("verdict" to "keep","assessment" to "Tuning sounds robotic",
                    "strategy" to "Relax Vocal Tune retune speed","remaining" to "",
                    "edits" to JSONArray().put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 3,"value" to 60,"reason" to "Slow retune")),
                    "regions" to JSONArray()),300,50)
                2 -> Answer(obj("verdict" to "keep","assessment" to "Vocal Tune is locked; adjust track gain instead",
                    "strategy" to "Trim level and advise unlocking Vocal Tune","remaining" to "Unlock Vocal Tune to reduce artifacts",
                    "edits" to JSONArray().put(edit("gain",0.8)),"regions" to JSONArray()),300,50)
                else -> Answer(obj("verdict" to "accept","assessment" to "Cleaner level","strategy" to "Done",
                    "remaining" to "Unlock Vocal Tune for further refinement","edits" to JSONArray(),"regions" to JSONArray()),300,40)
            }
        }
        val repaired=SessionRunner(tuned,catalog,Brief(Mission.Mix,"Fix robotic vocals",null,true),
            Budget(Limits(requests=6,passes=1),repairProvider),dir,bounce,{}).run()
        assertEquals(3,calls)
        assertTrue(prompts[0].contains("Global AutoPitch status: LOCKED"))
        assertTrue(prompts[0].contains("\"tuneLocked\":true"))
        assertTrue(prompts[1].contains("Global AutoPitch is locked"))
        assertEquals(0.8f,repaired.versions.last().song.tracks.first().gain)
        assertEquals(tuningPlugin.ports.map {it.def},repaired.versions.last().song.tracks.first().effects.single().values)

        // Scenario 3: Mix of locked Tune edit + valid gain edit -> Tune rejected transactionally, valid edit applied & verified.
        var mixedCalls=0
        val mixedProvider=Provider { _, _, _ ->
            if(++mixedCalls==1) Answer(obj("verdict" to "keep","assessment" to "Needs level and tune","strategy" to "Adjust both",
                "remaining" to "","edits" to JSONArray()
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 2,"value" to 40,"reason" to "Less tune"))
                    .put(edit("gain",0.85)),
                "regions" to JSONArray()),300,50)
            else response("accept")
        }
        val mixed=SessionRunner(tuned,catalog,Brief(Mission.Mix,"Smooth vocal",null,true),
            Budget(Limits(requests=6,passes=1),mixedProvider),dir,bounce,{}).run()
        assertEquals(2,mixedCalls)
        assertEquals(0.85f,mixed.versions.last().song.tracks.first().gain)
        assertTrue(mixed.notes.any { it.contains("Validation feedback (Mix pass 1) · rejected 1") })
        assertTrue(mixed.changes.none { it.contains("Vocal Tune") })
    }

    @Test fun scenario4_unlockedVocalTuneOptimizesSupportedPortsOnly()=runBlocking {
        val tuned=song.withTrack(song.tracks.single().copy(effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def}))))
        var calls=0
        val prompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            if(++calls==1) Answer(obj("verdict" to "keep","assessment" to "Robotic tuning on transitions",
                "strategy" to "Reduce strength, slow retune, raise humanize and tolerance","remaining" to "",
                "edits" to JSONArray()
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 0,"value" to 5,"reason" to "Illegal key change"))
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 2,"value" to 55,"reason" to "Lower strength"))
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 3,"value" to 65,"reason" to "Slower retune"))
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 4,"value" to 45,"reason" to "More humanize"))
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 5,"value" to 25,"reason" to "Wider tolerance"))
                    .put(obj("op" to "wet","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 0,"value" to 0.85,"reason" to "Natural blend")),
                "regions" to JSONArray()),300,70)
            else response("accept")
        }
        // Bounce reflects actual Tune strength change in rendered audio so audio comparison verifies real DSP difference.
        val tuneBounce=Bounce { s, f, _ ->
            val strength=s.tracks.single().effects.firstOrNull()?.values?.getOrNull(2) ?: 100f
            tone(f,0.6f + 0.4f*(strength/100f))
        }
        val session=SessionRunner(tuned,catalog,Brief(Mission.Mix,"Natural pitch correction",null,false),
            Budget(Limits(requests=6,passes=1),provider),dir,tuneBounce,{}).run()
        assertEquals(2,calls)
        assertTrue(prompts[0].contains("Global AutoPitch status: UNLOCKED"))
        val fx=session.versions.last().song.tracks.single().effects.single()
        assertEquals(tuningPlugin.ports[0].def,fx.values[0]) // Key port 0 stayed locked/protected
        assertEquals(55f,fx.values[2])
        assertEquals(65f,fx.values[3])
        assertEquals(45f,fx.values[4])
        assertEquals(25f,fx.values[5])
        assertEquals(0.85f,fx.mix)
        assertTrue(session.notes.any { it.contains("Port 0") || it.contains("Tune port 0") })
        assertNotEquals(session.versions.first().reading.lufs,session.versions.last().reading.lufs)
    }

    @Test fun scenario5_http503RetriesWithBackoffAndPreservesMidSessionProgress()=runBlocking {
        // Part A: Wire-level HTTP 503 UNAVAILABLE retries with Retry-After and succeeds.
        val requests=java.util.concurrent.atomic.AtomicInteger(0)
        val delays=mutableListOf<Long>()
        val server=java.net.ServerSocket(0,8,java.net.InetAddress.getByName("127.0.0.1"))
        val okBody=obj(
            "candidates" to JSONArray().put(obj("finishReason" to "STOP",
                "content" to obj("parts" to JSONArray().put(obj("text" to obj("ok" to true).toString()))))),
            "usageMetadata" to obj("promptTokenCount" to 10,"totalTokenCount" to 15)
        ).toString()
        val busyBody=obj("error" to obj("code" to 503,"status" to "UNAVAILABLE",
            "message" to "This model is currently experiencing high demand.")).toString()
        val worker=Thread {
            repeat(2) { idx ->
                val sock=try { server.accept() } catch(_:Exception) { return@Thread }
                sock.use { s ->
                    val input=s.getInputStream().buffered()
                    var len=0
                    while(true) {
                        val line=StringBuilder(); var prev=0
                        while(true) {
                            val b=input.read(); if(b==-1) break
                            if(prev=='\r'.code && b=='\n'.code) { line.setLength(line.length-1); break }
                            line.append(b.toChar()); prev=b
                        }
                        if(line.isEmpty()) break
                        if(line.toString().lowercase().startsWith("content-length:")) len=line.toString().substringAfter(":").trim().toInt()
                    }
                    val buf=ByteArray(len); var got=0
                    while(got<len) { val n=input.read(buf,got,len-got); if(n<=0) break; got+=n }
                    requests.incrementAndGet()
                    val out=s.getOutputStream()
                    if(idx==0) {
                        val b=busyBody.toByteArray()
                        out.write(("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 2\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(b)
                    } else {
                        val b=okBody.toByteArray()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(b)
                    }
                    out.flush()
                }
            }
        }
        worker.start()
        try {
            val client=Gemini("token",Model.Lite,"http://127.0.0.1:"+server.localPort,
                sleep={ delays.add(it) },jitter={ 0.0 })
            val ans=client.ask("Return ok true.",emptyList(),connectionSchema)
            assertTrue(ans.json.getBoolean("ok"))
            assertEquals(1,ans.retries)
            assertEquals(2,requests.get())
            assertEquals(listOf(2000L),delays)
        } finally {
            server.close()
            worker.join(2000)
        }

        // Part B: Persistent 503 during Master preserves already-accepted Mix progress and still enforces master safety.
        var step=0
        val flakyProvider=Provider { _, _, _ ->
            when(++step) {
                1 -> response("keep",edit("gain",0.8))
                2 -> response("accept")
                else -> throw Gemini.classifyHttpErrorInfo(503,busyBody,Model.Lite.code)
            }
        }
        val session=SessionRunner(song,catalog+limiterPlugin,Brief(Mission.Both,"Finish song",null,true),
            Budget(Limits(requests=6,passes=1),flakyProvider),dir,limiterAwareBounce(baseGain=4.2f),{}).run()
        assertEquals(3,session.versions.size)
        assertEquals(0.8f,session.versions.last().song.tracks.first().gain)
        assertTrue(session.versions.last().reading.estimatedPeakDB()<=-1.0)
        assertEquals(0L,session.versions.last().reading.clipped)
        assertTrue(session.notes.any { it.contains("Temporary API failure (prior accepted progress preserved)") })
    }

    @Test fun scenario6_instrumentalInNonstandardTrackPositionPreservesRoleIntegrity()=runBlocking {
        val multi=Song("alt-rock",tracks=listOf(
            Track(1,"Lead Vocal",clips=listOf(Clip(11,"lead.wav",0,96000,0))),
            Track(2,"Double Vocal",clips=listOf(Clip(12,"dbl.wav",0,96000,0))),
            Track(3,"Shoegaze Instrumental",clips=listOf(Clip(13,"inst.wav",0,96000,0))),
        ))
        val capturedPrompts=mutableListOf<String>()
        val capturedLabels=mutableListOf<String>()
        var calls=0
        val provider=Provider { prompt, audio, _ ->
            capturedPrompts.add(prompt)
            if(calls==0) capturedLabels.addAll(audio.map { it.label })
            if(++calls==1) response("keep",edit("gain",0.85,id=1)) else response("accept")
        }
        val multiBounce=Bounce { s, f, _ -> tone(f,s.tracks.first().gain) }
        val session=SessionRunner(multi,catalog,Brief(Mission.Mix,"Intimate vocal over shoegaze guitars",backing=3,locked=true),
            Budget(Limits(requests=6,passes=1),provider),dir,multiBounce,{}).run()
        assertTrue(capturedPrompts[0].contains("BACKING INSTRUMENTAL: #3 ('Shoegaze Instrumental')"))
        assertTrue(capturedPrompts[0].contains("VOCAL TRACKS: #1 ('Lead Vocal'), #2 ('Double Vocal')"))
        assertTrue(capturedPrompts[0].contains("\"id\":3,\"name\":\"Shoegaze Instrumental\",\"role\":\"backing_instrumental\""))
        assertTrue(capturedLabels.any { it.contains("Dry Backing · track 3") && it.contains("clip 13") })
        assertTrue(capturedLabels.any { it.contains("Dry Vocal · track 1") && it.contains("clip 11") })
        // Instrumental track 3 stayed untouched while Lead Vocal track 1 was adjusted.
        assertEquals(0.85f,session.versions.last().song.track(1)!!.gain)
        assertEquals(1.0f,session.versions.last().song.track(3)!!.gain)
        assertTrue(session.versions.last().song.track(3)!!.effects.isEmpty())
    }

    @Test fun scenario7_masterExceedingTruePeakCeilingEnforcedDeterministically()=runBlocking {
        // Original mix renders at ~+0 dBFS with heavy near-rail clipping; Gemini returns NO master edits.
        val lazyMaster=Provider { _, _, _ ->
            Answer(obj("verdict" to "keep","assessment" to "Looks fine","strategy" to "No adjustment necessary",
                "remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),300,30)
        }
        val hotSession=SessionRunner(song,catalog+limiterPlugin,Brief(Mission.Master,"Safe master",null,true),
            Budget(Limits(requests=6,passes=1),lazyMaster),dir,limiterAwareBounce(baseGain=5.0f),{}).run()
        val originalReading=hotSession.versions.first().reading
        val finalReading=hotSession.versions.last().reading
        assertTrue("Original must start clipped/hot for this regression",originalReading.clipped>0L || originalReading.estimatedPeakDB()>-1.0)
        assertTrue("Final master must enforce <= -1.0 dBTP (got ${finalReading.estimatedPeakDB()})",finalReading.estimatedPeakDB()<=-1.0)
        assertEquals(0L,finalReading.clipped)
        assertTrue(hotSession.versions.last().song.master.effects.any { it.pluginId==limiterPlugin.id })
        assertTrue(hotSession.notes.any { it.contains("Mastering safety enforced deterministically") })

        // Unfixable render (broken bounce always outputs 0 dBFS clipped) -> reports Technical mastering failure, never certifies safe.
        val alwaysClipped=Bounce { _, f, _ -> tone(f,6.0f) }
        val failedSession=SessionRunner(song,catalog+limiterPlugin,Brief(Mission.Master,"Safe master",null,true),
            Budget(Limits(requests=2,passes=1),lazyMaster),dir,alwaysClipped,{}).run()
        assertTrue(failedSession.notes.any { it.contains("Technical mastering failure") })
        assertFalse(failedSession.notes.any { it.contains("Mastering safety verified") })
    }

    @Test fun scenario8_preExistingSourceClippingReportedSeparatelyAsIrreversible()=runBlocking {
        // Dry source audio is itself clipped; wet mix scales by master gain.
        val clippedSourceBounce=Bounce { s, f, dry ->
            tone(f,if(dry) 5.5f else 5.5f*s.master.gain)
        }
        val prompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            Answer(obj("verdict" to "keep","assessment" to "Dry stem clipped","strategy" to "No adjustment necessary",
                "remaining" to "Source is clipped","edits" to JSONArray(),"regions" to JSONArray()),300,30)
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Both,"Clean master",null,true),
            Budget(Limits(requests=6,passes=1),provider),dir,clippedSourceBounce,{}).run()
        assertTrue(session.notes.any { it.contains("Pre-existing source clipping") && it.contains("cannot be reversed") })
        assertTrue(prompts.any { it.contains("Known pre-existing source clipping (irreversible)") })
        assertTrue(session.notes.any { it.contains("remains irreversible") })
        assertTrue(session.versions.last().reading.estimatedPeakDB()<=-1.0)
    }

    @Test fun scenario9_creativeCandidatePassesTechnicalChecksButRejectedByEvaluation()=runBlocking {
        var calls=0
        val provider=Provider { _, _, _ ->
            when(++calls) {
                1 -> response("keep",edit("gain",0.65)) // pass 1: technically safe, sounds worse
                2 -> Answer(obj("verdict" to "reject","assessment" to "Too thin and quiet","strategy" to "Restore baseline",
                    "remaining" to "Try gentler move","edits" to JSONArray(),"regions" to JSONArray()),300,40)
                3 -> response("keep",edit("gain",0.88)) // pass 2 alternative: better calibrated
                else -> response("accept")
            }
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Mix,"Intimate presence",null,true),
            Budget(Limits(requests=6,passes=2),provider),dir,bounce,{}).run()
        assertEquals(4,calls)
        assertEquals(0.88f,session.versions.last().song.tracks.first().gain)
        assertTrue(session.notes.any { it.contains("Rejected Mix pass 1 after listening review; superior previous version restored.") })
    }

    @Test fun scenario10_unappliedProposedEffectsAreNotClaimedAsApplied()=runBlocking {
        var calls=0
        val evalPrompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            if(++calls==1) Answer(obj("verdict" to "keep","assessment" to "Needs EQ and nonexistent delay",
                "strategy" to "Add delay and trim level","remaining" to "",
                "edits" to JSONArray()
                    .put(edit("add",0.0,plugin="builtin:nonexistent_fx"))
                    .put(edit("gain",0.9)),
                "regions" to JSONArray()),300,50)
            else {
                evalPrompts.add(prompt)
                response("accept")
            }
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Mix,"Add space",null,true),
            Budget(Limits(requests=6,passes=1),provider),dir,bounce,{}).run()
        assertEquals(1,session.changes.size)
        assertTrue(session.changes.single().contains("gain"))
        assertFalse(session.changes.any { it.contains("nonexistent_fx") })
        assertTrue(session.notes.any { it.contains("applied 1, rejected 1") })
        assertTrue(evalPrompts.single().contains("invalid edit(s) were skipped before rendering"))
    }

    @Test fun scenario11_vocalPerformanceIssueWithoutValidRegionTriggersClarificationWithoutFabrication()=runBlocking {
        var calls=0
        val prompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                1 -> Answer(obj("verdict" to "keep","assessment" to "Noticeable vocal strain and pitch instability",
                    "strategy" to "Review phrases","remaining" to "Needs retake",
                    "edits" to JSONArray(),
                    "regions" to JSONArray().put(obj("track" to 1,"clip" to 7,"start" to 50.0,"end" to 52.0,
                        "issue" to "strain","evidence" to "tight throat","severity" to "high","confidence" to 0.8,
                        "category" to categories[3],"solution" to "retake","advice" to "relax support"))),300,60)
                else -> Answer(obj("verdict" to "keep","assessment" to "Localized strained phrase",
                    "strategy" to "No edit","remaining" to "Retake phrase",
                    "edits" to JSONArray(),
                    "regions" to JSONArray().put(obj("track" to 1,"clip" to 7,"start" to 0.4,"end" to 1.4,
                        "issue" to "strain","evidence" to "tight high note","severity" to "high","confidence" to 0.85,
                        "category" to categories[3],"solution" to "retake","advice" to "ease breath pressure instead of pushing"))),300,60)
            }
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Review,"Find vocal retakes",null,true),
            Budget(Limits(requests=4,passes=1),provider),dir,bounce,{}).run()
        assertEquals(2,calls)
        assertTrue(prompts[1].contains("clip 7 [0.00, 2.00) s"))
        assertTrue(session.notes.any { it.contains("Dropped 1 vocal performance region(s) outside heard clip bounds") })
        assertEquals(1,session.regions.size)
        assertEquals(Span((0.4*RATE).roundToLong(),(1.4*RATE).roundToLong()),session.regions.single().span)
    }

    @Test fun scenario12_budgetExhaustedMidSessionPreservesAcceptedProgress()=runBlocking {
        // Budget allows 2 requests: Mix pass 1 proposes + gets accepted (2 requests used), then Master hits budget limit.
        var calls=0
        val provider=Provider { _, _, _ ->
            when(++calls) {
                1 -> response("keep",edit("gain",0.82))
                else -> response("accept")
            }
        }
        val session=SessionRunner(song,catalog+limiterPlugin,Brief(Mission.Both,"Mix and master",null,true),
            Budget(Limits(requests=2,passes=1),provider),dir,limiterAwareBounce(baseGain=4.5f),{}).run()
        assertEquals(2,calls)
        assertEquals(0.82f,session.versions.last().song.tracks.first().gain) // Accepted Mix preserved!
        assertTrue(session.versions.last().reading.estimatedPeakDB()<=-1.0) // Deterministic safety still enforced!
        assertTrue(session.notes.any { it.contains("Request budget exhausted") })

        // Budget of 1 request on Mix: candidate proposed on request 1 CANNOT be promoted without listening review.
        val oneShot=SessionRunner(song,catalog,Brief(Mission.Mix,"Mix",null,true),
            Budget(Limits(requests=1,passes=1),Provider { _, _, _ -> response("keep",edit("gain",0.7)) }),dir,bounce,{}).run()
        assertEquals(song,oneShot.versions.last().song)
        assertTrue(oneShot.notes.any { it.contains("Request budget exhausted") && it.contains("not promoted") })
    }

    @Test fun intelligentExcerptSelectionPrioritizesHotspotsWithinBudget() {
        val total=Span(0,RATE*200L) // 200 s song
        val budget=RATE*90L // 3 x 30 s windows
        val shortArr=JSONArray((0 until 200).map { sec -> if(sec in 135..150) -7.0 else -18.0 })
        val metrics=obj("shortLUFS_3s_step1s" to shortArr,"nearRailSeconds" to JSONArray(listOf(140))).toString()
        val spans=selectImportantSpans(
            focus=total,
            budget=budget,
            reading=Reading(-14.0,0.9,10,metrics),
            vocalBoundaries=listOf(12L*RATE),
            pitchStepCentsBySec=mapOf(78 to 55),
        )
        assertEquals(3,spans.size)
        assertTrue(spans.sumOf { it.size }<=budget)
        assertTrue("Should cover vocal entrance around 12 s",spans.any { it.covers(12L*RATE,13L*RATE) })
        assertTrue("Should cover pitch hotspot around 78 s",spans.any { it.covers(78L*RATE,79L*RATE) })
        assertTrue("Should cover climax/clipping hotspot around 140 s",spans.any { it.covers(140L*RATE,141L*RATE) })
    }

    // --- v0.9.6 Vocal Production, Individual Pitch Editing, Automation & Analysis Tests ---

    @Test fun v096_aiIndividualPitchEditingSharedTakeSafetyAndRollback()=runBlocking {
        // Clip 7 uses take "voice.wav" [0..48000); split clip 8 uses disjoint [48000..96000) within 2 s fixture.
        val splitSong=Song("vocal",tracks=listOf(Track(1,"Lead",
            clips=listOf(Clip(7,"voice.wav",0,48000,0),Clip(8,"voice.wav",48000,48000,48000)),
            effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def})))))
        var calls=0
        val provider=Provider { _, _, _ ->
            if(++calls==1) Answer(obj("verdict" to "keep","assessment" to "Sustained note at 0.2-0.8s is 40 cents flat",
                "strategy" to "Lock individual note on clip 7 to A3 (MIDI 57) with 95% strength and shift formants -1.2 st",
                "remaining" to "",
                "edits" to JSONArray()
                    .put(obj("op" to "pitch_set","track" to 1,"slot" to 7,"plugin" to "","port" to 95,
                        "value" to 57.0,"start" to 0.2,"end" to 0.8,"aux" to 80,"reason" to "Fix flat note"))
                    .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 7,
                        "value" to -1.2,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Darker intimate formant")),
                "regions" to JSONArray()),300,60)
            else response("accept")
        }
        val pitchBounce=Bounce { s, f, _ ->
            val hasEdit=s.tracks.single().pitchRegions.isNotEmpty()
            tone(f,if(hasEdit) 0.85f else 1.0f)
        }
        val session=SessionRunner(splitSong,catalog,Brief(Mission.Mix,"Dark intimate alt-rock",null,false),
            Budget(Limits(requests=6,passes=1),provider),dir,pitchBounce,{}).run()
        val after=session.versions.last().song
        val region=after.tracks.single().pitchRegions.single()
        assertEquals("voice.wav",region.take)
        assertEquals((0.2*RATE).roundToLong(),region.start)
        assertEquals((0.8*RATE).roundToLong(),region.end)
        assertEquals(57f,region.midi)
        assertEquals(95,region.strength)
        assertEquals(80,region.smoothMs)
        assertEquals(-1.2f,after.tracks.single().effects.single().values[7])
        // Snapshot restore and selective rollback handle pitchRegions cleanly.
        assertEquals(splitSong,restoreMix(after,splitSong,catalog))
        val rollbacks=rejections(splitSong,after,after,catalog)
        assertTrue(rollbacks.any { it.first.contains("pitch edits") })
        // Locked Vocal Tune blocks pitch_set cleanly.
        val lockedRes=proposeTransactional(splitSong,JSONArray().put(
            obj("op" to "pitch_set","track" to 1,"slot" to 7,"plugin" to "","port" to 90,
                "value" to 57.0,"start" to 0.2,"end" to 0.8,"aux" to 70,"reason" to "Locked test")
        ),catalog,false,true)
        assertEquals(splitSong,lockedRes.song)
        assertTrue(lockedRes.rejected.single().contains("disabled by permission"))
        // Duplicate clip sharing overlapping source frames blocks unintended edit to unrelated occurrence.
        val dupSong=splitSong.withTrack(splitSong.tracks.single().copy(
            clips=listOf(Clip(7,"voice.wav",0,96000,0),Clip(9,"voice.wav",0,96000,192000))))
        val dupRes=proposeTransactional(dupSong,JSONArray().put(
            obj("op" to "pitch_set","track" to 1,"slot" to 7,"plugin" to "","port" to 90,
                "value" to 57.0,"start" to 0.3,"end" to 1.1,"aux" to 70,"reason" to "Collision test")
        ),catalog,false,false)
        assertEquals(dupSong,dupRes.song)
        assertTrue(dupRes.rejected.single().contains("overlaps shared take"))
    }

    @Test fun v096_flatDefaultPluginGuardRejectsUnconfiguredEqAndRepairs()=runBlocking {
        val dynEq=PluginInfo("builtin:nos_dyneq","Dynamic EQ",true,listOf(
            PluginPort("Frequency (Hz)",3556f,20f,20000f,true,false,false),
            PluginPort("Q",2.19f,0.4f,12f,true,false,false),
            PluginPort("Max Gain (dB)",0f,-18f,12f,false,false,false),
            PluginPort("Threshold (dB)",-30f,-60f,0f,false,false,false),
            PluginPort("Attack (ms)",7f,0.5f,100f,true,false,false),
            PluginPort("Release (ms)",70f,10f,500f,true,false,false),
            PluginPort("Response (%)",50f,0f,100f,false,false,false),
            PluginPort("Output (dB)",0f,-12f,12f,false,false,false),
        ))
        var calls=0
        val prompts=mutableListOf<String>()
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                // Attempt 1: adds flat/default-only Dynamic EQ (Max Gain still 0 dB!) -> must be rolled back!
                1 -> Answer(obj("verdict" to "keep","assessment" to "Harsh at 3 kHz","strategy" to "Add Dynamic EQ",
                    "remaining" to "","edits" to JSONArray().put(edit("add",0.0,plugin=dynEq.id)),
                    "regions" to JSONArray()),300,40)
                // Attempt 2 (repair): adds Dynamic EQ AND configures Max Gain = -6 dB!
                2 -> Answer(obj("verdict" to "keep","assessment" to "Configuring Dynamic EQ cut","strategy" to "Cut 3 kHz dynamically",
                    "remaining" to "","edits" to JSONArray()
                        .put(edit("add",0.0,plugin=dynEq.id))
                        .put(obj("op" to "set","track" to 1,"slot" to 0,"plugin" to dynEq.id,"port" to 2,"value" to -6.0,"reason" to "Tame harshness")),
                    "regions" to JSONArray()),300,50)
                else -> response("accept")
            }
        }
        val session=SessionRunner(song,catalog+dynEq,Brief(Mission.Mix,"Smooth vocal",null,true),
            Budget(Limits(requests=6,passes=1),provider),dir,bounce,{}).run()
        assertEquals(3,calls)
        assertTrue(prompts[1].contains("flat/default-only"))
        val appliedFx=session.versions.last().song.tracks.single().effects.single()
        assertEquals(dynEq.id,appliedFx.pluginId)
        assertEquals(-6f,appliedFx.values[2])
    }

    @Test fun v096_automationPersistenceInterpolationSlotRemapAndRollback()=runBlocking {
        val reverb=PluginInfo("builtin:paw_reverb","PAW Reverb",true,listOf(
            PluginPort("Size (%)",50f,0f,100f,false,false,false),
            PluginPort("Damping (%)",50f,0f,100f,false,false,false),
            PluginPort("Pre-delay (ms)",0f,0f,200f,false,false,false),
            PluginPort("Mix (%)",25f,0f,100f,false,false,false),
        ))
        val edits=JSONArray()
            .put(edit("add",0.0,plugin=reverb.id))
            .put(obj("op" to "auto_set","track" to 1,"slot" to 0,"plugin" to "gain","port" to 0,"value" to 0.7,"start" to 0.0,"end" to 0.0,"aux" to 0.0,"reason" to "Intimate verse"))
            .put(obj("op" to "auto_set","track" to 1,"slot" to 0,"plugin" to "gain","port" to 0,"value" to 1.0,"start" to 2.0,"end" to 0.0,"aux" to 0.0,"reason" to "Chorus lift"))
            .put(obj("op" to "auto_set","track" to 1,"slot" to 0,"plugin" to "wet","port" to -1,"value" to 0.15,"start" to 0.0,"end" to 0.0,"aux" to 0.0,"reason" to "Dry verse"))
            .put(obj("op" to "auto_set","track" to 1,"slot" to 0,"plugin" to "wet","port" to -1,"value" to 0.55,"start" to 2.0,"end" to 0.0,"aux" to 0.0,"reason" to "Lush chorus"))
        val out=proposeTransactional(song,edits,catalog+reverb,false,true)
        assertTrue(out.rejected.isEmpty())
        val track=out.song.tracks.single()
        assertEquals(2,track.automation.size)
        val gainLane=track.automation.single { it.kind==AUTO_GAIN }
        assertEquals(0.85f,gainLane.evaluate(RATE.toLong())!!,0.005f)
        // JSON round-trip preserves automation and migrates legacy 7-port Tune effects cleanly.
        val roundTripped=songFromJson(out.song.toJson())
        assertEquals(out.song.tracks.single().automation,roundTripped.tracks.single().automation)
        val legacyTuneJson=obj("plugin" to TUNE,"values" to JSONArray(listOf(0,0,85,45,40,8,1)),"bypass" to false,"mix" to 1.0)
        assertEquals(8,effectFromJson(legacyTuneJson).values.size)
        assertEquals(0f,effectFromJson(legacyTuneJson).values[7])
        // Inserting an effect ahead of Reverb shifts Reverb's wet automation slot from 0 -> 1.
        val shifted=proposeTransactional(out.song,JSONArray().put(edit("add",0.0,plugin=plugin.id)),catalog+reverb,false,true).song
        assertEquals(1,shifted.tracks.single().automation.single { it.kind==AUTO_FX_WET }.slot)
        // Restore and selective rollback cover automation.
        assertEquals(song,restoreMix(out.song,song,catalog+reverb))
        assertTrue(rejections(song,out.song,out.song,catalog+reverb).any { it.first.contains("automation") })
    }

    @Test fun v096_spectralResonanceStereoAndNoteSegmentationMeasurements()=runBlocking {
        // Synthesize stereo signal with a sharp 2800 Hz resonance + slight L/R stereo width.
        val f=File(dir,"resonant.wav")
        val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
        data.put(wavHeader(96000*4,48000,2))
        val rng=java.util.Random(42)
        repeat(96000) { i ->
            val n=(rng.nextDouble()*2.0-1.0)*0.05
            val res=0.35*sin(2*PI*2800.0*i/48000.0)
            val l=((n+res)*32767).roundToInt().coerceIn(-32767,32767).toShort()
            val r=((n*0.5+res*0.8)*32767).roundToInt().coerceIn(-32767,32767).toShort()
            data.putShort(l); data.putShort(r)
        }
        f.writeBytes(data.array())
        val m=measure(f)
        val j=JSONObject(m.metrics)
        assertEquals(6,j.getJSONArray("bandsDB_sub_lowMid_boxy_pres_harsh_air").length())
        assertTrue(j.has("sideToMidDB") && j.has("monoCompatibilityLossDB") && j.has("airToMidDB"))
        val peaks=j.getJSONArray("resonantPeaks")
        assertTrue("Should detect 2.8 kHz resonant peak",peaks.length()>=1)
        val topHz=peaks.getJSONObject(0).getInt("hz")
        assertTrue("Top resonant peak ($topHz Hz) should be near 2800 Hz",topHz in 2200..3400)

        // Verify note segmentation accurately detects a flat A3 (-40 ct) + sharp C4 (+35 ct) note.
        val flatA3=(220.0*2.0.pow(-40.0/1200.0)).toFloat()
        val sharpC4=(261.63*2.0.pow(35.0/1200.0)).toFloat()
        val obs=List(10) { flatA3 } + List(3) { 0f } + List(10) { sharpC4 }
        val summary=segmentPitchNotes(obs,key=0,scale=0)
        assertEquals(2,summary.notes.size)
        assertEquals(57,summary.notes[0].nearestMidi)
        assertTrue("First note should be ~-40 ct flat (got ${summary.notes[0].errorCents})",summary.notes[0].errorCents in -46..-34)
        assertEquals(60,summary.notes[1].nearestMidi)
        assertTrue("Second note should be ~+35 ct sharp (got ${summary.notes[1].errorCents})",summary.notes[1].errorCents in 29..41)
    }

    @Test fun v096_stagedMultiPassWorkflowSeparatesPitchTonalAndCreativePasses()=runBlocking {
        val prompts=mutableListOf<String>()
        var calls=0
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                1 -> response("keep",edit("gain",0.88))
                2 -> response("accept",edit("gain",0.82))
                else -> response("accept")
            }
        }
        val session=SessionRunner(song,catalog,Brief(Mission.Mix,"Julia Wolf dark shoegaze vocal",null,false),
            Budget(Limits(requests=6,passes=2),provider),dir,bounce,{}).run()
        assertEquals(3,calls)
        assertTrue(prompts[0].contains("Stage A+B — Pitch & Tonal Foundation"))
        assertTrue(prompts[1].contains("Stage C+D — Dynamics, Creative Texture & Section Automation"))
        assertTrue(session.notes.any { it.contains("Verified ·") })
        assertTrue(session.notes.any { it.contains("Intended strategy:") })
        assertEquals(0.82f,session.versions.last().song.tracks.first().gain)
    }

    // --- v0.9.7 AI-controlled Vocal Editor corrections ---

    private val tuneFx get()=Effect(TUNE,tuningPlugin.ports.map {it.def})
    private val sharpMidi=57.45
    private fun midiHz(m:Double)=440.0*2.0.pow((m-69.0)/12.0)

    // Mock renderer whose pitch depends on the song's Vocal Editor regions (proves the pipeline consumes them).
    private fun writePitchTone(file:File,s:Song,honorRegions:Boolean=true) {
        val regions=if(honorRegions) s.tracks.first().pitchRegions else emptyList()
        val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
        data.put(wavHeader(96000*4,48000,2))
        var phase=0.0
        repeat(96000) {i->
            val r=regions.firstOrNull {i.toLong()>=it.start && i.toLong()<it.end}
            val m=if(r!=null) sharpMidi+(r.midi-sharpMidi)*r.strength/100.0 else sharpMidi
            phase+=2*PI*midiHz(m)/48000.0
            val v=(sin(phase)*8000).roundToInt().toShort()
            data.putShort(v);data.putShort(v)
        }
        file.writeBytes(data.array())
    }
    private val pitchAwareBounce=Bounce {s,f,_->writePitchTone(f,s)}
    private val deafBounce=Bounce {s,f,_->writePitchTone(f,s,honorRegions=false)}
    private val notesJson=JSONArray().put(obj("startSec" to 0.5,"endSec" to 1.0,"medianMidi" to sharpMidi,"nearestMidi" to 57,
        "errorCents" to 45,"driftCents" to 0,"vibratoCents" to 6,"isGlide" to false,"confidence" to 0.9))
    private val analyzeWithNotes:suspend (File,Boolean,Reading)->Reading={ _,voice,r->
        if(voice) Reading(r.lufs,r.peak,r.clipped,JSONObject(r.metrics).put("detectedNotes",notesJson).toString()) else r
    }
    private fun vocalSong(vararg ids:Int)=Song("vocal",tracks=ids.map {id->
        Track(id,"Lead $id",clips=listOf(Clip(7+id,"voice.wav",0,96000,0)),effects=listOf(tuneFx))})
    private fun noteEdit(track:Int,clip:Int,id:String,op:String="pitch_set",value:Double=57.0)=obj("op" to op,"track" to track,
        "slot" to clip,"plugin" to id,"port" to 100,"value" to value,"start" to 0.5,"end" to 1.0,"aux" to 60,"reason" to "Fix sharp note")
    private fun detected(track:Int,clip:Int,n:Int=1)=DetectedNote(0.5,1.0,sharpMidi,57,45,0,6,false,confidence=0.9,
        noteId="t${track}_c${clip}_n$n",trackId=track,clipId=clip)
    private fun pitchAnswer(edit:JSONObject)=Answer(obj("verdict" to "keep","assessment" to "Note at 0.5-1.0 s is 45 cents sharp",
        "strategy" to "Correct note via Vocal Editor","remaining" to "","edits" to JSONArray().put(edit),"regions" to JSONArray()),300,40)
    private fun pitchProvider(edit:JSONObject)=Provider {_,_,_->pitchAnswer(edit)}
    private fun acceptingPitchProvider(edit:JSONObject):Provider {
        var n=0
        return Provider {_,_,_->if(++n==1) pitchAnswer(edit) else response("accept")}
    }

    @Test fun v097_lockedAutoPitchStillAllowsAuthorizedVocalEditorCorrectionAndVerifiesAudio()=runBlocking {
        val s=vocalSong(1)
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Smooth",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),acceptingPitchProvider(noteEdit(1,8,"t1_c8_n1"))),dir,pitchAwareBounce,{},analyzeWithNotes).run()
        val after=session.versions.last().song.tracks.single()
        assertEquals(s.tracks.single().effects,after.effects) // global AutoPitch settings untouched
        val region=after.pitchRegions.single()
        assertEquals(57f,region.midi)
        assertEquals((0.5*RATE).roundToLong(),region.start)
        val rec=session.vocalEdits.single()
        assertEquals(VocalEditStatus.AppliedAndVerified,rec.status)
        assertTrue(rec.stateVerified && rec.persistenceVerified && rec.audioVerified)
        assertEquals(1,rec.trackId);assertEquals(8,rec.clipId)
        assertEquals(1,session.changes.size)
        // Save/reload retains edits (project JSON and session archive).
        assertEquals(after.pitchRegions,songFromJson(session.versions.last().song.toJson()).tracks.single().pitchRegions)
        val back=vocalEditRecordFromJson(rec.toJson())
        assertEquals(rec,back)
    }

    @Test fun v097_noPermissionBlocksNoteEditsAndReportsBlocked()=runBlocking {
        val s=vocalSong(1)
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Smooth",null,locked=true,allowVocalEditor=false),
            Budget(Limits(requests=6,passes=1),pitchProvider(noteEdit(1,8,"t1_c8_n1"))),dir,pitchAwareBounce,{},analyzeWithNotes).run()
        assertEquals(s,session.versions.last().song)
        assertTrue(session.changes.isEmpty())
        assertTrue(session.vocalEdits.isNotEmpty() && session.vocalEdits.all {it.status==VocalEditStatus.BlockedByPermission})
    }

    @Test fun v097_unappliedAudioMismatchIsNotClaimedAsVerified()=runBlocking {
        val s=vocalSong(1)
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Smooth",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),acceptingPitchProvider(noteEdit(1,8,"t1_c8_n1"))),dir,deafBounce,{},analyzeWithNotes).run()
        val rec=session.vocalEdits.single()
        assertEquals(VocalEditStatus.AppliedNotAudioVerified,rec.status)
        assertTrue(rec.stateVerified && !rec.audioVerified)
    }

    @Test fun v097_rejectedCandidateReportsSuggestedNotApplied()=runBlocking {
        val s=vocalSong(1)
        var n=0
        val provider=Provider {_,_,_->
            if(++n==1) pitchAnswer(noteEdit(1,8,"t1_c8_n1")) else response("reject")
        }
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Smooth",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),provider),dir,pitchAwareBounce,{},analyzeWithNotes).run()
        assertEquals(s,session.versions.last().song)
        assertEquals(VocalEditStatus.SuggestedNotApplied,session.vocalEdits.single().status)
        assertTrue(session.changes.isEmpty())
    }

    @Test fun v097_validationRejectsInvalidReferencesAndOutOfRangeEdits()=runBlocking {
        val s=vocalSong(1)
        val notes=mapOf(1 to listOf(detected(1,8)))
        fun run(e:JSONObject)=proposeTransactional(s,JSONArray().put(e),catalog,false,true,true,emptyMap(),notes)
        assertTrue(run(noteEdit(1,8,"t1_c8_n9")).rejected.single().contains("Unknown note reference"))
        assertTrue(run(noteEdit(1,8,"t2_c8_n1")).rejected.single().isNotEmpty())
        assertEquals(s,run(noteEdit(1,99,"")).song)
        assertEquals(s,run(noteEdit(1,8,"t1_c8_n1",value=5.0)).song)
        assertEquals(s,run(noteEdit(77,8,"")).song)
        val outside=noteEdit(1,8,"t1_c8_n1").put("start",3.0).put("end",3.5)
        assertEquals(s,run(outside).song)
        assertEquals(s,run(noteEdit(1,8,"t1_c8_n1").put("op","pitch_offset").put("value",9.0)).song)
    }

    @Test fun v097_multipleVocalTracksOnlyEditTargetAndRepeatedCallsAreIdempotent()=runBlocking {
        val s=vocalSong(1,2)
        val notes=mapOf(1 to listOf(detected(1,8)),2 to listOf(detected(2,9)))
        fun run(song:Song,e:JSONObject)=proposeTransactional(song,JSONArray().put(e),catalog,false,true,true,emptyMap(),notes)
        val first=run(s,noteEdit(2,9,"t2_c9_n1"))
        assertTrue(first.rejected.isEmpty())
        assertEquals(s.tracks[0],first.song.tracks[0])
        assertEquals(1,first.song.tracks[1].pitchRegions.size)
        assertEquals(1,first.vocalExecutions.size)
        val second=run(first.song,noteEdit(2,9,"t2_c9_n1"))
        assertEquals(first.song,second.song)
        assertTrue(second.applied.isEmpty())
        // pitch_offset is anchored to the dry detected pitch, so repeating it never accumulates shifts.
        val off1=run(s,noteEdit(1,8,"t1_c8_n1",op="pitch_offset",value=-0.45))
        val off2=run(off1.song,noteEdit(1,8,"t1_c8_n1",op="pitch_offset",value=-0.45))
        assertEquals(off1.song,off2.song)
        assertEquals((sharpMidi-0.45).toFloat(),off1.song.tracks[0].pitchRegions.single().midi,0.01f)
    }

    @Test fun v097_manualEditsArePreservedUnlessExplicitlyAdjusted()=runBlocking {
        val manual=PitchRegion("voice.wav",(0.6*RATE).roundToLong(),(0.9*RATE).roundToLong(),59f,100,60)
        val s=vocalSong(1).let {it.withTrack(it.tracks.single().copy(pitchRegions=listOf(manual)))}
        val notes=mapOf(1 to listOf(detected(1,8)))
        val res=proposeTransactional(s,JSONArray().put(noteEdit(1,8,"t1_c8_n1")),catalog,false,true,true,mapOf(1 to listOf(manual)),notes)
        assertEquals(s,res.song)
        assertTrue(res.rejected.single().contains("pitch_adjust"))
        val adj=proposeTransactional(s,JSONArray().put(noteEdit(1,8,"t1_c8_n1",op="pitch_adjust")),catalog,false,true,true,mapOf(1 to listOf(manual)),notes)
        assertTrue(adj.rejected.isEmpty())
        assertEquals(57f,adj.song.tracks.single().pitchRegions.single().midi)
    }

    @Test fun v097_globalAutoPitchSettingsStayLockedWhileNoteEditsAreAllowed()=runBlocking {
        val s=vocalSong(1)
        val notes=mapOf(1 to listOf(detected(1,8)))
        val globalEdit=obj("op" to "set","track" to 1,"slot" to 0,"plugin" to TUNE,"port" to 2,"value" to 40.0,"reason" to "Soften")
        val blocked=proposeTransactional(s,JSONArray().put(globalEdit),catalog,false,true,true,emptyMap(),notes)
        assertEquals(s,blocked.song)
        assertTrue(blocked.rejected.single().contains("AutoPitch is locked"))
        val both=proposeTransactional(s,JSONArray().put(noteEdit(1,8,"t1_c8_n1")).put(globalEdit),catalog,false,true,true,emptyMap(),notes)
        assertEquals(s.tracks.single().effects,both.song.tracks.single().effects)
        assertEquals(1,both.song.tracks.single().pitchRegions.size)
    }

    @Test fun v097_noteEditsOnTrackWithoutTuneUseNeutralHostAndPrompt()=runBlocking {
        val bare=Song("bare",tracks=listOf(Track(1,"Lead",clips=listOf(Clip(8,"voice.wav",0,96000,0)))))
        val notes=mapOf(1 to listOf(detected(1,8)))
        val res=proposeTransactional(bare,JSONArray().put(noteEdit(1,8,"t1_c8_n1")),catalog,false,true,true,emptyMap(),notes)
        assertTrue(res.rejected.isEmpty())
        val fx=res.song.tracks.single().effects.first()
        assertEquals(TUNE,fx.pluginId)
        assertEquals(0f,fx.values[2]) // neutral host: strength 0 so only explicit regions are processed
        val prompts=mutableListOf<String>()
        SessionRunner(vocalSong(1),catalog,Brief(Mission.Mix,"x",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),Provider {p,_,_->prompts.add(p);response("keep")}),dir,pitchAwareBounce,{},analyzeWithNotes).run()
        assertTrue(prompts.first().contains("Vocal Editor status: AUTHORIZED"))
        assertTrue(prompts.first().contains("Global AutoPitch status: LOCKED"))
        assertTrue(prompts.first().contains("t1_c8_n1"))
    }

    @Test fun v097_phraseEndDriftCorrectionTargetsSegmentAndVerifies()=runBlocking {
        val s=vocalSong(1)
        val driftNotes=JSONArray().put(obj("startSec" to 1.1,"endSec" to 1.8,"medianMidi" to 56.55,"nearestMidi" to 57,
            "errorCents" to -45,"driftCents" to -52,"vibratoCents" to 8,"isGlide" to false,"confidence" to 0.88))
        val analyzeDrift:suspend (File,Boolean,Reading)->Reading={ _,voice,r->
            if(voice) Reading(r.lufs,r.peak,r.clipped,JSONObject(r.metrics).put("detectedNotes",driftNotes).toString()) else r
        }
        val driftBounce=Bounce { cand, f, _ ->
            val regions=cand.tracks.first().pitchRegions
            val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
            data.put(wavHeader(96000*4,48000,2))
            var phase=0.0
            repeat(96000) { i ->
                val r=regions.firstOrNull { i.toLong()>=it.start && i.toLong()<it.end }
                val baseMidi=56.55
                val m=if(r!=null) baseMidi+(r.midi-baseMidi)*r.strength/100.0 else baseMidi
                phase+=2*PI*midiHz(m)/48000.0
                val v=(sin(phase)*8000).roundToInt().toShort()
                data.putShort(v); data.putShort(v)
            }
            f.writeBytes(data.array())
        }
        val driftEdit=obj("op" to "pitch_offset","track" to 1,"slot" to 8,"plugin" to "t1_c8_n1","port" to 90,
            "value" to 0.45,"start" to 1.1,"end" to 1.8,"aux" to 80,"reason" to "Correct phrase-end downward drift")
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Fix phrase-end drift",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),acceptingPitchProvider(driftEdit)),dir,driftBounce,{},analyzeDrift).run()
        val after=session.versions.last().song.tracks.single()
        assertEquals(s.tracks.single().effects,after.effects)
        val region=after.pitchRegions.single()
        assertEquals((1.1*RATE).roundToLong(),region.start)
        assertEquals((1.8*RATE).roundToLong(),region.end)
        assertEquals(57.0f,region.midi,0.02f)
        val rec=session.vocalEdits.single()
        assertEquals("drift_correction",rec.correctionType)
        assertEquals(VocalEditStatus.AppliedAndVerified,rec.status)
        assertTrue(rec.stateVerified && rec.persistenceVerified && rec.audioVerified)
    }

    @Test fun v097_reportDistinguishesVerifiedFailedAndSuggestedAndPersistsInStore()=runBlocking {
        val s=vocalSong(1)
        var calls=0
        val provider=Provider { _, _, _ ->
            if(++calls==1) Answer(obj("verdict" to "keep","assessment" to "Sharp note + unfixed phrase",
                "strategy" to "Fix first note, attempt bad ref, recommend second region","remaining" to "",
                "edits" to JSONArray()
                    .put(noteEdit(1,8,"t1_c8_n1"))
                    .put(noteEdit(1,8,"t1_c8_n99")), // invalid noteId -> Failed
                "regions" to JSONArray()
                    .put(obj("track" to 1,"clip" to 8,"start" to 1.2,"end" to 1.6,
                        "category" to "Potentially fixable through pitch correction","severity" to "medium",
                        "confidence" to 0.7,"issue" to "Slight flat tail","evidence" to "Heard flat",
                        "solution" to "Manual pitch nudge","advice" to "Review tail"))),300,80)
            else response("accept")
        }
        val session=SessionRunner(s,catalog,Brief(Mission.Mix,"Clean vocal",null,locked=true,allowVocalEditor=true),
            Budget(Limits(requests=6,passes=1),provider),dir,pitchAwareBounce,{},analyzeWithNotes).run()
        // Only the 1 actually applied edit is in accepted changes (never the failed or suggested ones).
        assertEquals(1,session.changes.size)
        val statuses=session.vocalEdits.map { it.status }.toSet()
        assertTrue("Expected AppliedAndVerified in $statuses",VocalEditStatus.AppliedAndVerified in statuses)
        assertTrue("Expected Failed in $statuses",VocalEditStatus.Failed in statuses)
        assertTrue("Expected SuggestedNotApplied in $statuses",VocalEditStatus.SuggestedNotApplied in statuses)
        // Session archive round-trip preserves vocalEdits cleanly.
        val archive=EngineerStore(ApplicationProvider.getApplicationContext(),dir)
        val workDir=archive.work()
        archive.save(session,workDir)
        val reloaded=archive.read(archive.sessions().first())
        assertEquals(session.vocalEdits,reloaded.vocalEdits)
    }
    @Test fun fineTargetsStayRelativeAndRoundTrip() {
        val raw=68.70f
        var target=raw
        repeat(25) {i->
            val delta=((target-raw)*100).roundToInt()+1
            target=relativeTarget(raw,delta)!!
            assertEquals(i+1,((target-raw)*100).roundToInt())
        }
        assertEquals(68.95f,target,.00001f)
        val r=PitchRegion("voice.wav",0,96000,target)
        val updated=song.withTrack(song.tracks.first().copy(pitchRegions=listOf(r)))
        assertEquals(r,songFromJson(JSONObject(updated.toJson().toString())).tracks.first().pitchRegions.single())
        assertNull(relativeTarget(96f,1))
    }

    @Test fun pitchPreviewUsesSourceAndProtectsManualTargets() {
        val trace=FloatArray(601) {if(it==0) 480f else if(it<401) 440f else 220f}
        val tune=Effect(TUNE,tuningPlugin.ports.map {it.def})
        val tuned=song.withTrack(song.tracks.single().copy(effects=listOf(tune)))
        val r=Advice(1,7,Span(12000,48000),2,"Raise","Pitch","cents",25.0)
        assertNull(previewChange(tuned,tuned,r,catalog,trace,false))
        val after=previewChange(tuned,tuned,r,catalog,trace,true)!!.second
        assertEquals(69.25f,after.tracks.single().pitchRegions.single().midi,0f)
        assertEquals(tuned,after.withTrack(after.tracks.single().copy(pitchRegions=emptyList())))
        assertNull(previewChange(after,after,r,catalog,trace,true))
        assertEquals(57f,medianPitch(trace,0,48000,true)!!,0f)
    }

    @Test fun discoveryAndNoMandatoryTwelveRequestCap()=runBlocking {
        fun row(id:String,method:String)=obj("name" to "models/"+id,"supportedGenerationMethods" to JSONArray().put(method))
        val page=obj("models" to JSONArray().put(row("gemini-next","generateContent"))
            .put(row("gemini-embed","embedContent")).put(row("gemini-../bad","generateContent")))
        assertEquals(listOf("gemini-next"),candidates(page))
        val budget=Budget(Limits(usd=Double.POSITIVE_INFINITY),Provider {_,_,_->response()})
        repeat(15) {budget.call("test",emptyList(),connectionSchema)}
        assertEquals(15,budget.count)
    }

    @Test fun quotaAfterFirstWindowKeepsReviewedPhrase()=runBlocking {
        val frames=111L*RATE
        val track=song.tracks.single()
        val late=track.clips.single().copy(id=8,start=frames-96000)
        val project=song.withTrack(track.copy(clips=track.clips+late))
        val renderer=Bounce {_,file,_->
            tone(file)
            java.io.RandomAccessFile(file,"rw").use {
                it.write(wavHeader((frames*4).toInt(),RATE,2))
                it.setLength(frames*4+44)
            }
        }
        var calls=0
        val provider=Provider {_,_,_->
            if(++calls==2) throw EngineerError("Quota exhausted",ErrorKind.Quota)
            response().also {it.json.getJSONArray("regions").put(obj("track" to 1,"clip" to 7,
                "start" to .2,"end" to .5,"issue" to "Timing","category" to categories[3],
                "severity" to "low","evidence" to "Late","solution" to "Retake","advice" to "Start earlier","confidence" to .6))}
        }
        val result=SessionRunner(project,catalog,Brief(Mission.Review,"",1,true,producer=true),
            Budget(Limits(),provider),dir,renderer,{}).run()
        assertEquals(2,calls)
        assertEquals(project,result.versions.single().song)
        assertEquals(7,result.regions.single().clip)
        assertTrue(result.notes.any {it.startsWith("Paused at") && it.contains("Quota")})
    }

    @Test fun phraseRideReturnsToOriginalLevelWithoutSplitting() {
        val issue=Advice(1,7,Span(12000,48000),1,"Quiet","Slice","ride",2.0)
        val lane=previewChange(song,song,issue,catalog,null,false)!!.second.tracks.single()
        assertEquals(song.tracks.first().clips,lane.clips)
        val ride=lane.automation.single()
        assertEquals(1f,ride.evaluate(10000)!!,0f)
        assertEquals(1.2589254f,ride.evaluate(24000)!!,.0001f)
        assertEquals(1f,ride.evaluate(48000)!!,0f)
    }

    @Test fun producerWaitsAndComparesRealRenders()=runBlocking {
        var calls=0
        val review=Brief(Mission.Review,"intimate",null,true,Span(0,48000),producer=true)
        val provider=Provider {_,audio,schema->
            calls++
            assertTrue(schema.toString().contains("topic"))
            assertEquals(if(calls==1) 2 else 3,audio.size)
            val item=obj("track" to 1,"clip" to 7,"start" to .1,"end" to .8,
                "topic" to "Effects","category" to categories[1],"confidence" to .7,"severity" to "medium",
                "issue" to "Quiet","evidence" to "Buried","solution" to "Raise","advice" to "Listen",
                "action" to "gain","amount" to 1,"port" to 0,"slot" to 0)
            response("keep",edit("gain",.4)).also {it.json.put("regions",JSONArray().put(item).put(item))}
        }
        suspend fun checkReview(s:Song,b:Brief)=SessionRunner(s,catalog,b,Budget(Limits(),provider),dir,bounce,{}).run()
        val first=checkReview(song,review)
        assertEquals(1,calls)
        assertEquals(song,first.versions.single().song)
        val proposal=previewChange(song,song,first.regions.single(),catalog,null,false)!!.second
        assertTrue(proposal.tracks.single().gain>1f)
        assertNull(previewChange(proposal,song,first.regions.single(),catalog,null,false))
        val recheck=review.copy(comparePrint=first.versions.single().file)
        assertTrue(runCatching {checkReview(song,recheck)}.exceptionOrNull() is EngineerError)
        assertEquals(1,calls)
        checkReview(proposal,recheck)
        assertEquals(2,calls)
    }

}
