package org.paw.app

import org.json.JSONArray
import org.json.JSONObject
import org.paw.app.model.*
import kotlin.math.*

internal enum class Mission(val label:String) {
    Inspect("Analyze Project"),Mix("AI Mix"),Master("AI Master"),Both("Mix & Master"),
    Review("Producer · recommendations only"),Compare("Compare Takes"),Refine("Refine Current Mix")
}
internal val categories=listOf("No adjustment necessary","Fixable through mixing","Potentially fixable through pitch correction",
    "Rerecording recommended","Rerecording strongly recommended")
internal val commands=listOf("gain","pan","add","remove","move","bypass","wet","set",
    "pitch_set","pitch_offset","pitch_adjust","pitch_clear","auto_set","auto_clear")
private val pitchOps=setOf("pitch_set","pitch_offset","pitch_adjust","pitch_clear")
private val noteIdRegex=Regex("^t(\\d+)_c(\\d+)_n(\\d+)$")

internal enum class VocalEditStatus(val label:String) {
    AppliedAndVerified("Applied and verified"),
    AppliedNotAudioVerified("Applied but not audio-verified"),
    SuggestedNotApplied("Suggested but not applied"),
    BlockedByPermission("Blocked by permission"),
    Failed("Failed"),
}

internal data class VocalEditRecord(
    val trackId:Int,
    val trackName:String,
    val clipId:Int,
    val startSec:Double,
    val endSec:Double,
    val originalPitch:String,
    val newPitch:String,
    val correctionType:String,
    val status:VocalEditStatus,
    val stateVerified:Boolean=false,
    val persistenceVerified:Boolean=false,
    val audioVerified:Boolean=false,
    val detail:String="",
) {
    internal fun toJson():JSONObject = obj(
        "trackId" to trackId,
        "trackName" to trackName,
        "clipId" to clipId,
        "startSec" to startSec,
        "endSec" to endSec,
        "originalPitch" to originalPitch,
        "newPitch" to newPitch,
        "correctionType" to correctionType,
        "status" to status.name,
        "stateVerified" to stateVerified,
        "persistenceVerified" to persistenceVerified,
        "audioVerified" to audioVerified,
        "detail" to detail,
    )
}

internal fun vocalEditRecordFromJson(o:JSONObject):VocalEditRecord = VocalEditRecord(
    trackId=o.optInt("trackId",-1),
    trackName=o.optString("trackName","Vocal"),
    clipId=o.optInt("clipId",-1),
    startSec=o.optDouble("startSec",0.0),
    endSec=o.optDouble("endSec",0.0),
    originalPitch=o.optString("originalPitch","Unknown"),
    newPitch=o.optString("newPitch","None"),
    correctionType=o.optString("correctionType","note_target"),
    status=runCatching { VocalEditStatus.valueOf(o.optString("status","Failed")) }.getOrDefault(VocalEditStatus.Failed),
    stateVerified=o.optBoolean("stateVerified",false),
    persistenceVerified=o.optBoolean("persistenceVerified",false),
    audioVerified=o.optBoolean("audioVerified",false),
    detail=o.optString("detail",""),
)

internal data class VocalEditExecution(
    val trackId:Int,
    val trackName:String,
    val clipId:Int,
    val take:String,
    val startSec:Double,
    val endSec:Double,
    val srcStart:Long,
    val srcEnd:Long,
    val originalPitch:String,
    val originalMidi:Double?,
    val originalDriftCents:Int?,
    val targetMidi:Float?,
    val newPitch:String,
    val correctionType:String,
    val region:PitchRegion?,
    val isClear:Boolean=false,
    val blocked:Boolean=false,
    val failed:Boolean=false,
    val detail:String="",
)

private class PermissionBlockedException(message:String):IllegalArgumentException(message)

private fun field(type:String)=obj("type" to type)
private fun choice(items:List<String>)=field("string").put("enum",JSONArray(items))
private fun record(vararg fields:Pair<String,JSONObject>)=obj("type" to "object",
    "properties" to JSONObject().apply {fields.forEach {put(it.first,it.second)}},
    "required" to JSONArray(fields.map {it.first}),"additionalProperties" to false)
internal val connectionSchema get()=record("ok" to field("boolean"))
internal val decisionSchema:JSONObject get() {
    val text=field("string")
    val int=field("integer")
    val number=field("number")
    val edit=record("op" to choice(commands),"track" to int,"slot" to int,"plugin" to text,
        "port" to int,"value" to number,"start" to number,"end" to number,"aux" to number,"reason" to text)
    val region=record("track" to int,"clip" to int,"start" to number,"end" to number,
        "issue" to text,"evidence" to text,"severity" to choice(listOf("low","medium","high")),
        "confidence" to number,"category" to choice(categories),"solution" to text,"advice" to text)
    // Omit maxItems in responseJsonSchema: Gemini duplicates the item grammar once per counted
    // slot, which exceeds its serving state limit (HTTP 400) for complex item objects.
    // Array size ceilings (32 edits, 30 regions) are enforced in prompt guidance and locally.
    return record("assessment" to text,"strategy" to text,"remaining" to text,
        "verdict" to choice(listOf("keep","accept","reject")),
        "edits" to field("array").put("items",edit),
        "regions" to field("array").put("items",region))
}
internal fun JSONObject.num(key:String):Double {
    val d=(get(key) as Number).toDouble()
    require(d.isFinite()) { "Field '$key' must be finite." }
    return d
}
internal fun JSONObject.optNum(key:String,fallback:Double=0.0):Double {
    if(!has(key)) return fallback
    val d=(get(key) as Number).toDouble()
    require(d.isFinite()) { "Field '$key' must be finite." }
    return d
}
internal fun JSONObject.int(key:String):Int=num(key).let {
    require(it==it.toInt().toDouble()) { "Field '$key' must be an integer." }
    it.toInt()
}
internal fun JSONObject.words(key:String):String=(get(key) as String).trim().take(3000).also {
    require(it.isNotEmpty()) { "Field '$key' must not be blank." }
}
internal fun JSONObject.optionalWords(key:String,fallback:String):String=(opt(key) as? String)?.trim()?.take(3000)?.ifEmpty { fallback } ?: fallback
internal data class Advice(val track:Int,val clip:Int,val span:Span,val priority:Int,val text:String,
    val topic:String="Review",val action:String="manual",val amount:Double=0.0,val slot:Int=0,val port:Int=0)

