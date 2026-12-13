package org.paw.app.snap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import org.junit.Test
import org.paw.app.ui.*
import org.robolectric.annotation.Config

class CeramicSnapshots : SnapshotBase() {
    @Test @Config(qualifiers="w412dp-h440dp-240dpi")
    fun components() {
        content {
            Column(Modifier.fillMaxSize().background(Colors.bg).padding(16.dp).panel().padding(16.dp),
                horizontalAlignment=Alignment.CenterHorizontally) {
                Text("NôS Studio   /   Ceramic",style=TitleStyle)
                Dial("Strength",.72f,144.dp,{}, {}, {})
                Text("72.00 %",style=MonoStyle)
                MiniSlider(.61f,{},Modifier.fillMaxWidth())
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Toggle("M",true,Ceramic.amber,{})
                    AppButton("Presets",{})
                    AppButton("Apply",{},filled=true)
                }
            }
        }
        snap("01-controls")
    }
    @Test @Config(qualifiers="w690dp-h790dp-240dpi")
    fun tracks() { val c=controller(); songWith(c); snap("02-studio"); c.stop() }
    @Test @Config(qualifiers="w344dp-h810dp-240dpi")
    fun cover() { val c=controller(); songWith(c); snap("02-cover"); c.stop() }
    @Test @Config(qualifiers="w412dp-h810dp-240dpi")
    fun rack() {
        val c=controller()
        val ui=SongUi()
        ui.open(SongPanel.Inspector(1,InspectorTab.Fx))
        songWith(c,ui)
        snap("03-rack")
        c.stop()
    }
    private fun editor(name:String,id:Int,pid:String,add:Boolean=false) {
        val c=controller()
        val ui=SongUi()
        ui.open(SongPanel.Inspector(id,InspectorTab.Fx))
        songWith(c,ui)
        settle()
        compose.runOnIdle {
            if(add) c.addEffect(id,checkNotNull(c.plugin(pid)))
            ui.plugin=OpenFx(id,0,pid)
        }
        snap(name)
        check(ui.plugin!=null)
        c.stop()
    }
    @Test @Config(qualifiers="w690dp-h810dp-240dpi")
    fun tune() = editor("04-tune",4,org.paw.app.TUNE,true)
    @Test @Config(qualifiers="w690dp-h810dp-240dpi")
    fun eq() = editor("04-eq",4,"builtin:nos_eq7",true)
    @Test @Config(qualifiers="w880dp-h490dp-240dpi")
    fun comp() = editor("04-compressor",1,"builtin:paw_comp")
    @Test @Config(qualifiers="w344dp-h810dp-240dpi")
    fun reverb() = editor("05-reverb",2,"builtin:paw_reverb")
}
