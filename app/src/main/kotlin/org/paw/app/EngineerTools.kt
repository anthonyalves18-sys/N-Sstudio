package org.paw.app

import org.json.JSONArray
import org.json.JSONObject
import org.paw.app.model.*
import kotlin.math.*

internal enum class Mission(val label:String) {
    Inspect("Analyze Project"),Mix("AI Mix"),Master("AI Master"),Both("Mix & Master"),
    Review("Review Vocal Performance"),Compare("Compare Takes"),Refine("Refine Current Mix")
}
internal val categories=listOf("No adjustment necessary","Fixable through mixing","Potentially fixable through pitch correction",
    "Rerecording recommended","Rerecording strongly recommended")
internal val commands=listOf("gain","pan","add","remove","move","bypass","wet","set")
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
        "port" to int,"value" to number,"reason" to text)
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
internal fun JSONObject.int(key:String):Int=num(key).let {
    require(it==it.toInt().toDouble()) { "Field '$key' must be an integer." }
    it.toInt()
}
internal fun JSONObject.words(key:String):String=(get(key) as String).trim().take(3000).also {
    require(it.isNotEmpty()) { "Field '$key' must not be blank." }
}
internal fun JSONObject.optionalWords(key:String,fallback:String):String=(opt(key) as? String)?.trim()?.take(3000)?.ifEmpty { fallback } ?: fallback
internal data class Advice(val track:Int,val clip:Int,val span:Span,val priority:Int,val text:String)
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
    return Advice(id,clip.id,Span(a,b),cat,categories[cat]+" · "+j.words("severity")+" · "+(100*confidence).roundToInt()+"% confidence\n"+details)
}

internal fun trackInfo(t:Track)=obj("id" to t.id,"name" to t.name,"gain" to t.gain.toDouble(),"pan" to t.pan.toDouble(),
    "mute" to t.mute,"solo" to t.solo,"effects" to JSONArray(t.effects.mapIndexed { i, fx -> fx.toJson().put("slot",i) }),
    "clips" to JSONArray(t.clips.map { obj("id" to it.id,"start" to it.start.toDouble()/RATE,
        "end" to it.end.toDouble()/RATE,"sourceStart" to it.srcStart.toDouble()/RATE,
        "fadeIn" to it.fadeIn.toDouble()/RATE,"fadeOut" to it.fadeOut.toDouble()/RATE) }))
