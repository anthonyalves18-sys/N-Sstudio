package org.paw.app.snap

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Test
import org.paw.app.*
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config
import java.io.File

class ProducerDesktopSnapshots : SnapshotBase() {
    @Test @Config(qualifiers="w906dp-h1088dp-160dpi")
    fun producerIntoExistingTune() {
        val c=demoController(app) { ShadowEngine.transport=0 }
        val ui=SongUi()
        val tl=TimelineState()
        val scope=MainScope()
        val desk=EngineerDesk(app,c,scope)
        val start=4L*RATE
        val region=Advice(2,3,Span(start+4800,start+16800),2,
            "Test phrase · Compare the end of this note with the next word.","Pitch","cents",10.0)
        val ride=region.copy(topic="Slice",text="Test phrase · Try a gentle volume ride.",action="ride",amount=1.0)
        val comp=OpenFx(1,0,"builtin:paw_comp")
        val tune=OpenFx(2,0,TUNE)
        c.enableTune(2)
        c.editPitch(2,listOf(PitchRegion(c.song.track(2)!!.clips.first().take,26000,45000,57.25f)))
        val original=c.song
        desk.page=1
        desk.report=Session(listOf(Version("Original",original,File(c.projectDir,"fixture.wav"),
            Reading(-18.0,.5,0,"{}"))),emptyList(),emptyList(),listOf(region,ride))
        var review by mutableStateOf(true)
        content {
            if(review) EngineerSurface(desk,{}) {item,action->
                if(desk.navigate(ui,tl,item,action)) review=false
            } else SongScreen(c,{},{},ui=ui,tl=tl)
        }
        snap("producer-01-approval")
        compose.runOnIdle {
            check(c.song==original)
            val proposal=checkNotNull(desk.preview(ride))
            desk.applyOne(ride,proposal.second)
            check(c.song.track(2)!!.automation.size==1)
            check(c.song.track(1)==original.track(1))
            check(desk.state(ride)=="Applied")
            c.undo()
            check(c.song==original)
            c.redo()
            check(c.song==proposal.second)
            c.undo()
            ui.windows.open(comp)
            ui.windows.open(tune)
            ui.windows.minimize(tune)
        }
        compose.onAllNodesWithText("Vocal Editor")[0].performClick()
        compose.mainClock.advanceTimeBy(600)
        settle()
        compose.runOnIdle {
            check(c.selectedClip==(2 to 3) && c.selectedTrack==2)
            check(ShadowEngine.playheadFrame==region.span.from)
            check(ui.windows.windows.size==2 && ui.plugin==tune)
            check(ui.windows.windows.single {it.ref==tune}.graph)
        }
        compose.onNodeWithTag("pitch-plot").assertExists()
        compose.onNodeWithText("+1").performClick()
        compose.runOnIdle {
            check(kotlin.math.abs(c.song.track(2)!!.pitchRegions.single().midi-57.26f)<.006f)
            check(c.song.track(2)!!.effects==original.track(2)!!.effects)
            c.undo()
            ui.windows.minimize(tune)
            check(ui.plugin==comp)
            ui.windows.restore(tune)
        }
        compose.mainClock.advanceTimeBy(600)
        snap("producer-02-note")
        scope.cancel()
        c.stop()
    }

    @Test @Config(qualifiers="w1280dp-h760dp-160dpi")
    fun keyboardAndMixer() {
        val c=demoController(app) {ShadowEngine.transport=0}
        val ui=SongUi()
        val tl=TimelineState()
        content { SongScreen(c,{},{},ui=ui,tl=tl) }
        settle()
        val initial=tl.framesPerPx
        compose.onRoot().performKeyInput {pressKey(Key.Equals)}
        compose.runOnIdle {check(tl.framesPerPx<initial)}
        compose.onRoot().performKeyInput {pressKey(Key.Spacebar)}
        compose.runOnIdle {check(ShadowEngine.transport==1)}
        compose.onRoot().performKeyInput {pressKey(Key.Two)}
        compose.runOnIdle {check(ui.mode==SongMode.Mix)}
        compose.onRoot().performKeyInput {pressKey(Key.One)}
        compose.runOnIdle {
            check(ui.mode==SongMode.Tracks)
            ui.windows.open(OpenFx(1,0,"builtin:paw_comp"))
        }
        settle()
        compose.onRoot().performKeyInput {pressKey(Key.Escape)}
        compose.runOnIdle {check(ui.plugin==null)}
        c.stop()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test @Config(qualifiers="w1280dp-h760dp-160dpi")
    fun mouseAndScaleExtremes() {
        val c=controller()
        val ui=SongUi()
        val before=c.song
        var factor by mutableFloatStateOf(1f)
        ui.windows.open(OpenFx(1,0,"builtin:paw_comp"))
        content {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(factor)) {
                SongScreen(c,{},{},ui=ui)
            }
        }
        settle()
        val knob=compose.onNodeWithContentDescription("Threshold")
        knob.assertIsDisplayed().performMouseInput {
            moveTo(center)
            scroll(1f)
        }
        compose.runOnIdle {
            check(c.song.track(1)!!.effects[0].values[0]!=before.track(1)!!.effects[0].values[0])
            c.undo()
            check(c.song==before)
            factor=1.5f
        }
        snap("real-13-scale150")
        knob.assertIsDisplayed()
        compose.runOnIdle {
            factor=.75f
            AppPrefs.of(app).updateDarkTheme(false)
        }
        snap("real-14-scale75-light")
        knob.assertIsDisplayed()
        compose.runOnIdle {
            check(!StudioTheme.dark)
            AppPrefs.of(app).updateDarkTheme(true)
            check(StudioTheme.dark)
            check(c.song==before)
        }
        c.stop()
    }
}
