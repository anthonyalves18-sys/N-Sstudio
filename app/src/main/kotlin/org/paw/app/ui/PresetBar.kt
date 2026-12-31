package org.paw.app.ui

import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.paw.app.SongController
import org.paw.app.model.*

private enum class Action { Save, Rename, Duplicate, Overwrite, Delete, Load, Paste }

private object Library {
    @Synchronized fun read(file: AtomicFile): List<FxPreset> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        return decodePresets(file.readFully().decodeToString())
    }

    @Synchronized fun write(file: AtomicFile, previous: List<FxPreset>, items: List<FxPreset>) {
        check(read(file) == previous)
        val bytes = encodePresets(items).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        check(read(file) == items)
    }
}

@Composable
internal fun PresetBar(controller: SongController, trackId: Int, chain: List<Effect>) {
    var open by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<Action?>(null) }
    var selected by remember { mutableStateOf<FxPreset?>(null) }
    var name by remember { mutableStateOf("") }
    val context = LocalContext.current
    val file = remember(context) { AtomicFile(File(context.filesDir, "fx-presets.json")) }
    var items by remember { mutableStateOf<List<FxPreset>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun start(next: Action, item: FxPreset? = null) {
        selected = item
        name = item?.name.orEmpty() + if (next == Action.Duplicate) " copy" else ""
        action = next
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AppButton("Presets", { open = true }, Modifier.weight(1f), padding = 0.dp)
        AppButton("Copy FX", { controller.copyChain(trackId) }, Modifier.weight(1f),
            enabled = chain.isNotEmpty(), padding = 0.dp)
        AppButton("Paste FX", { start(Action.Paste) }, Modifier.weight(1f),
            enabled = controller.copiedChain.isNotEmpty(), padding = 0.dp)
    }
    LaunchedEffect(open) {
        if (open) {
            items = null
            error = null
            try {
                items = withContext(Dispatchers.IO) { Library.read(file) }
            } catch (e: Exception) {
                error = "Could not read presets. Library left unchanged."
            }
        }
    }
    var showFactory by remember { mutableStateOf(false) }
    val task = action
    val list = items.orEmpty()
    if (open && task == null) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("FX presets", style = TitleStyle) },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth(.94f).widthIn(max = 820.dp),
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AppButton(
                            "Factory Vocal (${FACTORY_VOCAL_PRESETS.size})",
                            onClick = { showFactory = true },
                            modifier = Modifier.weight(1f),
                            filled = showFactory,
                            accent = if (showFactory) Colors.accent else Colors.text,
                            height = 30.dp,
                            fontSize = 11.sp,
                            padding = 0.dp,
                        )
                        AppButton(
                            "My Presets (${list.size})",
                            onClick = { showFactory = false },
                            modifier = Modifier.weight(1f),
                            filled = !showFactory,
                            accent = if (!showFactory) Colors.accent else Colors.text,
                            height = 30.dp,
                            fontSize = 11.sp,
                            padding = 0.dp,
                        )
                    }
                    if (showFactory) {
                        Text(
                            "Production-ready vocal chains. Loading keeps any existing Vocal Tune settings and never modifies your saved presets.",
                            style = DimStyle,
                            modifier = Modifier.padding(bottom = 10.dp),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FACTORY_VOCAL_PRESETS.forEach { entry ->
                                val p = entry.preset
                                Column(Modifier.fillMaxWidth().panel().padding(10.dp)) {
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(p.name, style = NameStyle)
                                            Text("${entry.style} · ${p.effects.size} FX", style = MonoDimStyle)
                                        }
                                        TextButton({ start(Action.Load, p) }) { Text("Load") }
                                    }
                                    Text(entry.summary, style = DimStyle)
                                }
                            }
                        }
                    } else {
                        error?.let { Text(it) }
                        if (items == null && error == null) Text("Loading…")
                        if (items != null && list.isEmpty()) Text("Save a chain to reuse it in any project, or switch to Factory Vocal presets above.")
                        PresetBrowser(list, { start(Action.Load, it) }) { item ->
                            Row {
                                TextButton({ start(Action.Rename, item) }) { Text("Rename") }
                                TextButton({ start(Action.Duplicate, item) }) { Text("Duplicate") }
                            }
                            Row {
                                TextButton({ start(Action.Overwrite, item) }, enabled = chain.isNotEmpty()) { Text("Overwrite") }
                                TextButton({ start(Action.Delete, item) }) { Text("Delete") }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton({ start(Action.Save) }, enabled = items != null && chain.isNotEmpty()) { Text("Save current FX") }
            },
            dismissButton = { TextButton({ open = false }) { Text("Close") } },
        )
    }
    if (task == null) return
    val target = selected
    val naming = task in listOf(Action.Save, Action.Duplicate, Action.Rename)
    val clean = name.trim()
    val conflict = list.any { it.name.equals(clean, true) && !(task == Action.Rename && it.id == target?.id) }
    AlertDialog(
        onDismissRequest = { if (!busy) action = null },
        title = { Text("$task FX") },
        text = {
            if (naming) {
                OutlinedTextField(value = name, onValueChange = { if (it.length <= 80) name = it },
                    label = { Text("Preset name") }, singleLine = true, isError = conflict,
                    supportingText = { if (conflict) Text("Name already used") })
            } else Text(when (task) {
                Action.Overwrite -> "Replace “${target?.name}” with this track’s FX?"
                Action.Delete -> "Delete “${target?.name}” from the library?"
                else -> {
                    val incoming=target?.effects ?: controller.copiedChain
                    val note=when {
                        incoming.any { it.pluginId==org.paw.app.TUNE } -> " Includes Vocal Tune settings."
                        chain.any { it.pluginId==org.paw.app.TUNE } -> " Keeps this track’s Tune settings."
                        else -> ""
                    }
                    "Replace this track’s FX with ${target?.name ?: "the copied chain"}?"+note
                }
            })
        },
        dismissButton = { TextButton({ action = null }, enabled = !busy) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = !busy && (!naming || clean.isNotEmpty() && !conflict), onClick = {
                val next = when (task) {
                    Action.Load, Action.Paste -> {
                        controller.replaceChain(trackId, target?.effects ?: controller.copiedChain)
                        open = false
                        action = null
                        return@TextButton
                    }
                    Action.Save -> list + FxPreset(clean, chain)
                    Action.Duplicate -> list + FxPreset(clean, requireNotNull(target).effects)
                    Action.Delete -> list.filterNot { it.id == target?.id }
                    Action.Overwrite -> list.map { if (it.id == target?.id) it.copy(effects = chain) else it }
                    Action.Rename -> list.map { if (it.id == target?.id) it.copy(name = clean) else it }
                }
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { Library.write(file, list, next) }
                        items = next
                        error = null
                    } catch (e: Exception) {
                        error = "Could not verify save. Close and reopen presets."
                        items = null
                    } finally {
                        busy = false
                        action = null
                    }
                }
            }) { Text(task.name) }
        },
    )
}

