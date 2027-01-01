package org.paw.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.model.*

private enum class Action { Save, Rename, Duplicate, Overwrite, Delete, Load }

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

internal fun copyTextToClipboard(context: Context, label: String, text: String): Boolean {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    return true
}

internal fun readTextFromClipboard(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0)?.coerceToText(context)?.toString()
}

@Composable
internal fun PresetBar(controller: SongController, trackId: Int, chain: List<Effect>) {
    var open by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<Action?>(null) }
    var selected by remember { mutableStateOf<FxPreset?>(null) }
    var name by remember { mutableStateOf("") }
    var showCopyOptions by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val file = remember(context) { AtomicFile(File(context.filesDir, "fx-presets.json")) }
    var items by remember { mutableStateOf<List<FxPreset>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val track = controller.song.track(trackId)
    val hasNonTune = chain.any { it.pluginId != TUNE }
    val hasTune = chain.any { it.pluginId == TUNE }
    val hasPocket = track != null && track.pocketSource > 0 && track.pocketDepth != 0

    fun start(next: Action, item: FxPreset? = null) {
        selected = item
        name = item?.name.orEmpty() + if (next == Action.Duplicate) " copy" else ""
        action = next
    }

    fun performCopy(includeTune: Boolean, includePocket: Boolean) {
        val json = controller.exportTrackNosFx(
            trackId = trackId,
            includeVocalTune = includeTune,
            includeVocalPocket = includePocket,
        ) ?: return
        controller.copyChain(trackId)
        val ok = copyTextToClipboard(context, "NôS Studio FX Chain", json)
        val extra = buildList {
            if (includeTune && hasTune) add("Vocal Tune")
            if (includePocket && hasPocket) add("Vocal Pocket")
        }
        val suffix = if (extra.isEmpty()) "" else " + ${extra.joinToString(" & ")}"
        controller.message = if (ok) {
            "Copied NOSFX chain$suffix to clipboard"
        } else {
            "Copied chain internally (clipboard unavailable)"
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppButton("Presets", { open = true }, Modifier.weight(1f), padding = 0.dp)
            AppButton(
                "Copy FX",
                onClick = {
                    if (hasTune || hasPocket) showCopyOptions = true
                    else performCopy(includeTune = false, includePocket = false)
                },
                modifier = Modifier.weight(1f),
                enabled = hasNonTune,
                padding = 0.dp,
            )
            AppButton(
                "Paste FX",
                onClick = { showPasteDialog = true },
                modifier = Modifier.weight(1f),
                enabled = true,
                padding = 0.dp,
            )
        }
        AppButton(
            "Copy FX Reference",
            onClick = {
                val ref = NosFxCatalog.compactAssistantReference()
                val ok = copyTextToClipboard(context, "NôS Studio FX Reference", ref)
                controller.message = if (ok) {
                    "Copied compact NOSFX v$NOSFX_VERSION reference (${NosFxCatalog.effects.size} effects)"
                } else {
                    "Clipboard unavailable"
                }
            },
            modifier = Modifier.fillMaxWidth(),
            height = 28.dp,
            fontSize = 10.sp,
            padding = 0.dp,
        )
    }

    if (showCopyOptions) {
        var includeTune by remember { mutableStateOf(false) }
        var includePocket by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showCopyOptions = false },
            title = { Text("Copy FX as NOSFX JSON", style = TitleStyle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Copies this track's ordered FX chain as plain-text NOSFX v$NOSFX_VERSION JSON. No recordings or file paths are included.",
                        style = DimStyle,
                    )
                    if (hasTune) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = includeTune, onCheckedChange = { includeTune = it })
                            Text("Include Vocal Tune settings", style = BodyStyle)
                        }
                    }
                    if (hasPocket) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = includePocket, onCheckedChange = { includePocket = it })
                            Text("Include Vocal Pocket settings", style = BodyStyle)
                        }
                    }
                }
            },
            dismissButton = { TextButton({ showCopyOptions = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton({
                    showCopyOptions = false
                    performCopy(includeTune = includeTune, includePocket = includePocket)
                }) { Text("Copy JSON") }
            },
        )
    }

    if (showPasteDialog) {
        NosFxImportDialog(
            controller = controller,
            trackId = trackId,
            presetFile = file,
            onDismiss = { showPasteDialog = false },
            onReadClipboard = { readTextFromClipboard(context) },
        )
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
                                    Row(verticalAlignment = Alignment.CenterVertically) {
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
                    val incoming = target?.effects ?: emptyList()
                    val note = when {
                        incoming.any { it.pluginId == TUNE } -> " Includes Vocal Tune settings."
                        chain.any { it.pluginId == TUNE } -> " Keeps this track’s Tune settings."
                        else -> ""
                    }
                    "Replace this track’s FX with ${target?.name ?: "the selected preset"}?$note"
                }
            })
        },
        dismissButton = { TextButton({ action = null }, enabled = !busy) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = !busy && (!naming || clean.isNotEmpty() && !conflict), onClick = {
                val next = when (task) {
                    Action.Load -> {
                        controller.replaceChain(trackId, target?.effects ?: emptyList())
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

/**
 * Editable, strictly validated NOSFX v1 paste & import preview dialog.
 * Never reads the system clipboard automatically on open — only on explicit button tap.
 */
@Composable
internal fun NosFxImportDialog(
    controller: SongController,
    trackId: Int,
    presetFile: AtomicFile,
    onDismiss: () -> Unit,
    onReadClipboard: () -> String?,
    initialText: String = "",
) {
    var rawText by remember { mutableStateOf(initialText) }
    var clipboardHint by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf(NosFxApplyMode.Replace) }
    var confirmDropOrphans by remember { mutableStateOf(false) }
    var savingPreset by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }
    var existingPresets by remember { mutableStateOf<List<FxPreset>?>(null) }
    var presetSaveError by remember { mutableStateOf<String?>(null) }
    var presetBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val parseResult = remember(rawText) {
        if (rawText.isBlank()) null else NosFxCodec.parse(rawText)
    }
    val validDoc = (parseResult as? NosFxParseResult.Valid)?.document
    val preview = remember(validDoc, mode, trackId, controller.song) {
        validDoc?.let { controller.previewNosFxImport(trackId, it, mode) }
    }

    LaunchedEffect(validDoc?.name, mode) {
        confirmDropOrphans = false
        if (validDoc != null && presetName.isBlank()) presetName = validDoc.name
    }

    LaunchedEffect(savingPreset) {
        if (savingPreset) {
            presetSaveError = null
            existingPresets = try {
                withContext(Dispatchers.IO) { Library.read(presetFile) }
            } catch (_: Exception) {
                presetSaveError = "Could not read existing preset library."
                null
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(.95f).widthIn(max = 760.dp).imePadding(),
        title = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Paste FX (NOSFX v$NOSFX_VERSION)", style = TitleStyle)
                val targetName = controller.song.track(trackId)?.name ?: "Track"
                Text("→ $targetName", style = MonoDimStyle, color = Colors.accent)
            }
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Explicit clipboard read row (never auto-reads clipboard)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppButton(
                        "Paste Clipboard",
                        onClick = {
                            val clip = onReadClipboard()
                            if (clip.isNullOrBlank()) {
                                clipboardHint = "Clipboard is empty or has no text."
                            } else {
                                rawText = clip
                                clipboardHint = null
                            }
                        },
                        filled = true,
                        accent = Colors.accent,
                        height = 30.dp,
                        fontSize = 11.sp,
                        padding = 10.dp,
                    )
                    if (controller.copiedChain.isNotEmpty()) {
                        AppButton(
                            "Use Track Copy",
                            onClick = {
                                val srcTrack = controller.song.track(trackId)
                                val tempTrack = (srcTrack ?: Track(trackId, "Copied Chain")).copy(effects = controller.copiedChain)
                                rawText = NosFxCodec.exportTrack(tempTrack, controller.song, presetName = "Copied FX")
                                clipboardHint = null
                            },
                            height = 30.dp,
                            fontSize = 11.sp,
                            padding = 10.dp,
                        )
                    }
                    if (rawText.isNotEmpty()) {
                        AppButton(
                            "Clear",
                            onClick = {
                                rawText = ""
                                clipboardHint = null
                                savingPreset = false
                            },
                            height = 30.dp,
                            fontSize = 11.sp,
                            padding = 8.dp,
                        )
                    }
                }
                clipboardHint?.let { Text(it, style = DimStyle, color = Colors.warn) }

                OutlinedTextField(
                    value = rawText,
                    onValueChange = { rawText = it; clipboardHint = null },
                    label = { Text("NOSFX JSON or ```json fenced block") },
                    placeholder = { Text("Tap 'Paste Clipboard' or paste NOSFX JSON here…", style = DimStyle) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 180.dp),
                    textStyle = MonoStyle.copy(fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                    maxLines = 8,
                    isError = parseResult is NosFxParseResult.Invalid,
                )

                // Validation Errors (never clamps or substitutes)
                if (parseResult is NosFxParseResult.Invalid) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(Colors.red.copy(alpha = 0.08f), RoundedCornerShape(4.dp))
                            .border(1.dp, Colors.red.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "Validation failed (${parseResult.errors.size} issue${if (parseResult.errors.size == 1) "" else "s"}) — track unchanged",
                            style = NameStyle.copy(color = Colors.red, fontSize = 11.sp),
                        )
                        parseResult.errors.take(6).forEach { err ->
                            Text("• $err", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.text))
                        }
                        if (parseResult.errors.size > 6) {
                            Text("…and ${parseResult.errors.size - 6} more issue(s).", style = DimStyle)
                        }
                    }
                }

                // Structured Valid Preview
                if (validDoc != null && preview != null) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(Colors.raised, RoundedCornerShape(4.dp))
                            .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Preview: ${preview.presetName}", style = NameStyle.copy(fontSize = 12.sp))
                                Text(
                                    "Target: ${preview.trackName} · ${validDoc.effects.size} FX · ${if (mode == NosFxApplyMode.Replace) "Replace chain" else "Append to chain"}",
                                    style = MonoDimStyle.copy(fontSize = 10.sp),
                                )
                            }
                            Text(
                                if (preview.canApply) "VALID" else "BLOCKED",
                                style = MonoStyle.copy(
                                    fontSize = 10.sp,
                                    color = if (preview.canApply) Colors.green else Colors.red,
                                ),
                            )
                        }

                        // Apply mode switcher
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AppButton(
                                "Replace current chain",
                                onClick = { mode = NosFxApplyMode.Replace; savingPreset = false },
                                modifier = Modifier.weight(1f),
                                filled = mode == NosFxApplyMode.Replace && !savingPreset,
                                accent = if (mode == NosFxApplyMode.Replace && !savingPreset) Colors.accent else Colors.text,
                                height = 28.dp,
                                fontSize = 10.sp,
                                padding = 0.dp,
                            )
                            AppButton(
                                "Append to chain",
                                onClick = { mode = NosFxApplyMode.Append; savingPreset = false },
                                modifier = Modifier.weight(1f),
                                filled = mode == NosFxApplyMode.Append && !savingPreset,
                                accent = if (mode == NosFxApplyMode.Append && !savingPreset) Colors.accent else Colors.text,
                                height = 28.dp,
                                fontSize = 10.sp,
                                padding = 0.dp,
                            )
                            AppButton(
                                "Save as preset",
                                onClick = { savingPreset = !savingPreset; presetName = validDoc.name },
                                filled = savingPreset,
                                accent = if (savingPreset) Colors.accent else Colors.text,
                                height = 28.dp,
                                fontSize = 10.sp,
                                padding = 8.dp,
                            )
                        }

                        // Ordered effects summary
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            validDoc.effects.forEachIndexed { idx, entry ->
                                val spec = NosFxCatalog.byId[entry.effect.pluginId]
                                val fxLabel = spec?.name ?: entry.effect.pluginId
                                val stateTag = if (entry.effect.bypass) "BYP" else "${(entry.effect.mix * 100f).toInt()}%"
                                val defText = when {
                                    entry.defaultedParams.isEmpty() -> "all params explicit"
                                    entry.defaultedParams.size <= 3 -> "defaults: ${entry.defaultedParams.joinToString()}"
                                    else -> "${entry.defaultedParams.size} defaulted params"
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .background(Colors.surface, RoundedCornerShape(3.dp))
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("%02d".format(idx + 1), style = MonoDimStyle.copy(fontSize = 9.sp))
                                    Column(Modifier.weight(1f)) {
                                        Text(fxLabel, style = NameStyle.copy(fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(defText, style = MonoDimStyle.copy(fontSize = 9.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text(
                                        stateTag,
                                        style = MonoStyle.copy(
                                            fontSize = 10.sp,
                                            color = if (entry.effect.bypass) Colors.muted else Colors.accent,
                                        ),
                                    )
                                }
                            }
                        }

                        // Optional sections status
                        Text(
                            "Vocal Tune: ${preview.tuneSummary}   ·   Vocal Pocket: ${preview.pocketSummary}",
                            style = MonoDimStyle.copy(fontSize = 10.sp),
                        )

                        preview.blockingError?.let { blk ->
                            Text("Blocked: $blk", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.red))
                        }

                        preview.warnings.forEach { warn ->
                            Text("Note: $warn", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.warn))
                        }

                        if (preview.orphanedAutomation.isNotEmpty() && !savingPreset) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(Colors.warn.copy(alpha = 0.08f), RoundedCornerShape(4.dp))
                                    .border(1.dp, Colors.warn.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    "Orphaned FX automation warning (${preview.orphanedAutomation.size} lane${if (preview.orphanedAutomation.size == 1) "" else "s"})",
                                    style = NameStyle.copy(fontSize = 10.sp, color = Colors.warn),
                                )
                                preview.orphanedAutomation.take(4).forEach { lane ->
                                    Text("• $lane", style = MonoStyle.copy(fontSize = 10.sp))
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = confirmDropOrphans,
                                        onCheckedChange = { confirmDropOrphans = it },
                                    )
                                    Text("Remove orphaned FX automation lanes (undoable)", style = BodyStyle.copy(fontSize = 11.sp))
                                }
                            }
                        }

                        // Inline Save-as-Preset with explicit name-conflict handling
                        if (savingPreset) {
                            val list = existingPresets.orEmpty()
                            val cleanName = presetName.trim()
                            val conflictPreset = list.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(Colors.surface, RoundedCornerShape(4.dp))
                                    .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedTextField(
                                    value = presetName,
                                    onValueChange = { if (it.length <= NOSFX_MAX_NAME_LEN) presetName = it },
                                    label = { Text("Preset name") },
                                    singleLine = true,
                                    isError = conflictPreset != null,
                                    supportingText = {
                                        if (conflictPreset != null) {
                                            Text("Preset \"${conflictPreset.name}\" already exists — rename above or choose Overwrite.")
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                presetSaveError?.let { Text(it, style = MonoStyle.copy(fontSize = 10.sp, color = Colors.red)) }
                                val effectsToSave = validDoc.effects.map { it.effect }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (conflictPreset == null) {
                                        AppButton(
                                            "Save Preset",
                                            onClick = {
                                                val prev = existingPresets ?: return@AppButton
                                                presetBusy = true
                                                scope.launch {
                                                    try {
                                                        val next = prev + FxPreset(cleanName, effectsToSave)
                                                        withContext(Dispatchers.IO) { Library.write(presetFile, prev, next) }
                                                        controller.message = "Saved preset \"$cleanName\" (${effectsToSave.size} FX)"
                                                        onDismiss()
                                                    } catch (_: Exception) {
                                                        presetSaveError = "Could not save preset."
                                                    } finally {
                                                        presetBusy = false
                                                    }
                                                }
                                            },
                                            enabled = !presetBusy && existingPresets != null && cleanName.isNotEmpty(),
                                            filled = true,
                                            accent = Colors.accent,
                                            height = 30.dp,
                                            fontSize = 11.sp,
                                            padding = 10.dp,
                                        )
                                    } else {
                                        AppButton(
                                            "Overwrite \"${conflictPreset.name}\"",
                                            onClick = {
                                                val prev = existingPresets ?: return@AppButton
                                                presetBusy = true
                                                scope.launch {
                                                    try {
                                                        val next = prev.map {
                                                            if (it.id == conflictPreset.id) it.copy(effects = effectsToSave) else it
                                                        }
                                                        withContext(Dispatchers.IO) { Library.write(presetFile, prev, next) }
                                                        controller.message = "Overwrote preset \"${conflictPreset.name}\" (${effectsToSave.size} FX)"
                                                        onDismiss()
                                                    } catch (_: Exception) {
                                                        presetSaveError = "Could not overwrite preset."
                                                    } finally {
                                                        presetBusy = false
                                                    }
                                                }
                                            },
                                            enabled = !presetBusy && existingPresets != null,
                                            filled = true,
                                            accent = Colors.warn,
                                            height = 30.dp,
                                            fontSize = 11.sp,
                                            padding = 10.dp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            if (!savingPreset) {
                val canCommit = validDoc != null && preview != null && preview.canApply &&
                    (preview.orphanedAutomation.isEmpty() || confirmDropOrphans)
                TextButton(
                    enabled = canCommit,
                    onClick = {
                        val doc = validDoc ?: return@TextButton
                        if (controller.applyNosFxImport(trackId, doc, mode, allowDropOrphanedAutomation = confirmDropOrphans)) {
                            onDismiss()
                        }
                    },
                ) {
                    Text(if (mode == NosFxApplyMode.Append) "Append FX" else "Replace FX")
                }
            }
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
