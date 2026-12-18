package org.paw.app.snap

import org.junit.Test
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config

class ProductionSnapshots : SnapshotBase() {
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
