package org.paw.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject

internal fun obj(vararg pairs:Pair<String,Any?>) = JSONObject().apply {
    for((k,v) in pairs) put(k,v)
}
internal fun JSONArray.rows()=List(length()) { getJSONObject(it) }
internal enum class ErrorKind {
    Credentials, Model, Schema, Audio, Payload, Malformed, RateLimit, Quota,
    TransientService, Network, Validation, Budget, Safety, Other
}
internal class EngineerError(
    val safe:String,
    val kind:ErrorKind=ErrorKind.Other,
    val retryable:Boolean=false,
    val retryAfterMs:Long?=null,
):Exception(safe)
internal fun guard(ok:Boolean,why:String,kind:ErrorKind=ErrorKind.Other) { if(!ok) throw EngineerError(why,kind) }

internal class Secret(context:Context) {
    private val file=File(context.noBackupFilesDir,"gemini.bin")
    private val alias="nos.engineer.v1"
    fun exists()=file.isFile
    private fun key():SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        (ks.getKey(alias,null) as? SecretKey)?.let { return it }
        val gen=KeyGenerator.getInstance("AES","AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
        return gen.generateKey()
    }
    fun save(value:String) {
        if(value.isBlank()) {
            check(!file.exists() || file.delete())
            KeyStore.getInstance("AndroidKeyStore").apply {load(null);deleteEntry(alias)}
            return
        }
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,key())
        check(c.iv.size==12)
        val tmp=File(file.parentFile,"gemini.tmp")
        tmp.writeBytes(c.iv+c.doFinal(value.trim().toByteArray()))
        check(tmp.renameTo(file))
    }
    fun read():String {
        guard(exists(),"Save your Gemini key first.",ErrorKind.Credentials)
        val data=file.readBytes()
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,data,0,12))
        return String(c.doFinal(data,12,data.size-12),Charsets.UTF_8)
    }
}

internal data class Model(val code:String,val input:Double=0.0,val output:Double=0.0,val thinking:String?=null) {
    val priced get()=input>0 && output>0
    companion object {
        val Lite=Model("gemini-3.5-flash-lite",.30,2.50,"MEDIUM")
        val Flash=Model("gemini-3.6-flash",1.50,7.50,"MEDIUM")
        val entries=listOf(Lite,Flash)
        fun named(code:String)=entries.find {it.code==code} ?: Model(code)
    }
}