internal val producerSchema:JSONObject get() {
    val schema=decisionSchema
    // The producer never requests executable commands. Keep its grammar small.
    schema.getJSONObject("properties").getJSONObject("edits").put("items",field("string"))
    val item=schema.getJSONObject("properties").getJSONObject("regions").getJSONObject("items")
    val extra=mapOf("topic" to choice(topics),"action" to choice(listOf("manual","cents","ride","gain","set")),
        "amount" to field("number"),"slot" to field("integer"),"port" to field("integer"))
    extra.forEach { (key,value) ->
        item.getJSONObject("properties").put(key,value)
        item.getJSONArray("required").put(key)
    }
    return schema
}
internal fun advice(s:Song,j:JSONObject,heard:Map<Int,List<Span>>):Advice? {
    val id=j.int("track")
    val clip=s.track(id)?.clips?.find {it.id==j.int("clip") && !it.isPattern} ?: return null
    val a=(j.num("start")*RATE).roundToLong()
    val b=(j.num("end")*RATE).roundToLong()
    if(a<clip.start || b>clip.end || a>=b || heard[id]?.any {it.covers(a,b)}!=true) return null
    val cat=categories.indexOf(j.words("category"))
    val confidence=j.num("confidence")
    require(cat>=0 && confidence in 0.0..1.0)
    val details=listOf("issue","evidence","solution","advice").joinToString("\n") {it+" · "+j.words(it)}
    if(j.has("topic")) {
        val severity=j.words("severity")
        val rank=listOf("low","medium","high").indexOf(severity)
        require(rank>=0 && j.words("topic") in topics)
        val body=j.words("issue")+"\n"+j.words("evidence")+"\nTry · "+j.words("solution")+"\nListen for · "+j.words("advice")+
            "\n"+categories[cat]+" · "+severity+" priority · "+(100*confidence).roundToInt()+"% confidence"
        return Advice(id,clip.id,Span(a,b),rank,body,j.words("topic"),j.words("action"),j.num("amount"),j.int("slot"),j.int("port"))
    }
    return Advice(id,clip.id,Span(a,b),cat,categories[cat]+" · "+j.words("severity")+" · "+(100*confidence).roundToInt()+"% confidence\n"+details)
}

private fun clipHasOverlappingSharedTake(track:Track,clip:Clip):Boolean {
    val cEnd=clip.srcStart+clip.length
    return track.clips.any { other ->
        !other.isPattern && other.id!=clip.id && other.take==clip.take &&
            other.srcStart<cEnd && (other.srcStart+other.length)>clip.srcStart
    }
}

private fun pluginPurpose(id:String):String = when(id) {
    TUNE -> "Global AutoPitch settings (Key, Scale, Strength, Retune, Humanize, Tolerance, Formants, Formant Shift) AND host for individual Melodyne-style Vocal Editor note regions (pitch_set, pitch_offset, pitch_adjust, pitch_clear)."
    "builtin:nos_eq7" -> "7-band parametric EQ for static tonal shaping (HPF rumble cut, broad warmth/presence shelves, fixed cuts). MUST configure bands with 'set' after adding."
    "builtin:paw_eq3" -> "Simple 3-band EQ (Low, Mid, High). MUST configure gains with 'set' after adding."
    "builtin:nos_dyneq" -> "Dynamic EQ: attenuates or boosts a frequency only when its momentary energy exceeds Threshold (ideal for nasal 800-1400 Hz, boxy 250-500 Hz, or harsh 2.5-5 kHz peaks). MUST set Max Gain != 0."
    "builtin:nos_soothe" -> "Adaptive Spectral Resonance Suppressor: dynamically tames harsh/whistling/nasal narrowband resonances relative to local spectral neighborhood while preserving vocal warmth."
    "builtin:nos_air" -> "Harmonic Exciter (Fresh Air-style): adds 2x-oversampled Mid Air and High Air harmonic sheen with automatic sibilance guard and loudness compensation."
    "builtin:nos_doubler" -> "Stereo Vocal Doubler: creates lush asymmetric-delay stereo vocal width with subtle micro-detune while keeping low-end and consonants mono-safe. Ideal for choruses or automated builds."
    "builtin:nos_formant" -> "Zero-latency Formant Shifter: shifts perceived vocal-tract resonance darker/fuller (negative st) or lighter/intimate (positive st) without changing musical pitch. MUST set Shift or Warmth != 0."
    "builtin:nos_mbcomp" -> "3-band Linkwitz-Riley Multiband Dynamics: independently controls low-mid buildup, upper-mid harshness, and inconsistent vocal brightness."
    "builtin:nos_ess" -> "De-esser: tames sharp sibilant 's'/'t' bursts (4-10 kHz)."
    "builtin:nos_sat" -> "Antialiased Saturation: adds rich harmonic texture, warmth, and density to intimate/alt-rock vocals."
    "builtin:paw_comp" -> "Broadband Compressor: evens vocal dynamics and adds upfront intimacy."
    "builtin:paw_delay" -> "Stereo Delay: adds depth, rhythmic space, and phrase-end atmosphere (can automate wet)."
    "builtin:paw_reverb" -> "Stereo Reverb: adds lush dark/shoegaze room/hall space (can automate wet)."
    "builtin:paw_chorus" -> "Stereo Chorus: lush modulated shimmer (use sparingly unless shoegaze texture is desired)."
    "builtin:paw_gate" -> "Noise Gate: cleans room noise between vocal phrases."
    "builtin:paw_limiter" -> "Peak Limiter: transparent ceiling protection on master (Threshold == Ceiling for zero makeup boost)."
    "builtin:paw_filter" -> "Resonant LP/HP Filter: creative lo-fi or smooth high-cut/low-cut shaping."
    else -> "Built-in audio effect."
}

