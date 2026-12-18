package org.paw.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.EOFException
import java.io.File
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException
import kotlin.math.pow
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal fun sha256Hex(bytes:ByteArray):String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
internal fun sha256Hex(text:String):String = sha256Hex(text.toByteArray(Charsets.UTF_8))

internal enum class ErrorKind {
    Credentials, Model, Schema, Audio, Payload, Malformed, RateLimit, Quota,
    TransientService, Network, Validation, Budget, Safety, Other
}

internal data class ApiAttemptLog(
    val requestIndex:Int,
    val attempt:Int,
    val stage:String,
    val model:String,
    val httpCode:Int,
    val apiStatus:String,
    val inputTokens:Int,
    val outputTokens:Int,
    val cachedTokens:Int=0,
    val usageReported:Boolean=httpCode==200,
    val estimatedInputTokens:Int=0,
    val payloadBytes:Long=0L,
    val audioBytes:Long=0L,
    val reusedUploads:Int=0,
    val newUploads:Int=0,
    val durationMs:Long=0L,
    val backoffMs:Long=0L,
    val fallbackFrom:String="",
    val outcome:String="",
    val errorDetail:String="",
) {
    internal fun toJson():JSONObject = obj(
        "requestIndex" to requestIndex,
        "attempt" to attempt,
        "stage" to stage,
        "model" to model,
        "httpCode" to httpCode,
        "apiStatus" to apiStatus,
        "inputTokens" to inputTokens,
        "outputTokens" to outputTokens,
        "cachedTokens" to cachedTokens,
        "usageReported" to usageReported,
        "estimatedInputTokens" to estimatedInputTokens,
        "payloadBytes" to payloadBytes,
        "audioBytes" to audioBytes,
        "reusedUploads" to reusedUploads,
        "newUploads" to newUploads,
        "durationMs" to durationMs,
        "backoffMs" to backoffMs,
        "fallbackFrom" to fallbackFrom,
        "outcome" to outcome,
        "errorDetail" to errorDetail,
    )

    internal fun formatLine():String = buildString {
        append("#$requestIndex")
        if(attempt>1) append(".$attempt")
        if(stage.isNotBlank()) append(" [$stage]")
        append(" $model")
        if(fallbackFrom.isNotBlank()) append(" (fallback from $fallbackFrom)")
        if(httpCode>0) {
            append(" · HTTP $httpCode")
            if(apiStatus.isNotBlank()) append(" $apiStatus")
        } else if(apiStatus.isNotBlank()) {
            append(" · $apiStatus")
        }
        if(outcome.isNotBlank()) append(" · $outcome")
        if(usageReported) {
            append(" · API-reported: $inputTokens in / $outputTokens out tok")
            if(cachedTokens>0) append(" ($cachedTokens model-cached)")
        } else if(outcome=="deduplicated") {
            append(" · 0 API tokens (local duplicate avoided)")
        } else {
            append(" · API usage: unreported")
            if(estimatedInputTokens>0) append(" (local est. ~$estimatedInputTokens in)")
        }
        if(payloadBytes>0) append(" · %.1f KB wire".format(payloadBytes/1024.0))
        if(reusedUploads>0 || newUploads>0) {
            append(" · wire uploads: $reusedUploads URI reused, $newUploads uploaded")
        }
        if(durationMs>0) append(" · %.1fs".format(durationMs/1000.0))
        if(backoffMs>0) append(" · backoff %.1fs".format(backoffMs/1000.0))
        if(errorDetail.isNotBlank()) append(" — $errorDetail")
    }
}

internal fun apiAttemptLogFromJson(o:JSONObject):ApiAttemptLog {
    val httpCode=o.optInt("httpCode",0)
    val outcome=o.optString("outcome","")
    return ApiAttemptLog(
        requestIndex=o.optInt("requestIndex",0),
        attempt=o.optInt("attempt",1),
        stage=o.optString("stage",""),
        model=o.optString("model",""),
        httpCode=httpCode,
        apiStatus=o.optString("apiStatus",""),
        inputTokens=o.optInt("inputTokens",0),
        outputTokens=o.optInt("outputTokens",0),
        cachedTokens=o.optInt("cachedTokens",0),
        usageReported=o.optBoolean("usageReported",httpCode==200 && outcome!="deduplicated"),
        estimatedInputTokens=o.optInt("estimatedInputTokens",0),
        payloadBytes=o.optLong("payloadBytes",0L),
        audioBytes=o.optLong("audioBytes",0L),
        reusedUploads=o.optInt("reusedUploads",0),
        newUploads=o.optInt("newUploads",0),
        durationMs=o.optLong("durationMs",0L),
        backoffMs=o.optLong("backoffMs",0L),
        fallbackFrom=o.optString("fallbackFrom",""),
        outcome=outcome,
        errorDetail=o.optString("errorDetail",""),
    )
}

