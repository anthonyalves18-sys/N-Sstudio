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
        assertEquals(9,effectFromJson(legacyTuneJson).values.size)
        assertEquals(0f,effectFromJson(legacyTuneJson).values[7])
        assertEquals(0f,effectFromJson(legacyTuneJson).values[8])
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
        assertTrue(prompts[0].contains("Holistic Mix Pass 1 of 2"))
        assertTrue(prompts[1].contains("Holistic Refinement Pass 2 of 2"))
        assertFalse(prompts[0].contains("Stage A+B"))
        assertFalse(prompts[1].contains("Stage C+D"))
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

    // --- AI Producer Execution, Bounded Recovery, Safe Candidate Audition & Source Clipping Tests ---

    private fun fullVocalCatalog():List<PluginInfo> {
        val eq7Ports=List(35) { i ->
            when(i%5) {
                0 -> PluginPort("Enabled",1f,0f,1f,false,true,false)
                1 -> PluginPort("Type",0f,0f,4f,false,true,false)
                2 -> PluginPort("Frequency (Hz)",listOf(60f,150f,400f,1000f,2500f,6000f,12000f)[i/5],20f,20000f,true,false,false)
                3 -> PluginPort("Gain (dB)",0f,-18f,18f,false,false,false)
                else -> PluginPort("Q",1f,.3f,10f,true,false,false)
            }
        }
        return listOf(
            tuningPlugin,
            PluginInfo("builtin:nos_eq7","7-band Parametric EQ",true,eq7Ports),
            PluginInfo("builtin:nos_soothe","Resonance Suppressor",true,listOf(
                PluginPort("Intensity (%)",25f,0f,100f,false,false,false),
                PluginPort("Min Freq (Hz)",300f,80f,4000f,true,false,false),
                PluginPort("Max Freq (Hz)",9000f,1500f,16000f,true,false,false),
                PluginPort("Sensitivity (%)",50f,0f,100f,false,false,false),
                PluginPort("Selectivity (%)",50f,0f,100f,false,false,false),
                PluginPort("Attack (ms)",9f,1f,80f,true,false,false),
                PluginPort("Release (ms)",77f,15f,400f,true,false,false),
                PluginPort("Max Cut (dB)",9f,0f,18f,false,false,false),
            )),
            PluginInfo("builtin:paw_comp","PAW Compressor",true,listOf(
                PluginPort("Threshold (dB)",-15f,-60f,0f,false,false,false),
                PluginPort("Ratio (:1)",4f,1f,16f,true,false,false),
                PluginPort("Attack (ms)",10f,1f,100f,true,false,false),
                PluginPort("Release (ms)",100f,10f,1000f,true,false,false),
                PluginPort("Makeup (dB)",0f,0f,24f,false,false,false),
            )),
            PluginInfo("builtin:paw_gate","PAW Noise Gate",true,listOf(
                PluginPort("Threshold (dB)",-60f,-80f,0f,false,false,false),
                PluginPort("Attack (ms)",0.6f,0.1f,100f,true,false,false),
                PluginPort("Hold (ms)",125f,0f,500f,false,false,false),
                PluginPort("Release (ms)",100f,10f,1000f,true,false,false),
            )),
            PluginInfo("builtin:nos_sat","Saturation",true,listOf(
                PluginPort("Drive (dB)",6f,0f,24f,false,false,false),
                PluginPort("Output (dB)",-6f,-24f,0f,false,false,false),
            )),
            PluginInfo("builtin:nos_ess","De-esser",true,listOf(
                PluginPort("Frequency (Hz)",7000f,2500f,11500f,false,false,false),
                PluginPort("Threshold (dB)",-30f,-54f,-6f,false,false,false),
                PluginPort("Range (dB)",8f,0f,16f,false,false,false),
            )),
            PluginInfo("builtin:paw_delay","PAW Delay",true,listOf(
                PluginPort("Time (ms)",200f,20f,2000f,true,false,false),
                PluginPort("Feedback (%)",24f,0f,95f,false,false,false),
                PluginPort("Mix (%)",25f,0f,100f,false,false,false),
            )),
            PluginInfo("builtin:paw_reverb","PAW Reverb",true,listOf(
                PluginPort("Size (%)",50f,0f,100f,false,false,false),
                PluginPort("Damping (%)",50f,0f,100f,false,false,false),
                PluginPort("Pre-delay (ms)",0f,0f,200f,false,false,false),
                PluginPort("Mix (%)",25f,0f,100f,false,false,false),
            )),
            limiterPlugin,
        )
    }

    private fun fxEdit(op:String,track:Int,slot:Int,plugin:String,port:Int=0,value:Double=0.0,reason:String="Mix move")=
        obj("op" to op,"track" to track,"slot" to slot,"plugin" to plugin,"port" to port,"value" to value,
            "start" to 0.0,"end" to 0.0,"aux" to 0.0,"reason" to reason)

    @Test fun reproduceAndRecoverComprehensiveFxStrategyWithLockedPitchAndExistingGate()=runBlocking {
        val fullCat=fullVocalCatalog()
        val gateDef=fullCat.single { it.id=="builtin:paw_gate" }.ports.map { it.def }
        val multiTrack=Song("vocal-mix",tracks=listOf(
            Track(1,"Lead Vocal",clips=listOf(Clip(10,"lead.wav",0,96000,0)),
                effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def}),Effect("builtin:paw_gate",gateDef))),
            Track(2,"Backing Beat",clips=listOf(Clip(11,"beat.wav",0,96000,0))),
        ))
        // Audible bounce whose output reflects active non-Tune FX count & parameters.
        val fxAwareBounce=Bounce { s, f, dry ->
            val lead=s.track(1) ?: s.tracks.first()
            val activeFx=if(dry) 0 else lead.effects.count { it.pluginId!=TUNE && !it.bypass && it.mix>0f }
            val gain=if(dry) 1.0f else lead.gain*(1.0f - 0.03f*activeFx).coerceAtLeast(0.45f)
            val data=ByteBuffer.allocate(96000*4+44).order(ByteOrder.LITTLE_ENDIAN)
            data.put(wavHeader(96000*4,48000,2))
            repeat(96000) { i ->
                val baseSig=sin(2*PI*440.0*i/48000.0)*0.25 + sin(2*PI*3200.0*i/48000.0)*(if(activeFx>=4) 0.04 else 0.12)
                val l=(baseSig*gain*32767.0).roundToInt().coerceIn(-32767,32767).toShort()
                val r=(baseSig*gain*(if(activeFx>=6) 0.92 else 1.0)*32767.0).roundToInt().coerceIn(-32767,32767).toShort()
                data.putShort(l); data.putShort(r)
            }
            f.writeBytes(data.array())
        }
        val prompts=mutableListOf<String>()
        var calls=0
        val strategyText="Apply EQ high-pass and mud cut, resonance suppression, compression, noise gate adjustment, harmonic saturation, de-essing, stereo delay, and dark reverb on Lead Vocal while respecting locked AutoPitch."
        val comprehensiveEdits=JSONArray().apply {
            // 1. Locked Tune edit (must be rejected cleanly WITHOUT rolling back the valid FX below!)
            put(fxEdit("set",1,0,TUNE,2,50.0,"Accidental tune tweak"))
            // 2. Insert 7-band EQ at slot 1 (shifts existing paw_gate from slot 1 -> slot 2!)
            put(fxEdit("add",1,1,"builtin:nos_eq7",reason="Add 7-band EQ"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",1,3.0,"HPF band 1"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",2,90.0,"Roll off 90 Hz"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",12,320.0,"Mud band"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",13,-3.0,"Cut 320 Hz mud"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",22,3200.0,"Presence band"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",23,2.0,"Presence lift"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",31,2.0,"High shelf"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",32,10000.0,"Air shelf freq"))
            put(fxEdit("set",1,1,"builtin:nos_eq7",33,2.5,"Air lift"))
            // 3. Adjust existing Noise Gate referencing pre-insert slot 1 (within-batch shift resolves to slot 2!)
            put(fxEdit("set",1,1,"builtin:paw_gate",0,-44.0,"Tighter vocal gate threshold"))
            put(fxEdit("set",1,1,"builtin:paw_gate",3,140.0,"Smoother gate release"))
            // 4. Add & configure Resonance Suppressor (slot 3)
            put(fxEdit("add",1,3,"builtin:nos_soothe",reason="Add resonance suppressor"))
            put(fxEdit("set",1,3,"builtin:nos_soothe",0,42.0,"Moderate intensity"))
            put(fxEdit("set",1,3,"builtin:nos_soothe",1,1800.0,"Min freq"))
            put(fxEdit("set",1,3,"builtin:nos_soothe",2,6500.0,"Max freq"))
            put(fxEdit("set",1,3,"builtin:nos_soothe",7,6.0,"Max cut"))
            // 5. Add & configure Compressor (slot 4)
            put(fxEdit("add",1,4,"builtin:paw_comp",reason="Add vocal compressor"))
            put(fxEdit("set",1,4,"builtin:paw_comp",0,-22.0,"Threshold"))
            put(fxEdit("set",1,4,"builtin:paw_comp",1,3.5,"Ratio"))
            put(fxEdit("set",1,4,"builtin:paw_comp",2,12.0,"Attack"))
            put(fxEdit("set",1,4,"builtin:paw_comp",3,90.0,"Release"))
            put(fxEdit("set",1,4,"builtin:paw_comp",4,2.5,"Makeup"))
            // 6. Add & configure Saturation (slot 5)
            put(fxEdit("add",1,5,"builtin:nos_sat",reason="Add harmonic saturation"))
            put(fxEdit("set",1,5,"builtin:nos_sat",0,5.5,"Warm drive"))
            put(fxEdit("set",1,5,"builtin:nos_sat",1,-2.0,"Level match"))
            put(fxEdit("wet",1,5,"builtin:nos_sat",0,0.45,"Parallel warmth"))
            // 7. Add & configure De-esser (slot 6)
            put(fxEdit("add",1,6,"builtin:nos_ess",reason="Add de-esser"))
            put(fxEdit("set",1,6,"builtin:nos_ess",0,6800.0,"Sibilance freq"))
            put(fxEdit("set",1,6,"builtin:nos_ess",1,-26.0,"Threshold"))
            put(fxEdit("set",1,6,"builtin:nos_ess",2,6.5,"Range"))
            // 8. Add & configure Delay (slot 7)
            put(fxEdit("add",1,7,"builtin:paw_delay",reason="Add vocal delay"))
            put(fxEdit("set",1,7,"builtin:paw_delay",0,280.0,"Delay time"))
            put(fxEdit("set",1,7,"builtin:paw_delay",1,22.0,"Feedback"))
            put(fxEdit("set",1,7,"builtin:paw_delay",2,18.0,"Mix"))
            // 9. Add & configure Reverb (slot 8) — exceeds old 32-edit ceiling (38 total edits)!
            put(fxEdit("add",1,8,"builtin:paw_reverb",reason="Add vocal reverb"))
            put(fxEdit("set",1,8,"builtin:paw_reverb",0,62.0,"Room size"))
            put(fxEdit("set",1,8,"builtin:paw_reverb",1,58.0,"Dark damping"))
            put(fxEdit("set",1,8,"builtin:paw_reverb",2,28.0,"Pre-delay"))
            put(fxEdit("set",1,8,"builtin:paw_reverb",3,22.0,"Reverb mix"))
        }
        assertTrue("Fixture must exceed legacy 32-edit ceiling",comprehensiveEdits.length()>32)
        val provider=Provider { prompt, _, _ ->
            prompts.add(prompt)
            when(++calls) {
                // Turn 1: Reproduces exact Flash Lite bug (rich strategy, empty edits)
                1 -> Answer(obj("verdict" to "keep","assessment" to "Lead vocal needs cleanup, control, warmth and space",
                    "strategy" to strategyText,"remaining" to "Apply full vocal chain",
                    "edits" to JSONArray(),"regions" to JSONArray()),42000,400)
                // Turn 2 (recovery #1): Emits a slot-0 Tune collision error -> triggers bounded repair #2!
                2 -> Answer(obj("verdict" to "keep","assessment" to "Adding EQ first",
                    "strategy" to strategyText,"remaining" to "",
                    "edits" to JSONArray().put(fxEdit("add",1,0,"builtin:nos_eq7",reason="Wrong slot 0")),
                    "regions" to JSONArray()),12000,150)
                // Turn 3 (repair #2): Emits complete 41-edit chain (including 1 locked Tune rejection that must NOT wipe out valid FX)
                3 -> Answer(obj("verdict" to "keep","assessment" to "Applying full non-Tune vocal FX chain",
                    "strategy" to strategyText,"remaining" to "",
                    "edits" to comprehensiveEdits,"regions" to JSONArray()),12000,900)
                // Turn 4 (listening review): Accepts the audible rendered candidate
                else -> Answer(obj("verdict" to "accept","assessment" to "Clearer, warmer, cohesive vocal mix",
                    "strategy" to "Keep processed mix","remaining" to "",
                    "edits" to JSONArray(),"regions" to JSONArray()),8000,120)
            }
        }
        val session=SessionRunner(
            original=multiTrack,
            catalog=fullCat,
            brief=Brief(Mission.Mix,"Comprehensive vocal mix: EQ, soothe, comp, gate, sat, de-ess, delay, reverb",
                backing=2,locked=true,allowVocalEditor=false,protectMelody=true),
            budget=Budget(Limits(requests=8,passes=1,usd=5.0),provider),
            dir=dir,
            bounce=fxAwareBounce,
            status={},
        ).run()

        assertEquals(4,calls)
        assertTrue("Recovery prompt must cite empty edits array",prompts[1].contains("empty edits array"))
        assertTrue("Recovery prompt must clarify non-Tune FX are unlocked",prompts[1].contains("FULLY UNLOCKED"))
        assertTrue("Repair prompt must cite slot 0 Vocal Tune reservation",prompts[2].contains("Slot 0"))

        val finalLead=session.versions.last().song.track(1)!!
        val finalIds=finalLead.effects.map { it.pluginId }
        assertEquals(listOf(TUNE,"builtin:nos_eq7","builtin:paw_gate","builtin:nos_soothe",
            "builtin:paw_comp","builtin:nos_sat","builtin:nos_ess","builtin:paw_delay","builtin:paw_reverb"),finalIds)
        // Global AutoPitch remained completely untouched despite lock!
        assertEquals(multiTrack.track(1)!!.effects[0],finalLead.effects[0])
        // Existing Noise Gate was adjusted cleanly after slot shift!
        assertEquals(-44f,finalLead.effects[2].values[0],0.001f)
        // All 8 non-Tune plugins configured past neutral defaults!
        assertEquals(3f,finalLead.effects[1].values[1],0.001f)
        assertEquals(90f,finalLead.effects[1].values[2],0.001f)
        assertEquals(42f,finalLead.effects[3].values[0],0.001f)
        assertEquals(-22f,finalLead.effects[4].values[0],0.001f)
        assertEquals(0.45f,finalLead.effects[5].mix,0.001f)
        assertEquals(6800f,finalLead.effects[6].values[0],0.001f)
        assertEquals(280f,finalLead.effects[7].values[0],0.001f)
        assertEquals(62f,finalLead.effects[8].values[0],0.001f)
        // Backing track untouched.
        assertEquals(multiTrack.track(2),session.versions.last().song.track(2))
        // Audible measurements genuinely changed between Original and Mix.
        assertNotEquals(session.versions.first().reading.lufs,session.versions.last().reading.lufs)
        // Reversible back to original!
        assertEquals(multiTrack,restoreMix(session.versions.last().song,multiTrack,fullCat))
        // Explicit operation execution report captures every stage accurately!
        assertEquals(1,session.execution.recoveryTurns)
        assertEquals(1,session.execution.repairTurns)
        assertEquals(1 + comprehensiveEdits.length(),session.execution.proposed)
        assertEquals(1 + comprehensiveEdits.length(),session.execution.parsed)
        assertEquals(2,session.execution.invalid) // slot-0 add + locked Tune set
        assertEquals(comprehensiveEdits.length()-1,session.execution.attempted)
        assertEquals(comprehensiveEdits.length()-1,session.execution.rendered)
        assertEquals(0,session.execution.rejected)
        assertEquals(comprehensiveEdits.length()-1,session.execution.accepted)
        assertTrue(session.execution.failureReasons.any { it.contains("Global AutoPitch is locked") })
        assertTrue(session.notes.any { it.contains("Mix execution · proposed") })
        assertTrue(session.notes.any { it.contains("Mix outcome · Improvements applied and verified") })
    }

    @Test fun boundedRecoveryStopsCleanlyWhenModelNeverSuppliesOperations()=runBlocking {
        var calls=0
        val emptyProvider=Provider { _, _, _ ->
            calls++
            Answer(obj("verdict" to "keep","assessment" to "Harsh resonances and muddy low-mid",
                "strategy" to "Use EQ, resonance suppressor, compression, saturation and reverb",
                "remaining" to "Still needs EQ and reverb","edits" to JSONArray(),"regions" to JSONArray()),500,80)
        }
        val session=SessionRunner(song,fullVocalCatalog(),Brief(Mission.Mix,"Rich vocal mix",null,true),
            Budget(Limits(requests=10,passes=1,usd=5.0),emptyProvider),dir,bounce,{}).run()
        // Strictly bounded: 1 initial + 2 recovery attempts = 3 total calls!
        assertEquals(3,calls)
        assertEquals(song,session.versions.last().song)
        assertEquals(2,session.execution.recoveryTurns)
        assertEquals(0,session.execution.proposed)
        assertEquals(0,session.execution.attempted)
        assertTrue(session.execution.failureReasons.any { it.contains("0 executable operations") })
        assertTrue(session.notes.any { it.contains("Improvements identified but not attempted (0 executable operations supplied after 2 recovery attempt(s))") })
    }

    @Test fun auditionSafeRenderedCandidatesWhenRejectedOrVerificationIncomplete()=runBlocking {
        // Part A: Safe rendered candidate rejected by automated listening review is preserved for manual audition & reversible apply.
        var calls=0
        val rejectProvider=Provider { _, _, _ ->
            if(++calls==1) response("keep",edit("gain",0.78))
            else response("reject")
        }
        val rejectedSession=SessionRunner(song,catalog,Brief(Mission.Mix,"Polish",null,true),
            Budget(Limits(requests=6,passes=1),rejectProvider),dir,bounce,{}).run()
        assertEquals(song,rejectedSession.versions.last().song) // Not auto-applied!
        assertEquals(1,rejectedSession.candidates.size)
        val rejCand=rejectedSession.candidates.single()
        assertTrue("Safe candidate WAV must remain on disk for audition",rejCand.file.isFile)
        assertTrue(rejCand.name.contains("rejected by AI"))
        assertEquals(0.78f,rejCand.song.tracks.first().gain,0.001f)
        assertNotEquals(rejectedSession.versions.first().reading.lufs,rejCand.reading.lufs)
        // Applying candidate manually is reversible via restoreMix!
        val appliedManual=restoreMix(song,rejCand.song,catalog)
        assertEquals(0.78f,appliedManual.tracks.first().gain,0.001f)
        assertEquals(song,restoreMix(appliedManual,song,catalog))
        assertEquals(1,rejectedSession.execution.rendered)
        assertEquals(1,rejectedSession.execution.rejected)
        assertEquals(0,rejectedSession.execution.accepted)

        // Archive round-trip preserves candidates & execution report cleanly.
        val archive=EngineerStore(ApplicationProvider.getApplicationContext(),dir)
        val folder=archive.work()
        rejCand.file.copyTo(File(folder,rejCand.file.name),overwrite=true)
        rejectedSession.versions.forEach { it.file.copyTo(File(folder,it.file.name),overwrite=true) }
        archive.save(rejectedSession,folder)
        val reloaded=archive.read(archive.sessions().first())
        assertEquals(1,reloaded.candidates.size)
        assertEquals(rejCand.name,reloaded.candidates.single().name)
        assertEquals(0.78f,reloaded.candidates.single().song.tracks.first().gain,0.001f)
        assertEquals(rejectedSession.execution,reloaded.execution)

        // Part B: Automated verification cannot complete (budget exhausted) -> safe candidate still preserved for audition!
        val oneShot=SessionRunner(song,catalog,Brief(Mission.Mix,"Mix",null,true),
            Budget(Limits(requests=1,passes=1),Provider { _, _, _ -> response("keep",edit("gain",0.72)) }),dir,bounce,{}).run()
        assertEquals(song,oneShot.versions.last().song)
        assertEquals(1,oneShot.candidates.size)
        val unverifiedCand=oneShot.candidates.single()
        assertTrue(unverifiedCand.file.isFile)
        assertTrue(unverifiedCand.name.contains("unverified"))
        assertEquals(0.72f,unverifiedCand.song.tracks.first().gain,0.001f)
        assertEquals(1,oneShot.execution.rendered)
        assertEquals(1,oneShot.execution.rejected)
    }

    @Test fun pluginAccessFullCrudReorderMultiInstanceAndNoCatastrophicRollback() {
        val fullCat=fullVocalCatalog()
        val gateDef=fullCat.single { it.id=="builtin:paw_gate" }.ports.map { it.def }
        val compDef=fullCat.single { it.id=="builtin:paw_comp" }.ports.map { it.def }
        val start=Song("crud",tracks=listOf(
            Track(1,"Lead",clips=listOf(Clip(1,"v.wav",0,96000,0)),
                effects=listOf(Effect(TUNE,tuningPlugin.ports.map {it.def}),Effect("builtin:paw_gate",gateDef),Effect("builtin:paw_comp",compDef))),
            Track(2,"Harmony",clips=listOf(Clip(2,"h.wav",0,96000,0))),
        ))
        val edits=JSONArray().apply {
            // Add first EQ7 at slot 3 and configure band 1
            put(fxEdit("add",1,3,"builtin:nos_eq7",reason="Corrective EQ"))
            put(fxEdit("set",1,3,"builtin:nos_eq7",1,3.0,"HPF"))
            put(fxEdit("set",1,3,"builtin:nos_eq7",2,85.0,"85 Hz"))
            // Add valid Saturation on Track 2
            put(fxEdit("add",2,0,"builtin:nos_sat",reason="Harmony warmth"))
            put(fxEdit("set",2,0,"builtin:nos_sat",0,8.0,"Drive"))
            // Add SECOND EQ7 instance on Track 1 (slot 4) — multi-instance allowed!
            put(fxEdit("add",1,4,"builtin:nos_eq7",reason="Tonal EQ"))
            put(fxEdit("set",1,4,"builtin:nos_eq7",33,3.0,"Air boost"))
            // Reorder Compressor from slot 2 -> slot 3 (after first EQ7)
            put(fxEdit("move",1,2,"builtin:paw_comp",0,3.0,"Move comp after corrective EQ"))
            // Remove Noise Gate at slot 1
            put(fxEdit("remove",1,1,"builtin:paw_gate",reason="Remove unnecessary gate"))
            // One invalid out-of-range edit on EQ7 must NOT roll back Track 1 or Track 2!
            put(fxEdit("set",1,1,"builtin:nos_eq7",3,99.0,"Invalid gain"))
        }
        val out=proposeTransactional(start,edits,fullCat,master=false,locked=true,allowVocalEditor=false,stageLabel="Mix pass 1")
        assertEquals(1,out.rejected.size)
        assertTrue(out.rolledBack.isEmpty())
        val t1=out.song.track(1)!!
        val t2=out.song.track(2)!!
        // Gate removed, Tune intact at 0, EQ7 (corrective) at 1, Comp moved to 2, second EQ7 (tonal) at 3!
        assertEquals(listOf(TUNE,"builtin:nos_eq7","builtin:paw_comp","builtin:nos_eq7"),t1.effects.map { it.pluginId })
        assertEquals(85f,t1.effects[1].values[2],0.001f)
        assertEquals(3f,t1.effects[3].values[33],0.001f)
        // Track 2's valid Saturation stayed intact!
        assertEquals(listOf("builtin:nos_sat"),t2.effects.map { it.pluginId })
        assertEquals(8f,t2.effects[0].values[0],0.001f)
    }

    private fun writeFloat32Wav(file:File,samples:FloatArray,channels:Int=1,rate:Int=48000) {
        val dataBytes=samples.size*4
        val out=ByteBuffer.allocate(44+dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36+dataBytes).put("WAVEfmt ".toByteArray()).putInt(16)
        out.putShort(3).putShort(channels.toShort()).putInt(rate).putInt(rate*channels*4)
        out.putShort((channels*4).toShort()).putShort(32).put("data".toByteArray()).putInt(dataBytes)
        for(v in samples) out.putFloat(v)
        file.writeBytes(out.array())
    }

    private fun writePcm16StereoWav(file:File,samplesL:ShortArray,samplesR:ShortArray=samplesL,rate:Int=48000) {
        val dataBytes=samplesL.size*4
        val out=ByteBuffer.allocate(44+dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put(wavHeader(dataBytes,rate,2))
        for(i in samplesL.indices) { out.putShort(samplesL[i]); out.putShort(samplesR[i]) }
        file.writeBytes(out.array())
    }

    @Test fun sourceClippingDistinguishesUnprocessedFloat32IntersampleNearRailAndConfirmedFlatTop()=runBlocking {
        val n=48000
        // 1. Float32 smooth unclipped sine peaking at +1.8 dBFS (1.23 linear) -> RecoverableFloat32Overs (NOT irreversible clipping!)
        val floatFile=File(dir,"t1_float_over.wav")
        writeFloat32Wav(floatFile,FloatArray(n) { i -> (sin(2*PI*440.0*i/48000.0)*1.23).toFloat() })
        val floatAnalysis=inspectSourceWav(floatFile)!!
        assertEquals(SourceClipClassification.RecoverableFloat32Overs,floatAnalysis.classification)
        assertTrue(floatAnalysis.reversibleByGain)
        assertTrue(floatAnalysis.floatOverFrames>1000L)
        assertEquals(0,floatAnalysis.confirmedClipRuns)
        assertTrue(floatAnalysis.samplePeakDBFS>1.5)

        // 1b. Low-frequency 60 Hz Float32 smooth unclipped bass peaking at +1.8 dBFS -> STILL RecoverableFloat32Overs, NOT flat-top clipped!
        val lowFloatFile=File(dir,"t1b_low_float_over.wav")
        writeFloat32Wav(lowFloatFile,FloatArray(n) { i -> (sin(2*PI*60.0*i/48000.0)*1.23).toFloat() })
        val lowFloatAnalysis=inspectSourceWav(lowFloatFile)!!
        assertEquals(SourceClipClassification.RecoverableFloat32Overs,lowFloatAnalysis.classification)
        assertEquals(0,lowFloatAnalysis.confirmedClipRuns)
        assertTrue(lowFloatAnalysis.reversibleByGain)

        // 2. 16-bit PCM with Fs/4 phase-shifted high-frequency wave at 0.85 amplitude (0 near-rail samples, > 0 dBTP intersample overs!)
        val interFile=File(dir,"t2_intersample.wav")
        val interSamples=ShortArray(n) { i ->
            val v=sin(2*PI*12000.0*i/48000.0 + PI/4.0)*0.85 // samples hit ±0.85/sqrt(2)? No, sin(pi/4+k*pi/2)=±0.7071 -> scale by 1.25 -> sample peak=0.884 (-1.07 dBFS), true peak=+1.94 dBTP!
            val scaled=(v*1.45).coerceIn(-0.92,0.92)
            (scaled*32767.0).roundToInt().toShort()
        }
        writePcm16StereoWav(interFile,interSamples)
        val interAnalysis=inspectSourceWav(interFile)!!
        assertEquals(0L,interAnalysis.nearRailFrames)
        assertEquals(0,interAnalysis.confirmedClipRuns)
        assertTrue("Expected estimated4xPeakDBTP > 0.0 (got ${interAnalysis.estimated4xPeakDBTP})",interAnalysis.estimated4xPeakDBTP>0.0)
        assertEquals(SourceClipClassification.IntersampleOversOnly,interAnalysis.classification)
        assertTrue(interAnalysis.reversibleByGain)

        // 3. 16-bit PCM with isolated single-sample rail touches (0 flat-top runs >= 3 consecutive samples)
        val nearFile=File(dir,"t3_near_rail.wav")
        val nearSamples=ShortArray(n) { i -> if(i%200==50) 32767 else (sin(2*PI*300.0*i/48000.0)*12000.0).roundToInt().toShort() }
        writePcm16StereoWav(nearFile,nearSamples)
        val nearAnalysis=inspectSourceWav(nearFile)!!
        assertEquals(SourceClipClassification.NearRailNoConfirmedClipping,nearAnalysis.classification)
        assertTrue(nearAnalysis.nearRailFrames>100L)
        assertEquals(0,nearAnalysis.confirmedClipRuns)
        assertEquals(1,nearAnalysis.maxConsecutiveRailSamples)
        assertTrue(nearAnalysis.reversibleByGain)

        // 4. 16-bit PCM with confirmed flat-top clipping (>= 10 consecutive rail samples per half-cycle)
        val clipFile=File(dir,"t4_confirmed_clip.wav")
        val clipSamples=ShortArray(n) { i -> (sin(2*PI*220.0*i/48000.0)*55000.0).roundToInt().coerceIn(-32767,32767).toShort() }
        writePcm16StereoWav(clipFile,clipSamples)
        val clipAnalysis=inspectSourceWav(clipFile)!!
        assertEquals(SourceClipClassification.ConfirmedWaveformClipping,clipAnalysis.classification)
        assertFalse(clipAnalysis.reversibleByGain)
        assertTrue(clipAnalysis.confirmedClipRuns>100)
        assertTrue(clipAnalysis.confirmedClippedFrames>1000L)

        // 5. Clean -12 dBFS raw file on a track with gain=3.5f (clipped ONLY in mixed output, NOT in raw source!)
        val cleanFile=File(dir,"t5_clean_hot_fader.wav")
        val cleanSamples=ShortArray(n) { i -> (sin(2*PI*440.0*i/48000.0)*8000.0).roundToInt().toShort() }
        writePcm16StereoWav(cleanFile,cleanSamples)

        val clipSong=Song("clip-audit",tracks=listOf(
            Track(5,"Clean Hot Fader",gain=3.5f,clips=listOf(Clip(1,cleanFile.name,0,n.toLong(),0))),
            Track(6,"Float32 Hot Stem",gain=0.5f,clips=listOf(Clip(2,floatFile.name,0,n.toLong(),0))),
            Track(7,"Confirmed Clipped Stem",gain=0.5f,clips=listOf(Clip(3,clipFile.name,0,n.toLong(),0))),
        ))
        // Bounce simulates Mixdown.cpp clamping dry Float32 to 16-bit AND applying track gain on wet mix!
        val clipBounce=Bounce { s, f, dry ->
            if(dry) {
                val t=s.tracks.single()
                when(t.id) {
                    5 -> cleanFile.copyTo(f,overwrite=true)
                    6 -> writePcm16StereoWav(f,ShortArray(n) { i -> (sin(2*PI*440.0*i/48000.0)*1.23*32767.0).roundToInt().coerceIn(-32767,32767).toShort() })
                    else -> clipFile.copyTo(f,overwrite=true)
                }
            } else {
                // Wet mix includes track 5's 3.5x gain (which clips mix output!)
                writePcm16StereoWav(f,ShortArray(n) { i -> (sin(2*PI*440.0*i/48000.0)*8000.0*3.5).roundToInt().coerceIn(-32767,32767).toShort() })
            }
        }
        val session=SessionRunner(
            original=clipSong,
            catalog=catalog,
            brief=Brief(Mission.Inspect,"Inspect clipping",null,true),
            budget=Budget(Limits(requests=2,passes=1),Provider { _, _, _ ->
                Answer(obj("verdict" to "keep","assessment" to "Checked","strategy" to "No adjustment necessary",
                    "remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),100,20)
            }),
            dir=dir,
            bounce=clipBounce,
            status={},
            sourceResolver={ rel -> File(dir,rel) },
        ).run()

        // Track 5 (clean source, hot mixer gain=3.5) MUST NOT be flagged as source clipping!
        assertFalse(session.notes.any { it.contains("track #5") && it.contains("clipping",ignoreCase=true) })
        // Track 6 (Float32 > 1.0 raw file) MUST be classified as Recoverable Float32 overs, NOT irreversible clipping!
        assertTrue(session.notes.any { it.contains("Recoverable Float32 source overs") && it.contains("track #6") && it.contains("unprocessed source file (float32)") })
        assertFalse(session.notes.any { it.contains("Pre-existing source clipping") && it.contains("track #6") })
        // Track 7 (PCM16 flat-topped raw file) MUST be classified as confirmed irreversible waveform clipping!
        assertTrue(session.notes.any { it.contains("Pre-existing source clipping (confirmed waveform clipping)") && it.contains("track #7") && it.contains("cannot be reversed") })
    }

    @Test fun comprehensiveMultiTrackMixExceedsLegacyCeilingsAndExplicitlyReportsOverflow() {
        val fullCat=fullVocalCatalog()
        val gateDef=fullCat.single { it.id=="builtin:paw_gate" }.ports.map { it.def }
        val tuneDef=tuningPlugin.ports.map { it.def }
        // 7-track project: 1 backing instrumental + 6 vocal tracks (each with locked Tune at slot 0 + existing Gate at slot 1)
        val tracks=buildList {
            add(Track(1,"Backing Instrumental",clips=listOf(Clip(1,"beat.wav",0,96000,0))))
            for(tid in 2..7) {
                add(Track(tid,"Vocal $tid",clips=listOf(Clip(tid,"vox$tid.wav",0,96000,0)),
                    effects=listOf(Effect(TUNE,tuneDef),Effect("builtin:paw_gate",gateDef))))
            }
        }
        val start=Song("multitrack-7",tracks=tracks)
        val edits=JSONArray().apply {
            // Subtle backing carving (5 edits)
            put(fxEdit("add",1,0,"builtin:nos_eq7",reason="Backing EQ"))
            put(fxEdit("set",1,0,"builtin:nos_eq7",16,0.0,"Bell"))
            put(fxEdit("set",1,0,"builtin:nos_eq7",17,2400.0,"Vocal pocket"))
            put(fxEdit("set",1,0,"builtin:nos_eq7",18,-2.0,"Carve -2 dB"))
            put(obj("op" to "gain","track" to 1,"slot" to 0,"plugin" to "","port" to 0,"value" to 0.85,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Headroom"))
            // 6 vocal tracks × 25 edits = 150 edits (155 total > legacy 32 and 96 ceilings!)
            for(tid in 2..7) {
                put(fxEdit("set",tid,1,"builtin:paw_gate",0,-32.0,"Adjust existing gate"))
                put(fxEdit("add",tid,2,"builtin:nos_eq7",reason="Vocal EQ"))
                put(fxEdit("set",tid,2,"builtin:nos_eq7",0,1.0,"Enable B1"))
                put(fxEdit("set",tid,2,"builtin:nos_eq7",1,3.0,"HPF"))
                put(fxEdit("set",tid,2,"builtin:nos_eq7",2,90.0,"90 Hz"))
                put(fxEdit("set",tid,2,"builtin:nos_eq7",18,-2.5,"De-mud"))
                put(fxEdit("add",tid,3,"builtin:nos_soothe",reason="Resonance suppressor"))
                put(fxEdit("set",tid,3,"builtin:nos_soothe",0,6.0,"Depth"))
                put(fxEdit("add",tid,4,"builtin:paw_comp",reason="Compressor"))
                put(fxEdit("set",tid,4,"builtin:paw_comp",0,-18.0,"Threshold"))
                put(fxEdit("set",tid,4,"builtin:paw_comp",1,4.0,"Ratio"))
                put(fxEdit("set",tid,4,"builtin:paw_comp",4,2.5,"Makeup"))
                put(fxEdit("add",tid,5,"builtin:nos_sat",reason="Saturation"))
                put(fxEdit("set",tid,5,"builtin:nos_sat",0,5.0,"Drive"))
                put(fxEdit("wet",tid,5,"builtin:nos_sat",0,0.45,"Parallel sat"))
                put(fxEdit("add",tid,6,"builtin:nos_ess",reason="De-esser"))
                put(fxEdit("set",tid,6,"builtin:nos_ess",0,6500.0,"De-ess frequency"))
                put(fxEdit("add",tid,7,"builtin:paw_delay",reason="Delay"))
                put(fxEdit("set",tid,7,"builtin:paw_delay",0,320.0,"Delay ms"))
                put(fxEdit("wet",tid,7,"builtin:paw_delay",0,0.18,"Delay wet"))
                put(fxEdit("add",tid,8,"builtin:paw_reverb",reason="Reverb"))
                put(fxEdit("set",tid,8,"builtin:paw_reverb",0,55.0,"Room"))
                put(fxEdit("wet",tid,8,"builtin:paw_reverb",0,0.22,"Reverb wet"))
                put(obj("op" to "pan","track" to tid,"slot" to 0,"plugin" to "","port" to 0,"value" to ((tid-4.5)*0.15),"start" to 0,"end" to 0,"aux" to 0,"reason" to "Stereo spread"))
                put(obj("op" to "auto_set","track" to tid,"slot" to 8,"plugin" to "wet","port" to -1,"value" to 0.35,"start" to 1.0,"end" to 0,"aux" to 0,"reason" to "Phrase reverb throw"))
            }
        }
        assertEquals(155,edits.length())
        val out=proposeTransactional(start,edits,fullCat,master=false,locked=true,allowVocalEditor=false,stageLabel="Mix pass 1",protectMelody=true)
        assertTrue("Expected zero rejections on 155-edit 7-track mix, got: ${out.rejected}",out.rejected.isEmpty())
        assertTrue(out.rolledBack.isEmpty())
        assertEquals(155,out.proposedCount)
        assertEquals(155,out.parsedCount)
        for(tid in 2..7) {
            val fxIds=out.song.track(tid)!!.effects.map { it.pluginId }
            assertEquals(listOf(TUNE,"builtin:paw_gate","builtin:nos_eq7","builtin:nos_soothe","builtin:paw_comp","builtin:nos_sat","builtin:nos_ess","builtin:paw_delay","builtin:paw_reverb"),fxIds)
            // Global AutoPitch remained completely untouched despite pitch lock!
            assertEquals(tuneDef,out.song.track(tid)!!.effects[0].values)
            assertEquals(1,out.song.track(tid)!!.automation.size)
        }

        // Explicitly exceeding MAX_AI_EDITS MUST NOT silently truncate: every dropped edit is accounted for!
        val overflow=JSONArray().apply {
            for(i in 0 until MAX_AI_EDITS+4) {
                put(obj("op" to "pan","track" to 2,"slot" to 0,"plugin" to "","port" to 0,"value" to (-0.5+i*0.002).coerceIn(-1.0,1.0),"start" to 0,"end" to 0,"aux" to 0,"reason" to "Step $i"))
            }
        }
        val overOut=proposeTransactional(start,overflow,fullCat,master=false,locked=true,allowVocalEditor=false,stageLabel="Mix pass 1")
        assertEquals(MAX_AI_EDITS+4,overOut.proposedCount)
        assertEquals(MAX_AI_EDITS,overOut.parsedCount)
        assertTrue(overOut.rejected.any { it.contains("Truncated 4 edit(s) beyond the $MAX_AI_EDITS-edit safety ceiling") })
        val truncatedEvents=overOut.events.filter { it.status==OperationStage.Invalid && it.reason.startsWith("Truncated:") }
        assertEquals(4,truncatedEvents.size)
        assertEquals(listOf(MAX_AI_EDITS+1,MAX_AI_EDITS+2,MAX_AI_EDITS+3,MAX_AI_EDITS+4),truncatedEvents.map { it.index })
    }

    @Test fun existingProjectsPresetsAndLegacyEngineerSessionsRemainCompatible() {
        val fullCat=fullVocalCatalog()
        // 1. Existing project JSON with legacy 7-port builtin:nos_tune + standard FX chain loads & restores cleanly.
        val legacyProjectJson=JSONObject("""{
            "version":1,"name":"Legacy Vocal Project","sampleRate":48000,
            "tracks":[{
                "id":1,"name":"Lead Vocal","gain":1.0,"pan":0.0,"mute":false,"solo":false,"armed":false,
                "inputDevice":"mic","inputMode":1,"monitor":false,
                "clips":[{"id":1,"take":"audio/vox.wav","srcStart":0,"length":96000,"start":0}],
                "effects":[
                    {"plugin":"builtin:nos_tune","values":[0,0,85,45,40,8,1],"bypass":false,"mix":1.0},
                    {"plugin":"builtin:paw_comp","values":[-18,4,10,120,3],"bypass":false,"mix":1.0}
                ]
            }],
            "master":{"id":-1,"name":"Master","gain":1.0,"pan":0.0,"mute":false,"solo":false,"armed":false,
                "inputDevice":"none","inputMode":0,"monitor":false,"clips":[],"effects":[]},
            "nextTrackId":2,"nextClipId":2
        }""")
        val loadedSong=songFromJson(legacyProjectJson)
        assertEquals(9,loadedSong.track(1)!!.effects[0].values.size) // 7-port tune migrated to 9-port
        assertEquals(0f,loadedSong.track(1)!!.effects[0].values[7],0f) // Formant Shift = 0 st
        assertEquals(0f,loadedSong.track(1)!!.effects[0].values[8],0f) // Legacy engine preserved
        // Legacy 8-port (v0.9.6/v0.10.0) JSON also migrates to 9-port Legacy engine (0f).
        val legacy8Json=JSONObject("""{"plugin":"builtin:nos_tune","values":[2,1,85,45,40,8,1,-1.5],"bypass":false,"mix":1.0}""")
        val migrated8=effectFromJson(legacy8Json)
        assertEquals(9,migrated8.values.size)
        assertEquals(-1.5f,migrated8.values[7],1e-5f)
        assertEquals(0f,migrated8.values[8],0f)
        // New Vocal Tune instances default to Studio PSOLA (1f) and tuneSettings packs a 9-float header.
        assertEquals(1f,tuningPlugin.ports[8].def,0f)
        val packed=tuneSettings(migrated8,listOf(PitchRegion("audio/vox.wav",0,48000,60f)),"audio/vox.wav")
        assertEquals(14,packed.size)
        assertEquals(0f,packed[8],0f)
        assertTrue(compatibleChain(loadedSong.track(1)!!.effects,fullCat))
        assertEquals(loadedSong,songFromJson(loadedSong.toJson()))
        val restored=restoreMix(loadedSong,loadedSong,fullCat)
        assertEquals(loadedSong,restored)

        // 2. Existing FX presets (single-instance and multi-instance chains) round-trip cleanly.
        val compVals=fullCat.single { it.id=="builtin:paw_comp" }.ports.map { it.def }
        val eqVals=fullCat.single { it.id=="builtin:nos_eq7" }.ports.map { it.def }
        val presets=listOf(
            FxPreset("Classic Vocal",listOf(Effect("builtin:paw_comp",compVals))),
            FxPreset("Dual EQ Vocal",listOf(Effect("builtin:nos_eq7",eqVals),Effect("builtin:paw_comp",compVals),Effect("builtin:nos_eq7",eqVals))),
        )
        val decodedPresets=decodePresets(encodePresets(presets))
        assertEquals(presets,decodedPresets)
        assertTrue(decodedPresets.all { compatibleChain(it.effects,fullCat) })

        // 3. Legacy EngineerStore session JSON (pre-v0.10.0, missing 'candidates' and 'execution') loads cleanly.
        val app=ApplicationProvider.getApplicationContext<android.content.Context>()
        val projDir=File(dir,"legacy-store-proj").apply { mkdirs() }
        val store=EngineerStore(app,projDir)
        val workDir=store.work()
        val legacySessionFile=File(dir,"legacy_session.json").apply {
            writeText(obj(
                "folder" to workDir.name,
                "notes" to JSONArray(listOf("Mix outcome · Improvements applied and verified")),
                "changes" to JSONArray(listOf("Lead Vocal #1 · gain 1.0 → 0.9")),
                "versions" to JSONArray(listOf(obj(
                    "name" to "Original","file" to "orig.wav","song" to loadedSong.toJson(),
                    "metrics" to "{}","lufs" to -18.0,"peak" to 0.5,"clipped" to 0L
                ))),
                "regions" to JSONArray(),
            ).toString())
        }
        val legacySession=store.read(legacySessionFile)
        assertEquals(1,legacySession.versions.size)
        assertTrue(legacySession.candidates.isEmpty())
        assertFalse(legacySession.execution.hasActivity)
        assertTrue(legacySession.apiLogs.isEmpty())
        assertEquals(1,legacySession.changes.size)
    }

    private data class MockHttpReq(
        val method:String,
        val path:String,
        val headers:Map<String,String>,
        val body:ByteArray,
    )

    private data class MockHttpResp(
        val code:Int,
        val body:String,
        val headers:Map<String,String> = emptyMap(),
    )

    private fun startMockHttpServer(handler:(MockHttpReq)->MockHttpResp):Pair<java.net.ServerSocket,Thread> {
        val server=java.net.ServerSocket(0,32,java.net.InetAddress.getByName("127.0.0.1"))
        val worker=Thread {
            while(!server.isClosed) {
                val sock=try { server.accept() } catch(_:Exception) { break }
                sock.use { s ->
                    val input=s.getInputStream().buffered()
                    fun readLineStr():String? {
                        val sb=StringBuilder()
                        var prev=0
                        while(true) {
                            val b=input.read()
                            if(b==-1) return if(sb.isEmpty()) null else sb.toString()
                            if(prev=='\r'.code && b=='\n'.code) {
                                sb.setLength(sb.length-1)
                                return sb.toString()
                            }
                            sb.append(b.toChar())
                            prev=b
                        }
                    }
                    val reqLine=readLineStr() ?: return@use
                    val parts=reqLine.split(" ")
                    val method=parts.getOrElse(0) { "GET" }
                    val path=parts.getOrElse(1) { "/" }
                    val hdrs=linkedMapOf<String,String>()
                    while(true) {
                        val line=readLineStr() ?: break
                        if(line.isEmpty()) break
                        val idx=line.indexOf(':')
                        if(idx>0) hdrs[line.substring(0,idx).trim().lowercase()]=line.substring(idx+1).trim()
                    }
                    val contentLen=hdrs["content-length"]?.toIntOrNull() ?: 0
                    val body=ByteArray(contentLen)
                    var got=0
                    while(got<contentLen) {
                        val n=input.read(body,got,contentLen-got)
                        if(n<=0) break
                        got+=n
                    }
                    val resp=handler(MockHttpReq(method,path,hdrs,body))
                    val respBytes=resp.body.toByteArray(Charsets.UTF_8)
                    val out=s.getOutputStream()
                    val head=buildString {
                        append("HTTP/1.1 ${resp.code} Status\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ${respBytes.size}\r\n")
                        for((k,v) in resp.headers) append("$k: $v\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(head.toByteArray(Charsets.UTF_8))
                    out.write(respBytes)
                    out.flush()
                }
            }
        }
        worker.isDaemon=true
        worker.start()
        return server to worker
    }

    private fun okGeminiEnvelope(inner:JSONObject,inTok:Int=4200,outTok:Int=380):String = obj(
        "candidates" to JSONArray().put(obj(
            "finishReason" to "STOP",
            "content" to obj("parts" to JSONArray().put(obj("text" to inner.toString())))
        )),
        "usageMetadata" to obj("promptTokenCount" to inTok,"totalTokenCount" to (inTok+outTok))
    ).toString()

    private fun errGeminiJson(code:Int,status:String,message:String,retryDelay:String=""):String {
        val details=if(retryDelay.isNotEmpty()) JSONArray().put(obj("retryDelay" to retryDelay)) else JSONArray()
        return obj("error" to obj("code" to code,"status" to status,"message" to message,"details" to details)).toString()
    }

    @Test fun reliability_exponentialBackoffStickyFallbackAndExactErrors()=runBlocking {
        // Part A: Exponential backoff (1.5s -> 3.0s -> 6.0s) on repeated 503 with no Retry-After header, then 200 OK.
        val paths=java.util.Collections.synchronizedList(mutableListOf<String>())
        val bodies=java.util.Collections.synchronizedList(mutableListOf<String>())
        var mode="backoff"
        val attemptsByModel=java.util.concurrent.ConcurrentHashMap<String,Int>()
        val (server,worker)=startMockHttpServer { req ->
            paths.add(req.path)
            bodies.add(String(req.body,Charsets.UTF_8))
            val modelId=req.path.substringAfter("/models/").substringBefore(":generateContent")
            val n=attemptsByModel.merge(modelId,1,Int::plus)!!
            when(mode) {
                "backoff" -> if(n<=3) MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","This model is currently experiencing high demand."))
                    else MockHttpResp(200,okGeminiEnvelope(obj("ok" to true),inTok=1200,outTok=45))
                "fallback" -> when(modelId) {
                    Model.Lite.code -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","High demand on 3.5-flash-lite"))
                    Model.Flash38.code -> MockHttpResp(429,errGeminiJson(429,"RESOURCE_EXHAUSTED","You exceeded your current quota, limit: 0 per day."))
                    Model.Flash.code -> MockHttpResp(200,okGeminiEnvelope(obj("verdict" to "keep","assessment" to "OK","strategy" to "None","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),inTok=6100,outTok=310))
                    else -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Busy"))
                }
                "creds" -> MockHttpResp(403,errGeminiJson(403,"PERMISSION_DENIED","API key AIzaSySecret1234567890 is invalid."))
                "all503" -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Service temporarily overloaded for $modelId"))
                "fallback25" -> when(modelId) {
                    Model.Lite.code -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Overloaded"))
                    Model.Lite25.code -> MockHttpResp(200,okGeminiEnvelope(obj("verdict" to "keep","assessment" to "OK","strategy" to "None","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),inTok=4100,outTok=200))
                    else -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Overloaded"))
                }
                else -> MockHttpResp(500,errGeminiJson(500,"INTERNAL","Unexpected"))
            }
        }
        try {
            val baseUrl="http://127.0.0.1:"+server.localPort+"/v1beta"

            // A: Exponential backoff delays with zero jitter -> exact 1500, 3000, 6000 ms
            val delaysA=mutableListOf<Long>()
            val clientA=Gemini("token-a",Model.Lite,baseUrl,maxRetries=4,sleep={ delaysA.add(it) },jitter={ 0.0 })
            val budgetA=Budget(Limits(model=Model.Lite,usd=5.0),clientA)
            val ansA=budgetA.call("Return ok true.",emptyList(),connectionSchema,"Connection probe")
            assertTrue(ansA.getBoolean("ok"))
            assertEquals(listOf(1500L,3000L,6000L),delaysA)
            assertEquals(4,budgetA.requestLogs.size)
            assertEquals(3,budgetA.requestLogs.count { it.httpCode==503 && it.outcome=="retry" && !it.usageReported && it.outputTokens==0 && it.estimatedInputTokens>0 })
            assertEquals(1,budgetA.requestLogs.count { it.httpCode==200 && it.outcome=="success" && it.usageReported && it.inputTokens==1200 && it.outputTokens==45 })
            assertEquals(3,budgetA.retries)

            // B: Quality-first fallback order: 3.5-flash-lite -> 3.8-flash (quota 429) -> 3.6-flash (200 OK) + sticky session switch!
            mode="fallback"
            attemptsByModel.clear()
            paths.clear()
            val fallbacksSeen=mutableListOf<Pair<String,String>>()
            val fbChain=Model.resolveFallbacks(Model.Lite,Model.FALLBACK_AUTO)
            assertEquals(listOf(Model.Flash38.code,Model.Flash.code,Model.Lite31.code,Model.Lite25.code),fbChain.map { it.code })
            val clientB=Gemini("token-b",Model.Lite,baseUrl,maxRetries=2,fallbackModels=fbChain,fallbackMaxRetries=1,
                sleep={},jitter={ 0.0 },onFallback={ from,to,_ -> fallbacksSeen.add(from to to) })
            val budgetB=Budget(Limits(model=Model.Lite,usd=5.0),clientB)
            budgetB.call("Mix turn 1",emptyList(),decisionSchema,"Mix pass 1")
            assertEquals(Model.Flash.code,budgetB.activeModelCode)
            assertEquals(listOf(Model.Lite.code to Model.Flash38.code, Model.Flash38.code to Model.Flash.code),fallbacksSeen)
            // Turn 2 must go DIRECTLY to sticky healthy model (gemini-3.6-flash) with 0 wasted calls to 3.5-flash-lite or 3.8-flash!
            val liteCountBeforeTurn2=attemptsByModel[Model.Lite.code] ?: 0
            val flash38CountBeforeTurn2=attemptsByModel[Model.Flash38.code] ?: 0
            budgetB.call("Mix turn 2",emptyList(),decisionSchema,"Mix review")
            assertEquals(liteCountBeforeTurn2,attemptsByModel[Model.Lite.code])
            assertEquals(flash38CountBeforeTurn2,attemptsByModel[Model.Flash38.code])
            assertEquals(2,attemptsByModel[Model.Flash.code])
            assertTrue(budgetB.summary().contains("fallback→${Model.Flash.code}"))

            // C: Non-retryable 403 credentials error never retries and never falls back, preserves exact code/status and redacts key.
            mode="creds"
            attemptsByModel.clear()
            val clientC=Gemini("AIzaSySecret1234567890",Model.Lite,baseUrl,maxRetries=4,fallbackModels=fbChain,sleep={},jitter={ 0.0 })
            val errC=runCatching { clientC.ask("Test",emptyList(),connectionSchema) }.exceptionOrNull() as EngineerError
            assertEquals(ErrorKind.Credentials,errC.kind)
            assertEquals(403,errC.httpCode)
            assertEquals("PERMISSION_DENIED",errC.apiStatus)
            assertEquals(Model.Lite.code,errC.modelCode)
            assertEquals(1,errC.attempts.size)
            assertFalse(errC.safe.contains("AIzaSySecret1234567890"))
            assertEquals(1,attemptsByModel.values.sum())

            // D: Total outage across primary + fallback reports exact HTTP 503, UNAVAILABLE, model chain summary, and every attempt.
            mode="all503"
            attemptsByModel.clear()
            val clientD=Gemini("token-d",Model.Lite,baseUrl,maxRetries=1,fallbackModels=listOf(Model.Flash),fallbackMaxRetries=1,sleep={},jitter={ 0.0 })
            val errD=runCatching { clientD.ask("Test",emptyList(),connectionSchema) }.exceptionOrNull() as EngineerError
            assertEquals(503,errD.httpCode)
            assertEquals("UNAVAILABLE",errD.apiStatus)
            assertTrue(errD.safe.contains("Tried models:"))
            assertTrue(errD.safe.contains(Model.Lite.code))
            assertTrue(errD.safe.contains(Model.Flash.code))
            assertEquals(4,errD.attempts.size) // 2 on Lite + 2 on Flash

            // E: Fallback to gemini-2.5-flash-lite automatically omits thinkingConfig (prevents HTTP 400).
            mode="fallback25"
            attemptsByModel.clear()
            bodies.clear()
            val clientE=Gemini("token-e",Model.Lite,baseUrl,maxRetries=0,fallbackModels=listOf(Model.Lite25),fallbackMaxRetries=0,sleep={},jitter={ 0.0 })
            val ansE=clientE.ask("Mix",emptyList(),decisionSchema)
            assertEquals(Model.Lite25.code,ansE.modelCode)
            val wire25=JSONObject(bodies.last())
            assertFalse("gemini-2.5 fallback must not send thinkingConfig",wire25.getJSONObject("generationConfig").has("thinkingConfig"))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    @Test fun reliability_filesApiUploadOnceAndReuseAcrossRetriesFallbacksSessionsAndExpiry()=runBlocking {
        val uploadStartCount=java.util.concurrent.atomic.AtomicInteger(0)
        val uploadFinalizeCount=java.util.concurrent.atomic.AtomicInteger(0)
        val uploadedRawSizes=java.util.Collections.synchronizedList(mutableListOf<Int>())
        val generateBodies=java.util.Collections.synchronizedList(mutableListOf<String>())
        var genCallNum=0
        var scenario="reuse"
        var serverPort=0

        val (server,worker)=startMockHttpServer { req ->
            when {
                req.path.startsWith("/upload/v1beta/files") -> {
                    uploadStartCount.incrementAndGet()
                    if(scenario=="upload_down") {
                        MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Upload service down"))
                    } else {
                        assertEquals("resumable",req.headers["x-goog-upload-protocol"])
                        assertEquals("start",req.headers["x-goog-upload-command"])
                        assertEquals("audio/wav",req.headers["x-goog-upload-header-content-type"])
                        val id=uploadStartCount.get()
                        MockHttpResp(200,"{}",mapOf("X-Goog-Upload-URL" to "http://127.0.0.1:$serverPort/upload-session/$id"))
                    }
                }
                req.path.startsWith("/upload-session/") -> {
                    val id=uploadFinalizeCount.incrementAndGet()
                    assertEquals("upload, finalize",req.headers["x-goog-upload-command"])
                    assertEquals("0",req.headers["x-goog-upload-offset"])
                    uploadedRawSizes.add(req.body.size)
                    val uri="https://generativelanguage.googleapis.com/v1beta/files/audio-$id"
                    MockHttpResp(200,obj("file" to obj(
                        "name" to "files/audio-$id",
                        "uri" to uri,
                        "mimeType" to "audio/wav",
                        "state" to "ACTIVE",
                        "expirationTime" to "2099-01-01T00:00:00Z",
                    )).toString())
                }
                req.path.contains(":generateContent") -> {
                    genCallNum++
                    generateBodies.add(String(req.body,Charsets.UTF_8))
                    val modelId=req.path.substringAfter("/models/").substringBefore(":generateContent")
                    when(scenario) {
                        "reuse" -> {
                            // Primary 3.5-flash-lite returns 503 twice, then fallback 3.6-flash returns 200 OK.
                            if(modelId==Model.Lite.code) MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","High demand"))
                            else MockHttpResp(200,okGeminiEnvelope(obj("verdict" to "keep","assessment" to "Heard","strategy" to "Done","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),inTok=4800,outTok=250))
                        }
                        "stale_uri" -> {
                            // First generateContent call reports expired/not-found cached file URI; after automatic re-upload it succeeds.
                            val bodyStr=String(req.body,Charsets.UTF_8).replace("\\/","/")
                            if(bodyStr.contains("files/audio-1")) {
                                MockHttpResp(404,errGeminiJson(404,"NOT_FOUND","File files/audio-1 not found or expired."))
                            } else {
                                MockHttpResp(200,okGeminiEnvelope(obj("verdict" to "keep","assessment" to "Reuploaded OK","strategy" to "Done","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),inTok=4800,outTok=220))
                            }
                        }
                        "upload_down" -> {
                            MockHttpResp(200,okGeminiEnvelope(obj("verdict" to "keep","assessment" to "Inline fallback OK","strategy" to "Done","remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),inTok=4800,outTok=210))
                        }
                        else -> MockHttpResp(500,errGeminiJson(500,"INTERNAL","Err"))
                    }
                }
                else -> MockHttpResp(404,"{}")
            }
        }
        serverPort=server.localPort
        try {
            val baseUrl="http://127.0.0.1:$serverPort/v1beta"
            val cacheFile=File(dir,"uploads-cache.json")
            val cache1=AudioUploadCache(cacheFile)
            // Build a 100 KB synthetic WAV (> 64 KB upload threshold)
            val bigWav=ByteArray(100_000) { i -> ((i*31) and 0xFF).toByte() }
            val sound=Sound("Dry Vocal · track 1",bigWav)

            // 1. Upload ONCE, fail 503 on primary + retry, fall back to Flash -> still only 1 upload!
            val client1=Gemini("key-files",Model.Lite,baseUrl,maxRetries=1,fallbackModels=listOf(Model.Flash),
                fallbackMaxRetries=0,sleep={},jitter={ 0.0 },uploadCache=cache1,usesFilesApi=true)
            val ans1=client1.ask("Mix vocal",listOf(sound),decisionSchema)
            assertEquals(Model.Flash.code,ans1.modelCode)
            assertEquals(1,uploadStartCount.get())
            assertEquals(1,uploadFinalizeCount.get())
            assertEquals(listOf(100_000),uploadedRawSizes)
            assertEquals(1,ans1.newUploads)
            assertEquals(0,ans1.reusedUploads)
            // Every generateContent wire body used fileData (NO inlineData) and shrank from >133 KB Base64 to <3 KB!
            assertTrue(generateBodies.all { it.contains("\"fileData\"") && !it.contains("\"inlineData\"") })
            assertTrue(generateBodies.all { it.length<4_000 })
            // Retry & fallback attempt logs accurately report 0 new uploads and 1 reused URI!
            val lastAttempt=ans1.attempts.last()
            assertEquals(1,lastAttempt.reusedUploads)
            assertEquals(0,lastAttempt.newUploads)

            // 2. Brand new client + brand new AudioUploadCache loaded from disk -> 0 new uploads, 100% cache hit!
            val cache2=AudioUploadCache(cacheFile)
            val client2=Gemini("key-files",Model.Flash,baseUrl,maxRetries=0,sleep={},jitter={ 0.0 },uploadCache=cache2,usesFilesApi=true)
            val ans2=client2.ask("Review vocal",listOf(sound),decisionSchema)
            assertEquals(1,uploadFinalizeCount.get())
            assertEquals(1,ans2.reusedUploads)
            assertEquals(0,ans2.newUploads)

            // 3. Stale/expired cached URI returns HTTP 404 -> automatically evicted, re-uploaded once, and succeeds!
            scenario="stale_uri"
            val ans3=client2.ask("Review after expiry",listOf(sound),decisionSchema)
            assertEquals("Reuploaded OK",ans3.json.getString("assessment"))
            assertEquals(2,uploadFinalizeCount.get())
            assertTrue(ans3.attempts.any { it.outcome=="reupload" })

            // 4. Files API unavailable -> transparent fallback to inlineData so session still succeeds!
            scenario="upload_down"
            val freshWav=ByteArray(80_000) { i -> ((i*17+5) and 0xFF).toByte() }
            generateBodies.clear()
            val ans4=client2.ask("Fallback inline",listOf(Sound("Fresh stem",freshWav)),decisionSchema)
            assertEquals("Inline fallback OK",ans4.json.getString("assessment"))
            assertTrue(generateBodies.single().contains("\"inlineData\""))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    @Test fun reliability_deduplicationLocalDryStemReuseAndNoRedundantAudioOnRepair()=runBlocking {
        // 1. In-session request deduplication prevents redundant identical calls & tokens.
        var providerCalls=0
        val budget=Budget(Limits(requests=10,usd=5.0),Provider { _, _, _ ->
            providerCalls++
            response("keep")
        },deduplicate=true)
        val r1=budget.call("Exact prompt",listOf(Sound("A",byteArrayOf(1,2,3,4))),decisionSchema,"Mix")
        val r2=budget.call("Exact prompt",listOf(Sound("A",byteArrayOf(1,2,3,4))),decisionSchema,"Mix")
        assertEquals(1,providerCalls)
        assertEquals(1,budget.count)
        assertEquals(1,budget.deduplicatedRequests)
        assertEquals(r1.toString(),r2.toString())
        assertEquals("deduplicated",budget.requestLogs.last().outcome)
        assertEquals(0,budget.requestLogs.last().inputTokens)

        // 2. Local DryStemCache reuses unchanged dry bounces & 48 kHz profiling across sessions, and invalidates on file change.
        val takeA=File(dir,"lead.wav").also { tone(it,0.8f) }
        val takeB=File(dir,"backing.wav").also { tone(it,0.6f) }
        val twoTrack=Song("cached",tracks=listOf(
            Track(1,"Lead",clips=listOf(Clip(10,"lead.wav",0,96000,0))),
            Track(2,"Beat",clips=listOf(Clip(11,"backing.wav",0,96000,0))),
        ))
        val stemCache=DryStemCache(File(dir,"dry-cache"))
        var dryBounces=0
        var totalBounces=0
        val countingBounce=Bounce { s, f, dry ->
            totalBounces++
            if(dry) dryBounces++
            tone(f,s.tracks.first().gain*s.master.gain)
        }
        val resolver:(String)->File? = { rel -> File(dir,rel) }
        val s1=SessionRunner(twoTrack,catalog,Brief(Mission.Inspect,"Check",2,true),
            Budget(Limits(requests=5,usd=5.0),Provider { _, _, _ -> response("keep") }),
            dir,countingBounce,{},sourceResolver=resolver,dryStemCache=stemCache).run()
        assertEquals(3,totalBounces) // 1 Original + 2 dry stems
        assertEquals(2,dryBounces)
        assertTrue(s1.apiLogs.isNotEmpty())

        // Run session 2 on unchanged project -> 0 dry bounces!
        dryBounces=0; totalBounces=0
        val s2=SessionRunner(twoTrack,catalog,Brief(Mission.Inspect,"Check again",2,true),
            Budget(Limits(requests=5,usd=5.0),Provider { _, _, _ -> response("keep") }),
            dir,countingBounce,{},sourceResolver=resolver,dryStemCache=stemCache).run()
        assertEquals(1,totalBounces) // Only Original mix bounced; both dry stems reused!
        assertEquals(0,dryBounces)
        assertTrue(s2.notes.any { it.contains("Local analysis cache · reused 2 unchanged dry stem(s)") })

        // Modify takeA on disk -> only Lead invalidates (1 dry bounce), Beat stays cached!
        takeA.setLastModified(takeA.lastModified()+10_000L)
        dryBounces=0; totalBounces=0
        val s3=SessionRunner(twoTrack,catalog,Brief(Mission.Inspect,"Check after edit",2,true),
            Budget(Limits(requests=5,usd=5.0),Provider { _, _, _ -> response("keep") }),
            dir,countingBounce,{},sourceResolver=resolver,dryStemCache=stemCache).run()
        assertEquals(1,dryBounces)
        assertTrue(s3.notes.any { it.contains("Local analysis cache · reused 1 unchanged dry stem(s)") })

        // 3. Artistic recovery MUST retain full audio (stateless generateContent), while strictly technical validation repair omits audio and includes exact rejected edits JSON.
        val audioCountsByTurn=mutableListOf<Int>()
        val capturedPromptsByTurn=mutableListOf<String>()
        var turn=0
        val repairFlowProvider=Provider { prompt, audio, _ ->
            audioCountsByTurn.add(audio.size)
            capturedPromptsByTurn.add(prompt)
            when(++turn) {
                1 -> Answer(obj("verdict" to "keep","assessment" to "Vocal is boxy and loud","strategy" to "Trim gain and add EQ",
                    "remaining" to "","edits" to JSONArray(),"regions" to JSONArray()),1200,100) // triggers artistic recovery
                2 -> Answer(obj("verdict" to "keep","assessment" to "Applying","strategy" to "Invalid gain",
                    "remaining" to "","edits" to JSONArray().put(edit("gain",99.0)),"regions" to JSONArray()),400,60) // triggers strictly technical repair
                3 -> response("keep",edit("gain",0.82))
                else -> response("accept")
            }
        }
        val repaired=SessionRunner(song,catalog,Brief(Mission.Mix,"Polish",null,true),
            Budget(Limits(requests=8,passes=1,usd=5.0),repairFlowProvider),dir,bounce,{}).run()
        assertEquals(0.82f,repaired.versions.last().song.tracks.first().gain)
        assertEquals(4,audioCountsByTurn.size)
        assertTrue("Turn 1 (initial) must include mix + dry audio",audioCountsByTurn[0]>=2)
        assertTrue("Turn 2 (stateless artistic recovery) MUST include full mix + dry audio",audioCountsByTurn[1]>=2)
        assertTrue("Turn 2 prompt must note stateless audio-grounded recovery",capturedPromptsByTurn[1].contains("STATELESS ARTISTIC RECOVERY"))
        assertEquals("Turn 3 (strictly technical validation repair #1) omits audio",0,audioCountsByTurn[2])
        assertTrue("Turn 3 technical repair must include verbatim rejected edits JSON",capturedPromptsByTurn[2].contains("99"))
        assertTrue("Turn 3 technical repair must be explicitly scoped to technical validation only",capturedPromptsByTurn[2].contains("STRICTLY TECHNICAL VALIDATION REPAIR"))
        assertEquals("Turn 4 (listening review) must include BOTH Baseline and Candidate audio",2,audioCountsByTurn[3])
        // Persist & reload apiLogs cleanly via EngineerStore.
        val store=EngineerStore(ApplicationProvider.getApplicationContext(),File(dir,"apilog-proj").apply { mkdirs() })
        val workDir=store.work()
        store.save(repaired,workDir)
        val reloaded=store.read(store.sessions().first())
        assertEquals(repaired.apiLogs,reloaded.apiLogs)
    }

    @Test fun reliability_payloadOptimizationPreservesPrecisionEqAndFullDspIntelligence()=runBlocking {
        // Build a realistic 3-minute (180 s), 6-track vocal production session with full EQ-7 + vocal FX chains.
        val fullCat=fullVocalCatalog()
        val eq7Info=fullCat.single { it.id=="builtin:nos_eq7" }
        val compInfo=fullCat.single { it.id=="builtin:paw_comp" }
        val eqVals=eq7Info.ports.map { it.def }.toMutableList().apply {
            this[0]=1f; this[1]=3f; this[2]=88f // Band 1 HPF @ 88 Hz
            this[10]=1f; this[11]=0f; this[12]=340f; this[13]=-3.2f; this[14]=2.4f // Band 3 boxy cut
        }
        val compVals=compInfo.ports.map { it.def }.toMutableList().apply {
            this[0]=-18f; this[1]=4f
        }
        val tracks=listOf(
            Track(1,"Shoegaze Beat",clips=listOf(Clip(1,"beat.wav",0,180L*RATE,0))),
            Track(2,"Lead Vocal",effects=listOf(Effect(TUNE,tuningPlugin.ports.map { it.def }),Effect("builtin:nos_eq7",eqVals),Effect("builtin:paw_comp",compVals)),
                clips=listOf(Clip(2,"lead.wav",0,180L*RATE,0))),
            Track(3,"Double L",effects=listOf(Effect(TUNE,tuningPlugin.ports.map { it.def }),Effect("builtin:nos_eq7",eqVals)),
                clips=listOf(Clip(3,"dbl_l.wav",0,180L*RATE,0))),
            Track(4,"Double R",effects=listOf(Effect(TUNE,tuningPlugin.ports.map { it.def }),Effect("builtin:nos_eq7",eqVals)),
                clips=listOf(Clip(4,"dbl_r.wav",0,180L*RATE,0))),
            Track(5,"Harmony",effects=listOf(Effect(TUNE,tuningPlugin.ports.map { it.def }),Effect("builtin:nos_eq7",eqVals)),
                clips=listOf(Clip(5,"harm.wav",0,180L*RATE,0))),
            Track(6,"Adlibs",effects=listOf(Effect("builtin:nos_eq7",eqVals)),
                clips=listOf(Clip(6,"adlib.wav",0,180L*RATE,0))),
        )
        val bigSong=Song("3min-shoegaze",tracks=tracks,master=Track(MASTER_TRACK_ID,"Master"))

        // Synthetic realistic 180-second 48 kHz Reading JSON with shortLUFS, pitchPerSecond, 30 detectedNotes, spectral bands, and resonantPeaks.
        val short180=JSONArray(List(180) { i -> -18.5 + 3.0*sin(i/15.0) })
        val pitch180=JSONArray(List(180) { i ->
            if(i%3==0) JSONObject.NULL else JSONArray(listOf(220+(i%24),14,if(i%11==0) 42 else 10))
        })
        val notes30=JSONArray(List(30) { i ->
            obj("startSec" to (i*4.5),"endSec" to (i*4.5+0.9),"medianMidi" to 57.32,"nearestMidi" to 57,
                "errorCents" to 32,"driftCents" to -18,"vibratoCents" to 12,"isGlide" to false,"confidence" to 0.87)
        })
        val rawMetricsObj=obj(
            "integratedLUFS" to -16.4,
            "shortLUFS_3s_step1s" to short180,
            "samplePeakDBFS" to -1.8,
            "estimated4xPeakDBTP" to -1.4,
            "nearRailFrames" to 0L,
            "confirmedClippedFrames" to 0L,
            "confirmedClipRuns" to 0,
            "maxConsecutiveRailSamples" to 0,
            "clipClassification" to "clean",
            "nearRailSeconds" to JSONArray(),
            "rmsDBFS" to -19.2,
            "crestDB" to 17.4,
            "p10_100msRmsDB" to -31.0,
            "p90_100msRmsDB" to -12.8,
            "leftMinusRightDB" to 0.1,
            "correlation" to 0.84,
            "sideToMidDB" to -9.4,
            "monoCompatibilityLossDB" to -0.6,
            "monoLowPass180RmsDB" to -25.1,
            "monoHighPass6000RmsDB" to -29.8,
            "bandsDB_sub_lowMid_boxy_pres_harsh_air" to JSONArray(listOf(-31.2,-22.4,-19.8,-17.5,-24.1,-30.6)),
            "airToMidDB" to -13.1,
            "resonantPeaks" to JSONArray()
                .put(obj("hz" to 340,"promDB" to 5.4,"levelDB" to -18.2))
                .put(obj("hz" to 2850,"promDB" to 4.8,"levelDB" to -19.0)),
            "pitchPerSecond_medianHz_voiced50msCount_medianAbsStepCents" to pitch180,
            "pitchAccuracy" to obj("voicedSec" to 112.0,"meanAbsErrorCents" to 21.4,"pctWithin25Cents" to 72.0,"meanVibratoCents" to 14.2),
            "detectedNotes" to notes30,
        )
        val rawMetricsStr=rawMetricsObj.toString()

        // Measure BEFORE (legacy verbose serializer) vs AFTER (optimized lossless serializer)
        val legacyTrackJson=JSONArray((bigSong.tracks+bigSong.master).map { t ->
            trackInfo(t,if(t.id==1) "backing_instrumental" else if(t.id==-1) "master" else "vocal",
                true,true,fullCat,true,emptyList(),compact=false)
        }).toString()
        val compactTrackJson=JSONArray((bigSong.tracks+bigSong.master).map { t ->
            trackInfo(t,if(t.id==1) "backing_instrumental" else if(t.id==-1) "master" else "vocal",
                true,true,fullCat,true,emptyList(),compact=true)
        }).toString()

        val legacyCatalogStr=catalogInfo(fullCat,true,true).toString()
        val compactCatalogStr=compactCatalogInfo(fullCat,true,true,includePurpose=true)

        val legacyAllMetrics=(0 until 6).joinToString("\n") { rawMetricsStr }
        val compactAllMetrics=(0 until 6).joinToString("\n") { compactMetricsForPrompt(rawMetricsStr,stripDetectedNotes=true) }

        val legacyTotalTextBytes=legacyTrackJson.toByteArray().size+legacyCatalogStr.toByteArray().size+legacyAllMetrics.toByteArray().size
        val optimizedTotalTextBytes=compactTrackJson.toByteArray().size+compactCatalogStr.toByteArray().size+compactAllMetrics.toByteArray().size
        val reductionPct=100.0*(legacyTotalTextBytes-optimizedTotalTextBytes)/legacyTotalTextBytes.toDouble()

        println("PAYLOAD BENCHMARK (6-track 3-min session): legacy text=${legacyTotalTextBytes} B (~${legacyTotalTextBytes/4} tok) -> optimized=${optimizedTotalTextBytes} B (~${optimizedTotalTextBytes/4} tok), reduction=${"%.1f".format(reductionPct)}%")
        assertTrue("Expected >55% text payload reduction without losing intelligence, got ${"%.1f".format(reductionPct)}%",reductionPct>55.0)

        // Verify 100% of precision EQ-7 and 48 kHz DSP intelligence is preserved!
        assertTrue(compactCatalogStr.contains("builtin:nos_eq7"))
        assertTrue(compactCatalogStr.contains("0=Peak,1=LowShelf,2=HighShelf,3=HP,4=LP"))
        assertTrue(compactCatalogStr.contains("B1(ports 0..4)"))
        assertTrue(compactCatalogStr.contains("B7(ports 30..34)"))
        assertTrue(compactCatalogStr.contains("builtin:nos_soothe"))
        assertTrue(compactCatalogStr.contains("builtin:paw_comp"))
        assertTrue(compactCatalogStr.contains("builtin:nos_sat"))
        assertTrue(compactCatalogStr.contains("builtin:nos_ess"))
        // Active customized EQ-7 bands (Band 1 @ 88 Hz HPF and Band 3 @ 340 Hz -3.2 dB) MUST remain explicit in compact trackInfo!
        assertTrue(compactTrackJson.contains("88"))
        assertTrue(compactTrackJson.contains("340"))
        assertTrue(compactTrackJson.contains("-3.2"))
        assertTrue(compactTrackJson.contains("defaultFlatBands"))

        // Verify every critical 48 kHz spectral, stereo, resonance, clipping, and pitchAccuracy metric stays intact!
        val compactedObj=JSONObject(compactMetricsForPrompt(rawMetricsStr,stripDetectedNotes=true))
        assertFalse("Duplicate detectedNotes stripped from metrics string",compactedObj.has("detectedNotes"))
        assertEquals(-16.4,compactedObj.getDouble("integratedLUFS"),0.01)
        assertEquals(-1.4,compactedObj.getDouble("estimated4xPeakDBTP"),0.01)
        assertEquals(-13.1,compactedObj.getDouble("airToMidDB"),0.01)
        assertEquals(-9.4,compactedObj.getDouble("sideToMidDB"),0.01)
        assertEquals(-0.6,compactedObj.getDouble("monoCompatibilityLossDB"),0.01)
        assertEquals(6,compactedObj.getJSONArray("bandsDB_sub_lowMid_boxy_pres_harsh_air").length())
        assertEquals(2,compactedObj.getJSONArray("resonantPeaks").length())
        assertEquals(340,compactedObj.getJSONArray("resonantPeaks").getJSONObject(0).getInt("hz"))
        assertEquals(21.4,compactedObj.getJSONObject("pitchAccuracy").getDouble("meanAbsErrorCents"),0.01)
        assertTrue("Macro loudness contour preserved",compactedObj.getJSONArray("shortLUFS_macro_sec_lufs").length() in 10..22)
        assertTrue("Pitch instability hotspots preserved",compactedObj.getJSONArray("pitchHotspots_sec_hz_stepCt").length() in 1..12)

        // Verify wire HTTP size drop when using Gemini Files API fileData vs inlineData for a 5.76 MB (180 s) audio set!
        val fakeAudio=Sound("Mix + Stems",ByteArray(5_760_000))
        val inlineReq=AudioRequest("prompt",listOf(fakeAudio),decisionSchema)
        val fileUriReq=AudioRequest("prompt",listOf(fakeAudio.copy(fileUri="https://generativelanguage.googleapis.com/v1beta/files/x1")),decisionSchema)
        val wireReductionPct=100.0*(inlineReq.contentLength()-fileUriReq.contentLength())/inlineReq.contentLength().toDouble()
        println("WIRE PAYLOAD BENCHMARK (180 s audio): inline=${inlineReq.contentLength()} B -> fileData=${fileUriReq.contentLength()} B (${"%.2f".format(wireReductionPct)}% wire reduction)")
        assertTrue("Expected >99% HTTP wire payload reduction via Files API",wireReductionPct>99.0)
    }

    @Test fun audit_globalHttpAttemptCapPreventsRetryAmplificationAndFiltersNonMixingModels()=runBlocking {
        // 1. Model discovery must filter out TTS, Live, Image, and Transcribe models that cannot run unary audio+JSON mixing.
        val page=obj("models" to JSONArray()
            .put(obj("name" to "models/gemini-3.8-flash","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
            .put(obj("name" to "models/gemini-3.8-flash-tts","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
            .put(obj("name" to "models/gemini-4-live","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
            .put(obj("name" to "models/gemini-3.1-flash-lite-image","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
            .put(obj("name" to "models/gemini-transcribe-1","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
            .put(obj("name" to "models/gemini-3.6-flash","supportedGenerationMethods" to JSONArray().put("generateContent"),"inputTokenLimit" to 1048576,"outputTokenLimit" to 65536))
        )
        assertEquals(listOf("gemini-3.8-flash","gemini-3.6-flash"),candidates(page))

        // 2. Global per-call AND per-session HTTP attempt budgets prevent retry amplification across 5-model Auto fallback chains.
        val totalHttpHits=java.util.concurrent.atomic.AtomicInteger(0)
        val (server,worker)=startMockHttpServer { _ ->
            totalHttpHits.incrementAndGet()
            MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","High demand across fleet"))
        }
        try {
            val baseUrl="http://127.0.0.1:"+server.localPort+"/v1beta"
            val fbChain=Model.resolveFallbacks(Model.Lite,Model.FALLBACK_AUTO)
            assertEquals(4,fbChain.size)
            // Even with maxRetries=4 + 4 fallback models, maxTotalAttemptsPerCall=6 caps call 1 to 6 attempts (NOT 17!),
            // and Limits.maxHttpAttempts=9 caps call 2 to the remaining 3 attempts and blocks call 3 at 0 attempts!
            val client=Gemini("token-cap",Model.Lite,baseUrl,maxRetries=4,fallbackModels=fbChain,fallbackMaxRetries=2,
                maxTotalAttemptsPerCall=6,sleep={},jitter={ 0.0 })
            val budget=Budget(Limits(model=Model.Lite,usd=5.0,maxHttpAttempts=9),client)

            val err1=runCatching { budget.call("Turn 1",emptyList(),connectionSchema,"Mix") }.exceptionOrNull() as EngineerError
            assertEquals(6,totalHttpHits.get())
            assertEquals(6,budget.httpAttempts)
            assertEquals(6,err1.attempts.size)
            assertTrue(err1.safe.contains("Stopped at HTTP attempt cap (6/6)"))
            assertEquals(0,budget.input) // Strictly API-reported: 0 because every attempt failed 503!
            assertEquals(6,budget.unreportedFailedAttempts)
            assertTrue(budget.estimatedUnreportedInputTokens>0)

            val err2=runCatching { budget.call("Turn 2",emptyList(),connectionSchema,"Master") }.exceptionOrNull() as EngineerError
            assertEquals(9,totalHttpHits.get())
            assertEquals(9,budget.httpAttempts)
            assertEquals(3,err2.attempts.size) // Remaining global session budget was 3!
            assertTrue(err2.safe.contains("Stopped at HTTP attempt cap (3/3)"))

            val err3=runCatching { budget.call("Turn 3",emptyList(),connectionSchema,"Review") }.exceptionOrNull() as EngineerError
            assertEquals(ErrorKind.Budget,err3.kind)
            assertEquals(9,totalHttpHits.get()) // 0 new HTTP requests fired!
            assertTrue(err3.safe.contains("Global HTTP attempt budget (9) exhausted"))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    @Test fun audit_distinguishesApiReportedModelCachingFromFilesApiAndLocalEstimates()=runBlocking {
        var callNum=0
        val (server,worker)=startMockHttpServer { req ->
            when {
                req.path.startsWith("/upload/v1beta/files") ->
                    MockHttpResp(200,"{}",mapOf("X-Goog-Upload-URL" to "http://127.0.0.1:${req.headers["host"]!!.substringAfter(":")}/up/1"))
                req.path.startsWith("/up/") ->
                    MockHttpResp(200,obj("file" to obj("name" to "files/a1","uri" to "https://generativelanguage.googleapis.com/v1beta/files/a1","mimeType" to "audio/wav","state" to "ACTIVE","expirationTime" to "2099-01-01T00:00:00Z")).toString())
                else -> when(++callNum) {
                    1 -> MockHttpResp(503,errGeminiJson(503,"UNAVAILABLE","Busy")) // unreported failed attempt
                    2 -> MockHttpResp(200,obj(
                        "candidates" to JSONArray().put(obj("finishReason" to "STOP","content" to obj("parts" to JSONArray().put(obj("text" to obj("ok" to true).toString()))))),
                        "usageMetadata" to obj("promptTokenCount" to 12000,"totalTokenCount" to 12800,"cachedContentTokenCount" to 4500),
                    ).toString())
                    else -> MockHttpResp(200,obj(
                        "candidates" to JSONArray().put(obj("finishReason" to "STOP","content" to obj("parts" to JSONArray().put(obj("text" to obj("ok" to true).toString()))))),
                        "usageMetadata" to obj("promptTokenCount" to 12000,"totalTokenCount" to 12500), // omitted cachedContentTokenCount -> 0 model-cached!
                    ).toString())
                }
            }
        }
        try {
            val baseUrl="http://127.0.0.1:"+server.localPort+"/v1beta"
            val cache=AudioUploadCache(File(dir,"audit-up.json"))
            val wav=ByteArray(80_000) { i -> (i and 0xFF).toByte() }
            val sound=Sound("Lead",wav)
            val client=Gemini("token-u",Model.Lite,baseUrl,maxRetries=2,sleep={},jitter={ 0.0 },uploadCache=cache,usesFilesApi=true)
            val budget=Budget(Limits(model=Model.Lite,usd=5.0),client)

            // Call 1: 1 failed 503 (unreported) + 1 HTTP 200 with 4500 API-reported cachedContentTokenCount
            budget.call("Prompt 1",listOf(sound),connectionSchema,"Pass 1")
            assertEquals(12000,budget.input)
            assertEquals(800,budget.output)
            assertEquals(4500,budget.cachedTokens)
            assertEquals(1,budget.unreportedFailedAttempts)
            assertTrue(budget.estimatedUnreportedInputTokens>0)
            // Failed attempt estimate is NEVER mixed into API-reported input!
            assertEquals(12000,budget.requestLogs.filter { it.usageReported }.sumOf { it.inputTokens })
            assertEquals(0,budget.requestLogs.filter { !it.usageReported }.sumOf { it.inputTokens })
            assertTrue(budget.requestLogs[0].formatLine().contains("API usage: unreported (local est."))
            assertTrue(budget.requestLogs[1].formatLine().contains("API-reported: 12000 in / 800 out tok (4500 model-cached)"))
            assertTrue(budget.summary().contains("API-reported: 12000 in / 800 out (4500 model-cached)"))
            assertTrue(budget.summary().contains("1 failed HTTP (usage unreported; local est."))

            // Call 2: Files API URI is reused (reusedUploads==1), but API omits cachedContentTokenCount -> model cachedTokens stays 4500 (adds 0)!
            budget.call("Prompt 2",listOf(sound),connectionSchema,"Pass 2")
            assertEquals(24000,budget.input)
            assertEquals(4500,budget.cachedTokens) // Files API URI reuse did NOT fabricate model cache hits!
            assertEquals(1,budget.reusedUploads)
            assertTrue(budget.requestLogs.last().formatLine().contains("wire uploads: 1 URI reused, 0 uploaded"))
            assertFalse(budget.requestLogs.last().formatLine().contains("model-cached"))
        } finally {
            server.close()
            worker.join(2000)
        }
    }

    @Test fun audit_holisticMultipassRefinesCompleteMixRevisitsEarlierFxAndRetainsBestVerified()=runBlocking {
        val fullCat=fullVocalCatalog()
        val tuneDef=tuningPlugin.ports.map { it.def }
        val tunedSong=Song("holistic-3pass",tracks=listOf(
            Track(1,"Lead Vocal",effects=listOf(Effect(TUNE,tuneDef)),clips=listOf(Clip(7,"voice.wav",0,96000,0)))
        ))
        val prompts=mutableListOf<String>()
        val audioCounts=mutableListOf<Int>()
        var calls=0
        val provider=Provider { prompt, audio, _ ->
            prompts.add(prompt)
            audioCounts.add(audio.size)
            when(++calls) {
                // Pass 1 (Holistic Mix Pass 1 of 3): adds EQ-7 (HPF 90 Hz + cut 350 Hz -3.0 dB) + Compressor + Reverb together!
                1 -> response("keep",
                    obj("op" to "add","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 0,"value" to 0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Add EQ-7"),
                    obj("op" to "set","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 1,"value" to 3,"start" to 0,"end" to 0,"aux" to 0,"reason" to "B1 HPF"),
                    obj("op" to "set","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 2,"value" to 90,"start" to 0,"end" to 0,"aux" to 0,"reason" to "HPF 90 Hz"),
                    obj("op" to "set","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 12,"value" to 350,"start" to 0,"end" to 0,"aux" to 0,"reason" to "B3 350 Hz"),
                    obj("op" to "set","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 13,"value" to -3.0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Cut mud -3 dB"),
                    obj("op" to "add","track" to 1,"slot" to 2,"plugin" to "builtin:paw_comp","port" to 0,"value" to 0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Add Comp"),
                    obj("op" to "set","track" to 1,"slot" to 2,"plugin" to "builtin:paw_comp","port" to 0,"value" to -18.0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Comp thresh"),
                    obj("op" to "add","track" to 1,"slot" to 3,"plugin" to "builtin:paw_reverb","port" to 0,"value" to 0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Add Reverb"),
                    obj("op" to "wet","track" to 1,"slot" to 3,"plugin" to "builtin:paw_reverb","port" to 0,"value" to 0.25,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Reverb wet"),
                    obj("op" to "gain","track" to 1,"slot" to 0,"plugin" to "","port" to 0,"value" to 0.90,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Balance level"),
                )
                // Listening Review of Pass 1 -> ACCEPTS Pass 1 AND emits Pass 2 holistic refinement revisiting Pass 1's EQ-7 + Compressor + Reverb!
                2 -> response("accept",
                    obj("op" to "set","track" to 1,"slot" to 1,"plugin" to "builtin:nos_eq7","port" to 13,"value" to -4.5,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Revisit Pass 1 EQ mud cut -> -4.5 dB"),
                    obj("op" to "set","track" to 1,"slot" to 2,"plugin" to "builtin:paw_comp","port" to 0,"value" to -16.0,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Ease Pass 1 compressor threshold"),
                    obj("op" to "wet","track" to 1,"slot" to 3,"plugin" to "builtin:paw_reverb","port" to 0,"value" to 0.18,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Tighten Pass 1 reverb"),
                    obj("op" to "gain","track" to 1,"slot" to 0,"plugin" to "","port" to 0,"value" to 0.85,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Refine level"),
                )
                // Listening Review of Pass 2 -> ACCEPTS Pass 2 AND attempts Pass 3 over-aggressive push
                3 -> response("accept",
                    obj("op" to "gain","track" to 1,"slot" to 0,"plugin" to "","port" to 0,"value" to 0.55,"start" to 0,"end" to 0,"aux" to 0,"reason" to "Too quiet test"),
                )
                // Listening Review of Pass 3 -> REJECTS Pass 3; must retain best verified result (Pass 2)!
                else -> response("reject")
            }
        }
        val gainAwareBounce=Bounce { s, f, _ -> tone(f,s.tracks.first().gain*s.master.gain) }
        val session=SessionRunner(tunedSong,fullCat,Brief(Mission.Mix,"Intimate, dark, lush vocal",null,locked=true),
            Budget(Limits(requests=10,passes=3,usd=5.0),provider),dir,gainAwareBounce,{}).run()

        assertEquals(4,calls)
        // Holistic directives used on every pass (no predetermined FX categories)
        assertTrue(prompts[0].contains("Holistic Mix Pass 1 of 3"))
        assertTrue(prompts[1].contains("Holistic Refinement Pass 2 of 3"))
        assertTrue(prompts[2].contains("Holistic Refinement Pass 3 of 3"))
        assertTrue("Multipass review must include Pass 1 active EQ-7 settings so Pass 2 can revisit them",prompts[1].contains("350") && prompts[1].contains("-3"))
        // Every pass & review carried audio
        assertTrue(audioCounts.all { it>=2 })

        // Best verified result (Pass 2) MUST be retained after Pass 3 rejection!
        val finalTrack=session.versions.last().song.track(1)!!
        assertEquals(0.85f,finalTrack.gain,0.001f)
        assertEquals(tuneDef,finalTrack.effects[0].values) // Global AutoPitch lock strictly preserved!
        assertEquals("builtin:nos_eq7",finalTrack.effects[1].pluginId)
        assertEquals(90f,finalTrack.effects[1].values[2],0.01f) // Band 1 HPF preserved
        assertEquals(-4.5f,finalTrack.effects[1].values[13],0.01f) // Pass 2 revisited Pass 1's EQ-7 cut!
        assertEquals(-16f,finalTrack.effects[2].values[0],0.01f) // Pass 2 revisited Pass 1's Compressor!
        assertEquals(0.18f,finalTrack.effects[3].mix,0.01f) // Pass 2 revisited Pass 1's Reverb!
        // Safe rejected Pass 3 candidate is preserved for manual audition, and retention note is logged.
        assertEquals(1,session.candidates.size)
        assertTrue(session.candidates.single().name.contains("Mix pass 3"))
        assertTrue(session.notes.any { it.contains("Retained best verified mix (Mix pass 2") })
    }
}


