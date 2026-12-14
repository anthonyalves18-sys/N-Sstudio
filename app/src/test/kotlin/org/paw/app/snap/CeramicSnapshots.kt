package org.paw.app.snap
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isPopup
import com.github.takahirom.roborazzi.captureRoboImage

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
    @Test @Config(qualifiers="w690dp-h810dp-240dpi")
    fun mix() { val c=controller(); songWith(c,SongUi(SongMode.Mix)); snap("06-mixer"); c.stop() }
    @Test @Config(qualifiers="w740dp-h480dp-240dpi")
    fun library() {
        val items=listOf("Lead · Clean","Wide harmony","Guitar room","Soft double").map {
            org.paw.app.model.FxPreset(it,listOf(org.paw.app.model.Effect("builtin:paw_reverb",listOf(60f,40f,20f,30f))))
        }
        content {
            Column(Modifier.fillMaxSize().background(Colors.bg).padding(24.dp)) {
                Text("FX presets",style=TitleStyle)
                PresetBrowser(items,{}) {}
            }
        }
        snap("06-presets")
    }
    @Test @Config(qualifiers="w1210dp-h712dp-160dpi")
    fun desktop() { val c=controller();songWith(c);snap("07-desktop");c.stop() }
    @Test fun colorsAndNavigation() {
        val context=androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val a=TrackColors(context,"test-a")
        val ink=androidx.compose.ui.graphics.Color(0xff29465b)
        a.write(2,true,ink)
        a.write(2,false,Ceramic.amber)
        val reopened=TrackColors(context,"test-a")
        check(reopened.read(2,true)==ink && reopened.read(2)==Ceramic.amber)
        check(TrackColors(context,"test-b").read(2,true)!=ink)
        reopened.relocate("test-b")
        val moved=TrackColors(context,"test-b")
        check(moved.read(2,true)==ink && moved.read(2)==Ceramic.amber)
        check(TrackColors(context,"test-a").read(2,true)!=ink)
        moved.relocate(null)
        check(TrackColors(context,"test-b").read(2,true)!=ink)
        val ui=SongUi()
        ui.open(SongPanel.Inspector(1,InspectorTab.Fx))
        ui.plugin=OpenFx(1,0,"builtin:paw_comp")
        ui.open(SongPanel.Tempo)
        check(ui.plugin==null && ui.panel==SongPanel.Tempo)
        ui.close()
        check(ui.panel==null)
    }
    @Test @Config(qualifiers="w690dp-h810dp-240dpi")
    fun focused() {
        val c=controller()
        c.selectedTrack=1
        c.selectedClip=1 to 1
        songWith(c)
        snap("08-expanded")
        c.stop()
    }
    @Test @Config(qualifiers="w690dp-h520dp-240dpi")
    fun pitch() {
        val f=java.io.File("/tmp/nos-curve.txt")
        org.junit.Assume.assumeTrue(f.exists())
        val trace=f.readLines().map { it.toFloat() }.toFloatArray()
        val clip=org.paw.app.model.Clip(1,"demo",0,96000,0)
        val a=org.paw.app.model.PitchRegion("demo",16800,48000,59f)
        val b=org.paw.app.model.PitchRegion("demo",48000,76800,57f)
        content {
            Column(Modifier.fillMaxSize().background(Colors.panel).padding(24.dp),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("Vocal editor",style=TitleStyle)
                PitchPlot(trace,true,true,clip,48000,0,1,listOf(a,b),a,0,{32000L},{},{_,_,_->})
                Text("Generated test tone   /   Source and measured output",style=MonoStyle)
            }
        }
        snap("09-pitch")
    }
    @Test @Config(qualifiers="w740dp-h920dp-240dpi")
    fun integratedEditor() {
        org.junit.Assume.assumeTrue(java.io.File("/tmp/nos-curve.txt").exists())
        val c=controller()
        val ui=SongUi()
        ui.open(SongPanel.Inspector(2,InspectorTab.Fx))
        songWith(c,ui)
        settle()
        compose.runOnIdle {
            val clip=org.paw.app.model.Clip(3,"demo.wav",0,96000,96000)
            c.updateTrack(2) { it.copy(clips=listOf(clip)) }
            c.enableTune(2)
            c.editPitch(2,listOf(org.paw.app.model.PitchRegion("demo.wav",16800,48000,59f),
                org.paw.app.model.PitchRegion("demo.wav",48000,76800,57f)))
            ui.plugin=OpenFx(2,0,org.paw.app.TUNE)
        }
        compose.mainClock.advanceTimeBy(500)
        settle()
        compose.onNodeWithText("Vocal editor").performClick()
        settle()
        compose.onNodeWithTag("pitch-plot").performTouchInput { click(androidx.compose.ui.geometry.Offset(center.x*.8f,center.y)) }
        snap("10-editor")
        val prior=c.song.track(2)!!.pitchRegions
        compose.onNodeWithText("+1").performClick()
        compose.runOnIdle {
            check(c.song.track(2)!!.pitchRegions!=prior)
            c.undo()
            check(c.song.track(2)!!.pitchRegions==prior)
        }
        c.stop()
    }

    @Test @Config(qualifiers="w740dp-h920dp-240dpi")
    fun emptyDesk() {
        val c=emptyController(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        songWith(c)
        snap("00-empty")
        compose.onNodeWithText("File").performClick()
        settle()
        compose.onNode(isPopup()).captureRoboImage("snapshots/00-file.png")
        c.stop()
    }

    @Test @Config(qualifiers="w740dp-h920dp-240dpi")
    fun engineerWorkspace() {
        val c=controller()
        content {
            val scope=androidx.compose.runtime.rememberCoroutineScope()
            val ctx=androidx.compose.ui.platform.LocalContext.current
            val desk=androidx.compose.runtime.remember { EngineerDesk(ctx,c,scope) }
            EngineerSurface(desk,{}) {_,_->}
        }
        snap("11-engineer-settings")
        compose.onNodeWithText("Session").performClick()
        snap("12-engineer-session")
        c.stop()
    }
}
