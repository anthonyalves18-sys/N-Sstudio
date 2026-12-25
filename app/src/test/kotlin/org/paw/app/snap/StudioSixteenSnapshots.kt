package org.paw.app.snap

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config
import androidx.compose.ui.test.*

class StudioSixteenSnapshots : SnapshotBase() {
    @Test @Config(qualifiers="w760dp-h880dp-240dpi") fun unfolded() = capture("fold")
    @Test @Config(qualifiers="w360dp-h800dp-240dpi") fun cover() = capture("cover")
    @Test @Config(qualifiers="w1280dp-h720dp-160dpi") fun desktop() = capture("dex")
    @Test @Config(qualifiers="w520dp-h680dp-160dpi") fun split() = capture("split")

    private fun capture(device: String) {
        val c=controller()
        try {
            StudioTheme.dark=true
            val id=c.addInstrumentTrack(PATCH_GLASS_STRUM)
            val clip=c.ensureMidiClip(id)!!
            c.toggleRecordQ(id)
            for (pitch in listOf(48,52,55,59)) {
                c.addMidiNote(id,clip.id,pitch,240L,690L,94)
                c.sendLiveMidi(id,MIDI_EV_NOTE_ON,0,pitch,94,0.74f)
            }
            c.seek(0L,updateReturnPoint=false)
            c.message=null
            val folder=File(c.projectDir,"kits/test").apply { mkdirs() }
            val entries=JSONArray()
            listOf("Guitars/Glass pickup","Guitars/Soft harmonics","Guitars/Clean bridge","Drums/Room snare","Bass/Short bass","FX/Air").forEachIndexed { i,path ->
                entries.put(JSONObject().put("path","$path.wav").put("take","test$i.wav")
                    .put("frames",48000).put("category",path.substringBefore('/')).put("root",48+i)
                    .put("confidence",92).put("peaks",JSONArray(List(80) { (80-it)*(it*7%13+3)/16 })))
            }
            File(folder,"index.json").writeText(JSONObject().put("name","Test kit").put("entries",entries).toString())
            val ui=SongUi().apply { openMidiEditor(id); midiEditorHeightDp=414f }
            songWith(c,ui)
            snap("v16-$device-playing")
            compose.onNodeWithContentDescription("Browse sounds").performClick()
            settle()
            compose.onNodeWithText("Import kit").assertExists()
            compose.onAllNodesWithText("Guitars").onFirst().performClick()
            settle()
            snap("v16-$device-sounds")
        } finally { c.stop() }
    }
}