// ListModels advertises methods and context size, not audio or schema support.
internal fun candidates(page:JSONObject)=page.getJSONArray("models").rows().mapNotNull { row ->
    val id=row.optString("name").removePrefix("models/")
    val methods=row.optJSONArray("supportedGenerationMethods") ?: return@mapNotNull null
    if(!id.matches(Regex("gemini-[A-Za-z0-9._-]+")) ||
        (0 until methods.length()).none {methods.optString(it)=="generateContent"} ||
        row.optInt("outputTokenLimit",8192)<8192 || row.optInt("inputTokenLimit",32768)<32768) null
    else id
}
internal data class Limits(val model:Model=Model.Lite,val requests:Int=Int.MAX_VALUE,val passes:Int=1,val usd:Double=.5)
internal data class Sound(val label:String,val bytes:ByteArray)
internal data class Answer(val json:JSONObject,val input:Int,val output:Int,val retries:Int=0)
internal fun interface Provider {
    suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer
}
internal class Budget(val limits:Limits,val provider:Provider,val log:(Int,Int,Double)->Unit={_,_,_->}) {
    var count=0
    var retries=0
    var input=0
    var output=0
    var cost=0.0
    var reserved=0.0
    fun remainingRequests():Int=(limits.requests-count).coerceAtLeast(0)
    fun hasRoomForAnotherRequest(estimatedAudioBytes:Long=2_000_000L):Boolean {
        if(count>=limits.requests) return false
        val m=limits.model
        val estimate=((20000+4096+estimatedAudioBytes/1000)*m.input+(if(m.thinking==null) 8192 else 16384)*m.output)/1e6
        return cost+estimate<=limits.usd
    }
    fun summary():String {
        val retryNote=if(retries>0) " ($retries ${if(retries==1) "retry" else "retries"})" else ""
        if(!limits.model.priced) return "$count requests$retryNote · $input in / $output out · cost unknown"
        return "%d requests%s · %d in / %d out · est. USD %.4f".format(count,retryNote,input,output,cost)
    }
    suspend fun call(prompt:String,sounds:List<Sound>,schema:JSONObject):JSONObject {
        val m=limits.model
        val textBytes=prompt.toByteArray().size+schema.toString().toByteArray().size+sounds.sumOf {it.label.toByteArray().size+96}
        val audio=sounds.sumOf {it.bytes.size.toLong()}
        guard(textBytes<300000 && audio*4/3+textBytes*2+20000<19000000,"Request too large. Choose a shorter region.",ErrorKind.Payload)
        val estimate=((textBytes+4096+audio/1000)*m.input+(if(m.thinking==null) 8192 else 16384)*m.output)/1e6
        guard(count<limits.requests && cost+estimate<=limits.usd,"Session limit reached before next request. No changes applied.",ErrorKind.Budget)
        currentCoroutineContext().ensureActive()
        count++
        reserved=estimate
        val a=try {
            provider.ask(prompt,sounds,schema)
        } catch(e:EngineerError) {
            // Failed HTTP rejections with no response payload were not billed for tokens; keep count accurate.
            if(e.kind in listOf(ErrorKind.TransientService,ErrorKind.RateLimit,ErrorKind.Quota,ErrorKind.Credentials,ErrorKind.Model,ErrorKind.Schema,ErrorKind.Audio,ErrorKind.Payload,ErrorKind.Malformed)) {
                reserved=0.0
            }
            throw e
        }
        retries+=a.retries
        guard(a.input>=0 && a.output>=0,"Usage unavailable. Stopped to protect your budget.",ErrorKind.Budget)
        val price=(a.input*m.input+a.output*m.output)/1e6
        input+=a.input
        output+=a.output
        cost+=price
        reserved=0.0
        log(a.input,a.output,price)
        guard(cost<=limits.usd,"Estimated session limit reached.",ErrorKind.Budget)
        return a.json
    }
}

// Encode in multiples of three so padding occurs only at the end of each WAV.
// Avoid retaining an additional full request, Base64 strings and JSON copies on Android.
internal class AudioRequest(
    prompt:String,
    private val sounds:List<Sound>,
    schema:JSONObject,
    thinkingLevel:String?=if(schema.optJSONObject("properties")?.has("edits")==true) "MEDIUM" else null,
):RequestBody() {
    private val head=("{\"contents\":[{\"role\":\"user\",\"parts\":["+obj("text" to prompt)).toByteArray(Charsets.UTF_8)
    private val labels=sounds.map {
        (","+obj("text" to it.label)+",{\"inlineData\":{\"mimeType\":\"audio/wav\",\"data\":\"").toByteArray(Charsets.UTF_8)
    }
    private val config=obj(
        "responseMimeType" to "application/json",
        "responseJsonSchema" to schema,
        "maxOutputTokens" to (if(thinkingLevel!=null) 16384 else 8192)
    ).apply {
        if(thinkingLevel!=null) put("thinkingConfig",obj("thinkingLevel" to thinkingLevel))
    }
    private val tail=("]}],\"generationConfig\":"+config+"}").toByteArray(Charsets.UTF_8)
    override fun contentType()="application/json; charset=utf-8".toMediaType()
    override fun contentLength()=head.size.toLong()+tail.size+labels.sumOf {it.size.toLong()}+
        sounds.sumOf {((it.bytes.size+2L)/3)*4+3}
    override fun writeTo(sink:okio.BufferedSink) {
        sink.write(head)
        sounds.forEachIndexed { i,s ->
            sink.write(labels[i])
            for(at in s.bytes.indices step 24576) {
                sink.write(Base64.encode(s.bytes,at,minOf(24576,s.bytes.size-at),Base64.NO_WRAP))
            }
            sink.writeUtf8("\"}}")
        }
        sink.write(tail)
    }
}