internal fun trackInfo(
    t:Track,
    role:String=if(t.id==MASTER_TRACK_ID) "master" else "vocal",
    editable:Boolean=true,
    pitchLocked:Boolean=true,
    catalog:List<PluginInfo> = emptyList(),
    vocalEditorAllowed:Boolean=!pitchLocked,
    manualRegions:List<PitchRegion> = emptyList(),
)=obj("id" to t.id,"name" to t.name,"role" to role,"editableInThisStage" to editable,
    "gain" to t.gain.toDouble(),"pan" to t.pan.toDouble(),
    "mute" to t.mute,"solo" to t.solo,
    "autoPitchLocked" to (pitchLocked && t.effects.any {it.pluginId==TUNE}),
    "tuneLocked" to (pitchLocked && t.effects.any {it.pluginId==TUNE}),
    "vocalEditorAllowed" to (vocalEditorAllowed && t.id!=MASTER_TRACK_ID && t.kind==TRACK_AUDIO),
    "effects" to JSONArray(t.effects.mapIndexed { i, fx ->
        val info=catalog.find {it.id==fx.pluginId}
        val lockedFx=fx.pluginId==TUNE && pitchLocked
        fx.toJson().put("slot",i).put("locked",lockedFx).apply {
            if(info!=null) {
                put("name",info.name)
                val isEq7=info.id=="builtin:nos_eq7" && info.ports.size==35
                put("params",JSONArray(info.ports.mapIndexed { idx, p ->
                    val pname=if(isEq7) "B${idx/5+1} "+p.name else p.name
                    val lockedPort=lockedFx || (fx.pluginId==TUNE && idx<2)
                    obj("index" to idx,"name" to pname,"value" to (fx.values.getOrNull(idx) ?: p.def).toDouble(),
                        "min" to p.min.toDouble(),"max" to p.max.toDouble(),"locked" to lockedPort)
                }))
            }
        }
    }),
    "pitchRegions" to JSONArray(t.pitchRegions.mapIndexed { idx, r ->
        val clip=t.clips.firstOrNull { !it.isPattern && it.take==r.take && r.start>=it.srcStart && r.end<=it.srcStart+it.length }
        val isManual=manualRegions.any { it.take==r.take && it.start==r.start && it.end==r.end }
        obj("regionIndex" to idx,"take" to r.take,"srcStart" to r.start,"srcEnd" to r.end,
            "midi" to r.midi.toDouble(),"note" to formatMidiName(r.midi.toDouble()),
            "strength" to r.strength,"smoothMs" to r.smoothMs,
            "origin" to if(isManual) "manual_existing" else "ai_session").apply {
            if(clip!=null) {
                put("clip",clip.id)
                put("startSec",(clip.start+(r.start-clip.srcStart)).toDouble()/RATE)
                put("endSec",(clip.start+(r.end-clip.srcStart)).toDouble()/RATE)
            }
        }
    }),
    "automation" to JSONArray(t.automation.filter { it.points.isNotEmpty() }.map { lane ->
        val targetName=when(lane.kind) {
            AUTO_GAIN -> "gain"
            AUTO_PAN -> "pan"
            AUTO_FX_WET -> "fx[${lane.slot}].wet"
            else -> "fx[${lane.slot}].port[${lane.port}]"
        }
        obj("target" to targetName,"slot" to lane.slot,"port" to lane.port,
            "points" to JSONArray(lane.points.map { obj("sec" to it.frame.toDouble()/RATE,"value" to it.value.toDouble()) }))
    }),
    "clips" to JSONArray(t.clips.filterNot {it.isPattern}.map { obj("id" to it.id,"take" to it.take,
        "start" to it.start.toDouble()/RATE,"end" to it.end.toDouble()/RATE,
        "sourceStart" to it.srcStart.toDouble()/RATE,
        "fadeIn" to it.fadeIn.toDouble()/RATE,"fadeOut" to it.fadeOut.toDouble()/RATE,
        "sharedTakeOverlap" to clipHasOverlappingSharedTake(t,it)) }))

internal fun catalogInfo(
    catalog:List<PluginInfo>,
    pitchLocked:Boolean=true,
    vocalEditorAllowed:Boolean=!pitchLocked,
)=JSONArray(catalog.map { p ->
    val isEq7=p.id=="builtin:nos_eq7" && p.ports.size==35
    val isTune=p.id==TUNE
    val allowed=when {
        isTune -> buildList {
            if(!pitchLocked) addAll(listOf("set","wet","bypass"))
            if(vocalEditorAllowed) addAll(listOf("pitch_set","pitch_offset","pitch_adjust","pitch_clear"))
        }
        else -> listOf("add","remove","move","set","wet","bypass","auto_set","auto_clear")
    }
    obj("id" to p.id,"name" to p.name,"purpose" to pluginPurpose(p.id),"allowedOps" to JSONArray(allowed),"ports" to JSONArray(p.ports.mapIndexed { idx, v ->
        val label=if(isEq7) {
            val band=idx/5+1
            val suffix=if(idx%5==1) " (0=Peak 1=LowShelf 2=HighShelf 3=HP 4=LP)" else ""
            "B$band "+v.name+suffix
        } else v.name
        val lockedPort=isTune && (pitchLocked || idx<2)
        obj("index" to idx,"name" to label,"min" to v.min.toDouble(),"max" to v.max.toDouble(),"default" to v.def.toDouble(),
            "integer" to v.integer,"toggle" to v.toggled,"locked" to lockedPort)
    })).apply {
        if(isTune) {
            val noteText=when {
                pitchLocked && vocalEditorAllowed ->
                    "Global AutoPitch settings (ports 0..7, wet, bypass) are LOCKED; do not edit them. Individual Vocal Editor note edits (pitch_set, pitch_offset, pitch_adjust, pitch_clear) ARE AUTHORIZED and execute without altering Global AutoPitch."
                !pitchLocked && vocalEditorAllowed ->
                    "Global AutoPitch (ports 2..7, wet, bypass on slot 0; Key/Scale ports 0..1 locked) AND individual Vocal Editor note edits (pitch_set, pitch_offset, pitch_adjust, pitch_clear) are both authorized."
                !pitchLocked && !vocalEditorAllowed ->
                    "Global AutoPitch (ports 2..7, wet, bypass on slot 0) is unlocked, but individual Vocal Editor note edits (pitch_set/pitch_offset/pitch_adjust/pitch_clear) are DISABLED."
                else ->
                    "Both Global AutoPitch and Vocal Editor note edits are locked/disabled; do not emit tuning or pitch_* edits."
            }
            put("note",noteText)
        }
    }
})

internal data class Proposal(val song:Song,val details:List<String>)
internal data class ValidationOutcome(
    val song:Song,
    val applied:List<String>,
    val rejected:List<String>,
    val rolledBack:List<String>,
    val vocalExecutions:List<VocalEditExecution> = emptyList(),
)

private val requiredEditKeys=setOf("op","track","plugin","slot","port","value","reason")
private val allowedEditKeys=requiredEditKeys+setOf("start","end","aux")
private val flatDefaultPluginIds=setOf("builtin:nos_eq7","builtin:paw_eq3","builtin:nos_dyneq","builtin:nos_formant")

private fun resolveAutoTarget(
    t:Track,
    plugin:String,
    slot:Int,
    port:Int,
    catalog:List<PluginInfo>,
):Triple<Int,Int,Int> = when(plugin) {
    "gain" -> Triple(AUTO_GAIN,-1,-1)
    "pan" -> Triple(AUTO_PAN,-1,-1)
    "wet" -> {
        require(slot in t.effects.indices) { "Automation wet slot $slot out of bounds (size ${t.effects.size})." }
        require(t.effects[slot].pluginId!=TUNE) { "Cannot automate offline Vocal Tune." }
        Triple(AUTO_FX_WET,slot,-1)
    }
    else -> {
        require(slot in t.effects.indices) { "Automation slot $slot out of bounds (size ${t.effects.size})." }
        val fx=t.effects[slot]
        require(fx.pluginId==plugin) { "Automation slot $slot holds '${fx.pluginId}', not '$plugin'." }
        require(plugin!=TUNE) { "Cannot automate offline Vocal Tune." }
        if(port==-1) Triple(AUTO_FX_WET,slot,-1)
        else {
            val info=catalog.singleOrNull { it.id==plugin && it.isBuiltin }
                ?: throw IllegalArgumentException("Unknown builtin plugin '$plugin' for automation.")
            require(port in info.ports.indices) { "Automation port $port out of bounds for '$plugin'." }
            Triple(AUTO_FX_PARAM,slot,port)
        }
    }
}

