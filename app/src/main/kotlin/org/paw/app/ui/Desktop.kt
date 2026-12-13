package org.paw.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import org.paw.app.R
import org.paw.app.SongController
import org.paw.app.model.ProjectStore

data class StudioFiles(
    val recent:List<ProjectStore.Entry> = emptyList(),
    val open:(ProjectStore.Entry)->Unit={}, val create:()->Unit={},
    val scale:Int=100, val resize:(Int)->Unit={}, val saveAs:(String)->Unit={}
)

@Composable
internal fun Tool(icon:Int, desc:String, active:Boolean=false, ink:Color=Ceramic.porcelain,
                  size:Dp=30.dp, enabled:Boolean=true, action:()->Unit) {
    val interaction=remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    Box(Modifier.size(size).clip(RoundedCornerShape(6.dp))
        .background(when { pressed -> Ceramic.silver
            active -> Ceramic.cyan
            hover -> ink.copy(alpha=.12f)
            else -> Color.Transparent })
        .hoverable(interaction).clickable(interactionSource=interaction,indication=null,enabled=enabled,
            onClickLabel=desc,onClick=action),contentAlignment=Alignment.Center) {
        Icon(painterResource(icon),desc,Modifier.size(size*.56f),
            tint=if(!enabled) ink.copy(alpha=.28f) else if(active || pressed) Ceramic.graphite else ink)
        if(hover) Popup(alignment=Alignment.BottomStart,offset=IntOffset(0,54)) {
            Text(desc,Modifier.background(Ceramic.graphite).padding(6.dp),style=LabelStyle.copy(color=Ceramic.porcelain))
        }
    }
}

@Composable
internal fun desktopKeys(c:SongController,library:()->Unit):Modifier {
    val focus=remember(c) { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    return Modifier.focusRequester(focus).onKeyEvent {
        if(it.type!=KeyEventType.KeyDown) return@onKeyEvent false
        when {
            it.key==Key.Spacebar -> c.playPause()
            !it.isCtrlPressed -> return@onKeyEvent false
            it.key==Key.Z && !it.isShiftPressed -> c.undo()
            it.key==Key.Y || it.key==Key.Z -> c.redo()
            it.key==Key.S -> c.flushProject()
            it.key==Key.O -> library()
            it.key==Key.D -> c.selectedClip?.let { (t,id)->c.duplicateClip(t,id) }
            else -> return@onKeyEvent false
        }
        true
    }.focusable()
}

@Composable
internal fun DesktopMenu(c:SongController,ui:SongUi,files:StudioFiles,tl:TimelineState,library:()->Unit,
                         settings:()->Unit,rename:(String)->Boolean,canExport:Boolean,export:()->Unit) {
    var engineer by remember {mutableStateOf(false)}
    if(engineer) EngineerWindow(c,ui,tl) {engineer=false}
    var menu by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if(it.isNotEmpty()) c.importRecordings(it)
    }
    if(title.isNotEmpty()) AlertDialog(onDismissRequest={title=""},title={Text(title)},
        text={OutlinedTextField(name,{name=it},singleLine=true,label={Text("Project name")})},
        confirmButton={TextButton(enabled=name.isNotBlank(),onClick={
            if(title=="Save as") { files.saveAs(name.trim()); title="" }
            else if(rename(name.trim())) title="" else c.message="Cannot rename this project"
        }) { Text("Save") }},dismissButton={TextButton({title=""}) { Text("Cancel") }})
    @Composable fun item(label:String,enabled:Boolean=true,run:()->Unit) {
        DropdownMenuItem(text={Text(label,style=BodyStyle)},enabled=enabled,modifier=Modifier.height(34.dp),
            onClick={menu="";run()})
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide=maxWidth>=510.dp
        Row(Modifier.fillMaxWidth().height(34.dp),verticalAlignment=Alignment.CenterVertically) {
            if(wide) Text("NôS",Modifier.padding(horizontal=10.dp),style=TitleStyle.copy(color=Ceramic.cyan,fontSize=15.sp))
            for(label in listOf("File","Edit","View")) Box {
                Text(label,Modifier.clickable {menu=label}.padding(horizontal=7.dp,vertical=6.dp),
                    style=NameStyle.copy(color=Ceramic.porcelain,fontSize=12.sp))
                DropdownMenu(menu==label,{menu=""},containerColor=Ceramic.porcelain) {
                    when(label) {
                        "File" -> {
                            item("New project",run=files.create)
                            item("Open project    Ctrl O",run=library)
                            item("Save    Ctrl S") { c.flushProject() }
                            item("Save as") { title="Save as";name=c.song.name+" copy" }
                            item("Rename") { title="Rename";name=c.song.name }
                            item("Import audio") { picker.launch(arrayOf("audio/*")) }
                            item("Export audio",canExport,export)
                            item("Manage projects",run=library)
                            if(files.recent.isNotEmpty()) {
                                HorizontalDivider()
                                Text("Recent projects",Modifier.padding(12.dp),style=DimStyle)
                                files.recent.forEach { entry->item(entry.name) {files.open(entry)} }
                            }
                        }
                        "Edit" -> {
                            item("Undo    Ctrl Z",c.canUndo) {c.undo()}
                            item("Redo    Ctrl Y",c.canRedo) {c.redo()}
                            item("Duplicate    Ctrl D",c.selectedClip!=null) {c.selectedClip?.let { (t,id)->c.duplicateClip(t,id) }}
                            item("Add audio track") {c.addTrack()}
                            item("Add beat track") {selectTrack(c,ui,c.addBeatTrack())}
                            item("Takes") {ui.open(SongPanel.Takes)}
                        }
                        else -> {
                            SongMode.entries.forEach { m->item(m.name) {ui.close();ui.mode=m} }
                            item("Track height   "+listOf("S","M","L")[ui.laneSize]) { ui.laneSize=(ui.laneSize+1)%3 }
                            item("AI Engineer") {engineer=true}
                            item("Audio I/O") {ui.open(SongPanel.Io)}
                            item("Settings",run=settings)
                            HorizontalDivider()
                            listOf(75,85,100,125,150).forEach { n->item("Scale   $n%",files.scale!=n) {files.resize(n)} }
                        }
                    }
                }
            }
            Text("AI",Modifier.clip(RoundedCornerShape(5.dp)).background(Ceramic.midnight).clickable(onClickLabel="AI Engineer"){engineer=true}.padding(horizontal=9.dp,vertical=5.dp),style=MonoStyle.copy(color=Ceramic.cyan))
            Text(c.song.name,Modifier.weight(1f).padding(horizontal=6.dp),maxLines=1,overflow=TextOverflow.Ellipsis,
                style=NameStyle.copy(color=Ceramic.silver,fontSize=12.sp))
            if(wide || c.saveStatus=="Save failed") Text(c.saveStatus,Modifier.padding(end=8.dp),style=LabelStyle.copy(
                color=if(c.saveStatus=="Save failed") Ceramic.red else Ceramic.green),maxLines=1)
            Tool(R.drawable.lc_panels_top_left,"Arrangement",ui.mode==SongMode.Tracks) {ui.close();ui.mode=SongMode.Tracks}
            Tool(R.drawable.lc_sliders_vertical,"Mixer",ui.mode==SongMode.Mix) {ui.close();ui.mode=SongMode.Mix}
            if(wide) Tool(R.drawable.lc_settings_2,"Settings",action=settings)
        }
    }
}