// Half-second synthetic 440 Hz mono 16 kHz PCM16 WAV for audio diagnostics. Never touches user recordings.
internal fun testToneWav():ByteArray {
    val frames=8000
    val bytes=frames*2
    val out=java.nio.ByteBuffer.allocate(44+bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    out.put(wavHeader(bytes,16000,1))
    for(i in 0 until frames) {
        val sample=(kotlin.math.sin(2.0*kotlin.math.PI*440.0*i/16000.0)*8000.0).toInt().toShort()
        out.putShort(sample)
    }
    return out.array()
}

internal class Gemini(
    private val token:String,
    private val model:Model,
    private val endpoint:String="https://generativelanguage.googleapis.com/v1beta",
    private val http:OkHttpClient=client,
    private val maxRetries:Int=2,
    private val sleep:suspend (Long)->Unit={ delay(it) },
    private val jitter:()->Double={ kotlin.random.Random.nextDouble() },
    private val onRetry:(Int,Long,String)->Unit={ _,_,_ -> },
):Provider {
    companion object {
        private val keyPattern=Regex("AIza[0-9A-Za-z_\\-]{8,}")
        private val queryKeyPattern=Regex("(?i)([?&]key=)[^&\\s]+")
        private val blobPattern=Regex("[A-Za-z0-9+/=]{80,}")
        private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15,TimeUnit.SECONDS)
            .readTimeout(120,TimeUnit.SECONDS).callTimeout(150,TimeUnit.SECONDS).build()

        internal fun sanitize(text:String,secret:String=""):String {
            var s=text
            if(secret.isNotBlank()) s=s.replace(secret,"[redacted]")
            s=keyPattern.replace(s,"[redacted]")
            s=queryKeyPattern.replace(s,"$1[redacted]")
            s=blobPattern.replace(s,"[omitted]")
            s=s.replace(Regex("\\s+")," ").trim()
            return if(s.length>240) s.take(239)+"…" else s
        }

        internal fun parseRetryAfterMs(header:String?):Long? {
            val h=header?.trim()?.takeIf {it.isNotEmpty()} ?: return null
            h.toLongOrNull()?.let { sec -> return (sec*1000L).coerceIn(500L,15000L) }
            return null
        }

        internal fun classifyHttpErrorInfo(
            code:Int,
            rawBody:String?,
            modelCode:String,
            secret:String="",
            retryAfterHeader:String?=null,
        ):EngineerError {
            var status=""
            var message=""
            var reason=""
            var violation=""
            if(!rawBody.isNullOrBlank()) runCatching {
                val root=JSONObject(rawBody)
                val err=root.optJSONObject("error") ?: root
                status=err.optString("status").trim()
                message=err.optString("message").trim()
                val details=err.optJSONArray("details")
                if(details!=null) for(i in 0 until details.length()) {
                    val d=details.optJSONObject(i) ?: continue
                    if(reason.isEmpty()) reason=d.optString("reason").trim()
                    if(violation.isEmpty()) {
                        val fv=d.optJSONArray("fieldViolations")
                        if(fv!=null && fv.length()>0) {
                            val first=fv.optJSONObject(0)
                            val field=first?.optString("field").orEmpty().trim()
                            val desc=first?.optString("description").orEmpty().trim()
                            violation=listOf(field,desc).filter {it.isNotEmpty()}.joinToString(": ")
                        }
                    }
                }
            }
            val combined=listOf(message,violation,reason).filter {it.isNotEmpty()}.joinToString(" · ")
            val detail=sanitize(combined,secret)
            val low=(status+" "+reason+" "+message+" "+violation).lowercase()
            val suffix=if(detail.isNotEmpty()) ": "+detail else "."
            val statusTag=if(status.isNotEmpty()) " "+status else ""
            val retryMs=parseRetryAfterMs(retryAfterHeader)
            val altHint=if(modelCode==Model.Lite.code) " Try again shortly or switch to ${Model.Flash.code} in Settings." else " Wait briefly and try again."
            return when {
                code in listOf(500,502,503,504) || status in listOf("UNAVAILABLE","INTERNAL","DEADLINE_EXCEEDED") ||
                    "high demand" in low || "overloaded" in low || "temporarily unavailable" in low || "service unavailable" in low ->
                    EngineerError(
                        "Temporary service unavailable for '$modelCode' (HTTP $code$statusTag)$suffix$altHint",
                        ErrorKind.TransientService,
                        retryable=true,
                        retryAfterMs=retryMs,
                    )
                code==401 || code==403 || status=="UNAUTHENTICATED" || status=="PERMISSION_DENIED" ||
                    reason.contains("API_KEY",ignoreCase=true) ||
                    "api key" in low || "permission" in low || "credentials" in low || "free tier is not available" in low ->
                    EngineerError(
                        "Invalid credentials (HTTP $code$statusTag)$suffix Check your Gemini API key and permissions.",
                        ErrorKind.Credentials,
                    )
                code==429 || status=="RESOURCE_EXHAUSTED" || "quota" in low || "rate limit" in low -> {
                    val exhausted="limit: 0" in low || "daily" in low || "per day" in low ||
                        "exceeded your current quota" in low || "billing" in low
                    if(exhausted) EngineerError(
                        "Quota exhausted (HTTP $code$statusTag)$suffix Check AI Studio daily/project limits before retrying.",
                        ErrorKind.Quota,
                        retryable=false,
                    ) else EngineerError(
                        "Temporary rate limit reached (HTTP $code$statusTag)$suffix Wait briefly before retrying.",
                        ErrorKind.RateLimit,
                        retryable=true,
                        retryAfterMs=retryMs,
                    )
                }
                code==404 || status=="NOT_FOUND" ||
                    ("model" in low && ("not found" in low || "not supported" in low || "deprecated" in low || "no longer available" in low)) ->
                    EngineerError(
                        "Unsupported model '$modelCode' (HTTP $code$statusTag)$suffix Try another model.",
                        ErrorKind.Model,
                    )
                code==413 || ("payload" in low && "large" in low) || "too large" in low || "request size" in low ||
                    "token count" in low || "context length" in low || "exceeds the maximum" in low ->
                    EngineerError(
                        "Payload or context limit (HTTP $code$statusTag)$suffix Select a shorter loop or fewer tracks.",
                        ErrorKind.Payload,
                    )
                "schema" in low || "too many states" in low || "constraint" in low ||
                    "responsejsonschema" in low || "responseschema" in low || "additionalproperties" in low || "maxitems" in low ->
                    EngineerError("Unsupported schema (HTTP $code$statusTag)$suffix",ErrorKind.Schema)
                "audio" in low || "wav" in low || "mime" in low || "inlinedata" in low || "inline_data" in low ||
                    "unable to process input" in low || "media" in low ->
                    EngineerError("Invalid audio input (HTTP $code$statusTag)$suffix",ErrorKind.Audio)
                code==400 || status=="INVALID_ARGUMENT" || status=="FAILED_PRECONDITION" ->
                    EngineerError("Malformed request (HTTP $code$statusTag)$suffix",ErrorKind.Malformed)
                code in 500..599 ->
                    EngineerError("Google service error (HTTP $code$statusTag)$suffix Wait and try again.",ErrorKind.TransientService,retryable=true,retryAfterMs=retryMs)
                else ->
                    EngineerError("Google returned HTTP $code$statusTag$suffix",ErrorKind.Other)
            }
        }

        internal fun classifyHttpError(code:Int,rawBody:String?,modelCode:String,secret:String=""):String =
            classifyHttpErrorInfo(code,rawBody,modelCode,secret).safe

        internal fun classifyNetworkError(e:java.io.IOException):String = when(e) {
            is java.net.SocketTimeoutException -> "Network timeout waiting for Google. Check connection. No automatic retry."
            is java.net.UnknownHostException -> "Network unreachable (DNS lookup failed). Check internet connection. No automatic retry."
            is javax.net.ssl.SSLException -> "Secure connection (TLS/SSL) failed. Check device date and network. No automatic retry."
            is java.net.ConnectException -> "Could not connect to Google API. Check network. No automatic retry."
            else -> "Network connection interrupted. Check network. No automatic retry."
        }

        fun decode(data:JSONObject):Answer {
            val candidates=data.optJSONArray("candidates")
            if(candidates==null || candidates.length()==0) {
                val block=data.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty().trim()
                val why=if(block.isNotEmpty()) "Response blocked by Google ($block). No edit applied."
                    else "Google returned no candidate response. No edit applied."
                throw EngineerError(why,ErrorKind.Other)
            }
            val c=candidates.getJSONObject(0)
            val finish=c.optString("finishReason").trim()
            guard(finish=="STOP",if(finish.isNotEmpty()) "Incomplete or blocked response (finishReason=$finish). No edit applied."
                else "Incomplete or blocked response. No edit applied.")
            val parts=c.optJSONObject("content")?.optJSONArray("parts")
            guard(parts!=null && parts.length()>0,"Model returned an empty response. No edit applied.")
            val raw=parts!!.rows()
                .filterNot { it.optBoolean("thought") }.joinToString("") { it.optString("text") }.trim()
            guard(raw.isNotEmpty(),"Model returned no structured JSON text. No edit applied.")
            val cleaned=if(raw.startsWith("```")) {
                raw.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            } else raw
            val parsed=try { JSONObject(cleaned) }
                catch(_:Exception) { throw EngineerError("Model returned invalid JSON. No edit applied.") }
            val usage=data.optJSONObject("usageMetadata")
            guard(usage!=null && usage.has("promptTokenCount") && usage.has("totalTokenCount"),
                "Usage unavailable. Stopped to protect your budget.",ErrorKind.Budget)
            val input=usage!!.getInt("promptTokenCount")
            return Answer(parsed,input,usage.getInt("totalTokenCount")-input)
        }
    }

    suspend fun discover():List<String> = withContext(Dispatchers.IO) {
        val ids=linkedSetOf<String>()
        val seen=mutableSetOf<String>()
        var next=""
        do {
            ensureActive()
            val url=okhttp3.HttpUrl.Builder().scheme("https").host("generativelanguage.googleapis.com")
                .addPathSegments("v1beta/models").addQueryParameter("pageSize","100")
                .apply {if(next.isNotBlank()) addQueryParameter("pageToken",next)}.build()
            val request=Request.Builder().url(url).header("x-goog-api-key",token).build()
            http.newCall(request).execute().use {
                val body=it.body?.string()
                if(!it.isSuccessful) throw classifyHttpErrorInfo(it.code,body,model.code,token)
                val page=JSONObject(body.orEmpty())
                ids+=candidates(page)
                next=page.optString("nextPageToken")
            }
        } while(next.isNotBlank() && seen.add(next))
        ids.sorted()
    }

    private suspend fun askOnce(payload:AudioRequest):Answer {
        val req=Request.Builder().url(endpoint.trimEnd('/')+"/models/"+model.code+":generateContent")
            .header("x-goog-api-key",token).post(payload).build()
        return suspendCancellableCoroutine { cont ->
            val call=http.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object:Callback {
                override fun onFailure(call:Call,e:java.io.IOException) {
                    cont.resumeWith(Result.failure(EngineerError(classifyNetworkError(e),ErrorKind.Network,retryable=false)))
                }
                override fun onResponse(call:Call,response:Response) {
                    cont.resumeWith(runCatching {
                        response.use {
                            if(!it.isSuccessful) {
                                val body=runCatching {
                                    val src=it.body?.source() ?: return@runCatching ""
                                    src.request(8192)
                                    val buf=src.buffer
                                    buf.clone().readString(minOf(buf.size,8192L),Charsets.UTF_8)
                                }.getOrDefault("")
                                throw classifyHttpErrorInfo(it.code,body,model.code,token,it.header("Retry-After"))
                            }
                            val text=it.body?.string() ?: throw EngineerError("Empty HTTP response body from Google.")
                            val root=try { JSONObject(text) }
                                catch(_:Exception) { throw EngineerError("Unexpected non-JSON response from Google.") }
                            decode(root)
                        }
                    })
                }
            })
        }
    }

    override suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer {
        val payload=AudioRequest(prompt,sounds,schema,if(schema.optJSONObject("properties")?.has("edits")==true) model.thinking else null)
        guard(payload.contentLength()<19000000,"Audio request too large (over 19 MB). Select a shorter loop.",ErrorKind.Payload)
        var retriesDone=0
        while(true) {
            currentCoroutineContext().ensureActive()
            try {
                return askOnce(payload).copy(retries=retriesDone)
            } catch(e:EngineerError) {
                if(!e.retryable || retriesDone>=maxRetries) throw e
                retriesDone++
                val baseMs=if(retriesDone==1) 1000L else 2500L
                val waitMs=e.retryAfterMs ?: (baseMs+(jitter().coerceIn(0.0,1.0)*(baseMs*0.5)).toLong())
                onRetry(retriesDone,waitMs,e.safe)
                sleep(waitMs)
            }
        }
    }
}