private fun overlapFrames(a1:Long,b1:Long,a2:Long,b2:Long):Long = (minOf(b1,b2)-maxOf(a1,a2)).coerceAtLeast(0L)

private fun findMatchingNote(
    notes:List<DetectedNote>,
    trackId:Int,
    clipId:Int,
    startSec:Double,
    endSec:Double,
    pluginField:String,
):DetectedNote? {
    val trimmed=pluginField.trim()
    if(noteIdRegex.matches(trimmed)) {
        val hit=notes.find { it.noteId==trimmed }
            ?: throw IllegalArgumentException("Unknown note reference '$trimmed' on track $trackId clip $clipId.")
        require(hit.trackId==trackId && hit.clipId==clipId) {
            "Note reference '$trimmed' belongs to track ${hit.trackId} clip ${hit.clipId}, not track $trackId clip $clipId."
        }
        val overlap=minOf(endSec,hit.endSec)-maxOf(startSec,hit.startSec)
        require(overlap>=0.01) {
            "Range [%.2f, %.2f) s does not overlap note '$trimmed' [%.2f, %.2f) s."
                .format(startSec,endSec,hit.startSec,hit.endSec)
        }
        return hit
    }
    return notes.filter { it.trackId==trackId && it.clipId==clipId }
        .maxByOrNull { minOf(endSec,it.endSec)-maxOf(startSec,it.startSec) }
        ?.takeIf { minOf(endSec,it.endSec)-maxOf(startSec,it.startSec)>=0.01 }
}

private fun inferCorrectionType(op:String,pluginField:String,matchedNote:DetectedNote?):String {
    val p=pluginField.trim().lowercase()
    return when {
        op=="pitch_clear" -> "pitch_clear"
        op=="pitch_adjust" -> "boundary_adjust"
        op=="pitch_offset" -> if("drift" in p || (matchedNote!=null && abs(matchedNote.driftCents)>=30)) "drift_correction" else "pitch_offset"
        "drift" in p -> "drift_correction"
        "offset" in p -> "pitch_offset"
        "boundary" in p -> "boundary_adjust"
        matchedNote!=null && abs(matchedNote.driftCents)>=30 && abs(matchedNote.errorCents)<25 -> "drift_correction"
        else -> "note_target"
    }
}

private fun ensureVocalEditorHost(
    song:Song,
    t:Track,
    chain:MutableList<Effect>,
    auto:List<AutoLane>,
    catalog:List<PluginInfo>,
    autoPitchLocked:Boolean,
):List<AutoLane> {
    val existing=chain.firstOrNull()?.takeIf { it.pluginId==TUNE }
    if(existing!=null) {
        if(existing.bypass || existing.mix<=0f) {
            val why=if(autoPitchLocked)
                "Vocal Tune at slot 0 is bypassed or 0% wet while Global AutoPitch is locked; cannot enable it silently. Unbypass Vocal Tune or unlock Global AutoPitch."
            else
                "Vocal Tune at slot 0 is bypassed or 0% wet; enable Vocal Tune with nonzero wet mix before applying Vocal Editor note edits."
            if(autoPitchLocked) throw PermissionBlockedException(why)
            throw IllegalArgumentException(why)
        }
        return auto
    }
    // Insert a strictly neutral Vocal Editor host (0% global AutoPitch strength, 0 st formant shift)
    // so only explicit PitchRegions are processed and untouched notes pass through bit-exact dry.
    require(catalog.any { it.id==TUNE } && chain.size<12) {
        "Track ${t.id} has no Vocal Tune host and cannot insert one (missing plugin or chain full)."
    }
    val neutralValues=listOf(
        song.projectKey.toFloat(),
        song.projectScale.toFloat(),
        0f, // 0% global AutoPitch strength -> zero global auto-tuning
        45f,
        40f,
        8f,
        1f,
        0f, // 0 st formant shift
    )
    chain.add(0,Effect(TUNE,neutralValues,bypass=false,mix=1f))
    return auto.shiftSlotsOnInsert(0)
}

private fun cleanPitchRegions(regions:List<PitchRegion>):List<PitchRegion> =
    regions.filter { it.end-it.start>=RATE/50L }.sortedWith(compareBy({it.take},{it.start}))

private data class SingleEditResult(
    val song:Song,
    val detail:String?,
    val vocalExec:VocalEditExecution?=null,
)