internal class EngineerError(
    val safe:String,
    val kind:ErrorKind=ErrorKind.Other,
    val retryable:Boolean=false,
    val retryAfterMs:Long?=null,
    val httpCode:Int?=null,
    val apiStatus:String="",
    val apiMessage:String="",
    val modelCode:String="",
    val attempts:List<ApiAttemptLog> = emptyList(),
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

internal data class Model(
    val code:String,
    val input:Double=0.0,
    val output:Double=0.0,
    val thinking:String?=null,
    val freeTierAudio:Boolean=false,
) {
    val priced get()=input>0 && output>0
    val supportsThinking get()=supportsThinkingCode(code)
    companion object {
        const val FALLBACK_AUTO="auto"
        const val FALLBACK_OFF="off"
        val Lite=Model("gemini-3.5-flash-lite",.30,2.50,"MEDIUM",freeTierAudio=true)
        val Flash38=Model("gemini-3.8-flash",.75,3.75,"MEDIUM",freeTierAudio=true)
        val Flash=Model("gemini-3.6-flash",1.50,7.50,"MEDIUM",freeTierAudio=true)
        val Lite31=Model("gemini-3.1-flash-lite",.25,1.50,"MEDIUM",freeTierAudio=true)
        val Lite25=Model("gemini-2.5-flash-lite",.10,.40,null,freeTierAudio=true)
        val entries=listOf(Lite,Flash38,Flash,Lite31,Lite25)
        // Quality-first verified free-tier audio-capable fallback order (Dec 2026):
        // prefer stronger Flash multimodal models (3.8 Flash, 3.6 Flash) before lighter/legacy tiers.
        val freeTierAudioOrder=listOf(Flash38,Flash,Lite,Lite31,Lite25)
        fun supportsThinkingCode(code:String)=code.startsWith("gemini-3") || code.startsWith("gemini-4")
        fun named(code:String)=entries.find {it.code==code} ?: Model(code)
        fun resolveFallbacks(primary:Model,setting:String,discovered:List<String> = emptyList()):List<Model> {
            val s=setting.trim()
            if(s.isEmpty() || s.equals(FALLBACK_OFF,ignoreCase=true)) return emptyList()
            if(!s.equals(FALLBACK_AUTO,ignoreCase=true)) {
                return if(s==primary.code) emptyList() else listOf(named(s))
            }
            val known=freeTierAudioOrder.filter { it.code!=primary.code }
            if(discovered.isEmpty()) return known
            val discSet=discovered.toSet()
            return known.filter { it.code in discSet } + known.filter { it.code !in discSet }
        }
    }
}

private val nonMixingModelTokens=listOf("-tts","-live","-image","transcribe","embedding","imagen","veo","lyria","aqa")

// ListModels advertises methods and context size, not audio or schema support.
// Filter out specialized TTS/Live/Image/Transcribe endpoints that cannot run unary audio+JSON mixing.
internal fun candidates(page:JSONObject)=page.getJSONArray("models").rows().mapNotNull { row ->
    val id=row.optString("name").removePrefix("models/")
    val low=id.lowercase()
    val methods=row.optJSONArray("supportedGenerationMethods") ?: return@mapNotNull null
    if(!id.matches(Regex("gemini-[A-Za-z0-9._-]+")) ||
        nonMixingModelTokens.any { it in low } ||
        (0 until methods.length()).none {methods.optString(it)=="generateContent"} ||
        row.optInt("outputTokenLimit",8192)<8192 || row.optInt("inputTokenLimit",32768)<32768) null
    else id
}

internal data class Limits(
    val model:Model=Model.Lite,
    val requests:Int=Int.MAX_VALUE,
    val passes:Int=1,
    val usd:Double=.5,
    val maxHttpAttempts:Int=24,
)
internal data class Sound(val label:String,val bytes:ByteArray,val fileUri:String?=null,val mimeType:String="audio/wav")
internal data class Answer(
    val json:JSONObject,
    val input:Int,
    val output:Int,
    val retries:Int=0,
    val modelCode:String="",
    val attempts:List<ApiAttemptLog> = emptyList(),
    val reusedUploads:Int=0,
    val newUploads:Int=0,
    val deduplicated:Boolean=false,
    val cachedTokens:Int=0,
)
internal fun interface Provider {
    suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer
}

internal data class UploadedAudio(
    val uri:String,
    val name:String,
    val mimeType:String="audio/wav",
    val sizeBytes:Long=0L,
    val expiresAtMs:Long=0L,
)

/**
 * Caches Gemini Files API URIs keyed by (API key fingerprint, SHA-256 of audio bytes)
 * so retries, model fallbacks, multi-turn passes, and repeat sessions reuse uploaded
 * audio instead of re-streaming megabytes of Base64 inline WAV data.
 */
internal class AudioUploadCache(
    private val storeFile:File?=null,
    private val clock:()->Long={ System.currentTimeMillis() },
) {
    private val map=LinkedHashMap<String,UploadedAudio>()

    init { load() }

    private fun load() {
        val f=storeFile ?: return
        if(!f.isFile) return
        runCatching {
            val root=JSONObject(f.readText())
            val now=clock()
            val keys=root.keys()
            while(keys.hasNext()) {
                val k=keys.next()
                val o=root.optJSONObject(k) ?: continue
                val exp=o.optLong("expiresAtMs",0L)
                val uri=o.optString("uri","")
                if(uri.isNotBlank() && exp>now+60_000L) {
                    map[k]=UploadedAudio(
                        uri=uri,
                        name=o.optString("name",""),
                        mimeType=o.optString("mimeType","audio/wav"),
                        sizeBytes=o.optLong("sizeBytes",0L),
                        expiresAtMs=exp,
                    )
                }
            }
        }
    }

    private fun saveLocked() {
        val f=storeFile ?: return
        runCatching {
            val now=clock()
            val iter=map.entries.iterator()
            while(iter.hasNext()) {
                if(iter.next().value.expiresAtMs<=now+60_000L) iter.remove()
            }
            while(map.size>128) {
                val first=map.entries.firstOrNull() ?: break
                map.remove(first.key)
            }
            f.parentFile?.mkdirs()
            val root=JSONObject()
            for((k,v) in map) {
                root.put(k,obj(
                    "uri" to v.uri,
                    "name" to v.name,
                    "mimeType" to v.mimeType,
                    "sizeBytes" to v.sizeBytes,
                    "expiresAtMs" to v.expiresAtMs,
                ))
            }
            val tmp=File(f.parentFile,f.name+".tmp")
            tmp.writeText(root.toString())
            if(!tmp.renameTo(f)) {
                f.writeText(root.toString())
                tmp.delete()
            }
        }
    }

    fun keyFor(token:String,bytes:ByteArray):String = sha256Hex(token).take(16)+":"+sha256Hex(bytes)

    @Synchronized fun get(key:String):UploadedAudio? {
        val entry=map[key] ?: return null
        if(entry.expiresAtMs<=clock()+60_000L) {
            map.remove(key)
            saveLocked()
            return null
        }
        return entry
    }

    @Synchronized fun put(key:String,entry:UploadedAudio) {
        map.remove(key)
        map[key]=entry
        saveLocked()
    }

    @Synchronized fun invalidate(keys:Collection<String>) {
        var changed=false
        for(k in keys) if(map.remove(k)!=null) changed=true
        if(changed) saveLocked()
    }

    @Synchronized fun clear() {
        map.clear()
        storeFile?.delete()
    }

    @Synchronized fun size():Int = map.size
}

internal class Budget(
    val limits:Limits,
    val provider:Provider,
    val deduplicate:Boolean=false,
    val log:(Int,Int,Double)->Unit={_,_,_->},
) {
    var count=0
    var retries=0
    var httpAttempts=0
    // Strictly API-reported token counts from Google's usageMetadata on successful responses.
    var input=0
    var output=0
    var cachedTokens=0
    // Failed HTTP attempts where Google returned no usageMetadata (local rough estimate kept strictly separate).
    var unreportedFailedAttempts=0
    var estimatedUnreportedInputTokens=0
    var cost=0.0
    var reserved=0.0
    var activeModelCode:String=limits.model.code
    var reusedUploads=0
    var newUploads=0
    var deduplicatedRequests=0
    val requestLogs=mutableListOf<ApiAttemptLog>()
    private val responseCache=mutableMapOf<String,JSONObject>()

    fun remainingRequests():Int=(limits.requests-count).coerceAtLeast(0)
    fun remainingHttpAttempts():Int=(limits.maxHttpAttempts-httpAttempts).coerceAtLeast(0)
    fun hasRoomForAnotherRequest(estimatedAudioBytes:Long=2_000_000L):Boolean {
        if(count>=limits.requests || httpAttempts>=limits.maxHttpAttempts) return false
        val m=Model.named(activeModelCode)
        val estimate=((20000+4096+estimatedAudioBytes/1000)*m.input+(if(m.thinking==null) 8192 else 16384)*m.output)/1e6
        return cost+estimate<=limits.usd
    }
    fun summary():String {
        val retryNote=if(retries>0) ", $retries ${if(retries==1) "retry" else "retries"}" else ""
        val httpNote=if(httpAttempts>0) " ($httpAttempts/${limits.maxHttpAttempts} HTTP$retryNote)" else if(retries>0) " ($retries ${if(retries==1) "retry" else "retries"})" else ""
        val fallbackNote=if(activeModelCode!=limits.model.code) " · fallback→$activeModelCode" else ""
        val cacheNote=if(cachedTokens>0) " ($cachedTokens model-cached)" else ""
        val failedNote=if(unreportedFailedAttempts>0) " · $unreportedFailedAttempts failed HTTP (usage unreported; local est. ~$estimatedUnreportedInputTokens in)" else ""
        val uploadNote=when {
            reusedUploads>0 && newUploads>0 -> " · wire uploads: $reusedUploads URI reused/$newUploads new"
            reusedUploads>0 -> " · wire uploads: $reusedUploads URI reused"
            newUploads>0 -> " · wire uploads: $newUploads new"
            else -> ""
        }
        val dedupNote=if(deduplicatedRequests>0) " · $deduplicatedRequests local dedup" else ""
        val activeModel=Model.named(activeModelCode)
        if(!activeModel.priced) {
            return "$count calls$httpNote$fallbackNote · API-reported: $input in / $output out$cacheNote$failedNote$uploadNote$dedupNote · cost unknown"
        }
        return "%d calls%s%s · API-reported: %d in / %d out%s%s%s%s · est. USD %.4f"
            .format(count,httpNote,fallbackNote,input,output,cacheNote,failedNote,uploadNote,dedupNote,cost)
    }

    private fun recordAttemptMetrics(logs:List<ApiAttemptLog>) {
        for(entry in logs) {
            if(entry.outcome=="deduplicated") continue
            httpAttempts++
            if(!entry.usageReported) {
                unreportedFailedAttempts++
                estimatedUnreportedInputTokens+=entry.estimatedInputTokens
            }
        }
    }

    private fun requestFingerprint(stage:String,prompt:String,sounds:List<Sound>,schema:JSONObject):String {
        val sb=StringBuilder()
        sb.append(stage).append('\n').append(sha256Hex(prompt)).append('\n').append(sha256Hex(schema.toString()))
        for(s in sounds) sb.append('\n').append(s.label).append(':').append(sha256Hex(s.bytes))
        return sha256Hex(sb.toString())
    }

    suspend fun call(prompt:String,sounds:List<Sound>,schema:JSONObject,stage:String=""):JSONObject {
        val textBytes=prompt.toByteArray().size+schema.toString().toByteArray().size+sounds.sumOf {it.label.toByteArray().size+96}
        val audio=sounds.sumOf {it.bytes.size.toLong()}
        val filesApiActive=(provider as? Gemini)?.usesFilesApi == true
        val maxAudioBudget=if(filesApiActive) 100_000_000L else 19_000_000L
        guard(textBytes<300000 && (filesApiActive && audio<maxAudioBudget || audio*4/3+textBytes*2+20000<19000000),
            "Request too large. Choose a shorter region.",ErrorKind.Payload)

        val fp=if(deduplicate) requestFingerprint(stage,prompt,sounds,schema) else null
        if(fp!=null) {
            responseCache[fp]?.let { cached ->
                deduplicatedRequests++
                requestLogs.add(ApiAttemptLog(
                    requestIndex=count,
                    attempt=1,
                    stage=stage,
                    model=activeModelCode,
                    httpCode=200,
                    apiStatus="CACHED",
                    inputTokens=0,
                    outputTokens=0,
                    cachedTokens=0,
                    usageReported=false,
                    audioBytes=audio,
                    outcome="deduplicated",
                ))
                return JSONObject(cached.toString())
            }
        }

        val m=Model.named(activeModelCode)
        val estimate=((textBytes/4+4096+audio/1000)*m.input+(if(m.thinking==null) 8192 else 16384)*m.output)/1e6
        guard(count<limits.requests && cost+estimate<=limits.usd,"Session limit reached before next request. No changes applied.",ErrorKind.Budget)
        guard(httpAttempts<limits.maxHttpAttempts,
            "Global HTTP attempt budget (${limits.maxHttpAttempts}) exhausted for this session. Stopped to prevent retry amplification.",ErrorKind.Budget)
        currentCoroutineContext().ensureActive()
        count++
        val reqNum=count
        reserved=estimate
        val startMs=System.currentTimeMillis()
        val estIn=(textBytes/4 + audio/1000).toInt()
        if(provider is Gemini) {
            provider.currentStage=stage
            provider.currentRequestIndex=reqNum
            provider.remainingSessionAttempts=(limits.maxHttpAttempts-httpAttempts).coerceAtLeast(1)
        }
        val a=try {
            provider.ask(prompt,sounds,schema)
        } catch(e:EngineerError) {
            val entries=if(e.attempts.isNotEmpty()) e.attempts else listOf(
                ApiAttemptLog(
                    requestIndex=reqNum,
                    attempt=1,
                    stage=stage,
                    model=e.modelCode.ifEmpty { activeModelCode },
                    httpCode=e.httpCode ?: 0,
                    apiStatus=e.apiStatus.ifEmpty { e.kind.name },
                    inputTokens=0,
                    outputTokens=0,
                    cachedTokens=0,
                    usageReported=false,
                    estimatedInputTokens=estIn,
                    audioBytes=audio,
                    durationMs=System.currentTimeMillis()-startMs,
                    outcome="failed",
                    errorDetail=e.apiMessage.ifEmpty { e.safe },
                )
            )
            requestLogs.addAll(entries)
            recordAttemptMetrics(entries)
            // Failed HTTP rejections with no response payload returned no usageMetadata; keep reserved USD clear.
            if(e.kind in listOf(ErrorKind.TransientService,ErrorKind.RateLimit,ErrorKind.Quota,ErrorKind.Credentials,ErrorKind.Model,ErrorKind.Schema,ErrorKind.Audio,ErrorKind.Payload,ErrorKind.Malformed,ErrorKind.Budget)) {
                reserved=0.0
            }
            throw e
        }
        val resolvedModelCode=a.modelCode.ifEmpty { activeModelCode }
        activeModelCode=resolvedModelCode
        retries+=a.retries
        reusedUploads+=a.reusedUploads
        newUploads+=a.newUploads
        val entries=if(a.attempts.isNotEmpty()) a.attempts else listOf(
            ApiAttemptLog(
                requestIndex=reqNum,
                attempt=1+a.retries,
                stage=stage,
                model=resolvedModelCode,
                httpCode=200,
                apiStatus="OK",
                inputTokens=a.input,
                outputTokens=a.output,
                cachedTokens=a.cachedTokens,
                usageReported=true,
                estimatedInputTokens=estIn,
                audioBytes=audio,
                reusedUploads=a.reusedUploads,
                newUploads=a.newUploads,
                durationMs=System.currentTimeMillis()-startMs,
                outcome="success",
            )
        )
        requestLogs.addAll(entries)
        recordAttemptMetrics(entries)
        guard(a.input>=0 && a.output>=0,"Usage unavailable. Stopped to protect your budget.",ErrorKind.Budget)
        val billedModel=Model.named(resolvedModelCode)
        val price=(a.input*billedModel.input+a.output*billedModel.output)/1e6
        input+=a.input
        output+=a.output
        cachedTokens+=a.cachedTokens
        cost+=price
        reserved=0.0
        log(a.input,a.output,price)
        if(fp!=null) responseCache[fp]=JSONObject(a.json.toString())
        guard(cost<=limits.usd,"Estimated session limit reached.",ErrorKind.Budget)
        return a.json
    }
}

// Encode inline WAV in multiples of three so padding occurs only at the end of each WAV,
// or reference pre-uploaded Gemini Files API URIs via fileData to avoid multi-MB Base64 wire payloads.
internal class AudioRequest(
    prompt:String,
    private val parts:List<Sound>,
    schema:JSONObject,
    thinkingLevel:String?=if(schema.optJSONObject("properties")?.has("edits")==true) "MEDIUM" else null,
):RequestBody() {
    private val head=("{\"contents\":[{\"role\":\"user\",\"parts\":["+obj("text" to prompt)).toByteArray(Charsets.UTF_8)
    private val partPrefixes=parts.map { p ->
        if(p.fileUri!=null) {
            (","+obj("text" to p.label)+","+obj("fileData" to obj("mimeType" to p.mimeType,"fileUri" to p.fileUri)))
                .toByteArray(Charsets.UTF_8)
        } else {
            (","+obj("text" to p.label)+",{\"inlineData\":{\"mimeType\":\"${p.mimeType}\",\"data\":\"").toByteArray(Charsets.UTF_8)
        }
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
    override fun contentLength()=head.size.toLong()+tail.size+partPrefixes.sumOf {it.size.toLong()}+
        parts.sumOf { p -> if(p.fileUri!=null) 0L else ((p.bytes.size+2L)/3)*4+3 }
    override fun writeTo(sink:okio.BufferedSink) {
        sink.write(head)
        parts.forEachIndexed { i,p ->
            sink.write(partPrefixes[i])
            if(p.fileUri==null) {
                for(at in p.bytes.indices step 24576) {
                    sink.write(Base64.encode(p.bytes,at,minOf(24576,p.bytes.size-at),Base64.NO_WRAP))
                }
                sink.writeUtf8("\"}}")
            }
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
    private val maxRetries:Int=4,
    private val sleep:suspend (Long)->Unit={ delay(it) },
    private val jitter:()->Double={ kotlin.random.Random.nextDouble() },
    private val onRetry:(Int,Long,String)->Unit={ _,_,_ -> },
    private val fallbackModels:List<Model> = emptyList(),
    private val fallbackMaxRetries:Int=1,
    private val initialBackoffMs:Long=1500L,
    private val maxBackoffMs:Long=30_000L,
    private val maxNetworkRetries:Int=2,
    private val maxTotalAttemptsPerCall:Int=6,
    private val uploadCache:AudioUploadCache?=null,
    internal val usesFilesApi:Boolean=false,
    private val uploadThresholdBytes:Int=65_536,
    private val onFallback:(String,String,String)->Unit={ _,_,_ -> },
    private val clock:()->Long={ System.currentTimeMillis() },
    private val networkAllowed: () -> Boolean = { true },
):Provider {
    internal var currentStage:String=""
    internal var currentRequestIndex:Int=0
    internal var remainingSessionAttempts:Int=Int.MAX_VALUE

    private val modelChain:List<Model> = (listOf(model)+fallbackModels).distinctBy { it.code }
    private var activeModel:Model = model
    private val permanentlyUnavailable=linkedSetOf<String>()
    private val recentlyCongested=linkedSetOf<String>()

    companion object {
        private val keyPattern=Regex("AIza[0-9A-Za-z_\\-]{8,}")
        private val queryKeyPattern=Regex("(?i)([?&]key=)[^&\\s]+")
        private val blobPattern=Regex("[A-Za-z0-9+/=]{80,}")
        private val durationSecPattern=Regex("^(\\d+(?:\\.\\d+)?)s$")
        private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15,TimeUnit.SECONDS)
            .readTimeout(120,TimeUnit.SECONDS).callTimeout(150,TimeUnit.SECONDS).build()

        internal fun uploadUrlFromEndpoint(endpoint:String):String {
            val clean=endpoint.trimEnd('/')
            return when {
                clean.endsWith("/v1beta") -> clean.removeSuffix("/v1beta")+"/upload/v1beta/files"
                clean.endsWith("/v1") -> clean.removeSuffix("/v1")+"/upload/v1/files"
                else -> "$clean/upload/v1beta/files"
            }
        }

        internal fun sanitize(text:String,secret:String=""):String {
            var s=text
            if(secret.isNotBlank()) s=s.replace(secret,"[redacted]")
            s=keyPattern.replace(s,"[redacted]")
            s=queryKeyPattern.replace(s,"$1[redacted]")
            s=blobPattern.replace(s,"[omitted]")
            s=s.replace(Regex("\\s+")," ").trim()
            return if(s.length>280) s.take(279)+"…" else s
        }

        internal fun parseRetryAfterMs(header:String?):Long? {
            val h=header?.trim()?.takeIf {it.isNotEmpty()} ?: return null
            h.toDoubleOrNull()?.let { sec -> return (sec*1000.0).toLong().coerceIn(500L,30_000L) }
            durationSecPattern.matchEntire(h)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { sec ->
                return (sec*1000.0).toLong().coerceIn(500L,30_000L)
            }
            return null
        }

        internal fun parseIsoUtcMs(iso:String?):Long? {
            val s=iso?.trim()?.takeIf {it.isNotEmpty()} ?: return null
            return runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()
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
            var bodyRetryDelay=""
            if(!rawBody.isNullOrBlank()) runCatching {
                val root=JSONObject(rawBody)
                val err=root.optJSONObject("error") ?: root
                status=err.optString("status").trim()
                message=err.optString("message").trim()
                val details=err.optJSONArray("details")
                if(details!=null) for(i in 0 until details.length()) {
                    val d=details.optJSONObject(i) ?: continue
                    if(reason.isEmpty()) reason=d.optString("reason").trim()
                    if(bodyRetryDelay.isEmpty()) bodyRetryDelay=d.optString("retryDelay").trim()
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
            val retryMs=parseRetryAfterMs(retryAfterHeader) ?: parseRetryAfterMs(bodyRetryDelay)
            val altHint=if(modelCode==Model.Lite.code) " Try again shortly or switch to ${Model.Flash.code} in Settings." else " Wait briefly and try again."
            return when {
                code in listOf(500,502,503,504) || status in listOf("UNAVAILABLE","INTERNAL","DEADLINE_EXCEEDED") ||
                    "high demand" in low || "overloaded" in low || "temporarily unavailable" in low || "service unavailable" in low ->
                    EngineerError(
                        "Temporary service unavailable for '$modelCode' (HTTP $code$statusTag)$suffix$altHint",
                        ErrorKind.TransientService,
                        retryable=true,
                        retryAfterMs=retryMs,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    )
                code==401 || code==403 || status=="UNAUTHENTICATED" || status=="PERMISSION_DENIED" ||
                    reason.contains("API_KEY",ignoreCase=true) ||
                    "api key" in low || "permission" in low || "credentials" in low || "free tier is not available" in low ->
                    EngineerError(
                        "Invalid credentials (HTTP $code$statusTag)$suffix Check your Gemini API key and permissions.",
                        ErrorKind.Credentials,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    )
                code==429 || status=="RESOURCE_EXHAUSTED" || "quota" in low || "rate limit" in low -> {
                    val exhausted="limit: 0" in low || "daily" in low || "per day" in low ||
                        "exceeded your current quota" in low || "billing" in low
                    if(exhausted) EngineerError(
                        "Quota exhausted (HTTP $code$statusTag)$suffix Check AI Studio daily/project limits before retrying.",
                        ErrorKind.Quota,
                        retryable=false,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    ) else EngineerError(
                        "Temporary rate limit reached (HTTP $code$statusTag)$suffix Wait briefly before retrying.",
                        ErrorKind.RateLimit,
                        retryable=true,
                        retryAfterMs=retryMs,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    )
                }
                code==404 || status=="NOT_FOUND" ||
                    ("model" in low && ("not found" in low || "not supported" in low || "deprecated" in low || "no longer available" in low)) ->
                    EngineerError(
                        "Unsupported model '$modelCode' (HTTP $code$statusTag)$suffix Try another model.",
                        ErrorKind.Model,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    )
                code==413 || ("payload" in low && "large" in low) || "too large" in low || "request size" in low ||
                    "token count" in low || "context length" in low || "exceeds the maximum" in low ->
                    EngineerError(
                        "Payload or context limit (HTTP $code$statusTag)$suffix Select a shorter loop or fewer tracks.",
                        ErrorKind.Payload,
                        httpCode=code,
                        apiStatus=status,
                        apiMessage=detail,
                        modelCode=modelCode,
                    )
                "schema" in low || "too many states" in low || "constraint" in low ||
                    "responsejsonschema" in low || "responseschema" in low || "additionalproperties" in low || "maxitems" in low ->
                    EngineerError("Unsupported schema (HTTP $code$statusTag)$suffix",ErrorKind.Schema,
                        httpCode=code,apiStatus=status,apiMessage=detail,modelCode=modelCode)
                "audio" in low || "wav" in low || "mime" in low || "inlinedata" in low || "inline_data" in low ||
                    "unable to process input" in low || "media" in low ->
                    EngineerError("Invalid audio input (HTTP $code$statusTag)$suffix",ErrorKind.Audio,
                        httpCode=code,apiStatus=status,apiMessage=detail,modelCode=modelCode)
                code==400 || status=="INVALID_ARGUMENT" || status=="FAILED_PRECONDITION" ->
                    EngineerError("Malformed request (HTTP $code$statusTag)$suffix",ErrorKind.Malformed,
                        httpCode=code,apiStatus=status,apiMessage=detail,modelCode=modelCode)
                code in 500..599 ->
                    EngineerError("Google service error (HTTP $code$statusTag)$suffix Wait and try again.",
                        ErrorKind.TransientService,retryable=true,retryAfterMs=retryMs,
                        httpCode=code,apiStatus=status,apiMessage=detail,modelCode=modelCode)
                else ->
                    EngineerError("Google returned HTTP $code$statusTag$suffix",ErrorKind.Other,
                        httpCode=code,apiStatus=status,apiMessage=detail,modelCode=modelCode)
            }
        }

        internal fun classifyHttpError(code:Int,rawBody:String?,modelCode:String,secret:String=""):String =
            classifyHttpErrorInfo(code,rawBody,modelCode,secret).safe

        internal fun classifyNetworkErrorInfo(e:java.io.IOException,modelCode:String=""):EngineerError {
            val detail=sanitize("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            return when(e) {
                is SocketTimeoutException -> EngineerError(
                    "Network timeout waiting for Google ($detail).",
                    ErrorKind.Network,retryable=true,apiStatus="TIMEOUT",apiMessage=detail,modelCode=modelCode)
                is UnknownHostException -> EngineerError(
                    "Network unreachable (DNS lookup failed). Check internet connection.",
                    ErrorKind.Network,retryable=false,apiStatus="DNS_ERROR",apiMessage=detail,modelCode=modelCode)
                is SSLException -> EngineerError(
                    "Secure connection (TLS/SSL) failed. Check device date and network.",
                    ErrorKind.Network,retryable=false,apiStatus="SSL_ERROR",apiMessage=detail,modelCode=modelCode)
                is ConnectException -> EngineerError(
                    "Could not connect to Google API ($detail). Check network.",
                    ErrorKind.Network,retryable=true,apiStatus="CONNECT_ERROR",apiMessage=detail,modelCode=modelCode)
                is EOFException, is InterruptedIOException -> EngineerError(
                    "Network connection interrupted ($detail).",
                    ErrorKind.Network,retryable=true,apiStatus="CONNECTION_RESET",apiMessage=detail,modelCode=modelCode)
                else -> EngineerError(
                    "Network connection interrupted ($detail). Check network.",
                    ErrorKind.Network,retryable=true,apiStatus="NETWORK_ERROR",apiMessage=detail,modelCode=modelCode)
            }
        }

        internal fun classifyNetworkError(e:java.io.IOException):String = classifyNetworkErrorInfo(e).safe

        fun decode(data:JSONObject):Answer {
            val candidates=data.optJSONArray("candidates")
            if(candidates==null || candidates.length()==0) {
                val block=data.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty().trim()
                val why=if(block.isNotEmpty()) "Response blocked by Google ($block). No edit applied."
                    else "Google returned no candidate response. No edit applied."
                throw EngineerError(why,ErrorKind.Safety,apiStatus=block.ifEmpty { "NO_CANDIDATE" },apiMessage=why)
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
            val cached=usage.optInt("cachedContentTokenCount",0).coerceAtLeast(0)
            return Answer(parsed,input,usage.getInt("totalTokenCount")-input,cachedTokens=cached)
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
            guard(networkAllowed(), "AI Producer is disabled.")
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

    private suspend fun executeAsync(req:Request):Response = suspendCancellableCoroutine { cont ->
        guard(networkAllowed(), "AI Producer is disabled.")
        val call=http.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object:Callback {
            override fun onFailure(call:Call,e:java.io.IOException) {
                cont.resumeWith(Result.failure(e))
            }
            override fun onResponse(call:Call,response:Response) {
                cont.resumeWith(Result.success(response))
            }
        })
    }

    private fun readErrorSnippet(resp:Response):String = runCatching {
        val src=resp.body?.source() ?: return@runCatching ""
        src.request(8192)
        val buf=src.buffer
        buf.clone().readString(minOf(buf.size,8192L),Charsets.UTF_8)
    }.getOrDefault("")

    private suspend fun uploadViaFilesApi(sound:Sound,cacheKey:String,cache:AudioUploadCache):UploadedAudio? {
        val uploadEndpoint=uploadUrlFromEndpoint(endpoint)
        val metaBody=obj("file" to obj("display_name" to sound.label.take(64)))
            .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val startReq=Request.Builder()
            .url(uploadEndpoint)
            .header("x-goog-api-key",token)
            .header("X-Goog-Upload-Protocol","resumable")
            .header("X-Goog-Upload-Command","start")
            .header("X-Goog-Upload-Header-Content-Length",sound.bytes.size.toString())
            .header("X-Goog-Upload-Header-Content-Type","audio/wav")
            .post(metaBody)
            .build()
        val uploadUrl=try {
            executeAsync(startReq).use { resp ->
                if(!resp.isSuccessful) {
                    val snippet=readErrorSnippet(resp)
                    val err=classifyHttpErrorInfo(resp.code,snippet,activeModel.code,token,resp.header("Retry-After"))
                    if(err.kind==ErrorKind.Credentials) throw err
                    return null
                }
                resp.header("X-Goog-Upload-URL")?.takeIf { it.isNotBlank() } ?: return null
            }
        } catch(e:EngineerError) {
            throw e
        } catch(e:CancellationException) {
            throw e
        } catch(_:Exception) {
            return null
        }

        val sendReq=Request.Builder()
            .url(uploadUrl)
            .header("x-goog-api-key",token)
            .header("X-Goog-Upload-Offset","0")
            .header("X-Goog-Upload-Command","upload, finalize")
            .post(sound.bytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        val uploaded=try {
            executeAsync(sendReq).use { resp ->
                if(!resp.isSuccessful) {
                    val snippet=readErrorSnippet(resp)
                    val err=classifyHttpErrorInfo(resp.code,snippet,activeModel.code,token,resp.header("Retry-After"))
                    if(err.kind==ErrorKind.Credentials) throw err
                    return null
                }
                val text=resp.body?.string() ?: return null
                val root=JSONObject(text)
                val fileObj=root.optJSONObject("file") ?: root
                val uri=fileObj.optString("uri","").trim()
                if(uri.isEmpty()) return null
                val name=fileObj.optString("name","").trim()
                val mime=fileObj.optString("mimeType","audio/wav").ifBlank { "audio/wav" }
                val state=fileObj.optString("state","ACTIVE").trim()
                val expMs=parseIsoUtcMs(fileObj.optString("expirationTime"))
                    ?: (clock()+46L*3600_000L)
                if(state.equals("FAILED",ignoreCase=true)) return null
                if(state.equals("PROCESSING",ignoreCase=true) && name.isNotBlank()) {
                    if(!waitForFileActive(name)) return null
                }
                UploadedAudio(uri=uri,name=name,mimeType=mime,sizeBytes=sound.bytes.size.toLong(),expiresAtMs=expMs)
            }
        } catch(e:EngineerError) {
            throw e
        } catch(e:CancellationException) {
            throw e
        } catch(_:Exception) {
            return null
        }
        cache.put(cacheKey,uploaded)
        return uploaded
    }

    private suspend fun waitForFileActive(fileName:String):Boolean {
        val path=fileName.removePrefix("/")
        val url=endpoint.trimEnd('/')+"/"+path
        repeat(5) {
            sleep(1000L)
            currentCoroutineContext().ensureActive()
            val req=Request.Builder().url(url).header("x-goog-api-key",token).get().build()
            val ready=runCatching {
                executeAsync(req).use { resp ->
                    if(!resp.isSuccessful) return@use false
                    val obj=JSONObject(resp.body?.string().orEmpty())
                    val f=obj.optJSONObject("file") ?: obj
                    val st=f.optString("state","ACTIVE")
                    if(st.equals("FAILED",ignoreCase=true)) return false
                    st.equals("ACTIVE",ignoreCase=true)
                }
            }.getOrDefault(false)
            if(ready) return true
        }
        return false
    }

    private data class PreparedAudio(
        val parts:List<Sound>,
        val reusedCount:Int,
        val newUploadCount:Int,
        val usedCacheKeys:List<String>,
    )

    private suspend fun prepareSoundParts(sounds:List<Sound>):PreparedAudio {
        if(!usesFilesApi || sounds.isEmpty()) {
            return PreparedAudio(sounds.map { it.copy(fileUri=null) },0,0,emptyList())
        }
        val cache=uploadCache ?: AudioUploadCache(null,clock)
        val parts=mutableListOf<Sound>()
        val usedKeys=mutableListOf<String>()
        var reused=0
        var uploaded=0
        for(s in sounds) {
            currentCoroutineContext().ensureActive()
            if(s.bytes.size<uploadThresholdBytes) {
                parts.add(s.copy(fileUri=null))
                continue
            }
            val key=cache.keyFor(token,s.bytes)
            val cached=cache.get(key)
            if(cached!=null) {
                reused++
                usedKeys.add(key)
                parts.add(s.copy(fileUri=cached.uri,mimeType=cached.mimeType))
                continue
            }
            val fresh=uploadViaFilesApi(s,key,cache)
            if(fresh!=null) {
                uploaded++
                usedKeys.add(key)
                parts.add(s.copy(fileUri=fresh.uri,mimeType=fresh.mimeType))
            } else {
                parts.add(s.copy(fileUri=null))
            }
        }
        return PreparedAudio(parts,reused,uploaded,usedKeys)
    }

    private fun isStaleFileUriError(e:EngineerError):Boolean {
        val code=e.httpCode ?: return false
        if(code !in listOf(400,403,404)) return false
        val low=(e.apiStatus+" "+e.apiMessage+" "+e.safe).lowercase()
        return ("file" in low || "file_uri" in low || "fileuri" in low) &&
            ("not found" in low || "expired" in low || "permission" in low || "invalid" in low || "does not exist" in low)
    }

    private fun isFallbackEligible(e:EngineerError):Boolean =
        e.kind in listOf(ErrorKind.TransientService,ErrorKind.RateLimit,ErrorKind.Quota,ErrorKind.Model)

    private suspend fun askOnce(targetModel:Model,payload:AudioRequest):Answer {
        val req=Request.Builder().url(endpoint.trimEnd('/')+"/models/"+targetModel.code+":generateContent")
            .header("x-goog-api-key",token).post(payload).build()
        val response=try {
            executeAsync(req)
        } catch(e:java.io.IOException) {
            throw classifyNetworkErrorInfo(e,targetModel.code)
        }
        return response.use {
            if(!it.isSuccessful) {
                val body=readErrorSnippet(it)
                throw classifyHttpErrorInfo(it.code,body,targetModel.code,token,it.header("Retry-After"))
            }
            val text=it.body?.string() ?: throw EngineerError("Empty HTTP response body from Google.",modelCode=targetModel.code)
            val root=try { JSONObject(text) }
                catch(_:Exception) { throw EngineerError("Unexpected non-JSON response from Google.",modelCode=targetModel.code) }
            decode(root).copy(modelCode=targetModel.code)
        }
    }

    private fun candidateModelsForCall():List<Model> {
        val remaining=modelChain.filter { it.code !in permanentlyUnavailable }
        val pool=if(remaining.isNotEmpty()) remaining else listOf(activeModel)
        val ordered=buildList {
            if(activeModel.code in pool.map { it.code }) add(activeModel)
            addAll(pool.filter { it.code!=activeModel.code && it.code !in recentlyCongested })
            addAll(pool.filter { it.code!=activeModel.code && it.code in recentlyCongested })
        }
        return ordered.distinctBy { it.code }
    }

    override suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer {
        val wantThinking=schema.optJSONObject("properties")?.has("edits")==true
        var prepared=prepareSoundParts(sounds)
        val audioBytes=sounds.sumOf { it.bytes.size.toLong() }
        val estInputTokens=((prompt.toByteArray(Charsets.UTF_8).size+schema.toString().toByteArray(Charsets.UTF_8).size)/4 + audioBytes/1000).toInt()
        val reqIdx=if(currentRequestIndex>0) currentRequestIndex else 1
        val stageLabel=currentStage
        val modelsToTry=candidateModelsForCall()
        val effectiveCallCap=minOf(maxTotalAttemptsPerCall.coerceAtLeast(1),remainingSessionAttempts.coerceAtLeast(1))
        val allAttempts=mutableListOf<ApiAttemptLog>()
        var attemptsUsedInCall=0
        var totalRetries=0
        var lastError:EngineerError?=null
        var prevModelCode=""
        var uploadsAccounted=false
        var hitAttemptCap=false

        outer@ for((modelIdx,candidate) in modelsToTry.withIndex()) {
            currentCoroutineContext().ensureActive()
            if(attemptsUsedInCall>=effectiveCallCap) {
                hitAttemptCap=true
                break
            }
            val hasNextModel=modelIdx<modelsToTry.lastIndex
            val nextModel=modelsToTry.getOrNull(modelIdx+1)
            // When fallback models are configured, cap primary retries to 2 (3 attempts max) so
            // failover happens promptly within the global HTTP attempt budget rather than amplifying 503s.
            val primaryRetryLimit=if(modelsToTry.size>1) minOf(maxRetries,2) else maxRetries
            val modelRetryLimit=if(modelIdx==0) primaryRetryLimit else minOf(maxRetries,fallbackMaxRetries)
            var retriesOnThisModel=0
            var netRetriesOnThisModel=0
            var fileRefreshed=false

            var thinking=if(wantThinking && candidate.supportsThinking) candidate.thinking else null
            var payload=AudioRequest(prompt,prepared.parts,schema,thinking)
            guard(payload.contentLength()<19_000_000,"Audio request too large (over 19 MB). Select a shorter loop.",ErrorKind.Payload)

            while(true) {
                currentCoroutineContext().ensureActive()
                if(attemptsUsedInCall>=effectiveCallCap) {
                    hitAttemptCap=true
                    break@outer
                }
                attemptsUsedInCall++
                val attemptNum=retriesOnThisModel+1
                val attemptNewUploads=if(!uploadsAccounted) prepared.newUploadCount else 0
                val attemptReusedUploads=if(!uploadsAccounted) prepared.reusedCount else prepared.reusedCount+prepared.newUploadCount
                uploadsAccounted=true
                val t0=clock()
                try {
                    val ans=askOnce(candidate,payload)
                    val dur=clock()-t0
                    allAttempts.add(ApiAttemptLog(
                        requestIndex=reqIdx,
                        attempt=attemptNum,
                        stage=stageLabel,
                        model=candidate.code,
                        httpCode=200,
                        apiStatus="OK",
                        inputTokens=ans.input,
                        outputTokens=ans.output,
                        cachedTokens=ans.cachedTokens,
                        usageReported=true,
                        estimatedInputTokens=estInputTokens,
                        payloadBytes=payload.contentLength(),
                        audioBytes=audioBytes,
                        reusedUploads=attemptReusedUploads,
                        newUploads=attemptNewUploads,
                        durationMs=dur,
                        fallbackFrom=prevModelCode,
                        outcome="success",
                    ))
                    activeModel=candidate
                    recentlyCongested.remove(candidate.code)
                    return ans.copy(
                        retries=totalRetries,
                        modelCode=candidate.code,
                        attempts=allAttempts.toList(),
                        reusedUploads=prepared.reusedCount,
                        newUploads=prepared.newUploadCount,
                    )
                } catch(e:EngineerError) {
                    val dur=clock()-t0
                    lastError=e
                    val detail=e.apiMessage.ifEmpty { e.safe }
                    val hasBudgetForMore=attemptsUsedInCall<effectiveCallCap

                    // If a cached Files API URI expired or was rejected, evict it, re-upload once, and retry cleanly.
                    if(hasBudgetForMore && prepared.usedCacheKeys.isNotEmpty() && !fileRefreshed && isStaleFileUriError(e)) {
                        fileRefreshed=true
                        uploadCache?.invalidate(prepared.usedCacheKeys)
                        prepared=prepareSoundParts(sounds)
                        uploadsAccounted=false
                        payload=AudioRequest(prompt,prepared.parts,schema,thinking)
                        allAttempts.add(ApiAttemptLog(
                            requestIndex=reqIdx,
                            attempt=attemptNum,
                            stage=stageLabel,
                            model=candidate.code,
                            httpCode=e.httpCode ?: 0,
                            apiStatus=e.apiStatus.ifEmpty { e.kind.name },
                            inputTokens=0,
                            outputTokens=0,
                            cachedTokens=0,
                            usageReported=false,
                            estimatedInputTokens=estInputTokens,
                            payloadBytes=payload.contentLength(),
                            audioBytes=audioBytes,
                            reusedUploads=attemptReusedUploads,
                            newUploads=attemptNewUploads,
                            durationMs=dur,
                            fallbackFrom=prevModelCode,
                            outcome="reupload",
                            errorDetail=detail,
                        ))
                        continue
                    }

                    // If a fallback/discovered model rejects thinkingConfig, drop thinkingConfig once on that model.
                    if(hasBudgetForMore && thinking!=null && e.httpCode==400 && detail.lowercase().contains("thinking")) {
                        thinking=null
                        payload=AudioRequest(prompt,prepared.parts,schema,null)
                        allAttempts.add(ApiAttemptLog(
                            requestIndex=reqIdx,
                            attempt=attemptNum,
                            stage=stageLabel,
                            model=candidate.code,
                            httpCode=400,
                            apiStatus=e.apiStatus.ifEmpty { "INVALID_ARGUMENT" },
                            inputTokens=0,
                            outputTokens=0,
                            cachedTokens=0,
                            usageReported=false,
                            estimatedInputTokens=estInputTokens,
                            payloadBytes=payload.contentLength(),
                            audioBytes=audioBytes,
                            reusedUploads=attemptReusedUploads,
                            newUploads=attemptNewUploads,
                            durationMs=dur,
                            fallbackFrom=prevModelCode,
                            outcome="retry_no_thinking",
                            errorDetail=detail,
                        ))
                        continue
                    }

                    val canRetryNet=hasBudgetForMore && e.kind==ErrorKind.Network && e.retryable && netRetriesOnThisModel<maxNetworkRetries
                    val canRetryHttp=hasBudgetForMore && e.kind!=ErrorKind.Network && e.retryable && retriesOnThisModel<modelRetryLimit
                    if(canRetryNet || canRetryHttp) {
                        retriesOnThisModel++
                        totalRetries++
                        if(canRetryNet) netRetriesOnThisModel++
                        val expMs=(initialBackoffMs*2.0.pow(retriesOnThisModel-1)).toLong().coerceAtMost(maxBackoffMs)
                        val jitterMs=(jitter().coerceIn(0.0,1.0)*(expMs*0.35)).toLong()
                        val waitMs=e.retryAfterMs?.coerceIn(500L,maxBackoffMs) ?: (expMs+jitterMs).coerceAtMost(maxBackoffMs)
                        allAttempts.add(ApiAttemptLog(
                            requestIndex=reqIdx,
                            attempt=attemptNum,
                            stage=stageLabel,
                            model=candidate.code,
                            httpCode=e.httpCode ?: 0,
                            apiStatus=e.apiStatus.ifEmpty { e.kind.name },
                            inputTokens=0,
                            outputTokens=0,
                            cachedTokens=0,
                            usageReported=false,
                            estimatedInputTokens=estInputTokens,
                            payloadBytes=payload.contentLength(),
                            audioBytes=audioBytes,
                            reusedUploads=attemptReusedUploads,
                            newUploads=attemptNewUploads,
                            durationMs=dur,
                            backoffMs=waitMs,
                            fallbackFrom=prevModelCode,
                            outcome="retry",
                            errorDetail=detail,
                        ))
                        onRetry(totalRetries,waitMs,"${candidate.code}: ${e.safe}")
                        sleep(waitMs)
                        continue
                    }

                    val canFallback=hasBudgetForMore && hasNextModel && nextModel!=null && isFallbackEligible(e)
                    if(!hasBudgetForMore && (e.retryable || (hasNextModel && isFallbackEligible(e)))) {
                        hitAttemptCap=true
                    }
                    if(e.kind in listOf(ErrorKind.Quota,ErrorKind.Model)) {
                        permanentlyUnavailable.add(candidate.code)
                    } else if(e.kind in listOf(ErrorKind.TransientService,ErrorKind.RateLimit)) {
                        recentlyCongested.add(candidate.code)
                    }
                    allAttempts.add(ApiAttemptLog(
                        requestIndex=reqIdx,
                        attempt=attemptNum,
                        stage=stageLabel,
                        model=candidate.code,
                        httpCode=e.httpCode ?: 0,
                        apiStatus=e.apiStatus.ifEmpty { e.kind.name },
                        inputTokens=0,
                        outputTokens=0,
                        cachedTokens=0,
                        usageReported=false,
                        estimatedInputTokens=estInputTokens,
                        payloadBytes=payload.contentLength(),
                        audioBytes=audioBytes,
                        reusedUploads=attemptReusedUploads,
                        newUploads=attemptNewUploads,
                        durationMs=dur,
                        fallbackFrom=prevModelCode,
                        outcome=if(canFallback) "fallback" else if(hitAttemptCap) "capped" else "failed",
                        errorDetail=detail,
                    ))
                    if(canFallback && nextModel!=null) {
                        prevModelCode=candidate.code
                        onFallback(candidate.code,nextModel.code,detail)
                        break
                    }
                    val chainSummary=if(modelsToTry.size>1 && allAttempts.map { it.model }.distinct().size>1) {
                        val tried=allAttempts.groupBy { it.model }.entries.joinToString(", ") { (mc,logs) ->
                            val last=logs.last()
                            val codeTag=if(last.httpCode>0) "HTTP ${last.httpCode}${if(last.apiStatus.isNotEmpty()) " "+last.apiStatus else ""}" else last.apiStatus
                            "$mc (${logs.size}x, $codeTag)"
                        }
                        " Tried models: $tried."
                    } else ""
                    val capNote=if(hitAttemptCap) " Stopped at HTTP attempt cap ($attemptsUsedInCall/$effectiveCallCap)." else ""
                    throw EngineerError(
                        safe=e.safe+chainSummary+capNote,
                        kind=e.kind,
                        retryable=e.retryable,
                        retryAfterMs=e.retryAfterMs,
                        httpCode=e.httpCode,
                        apiStatus=e.apiStatus,
                        apiMessage=e.apiMessage,
                        modelCode=candidate.code,
                        attempts=allAttempts.toList(),
                    )
                }
            }
        }
        val finalErr=lastError ?: EngineerError("All configured Gemini models failed.",ErrorKind.TransientService)
        val capNote=if(hitAttemptCap) " Stopped at HTTP attempt cap ($attemptsUsedInCall/$effectiveCallCap)." else ""
        throw EngineerError(
            safe=finalErr.safe+capNote,
            kind=finalErr.kind,
            retryable=finalErr.retryable,
            retryAfterMs=finalErr.retryAfterMs,
            httpCode=finalErr.httpCode,
            apiStatus=finalErr.apiStatus,
            apiMessage=finalErr.apiMessage,
            modelCode=finalErr.modelCode,
            attempts=allAttempts.toList(),
        )
    }
}
