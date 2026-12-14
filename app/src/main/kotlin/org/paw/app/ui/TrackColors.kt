package org.paw.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp

class TrackColors(context: Context, private val song: String) {
    private val prefs = context.getSharedPreferences("ceramic-colors", Context.MODE_PRIVATE)
    private val changes = mutableStateMapOf<String,Int>()
    // The project directory changes on rename. Move only this project's
    // preference entries after the file operation succeeds.
    fun relocate(destination: String?,keepSource:Boolean=false) {
        if (destination == song) return
        val edit = prefs.edit()
        for ((key, value) in prefs.all) {
            if (!key.startsWith("$song/") || value !is Int) continue
            val suffix = key.removePrefix(song)
            if (suffix.count { it == '/' } != 2) continue
            if (destination != null) edit.putInt(destination + suffix, value)
            if(!keepSource) edit.remove(key)
        }
        edit.apply()
        changes.clear()
    }

    fun read(id: Int, wave: Boolean = false): Color {
        val key = "$song/$id/$wave"
        val default = if (wave) (if (StudioTheme.dark) Color(0xFFCDDBE4) else Color(0xFF263F50)) else listOf(
            Color(0xFF9AB7C9), // brushed steel
            Color(0xFF8392A0), // cool slate
            Color(0xFF9299A3), // pewter gray
            Color(0xFF849D91), // muted sage-slate
            Color(0xFFA6998B), // warm titanium
        )[id.mod(5)]
        return Color(changes[key] ?: prefs.getInt(key, default.toArgb()))
    }
    fun write(id: Int, wave: Boolean, color: Color) {
        val key = "$song/$id/$wave"
        changes[key] = color.toArgb()
        prefs.edit().putInt(key,color.toArgb()).apply()
    }
}

@Composable
internal fun ColorEditor(colors: TrackColors,id: Int) {
    var open by remember(id) { mutableStateOf(false) }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        AppButton("Track & waveform colors",{open=true})
        for(wave in listOf(false,true))
            Box(Modifier.size(24.dp).background(colors.read(id,wave)))
    }
    if(!open) return
    val fields = remember(id) { mutableStateListOf(*listOf(false,true).map {
        "%06X".format(colors.read(id,it).toArgb() and 0xffffff)
    }.toTypedArray()) }
    AlertDialog(onDismissRequest={open=false},title={Text("Colors · RGB hex")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf("89949E","839FAF","829D8A","A89383","988AA6").forEach { hex ->
                    Box(Modifier.size(30.dp).background(Color(hex.toInt(16) or -16777216))
                        .clickable(onClickLabel="Track #$hex") { fields[0]=hex })
                }
            }
            fields.forEachIndexed { i, field ->
                OutlinedTextField(field,{ if(it.removePrefix("#").matches(Regex("[a-fA-F0-9]{0,6}"))) fields[i]=it.removePrefix("#") },
                    label={ Text(if(i==0) "Track" else "Waveform") }, singleLine=true,
                    trailingIcon={ Box(Modifier.size(24.dp).background(Color((field.toIntOrNull(16) ?: 0) or -16777216))) })
            }
        }
    },confirmButton={AppButton("Apply",{
        fields.forEachIndexed { i,s -> colors.write(id,i==1,Color(s.toInt(16) or -16777216)) }
        open=false
    },enabled=fields.all { it.length==6 })},dismissButton={AppButton("Cancel",{open=false})})
}
