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
    val task = action
    val list = items.orEmpty()
    if (open && task == null) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("FX presets") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    error?.let { Text(it) }
                    if (items == null && error == null) Text("Loading…")
                    if (items != null && list.isEmpty()) Text("Save a chain to reuse it in any project.")
                    for (item in list) {
                        HorizontalDivider()
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        Row {
                            TextButton({ start(Action.Load, item) }) { Text("Load") }
                            TextButton({ start(Action.Rename, item) }) { Text("Rename") }
                            TextButton({ start(Action.Duplicate, item) }) { Text("Duplicate") }
                        }
                        Row {
                            TextButton({ start(Action.Overwrite, item) }, enabled = chain.isNotEmpty()) { Text("Overwrite") }
                            TextButton({ start(Action.Delete, item) }) { Text("Delete") }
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
                else -> "Replace this track’s FX with ${target?.name ?: "the copied chain"}?"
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