private fun applySingleEdit(
    song:Song,
    e:JSONObject,
    catalog:List<PluginInfo>,
    master:Boolean,
    locked:Boolean,
    allowVocalEditor:Boolean=!locked,
    manualBaseline:Map<Int,List<PitchRegion>> = emptyMap(),
    detectedNotes:Map<Int,List<DetectedNote>> = emptyMap(),
):SingleEditResult {
    val keys=e.keys().asSequence().toSet()
    require(keys.containsAll(requiredEditKeys) && allowedEditKeys.containsAll(keys)) { "Unexpected edit keys." }
    val op=e.words("op")
    val id=e.int("track")
    require((id==MASTER_TRACK_ID)==master) {
        if(master) "Master stage only allows track -1 (got track $id)."
        else "Mix stage only allows audio tracks, never master -1."
    }
    val t=requireNotNull(song.track(id)) { "Unknown track $id." }
    require(t.kind==TRACK_AUDIO) { "Track $id is not an audio track." }
    val chain=t.effects.toMutableList()
    var auto=t.automation
    val slot=e.int("slot")
    val port=e.int("port")
    val v=e.num("value").toFloat()
    require(v.isFinite()) { "Non-finite value for $op." }
    val startSec=e.optNum("start",0.0)
    val endSec=e.optNum("end",0.0)
    val auxVal=e.optNum("aux",0.0)
    val plugin=e.get("plugin") as String
    val reason=e.optionalWords("reason","Adjustment")
    val prefix=t.name+" #"+id+" · "
    var label=""
    var vocalExec:VocalEditExecution?=null
    val next=when(op) {
        "gain" -> {
            require(v in .001f..3.98f && t.gain>0f && v/t.gain in .25f..2f) { "Gain $v out of safe step range (0.25x..2x from ${t.gain}, max 3.98)." }
            label="gain "+t.gain+" → "+v
            t.copy(gain=v)
        }
        "pan" -> {
            require(v in -1f..1f) { "Pan $v out of range [-1, 1]." }
            label="pan "+t.pan+" → "+v
            t.copy(pan=v)
        }
        "pitch_set","pitch_offset","pitch_adjust" -> {
            require(!master) { "Vocal Editor edits are not allowed on master -1." }
            if(!allowVocalEditor) {
                throw PermissionBlockedException("Vocal Editor note edits are disabled by permission; enable 'Allow AI Vocal Editor note edits' to run '$op'.")
            }
            val clip=t.clips.find { !it.isPattern && it.id==slot }
                ?: throw IllegalArgumentException("Unknown audio clip $slot on track $id for $op.")
            val tlA=(startSec*RATE).roundToLong()
            val tlB=(endSec*RATE).roundToLong()
            require(tlA>=clip.start && tlB<=clip.end && tlB-tlA>=RATE/50L) {
                "$op range [%.2f, %.2f) s must lie inside clip $slot [%.2f, %.2f) s and be >= 20 ms."
                    .format(startSec,endSec,clip.start.toDouble()/RATE,clip.end.toDouble()/RATE)
            }
            val srcA=clip.srcStart+(tlA-clip.start)
            val srcB=clip.srcStart+(tlB-clip.start)
            val collidingClip=t.clips.find { other ->
                !other.isPattern && other.id!=clip.id && other.take==clip.take &&
                    other.srcStart<srcB && (other.srcStart+other.length)>srcA
            }
            require(collidingClip==null) {
                "$op on clip $slot overlaps shared take '${clip.take}' source frames used by clip ${collidingClip!!.id}; skipped to avoid altering unrelated occurrences."
            }
            val trackNotes=detectedNotes[id].orEmpty()
            val matchedNote=findMatchingNote(trackNotes,id,slot,startSec,endSec,plugin)
            val manualList=manualBaseline[id].orEmpty()
            val overlappingManual=manualList.firstOrNull {
                it.take==clip.take && overlapFrames(it.start,it.end,srcA,srcB)>=RATE/50L
            }
            val overlappingExisting=t.pitchRegions.filter {
                it.take==clip.take && overlapFrames(it.start,it.end,srcA,srcB)>=RATE/50L
            }
            if(op!="pitch_adjust" && overlappingManual!=null) {
                throw IllegalArgumentException(
                    "$op on clip $slot [%.2f, %.2f) s conflicts with an existing manual Vocal Editor edit (%s); use 'pitch_adjust' to explicitly modify it."
                        .format(startSec,endSec,formatMidiName(overlappingManual.midi.toDouble()))
                )
            }
            if(op=="pitch_adjust") {
                val nearExisting=overlappingExisting.ifEmpty {
                    t.pitchRegions.filter { it.take==clip.take && it.start<=srcB+RATE/10L && it.end>=srcA-RATE/10L }
                }
                require(nearExisting.isNotEmpty()) {
                    "pitch_adjust found no existing Vocal Editor region near clip $slot [%.2f, %.2f) s; use 'pitch_set' to create a new edit.".format(startSec,endSec)
                }
            }
            require(port in 0..100) { "$op strength (port=$port) out of range [0, 100]." }
            val smooth=(if(auxVal<=0.0) 70 else auxVal.roundToInt())
            require(smooth in 10..350) { "$op smoothMs (aux=$smooth) out of range [10, 350]." }
            val targetMidi:Float=when(op) {
                "pitch_offset" -> {
                    require(v in -6f..6f && abs(v)>=0.05f) {
                        "pitch_offset value $v st must be in [-6, 6] st with |offset| >= 0.05 st."
                    }
                    // Anchor relative offsets to the ORIGINAL dry detected note pitch so repeated
                    // calls never accumulate double shifts on top of prior AI edits.
                    val anchorMidi=matchedNote?.medianMidi
                        ?: throw IllegalArgumentException("pitch_offset requires a detected voiced note in clip $slot [%.2f, %.2f) s; provide a valid noteId or use pitch_set with an explicit MIDI target.".format(startSec,endSec))
                    (anchorMidi+v.toDouble()).toFloat().coerceIn(24f,96f)
                }
                else -> {
                    require(v in 24f..96f) { "$op MIDI target $v out of range [24, 96]." }
                    v
                }
            }
            // Idempotency / anti-accumulation check against existing AI regions on the same segment.
            val sameExisting=t.pitchRegions.firstOrNull { old ->
                if(old.take!=clip.take) return@firstOrNull false
                val ov=overlapFrames(old.start,old.end,srcA,srcB)
                val maxLen=maxOf(old.end-old.start,srcB-srcA).coerceAtLeast(1L)
                val nearEdges=abs(old.start-srcA)<=RATE*3L/100L && abs(old.end-srcB)<=RATE*3L/100L
                ov.toDouble()/maxLen.toDouble()>=0.75 || nearEdges
            }
            if(sameExisting!=null &&
                abs(sameExisting.midi-targetMidi)<=0.05f &&
                abs(sameExisting.strength-port)<=2 &&
                abs(sameExisting.smoothMs-smooth)<=10 &&
                abs(sameExisting.start-srcA)<=RATE*3L/100L &&
                abs(sameExisting.end-srcB)<=RATE*3L/100L) {
                return SingleEditResult(song,null,null)
            }
            auto=ensureVocalEditorHost(song,t,chain,auto,catalog,locked)
            val region=PitchRegion(clip.take,srcA,srcB,targetMidi,port,smooth)
            val baseRegions=when {
                op=="pitch_adjust" -> {
                    val replaceTargets=overlappingExisting.ifEmpty {
                        t.pitchRegions.filter { it.take==clip.take && it.start<=srcB+RATE/10L && it.end>=srcA-RATE/10L }
                    }.toSet()
                    t.pitchRegions.filterNot { it in replaceTargets }
                }
                sameExisting!=null && sameExisting !in manualList ->
                    t.pitchRegions.filterNot { it==sameExisting }
                else -> t.pitchRegions
            }
            val updatedRegions=cleanPitchRegions(baseRegions.overlay(region))
            val corrType=inferCorrectionType(op,plugin,matchedNote)
            val origDesc=when {
                matchedNote!=null -> {
                    val driftTag=if(abs(matchedNote.driftCents)>=25) ", drift %+d ct".format(matchedNote.driftCents) else ""
                    "${formatMidiName(matchedNote.medianMidi)}$driftTag"
                }
                overlappingExisting.isNotEmpty() -> "Existing ${formatMidiName(overlappingExisting.first().midi.toDouble())}"
                else -> "Measured clip audio"
            }
            val newDesc="${formatMidiName(targetMidi.toDouble())} (MIDI %.2f, %d%%, %d ms)".format(targetMidi,port,smooth)
            val offsetTag=if(op=="pitch_offset") " [%+.2f st]".format(v) else ""
            label="Vocal Editor ($corrType) clip $slot [%.2f, %.2f) s: %s → %s%s"
                .format(startSec,endSec,origDesc,newDesc,offsetTag)
            vocalExec=VocalEditExecution(
                trackId=id,
                trackName=t.name,
                clipId=slot,
                take=clip.take,
                startSec=startSec,
                endSec=endSec,
                srcStart=srcA,
                srcEnd=srcB,
                originalPitch=origDesc,
                originalMidi=matchedNote?.medianMidi,
                originalDriftCents=matchedNote?.driftCents,
                targetMidi=targetMidi,
                newPitch=newDesc,
                correctionType=corrType,
                region=region,
                detail=reason,
            )
            t.copy(effects=chain,automation=auto,pitchRegions=updatedRegions)
        }
        "pitch_clear" -> {
            require(!master) { "Vocal Editor edits are not allowed on master -1." }
            if(!allowVocalEditor) {
                throw PermissionBlockedException("Vocal Editor note edits are disabled by permission; enable 'Allow AI Vocal Editor note edits' to run 'pitch_clear'.")
            }
            val clip=t.clips.find { !it.isPattern && it.id==slot }
                ?: throw IllegalArgumentException("Unknown audio clip $slot on track $id for pitch_clear.")
            val tlA=(startSec*RATE).roundToLong()
            val tlB=(endSec*RATE).roundToLong()
            require(tlA>=clip.start && tlB<=clip.end && tlB>tlA) {
                "pitch_clear range [%.2f, %.2f) s must lie inside clip $slot [%.2f, %.2f) s."
                    .format(startSec,endSec,clip.start.toDouble()/RATE,clip.end.toDouble()/RATE)
            }
            val srcA=clip.srcStart+(tlA-clip.start)
            val srcB=clip.srcStart+(tlB-clip.start)
            val removed=t.pitchRegions.filter { it.take==clip.take && overlapFrames(it.start,it.end,srcA,srcB)>0L }
            val kept=cleanPitchRegions(buildList {
                for(old in t.pitchRegions) {
                    if(old.take!=clip.take || old.end<=srcA || old.start>=srcB) add(old)
                    else {
                        if(old.start<srcA) add(old.copy(end=srcA))
                        if(old.end>srcB) add(old.copy(start=srcB))
                    }
                }
            })
            if(kept==t.pitchRegions) return SingleEditResult(song,null,null)
            val prevDesc=removed.firstOrNull()?.let { formatMidiName(it.midi.toDouble()) } ?: "Edited region"
            label="Vocal Editor clear clip $slot [%.2f, %.2f) s".format(startSec,endSec)
            vocalExec=VocalEditExecution(
                trackId=id,
                trackName=t.name,
                clipId=slot,
                take=clip.take,
                startSec=startSec,
                endSec=endSec,
                srcStart=srcA,
                srcEnd=srcB,
                originalPitch=prevDesc,
                originalMidi=removed.firstOrNull()?.midi?.toDouble(),
                originalDriftCents=null,
                targetMidi=null,
                newPitch="Restored original pitch",
                correctionType="pitch_clear",
                region=null,
                isClear=true,
                detail=reason,
            )
            t.copy(pitchRegions=kept)
        }
        "auto_set" -> {
            val (kind,targetSlot,targetPort)=resolveAutoTarget(t,plugin,slot,port,catalog)
            val maxSec=maxOf(1.0,song.endFrame.toDouble()/RATE+1.0)
            require(startSec in 0.0..maxSec) { "Automation time %.2f s out of song range [0, %.2f].".format(startSec,maxSec) }
            when(kind) {
                AUTO_GAIN -> require(v in 0f..3.98f) { "Automated gain $v out of range [0, 3.98]." }
                AUTO_PAN -> require(v in -1f..1f) { "Automated pan $v out of range [-1, 1]." }
                AUTO_FX_WET -> require(v in 0f..1f) { "Automated wet $v out of range [0, 1]." }
                AUTO_FX_PARAM -> {
                    val info=catalog.single { it.id==plugin && it.isBuiltin }
                    val pi=info.ports[targetPort]
                    require(v in pi.min..pi.max) { "Automated ${pi.name} value $v out of range [${pi.min}, ${pi.max}]." }
                    require(!pi.integer || v%1f==0f) { "Automated ${pi.name} requires integer value." }
                    require(!pi.toggled || v==0f || v==1f) { "Automated ${pi.name} requires 0 or 1." }
                }
            }
            val frame=(startSec*RATE).roundToLong()
            val targetDesc=when(kind) {
                AUTO_GAIN -> "gain"
                AUTO_PAN -> "pan"
                AUTO_FX_WET -> "${t.effects[targetSlot].pluginId}[$targetSlot].wet"
                else -> "${plugin}[$targetSlot].port[$targetPort]"
            }
            label="Automation $targetDesc @ %.2f s → %.3f".format(startSec,v)
            t.copy(automation=auto.upsertAutoPoint(kind,targetSlot,targetPort,frame,v))
        }
        "auto_clear" -> {
            val (kind,targetSlot,targetPort)=resolveAutoTarget(t,plugin,slot,port,catalog)
            val fromF=if(endSec>startSec) (startSec*RATE).roundToLong().coerceAtLeast(0L) else 0L
            val untilF=if(endSec>startSec) (endSec*RATE).roundToLong() else Long.MAX_VALUE
            label="Automation clear $plugin[$targetSlot] [%.2f, %.2f] s".format(startSec,endSec)
            t.copy(automation=auto.clearAutoRange(kind,targetSlot,targetPort,fromF,untilF))
        }
        else -> {
            val p=catalog.singleOrNull {it.id==plugin && it.isBuiltin}
                ?: throw IllegalArgumentException("Unknown or non-builtin plugin '$plugin'.")
            if(plugin==TUNE) {
                if(locked) {
                    throw PermissionBlockedException("Global AutoPitch is locked; cannot run '$op' on builtin:nos_tune slot $slot. Leave Global AutoPitch settings unchanged.")
                }
                require(!master) { "Vocal Tune cannot be used on master -1." }
                require(op in listOf("set","wet","bypass") && slot==0) {
                    "Tune edit not allowed ($op on slot $slot); only set/wet/bypass on existing slot 0."
                }
            }
            if(op=="add") require(slot in 0..chain.size) { "Add slot $slot out of bounds (0..${chain.size})." }
            else {
                require(slot in chain.indices) { "Slot $slot out of bounds (size ${chain.size})." }
                require(chain[slot].pluginId==plugin) { "Slot $slot holds '${chain[slot].pluginId}', not '$plugin'." }
            }
            label=p.name+" ["+slot+"] "
            when(op) {
                "add" -> {
                    require(chain.size<12 && chain.none {it.pluginId==plugin}) { "Cannot add '$plugin' (already present on track $id or chain full)." }
                    chain.add(slot,Effect(plugin,p.ports.map {it.def}))
                    auto=auto.shiftSlotsOnInsert(slot)
                    label+="added "+chain[slot].toJson()
                }
                "remove" -> {
                    label+="removed "+chain.removeAt(slot).toJson()
                    auto=auto.shiftSlotsOnRemove(slot)
                }
                "move" -> {
                    require(v%1f==0f && v.toInt() in chain.indices) { "Move target slot $v out of bounds." }
                    chain.add(v.toInt(),chain.removeAt(slot))
                    auto=auto.shiftSlotsOnMove(slot,v.toInt())
                    label+="→ slot "+v.toInt()
                }
                "bypass" -> {
                    require(v==0f || v==1f) { "Bypass must be 0 or 1." }
                    label+="bypass "+chain[slot].bypass+" → "+(v==1f)
                    chain[slot]=chain[slot].copy(bypass=v==1f)
                }
                "wet" -> {
                    require(v in 0f..1f) { "Wet mix $v out of range [0, 1]." }
                    label+="wet "+chain[slot].mix+" → "+v
                    chain[slot]=chain[slot].copy(mix=v)
                }
                "set" -> {
                    require(port in p.ports.indices) { "Port $port out of bounds for '${p.id}' (0..${p.ports.lastIndex})." }
                    require(plugin!=TUNE || port in 2..7) { "Tune port $port (${p.ports[port].name}) is locked; only ports 2..7 are editable." }
                    val portInfo=p.ports[port]
                    require(v in portInfo.min..portInfo.max) { "Port $port (${portInfo.name}) value $v out of range [${portInfo.min}, ${portInfo.max}]." }
                    require(!portInfo.integer || v%1f==0f) { "Port $port (${portInfo.name}) requires an integer value (got $v)." }
                    require(!portInfo.toggled || v==0f || v==1f) { "Port $port (${portInfo.name}) requires 0 or 1 (got $v)." }
                    val values=chain[slot].values.toMutableList()
                    label+=portInfo.name+" "+values[port]+" → "+v
                    values[port]=v
                    chain[slot]=chain[slot].copy(values=values)
                }
                else -> error("Unknown tool '$op'")
            }
            require(chain.indexOfFirst {it.pluginId==TUNE}<=0) { "Tune must remain at slot 0." }
            require(chain.isEmpty() || compatibleChain(chain,catalog)) { "Effect parameters out of plugin bounds for '${p.id}'." }
            t.copy(effects=chain,automation=auto)
        }
    }
    val changed=next!=t
    return SingleEditResult(song.withTrack(next),if(changed) prefix+label+"\n"+reason else null,if(changed) vocalExec else null)
}

