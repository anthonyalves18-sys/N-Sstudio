package org.paw.app.ui

import android.content.Context
import android.media.MediaPlayer
import androidx.compose.runtime.*
import java.io.File
import kotlin.math.pow
import kotlinx.coroutines.*
import org.paw.app.*
import org.paw.app.model.*

internal class EngineerDesk(context:Context,val c:SongController,val scope:CoroutineScope) {
    private val appPrefs = AppPrefs.of(context)
    private val secret=Secret(context)
    private val prefs=context.getSharedPreferences("engineer-controls",Context.MODE_PRIVATE)
    private val store=EngineerStore(context,c.projectDir)
    var hasKey by mutableStateOf(secret.exists())
    var page by mutableIntStateOf(if(hasKey) 0 else 2)
    var code by mutableStateOf(prefs.getString("modelCode",null) ?: Model.entries.getOrNull(prefs.getInt("model",0))?.code ?: Model.Lite.code)
    var models by mutableStateOf((Model.entries.map {it.code}+code+prefs.getStringSet("models",emptySet()).orEmpty()).distinct())
    var thinking by mutableStateOf(prefs.getString("effort_"+code,Model.named(code).thinking ?: "Default")!!)
    val model get()=Model.named(code).copy(thinking=if(Model.supportsThinkingCode(code)) thinking.takeUnless {it=="Default"} else null)
    var checked by mutableStateOf(prefs.getBoolean("audio:"+code+thinking,false))

    // Configurable reliability settings: free-tier audio fallback, exponential backoff retries, and Files API reuse.
    var fallbackSetting by mutableStateOf(prefs.getString("fallbackModel",Model.FALLBACK_AUTO) ?: Model.FALLBACK_AUTO)
    var maxRetries by mutableIntStateOf(prefs.getInt("maxRetries",4).coerceIn(0,6))
    var useFilesApi by mutableStateOf(prefs.getBoolean("useFilesApi",true))
    var lastApiLogs by mutableStateOf<List<ApiAttemptLog>>(emptyList())
    var lastApiError by mutableStateOf("")

    fun fallbackOptions():List<Pair<String,String>> = buildList {
        add(Model.FALLBACK_AUTO to "Auto (free-tier audio chain)")
        add(Model.FALLBACK_OFF to "Off (primary model only)")
        for(m in models) {
            if(m!=code) add(m to m)
        }
    }

    fun chooseFallback(setting:String) {
        fallbackSetting=setting
        prefs.edit().putString("fallbackModel",setting).apply()
    }

    fun chooseMaxRetries(value:Int) {
        maxRetries=value.coerceIn(0,6)
        prefs.edit().putInt("maxRetries",maxRetries).apply()
    }

    fun toggleFilesApi() {
        useFilesApi=!useFilesApi
        prefs.edit().putBoolean("useFilesApi",useFilesApi).apply()
    }

    fun resolvedFallbacks():List<Model> {
        val discovered=prefs.getStringSet("models",emptySet()).orEmpty().toList()
        return Model.resolveFallbacks(model,fallbackSetting,discovered)
    }

    fun fallbackSummary():String {
        val chain=resolvedFallbacks()
        return when {
            fallbackSetting==Model.FALLBACK_OFF || chain.isEmpty() -> "Off"
            fallbackSetting==Model.FALLBACK_AUTO -> "Auto: "+chain.joinToString(" → ") { it.code }
            else -> chain.first().code
        }
    }

