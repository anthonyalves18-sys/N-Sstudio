package org.paw.app.ui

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

data class OpenFx(val trackId: Int, val slot: Int, val id: String)

@Composable
internal fun FloatingPlugin(c: SongController, ui: SongUi, ref: OpenFx) {
    val (id,index,pid) = ref
    val track = c.song.track(id)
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
        val tiny = maxHeight<320.dp
        Surface(modifier=Modifier.fillMaxWidth(if(slim) .97f else .85f)
            .fillMaxHeight(if(tiny || slim) .98f else .85f),
            shape=RoundedCornerShape(24.dp),color=Ceramic.porcelain,shadowElevation=12.dp) {
            Column(Modifier.padding(horizontal=if(slim) 8.dp else 16.dp)) {
                Row(Modifier.height(56.dp),verticalAlignment=Alignment.CenterVertically) {
                    Toggle(if(fx.bypass) "Off" else "On",!fx.bypass,Colors.green,{
                        c.setEffectState(id,index,!fx.bypass,fx.mix)
                    },Modifier.width(52.dp))
                    HSpace(8.dp)
                    Column(Modifier.weight(1f)) {
                        Text(effectName(plugin.name),style=NameStyle,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(track.name,style=DimStyle,maxLines=1)
                    }
                    TextButton(onClick={ui.plugin=null},modifier=Modifier.width(48.dp),contentPadding=PaddingValues(0.dp)) {
                        Text("−",style=TitleStyle)
                    }
                    IconButton(CloseGlyph,onClick={ui.close()})
                }
                HorizontalDivider(color=Ceramic.silver)
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical=8.dp),
                    verticalArrangement=Arrangement.spacedBy(8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    PluginControls(c,track,index,plugin,fx)
                    if(tiny) MixRow(c,id,index,fx.bypass,fx.mix)
                }
                if(!tiny) {
                    HorizontalDivider(color=Ceramic.silver)
                    MixRow(c,id,index,fx.bypass,fx.mix)
                }
            }
        }
    }
}

@Composable
private fun PluginControls(c: SongController,track: Track,index: Int,plugin: PluginInfo,fx: Effect) {
    plugin.ports.forEachIndexed { i,port -> PortRow(c,track.id,index,i,port,fx.values.getOrNull(i) ?: port.def) }
}