internal fun propose(
    start:Song,
    edits:JSONArray,
    catalog:List<PluginInfo>,
    master:Boolean,
    locked:Boolean,
    allowVocalEditor:Boolean=!locked,
    manualBaseline:Map<Int,List<PitchRegion>> = emptyMap(),
    detectedNotes:Map<Int,List<DetectedNote>> = emptyMap(),
):Proposal {
    require(edits.length()<=32) { "Too many edits (${edits.length()} > 32)." }
    var song=start
    val details=mutableListOf<String>()
    for(e in edits.rows()) {
        val res=applySingleEdit(song,e,catalog,master,locked,allowVocalEditor,manualBaseline,detectedNotes)
        if(res.detail!=null) details.add(res.detail)
        song=res.song
    }
    return Proposal(song,details)
}

internal fun proposeTransactional(
    start:Song,
    edits:JSONArray,
    catalog:List<PluginInfo>,
    master:Boolean,
    locked:Boolean,
    allowVocalEditor:Boolean=!locked,
    manualBaseline:Map<Int,List<PitchRegion>> = emptyMap(),
    detectedNotes:Map<Int,List<DetectedNote>> = emptyMap(),
):ValidationOutcome {
    var song=start
    val applied=mutableListOf<String>()
    val rejected=mutableListOf<String>()
    val rolledBack=mutableListOf<String>()
    val vocalExecs=mutableListOf<VocalEditExecution>()
    val failedAdditions=mutableSetOf<Pair<Int,String>>()
    val addedSnapshots=mutableMapOf<Pair<Int,String>,Pair<Song,Int>>()
    val newlyAdded=mutableListOf<Triple<Int,String,Int>>() // (trackId, pluginId, appliedIndex)
    val rows=edits.rows()
    if(rows.size>32) rejected.add("Ignored ${rows.size-32} edits beyond the 32-edit ceiling.")
    for((idx,e) in rows.take(32).withIndex()) {
        val op=e.optString("op").trim()
        val trackId=runCatching { e.int("track") }.getOrNull()
        val plugin=e.optString("plugin").trim()
        if(trackId!=null && plugin.isNotEmpty() && op!="add" && (trackId to plugin) in failedAdditions) {
            rejected.add("Edit #${idx+1} ($op $plugin on track $trackId) skipped because its prerequisite 'add' failed.")
            continue
        }
        val beforeEdit=song
        val beforeCount=applied.size
        try {
            val res=applySingleEdit(song,e,catalog,master,locked,allowVocalEditor,manualBaseline,detectedNotes)
            if(op=="add" && trackId!=null && plugin.isNotEmpty()) {
                addedSnapshots[trackId to plugin]=beforeEdit to beforeCount
                newlyAdded.add(Triple(trackId,plugin,beforeCount))
            }
            if(res.detail!=null) applied.add(res.detail)
            if(res.vocalExec!=null) vocalExecs.add(res.vocalExec)
            song=res.song
        } catch(ex:Exception) {
            val why=ex.message ?: ex.javaClass.simpleName
            rejected.add("Edit #${idx+1} ($op track=${trackId ?: "?"} plugin='$plugin'): $why")
            if(op in pitchOps) {
                val tid=trackId ?: -1
                val tr=song.track(tid)
                val cid=runCatching { e.int("slot") }.getOrDefault(-1)
                val st=runCatching { e.optNum("start",0.0) }.getOrDefault(0.0)
                val en=runCatching { e.optNum("end",0.0) }.getOrDefault(0.0)
                val v=runCatching { e.optNum("value",0.0) }.getOrDefault(0.0)
                val newDesc=when(op) {
                    "pitch_clear" -> "Clear edit"
                    "pitch_offset" -> "%+.2f st offset".format(v)
                    else -> if(v in 24.0..96.0) formatMidiName(v) else "MIDI %.2f".format(v)
                }
                vocalExecs.add(VocalEditExecution(
                    trackId=tid,
                    trackName=tr?.name ?: "Track #$tid",
                    clipId=cid,
                    take="",
                    startSec=st,
                    endSec=en,
                    srcStart=0L,
                    srcEnd=0L,
                    originalPitch="Unchanged",
                    originalMidi=null,
                    originalDriftCents=null,
                    targetMidi=null,
                    newPitch=newDesc,
                    correctionType=inferCorrectionType(op,plugin,null),
                    region=null,
                    isClear=op=="pitch_clear",
                    blocked=ex is PermissionBlockedException,
                    failed=ex !is PermissionBlockedException,
                    detail=why,
                ))
            }
            if(op=="add" && trackId!=null && plugin.isNotEmpty()) {
                failedAdditions.add(trackId to plugin)
            } else if(trackId!=null && plugin.isNotEmpty() && (trackId to plugin) in addedSnapshots) {
                val (snapSong,snapCount)=addedSnapshots.remove(trackId to plugin)!!
                // Roll back the newly added plugin on this track if configuring it failed, preserving other tracks.
                val prevTrack=snapSong.track(trackId)
                if(prevTrack!=null) {
                    song=song.withTrack(prevTrack)
                    while(applied.size>snapCount) applied.removeAt(applied.lastIndex)
                    failedAdditions.add(trackId to plugin)
                    rolledBack.add("Rolled back incomplete '$plugin' setup on track $trackId after invalid dependent edit #${idx+1}.")
                }
            }
        }
    }
    // Parameter optimization guard: never allow newly added neutral/flat-default plugins
    // (EQs, Dynamic EQ, Formant Shifter) to remain unconfigured with zero audio effect.
    for((trackId,pluginId,_) in newlyAdded.distinctBy { it.first to it.second }) {
        if(pluginId !in flatDefaultPluginIds) continue
        val info=catalog.find { it.id==pluginId && it.isBuiltin } ?: continue
        val t=song.track(trackId) ?: continue
        val fxIdx=t.effects.indexOfFirst { it.pluginId==pluginId }
        if(fxIdx<0) continue
        val fx=t.effects[fxIdx]
        val defaults=info.ports.map { it.def }
        val hasAutomation=t.automation.any { (it.kind==AUTO_FX_PARAM || it.kind==AUTO_FX_WET) && it.slot==fxIdx }
        if(fx.values==defaults && !hasAutomation) {
            val trimmed=t.copy(
                effects=t.effects.filterIndexed { i, _ -> i!=fxIdx },
                automation=t.automation.shiftSlotsOnRemove(fxIdx),
            )
            song=song.withTrack(trimmed)
            applied.removeAll { it.contains("#$trackId") && it.contains(info.name) }
            val msg="Removed flat/default-only '${info.name}' on track $trackId: all parameters stayed at neutral defaults (no audio effect). Configure its parameters with 'set' edits or omit it."
            rejected.add(msg)
            rolledBack.add(msg)
        }
    }
    return ValidationOutcome(song,applied,rejected,rolledBack,vocalExecs)
}

