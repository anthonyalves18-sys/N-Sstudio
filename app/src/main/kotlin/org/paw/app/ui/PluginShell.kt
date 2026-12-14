package org.paw.app.ui
import org.paw.app.TUNE
import org.paw.app.notes
import org.paw.app.scales

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.paw.app.SongController
import org.paw.app.model.*

data class OpenFx(val trackId: Int, val slot: Int, val id: String,val focusFrame:Long?=null)

@Composable
internal fun FloatingPlugin(c: SongController, ui: SongUi, ref: OpenFx) {
    val (id,index,pid) = ref
    var graph by remember(ref) { mutableStateOf(pid==TUNE && ref.focusFrame!=null) }
    val track = c.song.track(id)
    if(pid==TUNE && track!=null && track.effects.none { it.pluginId==TUNE }) {
        Box(Modifier.fillMaxSize().background(Ceramic.graphite.copy(alpha=.7f)).clickable { ui.close() },
            contentAlignment=Alignment.Center) {
            Surface(shape=RoundedCornerShape(24.dp),color=Ceramic.porcelain,modifier=Modifier.fillMaxWidth(.92f).widthIn(max=480.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("Vocal Tune",style=TitleStyle)
                    Text(track.name+"   /   Off",style=MonoStyle)
                    Text("Enable pitch correction to analyze this track. Your recordings stay untouched.",style=BodyStyle)
                    AppButton("Enable Tune",{c.enableTune(id)},filled=true)
                    AppButton("Close",{ui.close()})
                }
            }
        }
        return
    }
    val fx = track?.effects?.getOrNull(index)
    val plugin = c.plugin(pid)
    if (track==null || fx==null || fx.pluginId!=pid || plugin==null) {
        LaunchedEffect(ref,fx,plugin) { ui.plugin=null }
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
        Box(Modifier.fillMaxSize().background(Ceramic.graphite.copy(alpha=.65f))
            .clickable(onClickLabel="Minimize effect") { ui.plugin=null })
        val slim = maxWidth<580.dp
        val tiny = maxHeight<292.dp
        val shallow = maxHeight<410.dp
        val desired=when(pid) {
            "builtin:nos_eq7" -> 550.dp
            TUNE -> if(slim) 676.dp else 472.dp
            "builtin:paw_comp" -> if(slim) 584.dp else if(maxWidth>=752.dp) 298.dp else 458.dp
            else -> if(slim) 460.dp else if(plugin.ports.size<=4) 274.dp else 420.dp
        }
        Surface(modifier=Modifier.widthIn(max=if(graph) maxWidth else 980.dp)
            .fillMaxWidth(if(slim || graph) .99f else .9f)
            .height(if(graph) maxHeight else minOf(maxHeight*.98f,desired)),
            shape=RoundedCornerShape(if(graph) 6.dp else 16.dp),color=Ceramic.porcelain,shadowElevation=12.dp) {
            Column(Modifier.padding(horizontal=if(slim) 8.dp else 16.dp)) {
                Row(Modifier.height(42.dp),verticalAlignment=Alignment.CenterVertically) {
                    Toggle(if(fx.bypass) "Off" else "On",!fx.bypass,Colors.green,{
                        c.setEffectState(id,index,!fx.bypass,fx.mix)
                    },Modifier.width(46.dp),size=30.dp)
                    HSpace(8.dp)
                    Column(Modifier.weight(1f)) {
                        Text(effectName(plugin.name),style=NameStyle,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(track.name,style=DimStyle,maxLines=1)
                    }
                    if(pid==TUNE) {
                        Text(if(graph) "Automatic" else "Vocal editor",
                            Modifier.clickable { graph=!graph }.padding(8.dp),style=NameStyle)
                    }
                    Tool(org.paw.app.R.drawable.lc_minus,"Minimize",ink=Ceramic.ink) {ui.plugin=null}
                    Tool(org.paw.app.R.drawable.lc_x,"Close",ink=Ceramic.ink) {ui.close()}
                }
                HorizontalDivider(color=Ceramic.silver)
                if(graph) {
                    Column(Modifier.fillMaxWidth().weight(1f)) { VocalEditor(c,track,fx,ref.focusFrame) }
                } else {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical=8.dp),
                    verticalArrangement=Arrangement.spacedBy(8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    PluginControls(c,track,index,plugin,fx,shallow)
                    if(tiny) MixRow(c,id,index,fx.bypass,fx.mix)
                }
                }
                if(!tiny && !graph) {
                    HorizontalDivider(color=Ceramic.silver)
                    MixRow(c,id,index,fx.bypass,fx.mix)
                }
            }
        }
    }
}

@Composable
private fun PluginControls(c: SongController,track: Track,index: Int,plugin: PluginInfo,fx: Effect,shallow: Boolean) {
    val id=track.id
    when(plugin.id) {
        "builtin:nos_eq7" -> {
            Equalizer(c,id,index,plugin,fx)
            return
        }
        "builtin:paw_comp" -> ReductionMeter(c,id,index)
        TUNE -> {
            TuneReading(c,track)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide=maxWidth>=492.dp
                val choices: @Composable () -> Unit = {
                    Column(Modifier.widthIn(max=300.dp)) {
                        Choice("Key source",listOf("This track","Project"),if(track.followKey) 1 else 0) {
                            c.setHarmony(id,it==1)
                        }
                        for(i in listOf(1,0,6)) {
                            if(i==0 && fx.values[1]==0f) continue
                            val options=when(i) {
                                0 -> notes
                                1 -> scales
                                else -> listOf("Off","Preserve")
                            }
                            Choice((if(track.followKey && i<2) "Project " else "")+plugin.ports[i].name,options,fx.values[i].toInt()) {
                                if(track.followKey && i<2) {
                                    c.setHarmony(id,true,if(i==0) it else c.song.projectKey,if(i==1) it else c.song.projectScale)
                                    return@Choice
                                }
                                c.beginGesture()
                                c.setEffectValue(id,index,i,it.toFloat())
                            }
                        }
                    }
                }
                val strength: @Composable () -> Unit = {
                    PortRow(c,id,index,2,plugin.ports[2],fx.values[2],if(wide) 118.dp else 108.dp)
                }
                if(wide) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.SpaceEvenly) { strength(); choices() }
                else Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                    strength()
                    choices()
                }
            }
        }
    }
    val ports=if(plugin.id==TUNE) listOf(3,4,5,7).filter { it<plugin.ports.size } else plugin.ports.indices.toList()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available=maxWidth
        val cols=(maxWidth/124.dp).toInt().coerceIn(1,6)
        val diameter=if(shallow) 68.dp else if(plugin.id==TUNE) 78.dp else if(maxWidth>=480.dp) 96.dp else 84.dp
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            ports.chunked(cols).forEach { group ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
                    group.forEach { i ->
                        key(i) {
                            Box(Modifier.width(available/group.size.coerceAtLeast(1)).padding(horizontal=2.dp),
                                contentAlignment=Alignment.Center) {
                                val port=plugin.ports[i]
                                PortRow(c,id,index,i,port,fx.values.getOrNull(i) ?: port.def,diameter)
                            }
                        }
                    }
                }
            }
        }
    }
}
