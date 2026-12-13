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
internal class EngineerError(val safe:String):Exception(safe)
internal fun guard(ok:Boolean,why:String) { if(!ok) throw EngineerError(why) }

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
        guard(exists(),"Save your Gemini key first.")
        val data=file.readBytes()
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,data,0,12))
        return String(c.doFinal(data,12,data.size-12),Charsets.UTF_8)
    }
}

internal enum class Model(val code:String,val input:Double,val output:Double) {
    Lite("gemini-3.5-flash-lite",.30,2.50),
    Flash("gemini-3.6-flash",1.50,7.50)
}
internal data class Limits(val model:Model=Model.Lite,val requests:Int=6,val passes:Int=1,val usd:Double=.5)
internal data class Sound(val label:String,val bytes:ByteArray)
internal data class Answer(val json:JSONObject,val input:Int,val output:Int)
internal fun interface Provider {
    suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer
}
internal class Budget(val limits:Limits,val provider:Provider,val log:(Int,Int,Double)->Unit={_,_,_->}) {
    var count=0
    var input=0
    var output=0
    var cost=0.0
    var reserved=0.0
    fun summary()="%d requests · %d in / %d out · est. USD %.4f".format(count,input,output,cost)
    suspend fun call(prompt:String,sounds:List<Sound>,schema:JSONObject):JSONObject {
        val m=limits.model
        val textBytes=prompt.toByteArray().size+schema.toString().toByteArray().size+sounds.sumOf {it.label.toByteArray().size+96}
        val audio=sounds.sumOf {it.bytes.size.toLong()}
        guard(textBytes<300000 && audio*4/3+textBytes*2+20000<19000000,"Request too large. Choose a shorter region.")
        val estimate=((textBytes+4096+audio/1000)*m.input+8192*m.output)/1e6
        guard(count<limits.requests && cost+estimate<=limits.usd,"Session limit reached before next request. No changes applied.")
        currentCoroutineContext().ensureActive()
        count++
        reserved=estimate
        val a=provider.ask(prompt,sounds,schema)
        guard(a.input>=0 && a.output>=0,"Usage unavailable. Stopped to protect your budget.")
        val price=(a.input*m.input+a.output*m.output)/1e6
        input+=a.input
        output+=a.output
        cost+=price
        reserved=0.0
        log(a.input,a.output,price)
        guard(cost<=limits.usd,"Estimated session limit reached.")
        return a.json
    }
}

// Encode in multiples of three so padding occurs only at the end of each WAV.
// Avoid retaining an additional full request, Base64 strings and JSON copies on Android.
internal class AudioRequest(prompt:String,private val sounds:List<Sound>,schema:JSONObject):RequestBody() {
    private val head=("{\"contents\":[{\"role\":\"user\",\"parts\":["+obj("text" to prompt)).toByteArray()
    private val labels=sounds.map {
        (","+obj("text" to it.label)+",{\"inlineData\":{\"mimeType\":\"audio/wav\",\"data\":\"").toByteArray()
    }
    private val tail=("]}],\"generationConfig\":"+obj("responseMimeType" to "application/json",
        "responseJsonSchema" to schema,"maxOutputTokens" to 8192)+"}").toByteArray()
    override fun contentType()="application/json; charset=utf-8".toMediaType()
    override fun contentLength()=head.size.toLong()+tail.size+labels.sumOf {it.size}+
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

internal class Gemini(private val token:String,private val model:Model):Provider {
    companion object {
        private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15,TimeUnit.SECONDS)
            .readTimeout(120,TimeUnit.SECONDS).callTimeout(150,TimeUnit.SECONDS).build()
        fun decode(data:JSONObject):Answer {
            val c=data.getJSONArray("candidates").getJSONObject(0)
            guard(c.optString("finishReason")=="STOP","Incomplete or blocked response. No edit applied.")
            val body=c.getJSONObject("content").getJSONArray("parts").rows()
                .filterNot { it.optBoolean("thought") }.joinToString("") { it.optString("text") }
            val usage=data.getJSONObject("usageMetadata")
            val input=usage.getInt("promptTokenCount")
            return Answer(JSONObject(body),input,usage.getInt("totalTokenCount")-input)
        }
    }
    override suspend fun ask(prompt:String,sounds:List<Sound>,schema:JSONObject):Answer {
        val payload=AudioRequest(prompt,sounds,schema)
        guard(payload.contentLength()<19000000,"Audio request too large.")
        val req=Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/"+model.code+":generateContent")
            .header("x-goog-api-key",token).post(payload).build()
        return suspendCancellableCoroutine { cont ->
            val call=client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object:Callback {
                override fun onFailure(call:Call,e:java.io.IOException) {
                    cont.resumeWith(Result.failure(EngineerError("Connection interrupted or timed out. Check network. No automatic retry.")))
                }
                override fun onResponse(call:Call,response:Response) {
                    cont.resumeWith(runCatching {
                        response.use {
                            guard(it.isSuccessful,when(it.code) {
                                401,403 -> "Google refused access. Check your key and model permissions."
                                429 -> "Google quota or rate limit. Wait before retrying."
                                404 -> "Model unavailable for this endpoint. Try another model."
                                else -> "Google returned HTTP "+it.code+". Check key, model and service availability."
                            })
                            decode(JSONObject(it.body!!.string()))
                        }
                    })
                }
            })
        }
    }
}
