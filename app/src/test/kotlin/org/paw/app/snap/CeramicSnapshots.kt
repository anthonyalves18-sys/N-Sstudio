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
}