// Restore only mix, pitch-region, and automation fields. Never load old clips, paths, recording switches or transport state.
internal fun restoreMix(current:Song,snapshot:Song,catalog:List<PluginInfo>):Song {
    require(current.tracks.map {it.id}==snapshot.tracks.map {it.id})
    var result=current
    for(t in current.tracks+current.master) {
        val saved=requireNotNull(snapshot.track(t.id))
        require(t.clips==saved.clips && saved.kind==t.kind && saved.gain.isFinite() && saved.gain in 0f..4f && saved.pan in -1f..1f)
        require(saved.effects.isEmpty() || compatibleChain(saved.effects,catalog))
        result=result.withTrack(t.copy(
            gain=saved.gain,
            pan=saved.pan,
            effects=saved.effects,
            pitchRegions=saved.pitchRegions,
            automation=saved.automation,
        ))
    }
    return result
}

// Offer reversions only while the relevant field still matches the accepted result.
// A changed topology must be restored as a chain so a slot never points at another plugin.
internal fun rejections(before:Song,after:Song,now:Song,plugins:List<PluginInfo>):List<Pair<String,Song>> = buildList {
    for(t in now.tracks+now.master) {
        val a=before.track(t.id) ?: continue
        val b=after.track(t.id) ?: continue
        if(t.clips!=a.clips || b.clips!=a.clips || a.kind!=t.kind) continue
        val label=t.name+" · "
        if(a.gain!=b.gain && t.gain==b.gain) add(label+"gain" to now.withTrack(t.copy(gain=a.gain)))
        if(a.pan!=b.pan && t.pan==b.pan) add(label+"pan" to now.withTrack(t.copy(pan=a.pan)))
        if(a.pitchRegions!=b.pitchRegions && t.pitchRegions==b.pitchRegions) add(label+"pitch edits" to now.withTrack(t.copy(pitchRegions=a.pitchRegions)))
        if(a.automation!=b.automation && t.automation==b.automation) add(label+"automation" to now.withTrack(t.copy(automation=a.automation)))
        val ids=b.effects.map {it.pluginId}
        if(a.effects==b.effects || t.effects.map {it.pluginId}!=ids) continue
        if(a.effects.map {it.pluginId}!=ids || ids.distinct().size!=ids.size) {
            if(t.effects==b.effects) add(label+"FX chain" to now.withTrack(t.copy(effects=a.effects)))
            continue
        }
        for(i in ids.indices) {
            val old=a.effects[i]
            val accepted=b.effects[i]
            val live=t.effects[i]
            val info=plugins.find {it.id==ids[i]} ?: continue
            fun revert(title:String,effect:Effect) {
                val chain=t.effects.toMutableList()
                chain[i]=effect
                add(label+info.name+" · "+title to now.withTrack(t.copy(effects=chain)))
            }
            if(old.mix!=accepted.mix && live.mix==accepted.mix) revert("wet",live.copy(mix=old.mix))
            if(old.bypass!=accepted.bypass && live.bypass==accepted.bypass) revert("bypass",live.copy(bypass=old.bypass))
            if(listOf(old,accepted,live).any {it.values.size!=info.ports.size}) continue
            for(j in info.ports.indices) if(old.values[j]!=accepted.values[j] && live.values[j]==accepted.values[j]) {
                revert(info.ports[j].name,live.copy(values=live.values.toMutableList().apply {this[j]=old.values[j]}))
            }
        }
    }
}