    fun chooseModel(id:String,level:String?=null) {
        code=id
        thinking=level ?: prefs.getString("effort_"+id,Model.named(id).thinking ?: "Default")!!
        checked=prefs.getBoolean("audio:"+code+thinking,false)
        if(fallbackSetting==id) {
            fallbackSetting=Model.FALLBACK_AUTO
            prefs.edit().putString("fallbackModel",fallbackSetting).apply()
        }
        prefs.edit().putString("modelCode",code).putString("effort_"+code,thinking).apply()
    }
    fun discover()=launchWork {
        progress="Checking available generation models…"
        val ids=Gemini(withContext(Dispatchers.IO){secret.read()},model,networkAllowed={ appPrefs.aiEnabled }).discover()
        models=(Model.entries.map {it.code}+listOf(code)+ids).distinct()
        prefs.edit().putStringSet("models",ids.toSet()).apply()
        progress=if(code in ids) "Found "+ids.size+" candidates. Test audio to check the selected model."
            else "Selected model was not listed for this key. Choose a candidate or retry."
    }
    var cap by mutableStateOf(prefs.getString("cap","0.50")!!)
    val requests=Int.MAX_VALUE
    var passes by mutableIntStateOf(prefs.getInt("passes",1))
    var task by mutableStateOf(Mission.Review)