// Library metadata follows stable IDs. Saving a favorite never rewrites a chain.
@Composable
internal fun PresetBrowser(items: List<FxPreset>, load: (FxPreset)->Unit,
                           actions: @Composable (FxPreset)->Unit) {
    val context=LocalContext.current
    val prefs=remember(context) {context.getSharedPreferences("preset-display",0)}
    var query by remember { mutableStateOf("") }
    var onlyStars by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val stars=remember(items) { mutableStateMapOf<String,Boolean>().apply {
        items.forEach { put(it.id,prefs.getBoolean(it.id,false)) }
    } }
    val categories=remember(items) { mutableStateMapOf<String,String>().apply {
        items.forEach { put(it.id,prefs.getString("group/"+it.id,"").orEmpty()) }
    } }
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        OutlinedTextField(query,{query=it},label={Text("Name or category")},singleLine=true,modifier=Modifier.weight(1f))
        HSpace(8.dp)
        Toggle("★",onlyStars,Colors.warn,{onlyStars=!onlyStars},Modifier.width(48.dp))
    }
    VSpace(12.dp)
    val matches=items.filter {
        (!onlyStars || stars[it.id]==true) &&
            (it.name.contains(query,true) || categories[it.id].orEmpty().contains(query,true))
    }
    if(items.isNotEmpty() && matches.isEmpty()) Text("No matching presets",style=DimStyle)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols=if(maxWidth>=580.dp) 2 else 1
        val w=(maxWidth-8.dp*(cols-1))/cols
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            matches.chunked(cols).forEach { group ->
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    group.forEach { p ->
                        val id=p.id
                        val favorite=stars[id]==true
                        Column(Modifier.width(w).panel().padding(8.dp)) {
                            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(p.name,style=NameStyle)
                                    Text(listOf(categories[id].orEmpty(),"${p.effects.size} FX").filter { it.isNotBlank() }.joinToString(" · "),style=DimStyle)
                                }
                                TextButton(onClick={
                                    stars[id]=!favorite
                                    prefs.edit().putBoolean(id,!favorite).apply()
                                }) { Text(if(favorite) "★" else "☆",style=TitleStyle) }
                            }
                            Row {
                                TextButton({load(p)}) { Text("Load") }
                                TextButton({expanded=if(expanded==id) null else id}) { Text("Manage") }
                            }
                            if(expanded==id) {
                                OutlinedTextField(categories[id].orEmpty(),{ value ->
                                    categories[id]=value.take(48)
                                    prefs.edit().putString("group/$id",value.take(48)).apply()
                                },label={ Text("Category") },singleLine=true)
                                actions(p)
                            }
                        }
                    }
                }
            }
        }
    }
}
