package org.paw.app.sounds

import org.paw.app.model.InstrumentSampleBinding
import java.io.File
import kotlin.math.pow

/** The numeric GuitarBank SFZ subset, resolved against the import manifest rather than
 * opening paths supplied by the map. Retains spaces in relative sample names. */
internal data class KitMap(val name:String, val zones:List<InstrumentSampleBinding>, val warnings:List<String>)

internal fun kitSfz(name:String, text:String, samples:Map<String,Sound>):KitMap {
    val trouble = linkedSetOf<String>()
    val zones = mutableListOf<Pair<Int,InstrumentSampleBinding>>()
    val parent = name.substringBeforeLast('/',"").let { if (it.isEmpty()) "" else "$it/" }
    var group = mutableMapOf<String,String>()
    var region:MutableMap<String,String>? = null
    fun flush() {
        val r=region ?: return
        region=null
        if (zones.size>=32) { trouble+="32 zone limit"; return }
        if (r["trigger"] !in listOf(null,"attack")) { trouble+="trigger="+r["trigger"]; return }
        try {
            val path=parent+safeKitPath(r.getValue("sample"))
            val sound=samples.getValue(path)
            fun number(key:String,default:Int) = r[key]?.toInt() ?: default
            fun scale(key:String) = (r[key]?.toFloat() ?: 0f).also { require(it.isFinite()) }
            val lo=number("lokey",0)
            val hi=number("hikey",127)
            val root=number("pitch_keycenter",60)
            val min=number("lovel",1).coerceAtLeast(1)
            val max=number("hivel",127)
            require(lo in 0..hi && hi<=127 && root in 0..127 && min<=max && max<=127)
            zones += number("seq_position",1) to sound.bind().copy(
                gated=true,rootNote=root,low=lo,high=hi,minVelocity=min,maxVelocity=max,
                gain=10f.pow(scale("volume")/20f).coerceIn(0f,4f),fineTuneCents=scale("tune").coerceIn(-1200f,1200f))
        } catch (_: Exception) { trouble+="Missing sample or invalid region" }
    }
    val body=text.lineSequence().map { it.substringBefore("//") }.joinToString(" ")
    val tokens=Regex("""<[^<>]*>|\b\w+=""").findAll(body).iterator()
    var tok=if(tokens.hasNext()) tokens.next() else null
    while (tok!=null) {
        val key=tok.value
        val start=tok.range.last+1
        tok=if(tokens.hasNext()) tokens.next() else null
        val value=body.substring(start,tok?.range?.first ?: body.length).trim().trim('"')
        val dst=region ?: group
        when(key) {
            "<group>" -> { flush(); group=mutableMapOf() }
            "<region>" -> { flush(); region=group.toMutableMap() }
            "key=" -> for (k in listOf("lokey","hikey","pitch_keycenter")) dst[k]=value
            "sample=","lokey=","hikey=","lovel=","hivel=","pitch_keycenter=",
            "volume=","tune=","trigger=","seq_position=" -> dst[key.dropLast(1)]=value
            else -> if (trouble.size<12) trouble+=key.take(32)
        }
    }
    flush()
    return KitMap(name,zones.sortedBy { it.first }.map { it.second },trouble.toList())
}

internal fun loadKitMaps(project:File,sounds:List<Sound>):List<KitMap> {
    val maps=mutableListOf<KitMap>()
    for ((directory,items) in sounds.groupBy { it.take.substringBefore("/audio/") }) {
        if (!directory.startsWith("kits/") || directory.count { it=='/' }!=1) continue
        val files=File(project,"$directory/files")
        val lookup=items.associateBy { it.path }
        for (file in files.walkTopDown().maxDepth(25)) {
            if (maps.size>=64) return maps
            if (file.extension.equals("sfz",true) && file.isFile) {
                val name=file.relativeTo(files).invariantSeparatorsPath
                maps+=runCatching {
                    require(file.length() in 1..262144)
                    kitSfz(name,file.readText(),lookup)
                }.getOrElse { KitMap(name,emptyList(),listOf("Unreadable or larger than 256 KB")) }
            }
        }
    }
    return maps
}