    var pitchLock by mutableStateOf(true)
    var vocalEdit by mutableStateOf(prefs.getBoolean("vocalEditor",false))
    fun toggleVocalEdit() {
        vocalEdit=!vocalEdit
        prefs.edit().putBoolean("vocalEditor",vocalEdit).apply()
    }
    var focus by mutableStateOf(false)
    private val backingKey="backing_"+java.security.MessageDigest.getInstance("SHA-256")
        .digest(c.projectDir.absolutePath.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    val tracks get()=c.song.tracks.filter {it.kind==TRACK_AUDIO && it.clips.isNotEmpty()}
    val clips get()=tracks.flatMap {t-> t.clips.map {t.id to it.id}}
    var backing by mutableIntStateOf(run {
        val saved=prefs.getInt(backingKey,Int.MIN_VALUE)
        when {
            saved==-999 -> 0
            saved!=Int.MIN_VALUE -> tracks.indexOfFirst { it.id==saved }.let { if(it>=0) it+1 else if(tracks.size>1) 1 else 0 }
            else -> if(tracks.size>1) 1 else 0
        }
    })
    var first by mutableIntStateOf(0)
    var second by mutableIntStateOf(if(clips.size>=2) 1 else 0)
    var sessions by mutableStateOf(store.sessions())
    var report by mutableStateOf<Session?>(null)
    var progress by mutableStateOf("")
    var usage by mutableStateOf("")
    var busy by mutableStateOf(false)
    private var job:Job?=null
    private var player:MediaPlayer?=null
    var listening by mutableStateOf("")
    private var head=0
    var selected by mutableIntStateOf(0)
    private val project=backingKey.removePrefix("backing_")
    var instruction by mutableStateOf(prefs.getString(project+"direction","Intimate, dark, textured melodic alternative rock and shoegaze. Keep the voice expressive and distinctive.")!!)
    var revision by mutableIntStateOf(0)
    fun issue(r:Advice):String {
        val clip=report?.versions?.first()?.song?.track(r.track)?.clips?.find {it.id==r.clip}
        return project+r.identity(clip?.take.orEmpty())
    }
    fun state(r:Advice):String {
        @Suppress("UNUSED_VARIABLE") val currentRevision=revision
        val id=issue(r)
        if(prefs.getBoolean("dismissed"+id,false)) return "Dismissed"
        return prefs.getString(sessions.getOrNull(selected)?.name+id,"Pending")!!
    }
    fun mark(r:Advice,status:String) {
        val id=issue(r)
        prefs.edit().putBoolean("dismissed"+id,status=="Dismissed")
            .putString(sessions.getOrNull(selected)?.name+id,status).apply()
        revision++
    }
    fun preview(r:Advice):Pair<String,Song>? {
        val before=report?.versions?.first()?.song ?: return null
        val clip=c.song.track(r.track)?.clips?.find {it.id==r.clip} ?: return null
        return previewChange(c.song,before,r,c.catalog,c.pitchData(r.track,clip.take),vocalEdit)
    }
    fun applyOne(r:Advice,expected:Song) {
        stop()
        val next=preview(r)?.second
        if(next!=expected || !c.engineerIdle()) {progress="Stop playback and review the current track first.";return}
        c.approve(c.song,expected)
        mark(r,"Applied")
        progress="One change applied · Undo available. Listen before deciding."
    }
    fun totals()="Device · "+prefs.getInt("calls",0)+" HTTP attempts · "+prefs.getLong("tokens",0)+" API-reported tokens · priced calls only · est. USD %.4f".format(prefs.getFloat("usd",0f))
    fun maxSessionHttpAttempts():Int = maxOf(24,passes*8+8)
    fun maxPerCallHttpAttempts():Int = if(fallbackSetting==Model.FALLBACK_OFF) (1+maxRetries).coerceIn(1,7) else (maxRetries+2).coerceIn(4,8)
    fun limits():Limits? {
        val capAttempts=maxSessionHttpAttempts()
        if(cap.isBlank()) return Limits(model,requests,passes,Double.POSITIVE_INFINITY,capAttempts)
        val d=cap.replace(',','.').toDoubleOrNull() ?: return null
        if(!model.priced || d !in .001..100.0) return null
        return Limits(model,requests,passes,d,capAttempts)
    }
    fun rememberLimits() {
        if(limits()!=null) prefs.edit().putString("cap",cap)
            .putInt("passes",passes).apply()
    }
    fun key(value:String) {
        launchWork {
            withContext(Dispatchers.IO) {
                secret.save(value)
                store.clearUploadCache()
            }
            checked=false
            val edit=prefs.edit()
            prefs.all.keys.filter {it.startsWith("audio:")}.forEach {edit.remove(it)}
            edit.apply()
            hasKey=secret.exists()
            progress=if(hasKey) "Key saved on this device." else "Key removed."
        }
    }
    private fun formatExactError(e:EngineerError):String = buildString {
        if(e.modelCode.isNotBlank()) append("Model: ${e.modelCode}")
        if(e.httpCode!=null && e.httpCode>0) {
            if(isNotEmpty()) append(" · ")
            append("HTTP ${e.httpCode}")
            if(e.apiStatus.isNotBlank()) append(" ${e.apiStatus}")
        } else if(e.apiStatus.isNotBlank()) {
            if(isNotEmpty()) append(" · ")
            append(e.apiStatus)
        }
        val msg=e.apiMessage.ifBlank { e.safe }
        if(msg.isNotBlank()) {
            if(isNotEmpty()) append(" — ")
            append(msg)
        }
    }
    private fun launchWork(block:suspend ()->Unit) {
        if(busy || !appPrefs.aiEnabled) return
        stop()
        busy=true
        lastApiError=""
        progress="Preparing…"
        job=scope.launch {
            try {block()}
            catch(e:CancellationException) {progress="Cancelled. Already sent requests may be billed."}
            catch(e:EngineerError) {
                if(e.attempts.isNotEmpty() && lastApiLogs.isEmpty()) lastApiLogs=e.attempts
                lastApiError=formatExactError(e)
                progress=e.safe
            }
            catch(e:Exception) {
                val detail="${e.javaClass.simpleName}: ${e.message.orEmpty().take(160)}"
                lastApiError=detail
                progress="Stopped ($detail). Check key, storage, project and model response."
            }
            finally {busy=false}
        }
    }
    fun cancel() {progress="Cancelling after current render…";job?.cancel()}
    fun load(index:Int) {
        if(index !in sessions.indices) return
        launchWork {
            report=withContext(Dispatchers.IO) {store.read(sessions[index])}
            selected=index
            head=0
            progress=""
            lastApiError=""
            lastApiLogs=report?.apiLogs.orEmpty()
        }
    }
    private fun buildProvider(token:String,controls:Limits,enableFilesApi:Boolean):Gemini = Gemini(
        token=token,
        networkAllowed = { appPrefs.aiEnabled },
        model=controls.model,
        maxRetries=maxRetries,
        fallbackModels=resolvedFallbacks(),
        maxTotalAttemptsPerCall=maxPerCallHttpAttempts(),
        uploadCache=if(enableFilesApi) store.uploadCache() else null,
        usesFilesApi=enableFilesApi,
        onRetry={ n,waitMs,msg ->
            progress="Retry #$n in %.1fs · %s".format(waitMs/1000.0,msg.take(120))
        },
        onFallback={ from,to,why ->
            progress="$from unavailable (${why.take(80)}) · switching to fallback $to…"
        },
    )
    fun test(audio:Boolean) {
        val controls=limits() ?: return
        rememberLimits()
        launchWork {
            usage=""
            lastApiLogs=emptyList()
            val token=withContext(Dispatchers.IO){secret.read()}
            val provider=buildProvider(token,controls,enableFilesApi=false)
            val budget=Budget(controls,provider) {input,output,cost->
                prefs.edit().putLong("tokens",prefs.getLong("tokens",0)+input+output)
                    .putFloat("usd",prefs.getFloat("usd",0f)+cost.toFloat()).apply()
            }
            try {
                if(!audio) {
                    progress="Checking Gemini structured text…"
                    val ok=withContext(Dispatchers.IO) {
                        budget.call("Return ok true.",emptyList(),connectionSchema,"Text connection test").getBoolean("ok")
                    }
                    guard(ok,"Unexpected connection response.")
                    val via=if(budget.activeModelCode!=controls.model.code) " via fallback ${budget.activeModelCode}" else ""
                    progress="Connected$via · structured text verified. Run Test audio connection to verify WAV input and engineering schema."
                } else {
                    progress="Checking Gemini WAV audio & producer schema…"
                    val answer=withContext(Dispatchers.IO) {
                        val sound=Sound("Synthetic 440 Hz test tone (0.5 s mono 16 kHz WAV)",testToneWav())
                        val prompt="Audio diagnostic check. Confirm you received this synthetic 440 Hz test tone. Return verdict keep, empty edits array, empty regions array, and concise assessment/strategy/remaining text."
                        budget.call(prompt,listOf(sound),producerSchema,"Audio connection test")
                    }
                    val verdict=runCatching { answer.words("verdict") }.getOrDefault("")
                    guard(verdict in listOf("keep","accept","reject") &&
                        answer.optJSONArray("edits")!=null && answer.optJSONArray("regions")!=null,
                        "Audio test succeeded on HTTP, but returned an unexpected engineering schema shape.")
                    val note=answer.optionalWords("assessment","").take(120)
                    checked=true
                    prefs.edit().putBoolean("audio:"+code+thinking,true).apply()
                    val via=if(budget.activeModelCode!=controls.model.code) " via fallback ${budget.activeModelCode}" else ""
                    progress="Audio connected$via · WAV input and producer schema verified."+
                        if(note.isNotEmpty()) " ("+note+")" else ""
                }
            } finally {
                lastApiLogs=budget.requestLogs.toList()
                val attemptCount=budget.requestLogs.count { it.outcome!="deduplicated" }.coerceAtLeast(budget.count)
                prefs.edit().putInt("calls",prefs.getInt("calls",0)+attemptCount).apply()
                usage=budget.summary()+if(budget.reserved>0) " · last request usage unknown" else ""
            }
        }
    }
    fun run(recheck:Advice?=null) {
        val controls=limits() ?: return
        rememberLimits()
        val backingTrackId=tracks.getOrNull(backing-1)?.id
        prefs.edit().putInt(backingKey,backingTrackId ?: -999).apply()
        val kind=if(recheck!=null) Mission.Review else task
        val scopeRange=recheck?.let {Span(maxOf(0L,it.span.from-2*RATE),minOf(c.song.endFrame,it.span.until+2*RATE))}
        val before=report?.versions?.first()
        if(recheck!=null && (before?.file?.isFile!=true || before.song.track(recheck.track)?.clips!=c.song.track(recheck.track)?.clips ||
            scopeRange!!.until>before.song.endFrame || reviewRanges(scopeRange,tracks.size+1).size!=1)) {
            progress="Earlier print unavailable or clips changed. Review a timeline loop instead."
            return
        }
        prefs.edit().putString(project+"direction",instruction).apply()
        val brief=Brief(kind,instruction,backingTrackId,pitchLock,
            scopeRange ?: if(focus) Span(c.song.loopStart,c.song.loopEnd) else null,
            if(task==Mission.Compare) listOfNotNull(clips.getOrNull(first),clips.getOrNull(second)) else emptyList(),
            report?.let {session->session.regions.joinToString("\n") {state(it)+" "+it.span+" "+it.text.take(140)}}.orEmpty()+
                (recheck?.let {" Compare this issue: "+it.text} ?: ""),
            protectMelody=true,producer=kind==Mission.Review,comparePrint=if(recheck!=null) before?.file else null,
            allowVocalEditor=vocalEdit)
        launchWork {
            usage=""
            lastApiLogs=emptyList()
            val token=withContext(Dispatchers.IO){secret.read()}
            val provider=buildProvider(token,controls,enableFilesApi=useFilesApi)
            val budget=Budget(controls,provider,deduplicate=true) {input,output,cost->
                prefs.edit().putLong("tokens",prefs.getLong("tokens",0)+input+output)
                    .putFloat("usd",prefs.getFloat("usd",0f)+cost.toFloat()).apply()
            }
            try {
                val result=c.engineer(brief,budget,store) {progress=it}
                report=result
                head=0
                selected=0
                sessions=store.sessions()
                page=1
                val fallbackTag=if(budget.activeModelCode!=controls.model.code) " (fallback: ${budget.activeModelCode})" else ""
                progress=when {
                    result.notes.any {it.startsWith("Paused at")} -> result.notes.first {it.startsWith("Paused at")}
                    kind==Mission.Review -> "Recommendations only$fallbackTag · waiting for you"
                    result.notes.any { it.contains("Technical mastering failure") } -> "Stopped · technical mastering failure (see report)"
                    result.versions.first().song==result.versions.last().song && result.candidates.isNotEmpty() ->
                        "Complete$fallbackTag · original retained (${result.candidates.size} safe candidate(s) ready to audition)"
                    result.versions.first().song==result.versions.last().song -> "Complete$fallbackTag · original retained"
                    else -> "Complete$fallbackTag · changes in mixer"
                }
            } finally {
                lastApiLogs=budget.requestLogs.toList()
                val attemptCount=budget.requestLogs.count { it.outcome!="deduplicated" }.coerceAtLeast(budget.count)
                prefs.edit().putInt("calls",prefs.getInt("calls",0)+attemptCount).apply()
                usage=budget.summary()+if(budget.reserved>0) " · last request usage unknown" else ""
            }
        }
    }
    fun stop() {
        val p=player
        player=null
        if(p!=null) {
            runCatching {head=p.currentPosition}
            p.release()
        }
        listening=""
    }
    fun audition(v:Version) {
        val same=listening==v.name
        stop()
        if(same) return
        if(!c.engineerIdle() || !v.file.exists()) {progress="Stop transport or render a new session to listen.";return}
        runCatching {
            val all=report!!.versions+report!!.candidates
            val target=all.map { it.reading.lufs }.filter { it>-70.0 }.minOrNull() ?: v.reading.lufs
            check(target> -70)
            val gain=10.0.pow((target-v.reading.lufs)/20).toFloat().coerceIn(0f,1f)
            val p=MediaPlayer()
            player=p
            listening=v.name
            p.setDataSource(v.file.absolutePath)
            p.setVolume(gain,gain)
            p.setOnCompletionListener {if(player===it) {stop();head=0}}
            p.setOnErrorListener {mp,_,_->if(player===mp) stop();true}
            p.setOnPreparedListener {mp->
                if(player===mp) {
                    if(head in 1 until mp.duration) mp.seekTo(head)
                    mp.start()
                }
            }
            p.prepareAsync()
        }.onFailure {stop();progress="Could not preview this version."}
    }
    fun restore(v:Version) {
        stop()
        progress=try {c.recall(v);"Restored "+v.name+" · undo available"}
        catch(e:Exception) {"Stop transport and make sure the clips and plugins still match."}
    }
}