internal fun catalogInfo(catalog:List<PluginInfo>)=JSONArray(catalog.map { p ->
    val isEq7=p.id=="builtin:nos_eq7" && p.ports.size==35
    obj("id" to p.id,"name" to p.name,"ports" to JSONArray(p.ports.mapIndexed { idx, v ->
        val label=if(isEq7) {
            val band=idx/5+1
            val suffix=if(idx%5==1) " (0=Peak 1=LowShelf 2=HighShelf 3=HP 4=LP)" else ""
            "B$band "+v.name+suffix
        } else v.name
        obj("index" to idx,"name" to label,"min" to v.min.toDouble(),"max" to v.max.toDouble(),"default" to v.def.toDouble(),
            "integer" to v.integer,"toggle" to v.toggled)
    }))
})
internal data class Proposal(val song:Song,val details:List<String>)
internal fun propose(start:Song,edits:JSONArray,catalog:List<PluginInfo>,master:Boolean,locked:Boolean):Proposal {
    require(edits.length()<=32) { "Too many edits (${edits.length()} > 32)." }
    var song=start
    val details=mutableListOf<String>()
    for(e in edits.rows()) {
        require(e.keys().asSequence().toSet()==setOf("op","track","plugin","slot","port","value","reason")) { "Unexpected edit keys." }
        val op=e.words("op")
        val id=e.int("track")
        require((id==MASTER_TRACK_ID)==master) { "Edit targeted wrong stage track ($id)." }
        val t=requireNotNull(song.track(id)) { "Unknown track $id." }
        require(t.kind==TRACK_AUDIO) { "Track $id is not an audio track." }
        val chain=t.effects.toMutableList()
        val slot=e.int("slot")
        val port=e.int("port")
        val v=e.num("value").toFloat()
        require(v.isFinite()) { "Non-finite value for $op." }
        val plugin=e.get("plugin") as String
        val reason=e.optionalWords("reason","Adjustment")
        val prefix=t.name+" #"+id+" · "
        var label=""
        val next=when(op) {
            "gain" -> {
                require(v in .001f..3.98f && t.gain>0f && v/t.gain in .25f..2f) { "Gain $v out of safe step range from ${t.gain}." }
                label="gain "+t.gain+" → "+v
                t.copy(gain=v)
            }
            "pan" -> {
                require(v in -1f..1f) { "Pan $v out of range [-1, 1]." }
                label="pan "+t.pan+" → "+v
                t.copy(pan=v)
            }
            else -> {
                val p=catalog.singleOrNull {it.id==plugin && it.isBuiltin}
                    ?: throw IllegalArgumentException("Unknown or non-builtin plugin '$plugin'.")
                require(plugin!=TUNE || (!locked && !master && op in listOf("set","wet","bypass") && slot==0)) {
                    "Tune edit not allowed ($op on slot $slot)."
                }
                if(op=="add") require(slot in 0..chain.size) { "Add slot $slot out of bounds (0..${chain.size})." }
                else {
                    require(slot in chain.indices) { "Slot $slot out of bounds (size ${chain.size})." }
                    require(chain[slot].pluginId==plugin) { "Slot $slot holds '${chain[slot].pluginId}', not '$plugin'." }
                }
                label=p.name+" ["+slot+"] "
                when(op) {
                    "add" -> {
                        require(chain.size<12 && chain.none {it.pluginId==plugin}) { "Cannot add '$plugin' (duplicate or chain full)." }
                        chain.add(slot,Effect(plugin,p.ports.map {it.def}))
                        label+="added "+chain[slot].toJson()
                    }
                    "remove" -> label+="removed "+chain.removeAt(slot).toJson()
                    "move" -> {
                        require(v%1f==0f && v.toInt() in chain.indices) { "Move target slot $v out of bounds." }
                        chain.add(v.toInt(),chain.removeAt(slot))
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
                        require(port in p.ports.indices) { "Port $port out of bounds for '${p.id}'." }
                        require(plugin!=TUNE || port in 2..6) { "Tune port $port is locked." }
                        val values=chain[slot].values.toMutableList()
                        label+=p.ports[port].name+" "+values[port]+" → "+v
                        values[port]=v
                        chain[slot]=chain[slot].copy(values=values)
                    }
                    else -> error("Unknown tool '$op'")
                }
                require(chain.indexOfFirst {it.pluginId==TUNE}<=0) { "Tune must remain at slot 0." }
                require(chain.isEmpty() || compatibleChain(chain,catalog)) { "Effect parameters out of plugin bounds for '${p.id}'." }
                t.copy(effects=chain)
            }
        }
        if(next!=t) details.add(prefix+label+"\n"+reason)
        song=song.withTrack(next)
    }
    return Proposal(song,details)
}

// Restore only mix fields. Never load old clips, paths, recording switches or transport state.
internal fun restoreMix(current:Song,snapshot:Song,catalog:List<PluginInfo>):Song {
    require(current.tracks.map {it.id}==snapshot.tracks.map {it.id})
    var result=current
    for(t in current.tracks+current.master) {
        val saved=requireNotNull(snapshot.track(t.id))
        require(t.clips==saved.clips && saved.kind==t.kind && saved.gain.isFinite() && saved.gain in 0f..4f && saved.pan in -1f..1f)
        require(saved.effects.isEmpty() || compatibleChain(saved.effects,catalog))
        result=result.withTrack(t.copy(gain=saved.gain,pan=saved.pan,effects=saved.effects))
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
