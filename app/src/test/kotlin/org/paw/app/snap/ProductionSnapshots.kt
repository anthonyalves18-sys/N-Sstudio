package org.paw.app.snap

import org.junit.Test
import org.paw.app.*
import java.io.File
import kotlinx.coroutines.runBlocking
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config

class ProductionSnapshots : SnapshotBase() {
    private fun meter(name: String) {
        StudioTheme.dark = false
        val scan = runBlocking {
            val file = File.createTempFile("meter-", ".wav")
            try {
                val traces = listOf(220.0,3500.0).mapIndexed { i,hz ->
                    fixtureWave(file,hz)
                    val raw = requireNotNull(inspectSourceWav(file))
                    val r = measure(file)
                    val metrics = org.json.JSONObject(r.metrics).put("estimated4xPeakDBTP",raw.estimated4xPeakDBTP)
                    Trace(i,"Tone " + hz.toInt() + " Hz",false,r.copy(metrics=metrics.toString()),
                        spectrum(file,8192),BounceStats(0,-1,false),raw)
                }
                Scan(AnalysisRequest(0,span=Span(0,4L*RATE),resolution=8192),traces)
            } finally { file.delete() }
        }
        content {
            Column(Modifier.fillMaxSize().background(Colors.panel).verticalScroll(rememberScrollState()).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                AnalysisReport(scan, {}, {_,_->})
            }
        }
        snap("manual-analysis-" + name)
    }
    @Test @Config(qualifiers="w344dp-h810dp-240dpi") fun narrowSpectrum() = meter("cover")
    @Test @Config(qualifiers="w864dp-h1060dp-160dpi") fun largeSpectrum() = meter("wide")

    @Test @Config(qualifiers="w344dp-h810dp-240dpi") fun compareNarrow() {
        val c = controller()
        try {
            StudioTheme.dark = false
            val ui = SongUi()
            ui.versionA = Print("Clean",c.song,"a")
            ui.versionB = Print("Room",c.song.copy(master=c.song.master.copy(gain=.82f)),"a")
            content {
                Column(Modifier.fillMaxSize().background(Colors.panel).verticalScroll(rememberScrollState()).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Comparison(c,ui)
                }
            }
            snap("manual-comparison-cover")
        } finally { c.stop() }
    }

    private fun lanes(name: String) {
        val c = controller()
        try {
            StudioTheme.dark = false
            val ui = SongUi()
            val lane = AutoLane(AUTO_FX_WET, 0, points = listOf(
                AutoPoint(0,.15f,Curve.Hold), AutoPoint(210000,.15f,Curve.Smooth),
                AutoPoint(340000,.72f,Curve.Hold), AutoPoint(418000,.15f),
                AutoPoint(700000,.42f,Curve.Smooth), AutoPoint(800000,.15f)))
            c.writeLane(2, lane, lane)
            c.writeLane(2, AutoLane(AUTO_GAIN), AutoLane(AUTO_GAIN, points = listOf(
                AutoPoint(0,.9f), AutoPoint(390000,.68f,Curve.Smooth), AutoPoint(600000,1.3f))))
            c.selectedClip = 2 to 3
            c.selectedTrack = 2
            ui.openLanes = setOf(2)
            if (name == "cover-wide") ui.scrollLane = lane.key(2)
            songWith(c,ui)
            snap("manual-" + name)
        } finally { c.stop() }
    }
    @Test @Config(qualifiers="w344dp-h810dp-240dpi") fun cover() = lanes("cover")
    @Test @Config(qualifiers="w810dp-h344dp-240dpi") fun coverWide() = lanes("cover-wide")
    @Test @Config(qualifiers="w690dp-h810dp-240dpi") fun inner() = lanes("inner")
    @Test @Config(qualifiers="w810dp-h690dp-240dpi") fun innerWide() = lanes("inner-wide")
    @Test @Config(qualifiers="w1440dp-h900dp-160dpi") fun dex() = lanes("dex")
}
