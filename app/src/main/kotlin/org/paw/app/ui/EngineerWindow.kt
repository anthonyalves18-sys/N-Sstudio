package org.paw.app.ui

import android.view.WindowManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import org.paw.app.*
import org.paw.app.R
import java.util.Date

@Composable
internal fun EngineerWindow(c:SongController,ui:SongUi,tl:TimelineState,close:()->Unit) {
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,
        dismissOnClickOutside=false,dismissOnBackPress=false)) {
        val context=LocalContext.current.applicationContext
        val scope=rememberCoroutineScope()
        val d=remember(c) {EngineerDesk(context,c,scope)}
        val window=(LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(d,window) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {d.stop();d.cancel()}
        }
        LaunchedEffect(d) {if(d.sessions.isNotEmpty()) d.load(0)}
        EngineerSurface(d,close) { r,action->
            if(d.navigate(ui,tl,r,action)) close()
        }
    }
}

internal fun EngineerDesk.navigate(ui:SongUi,tl:TimelineState,r:Advice,action:String):Boolean {
    val reviewed=report?.versions?.firstOrNull()?.song?.track(r.track)
    val current=c.song.track(r.track)
    val clip=current?.clips?.find {it.id==r.clip}
    if(clip==null || clip!=reviewed?.clips?.find {it.id==r.clip} ||
        r.span.from<clip.start || r.span.until>clip.end || !c.engineerIdle()) {
        progress="Clip changed or transport busy."
        return false
    }
    stop()
    ui.panel=null
    ui.mode=SongMode.Tracks
    selectTrack(c,ui,r.track)
    c.selectedClip=r.track to r.clip
    val loop=action=="Loop"
    val a=if(loop) maxOf(0L,r.span.from-RATE/2) else r.span.from
    c.seek(a)
    tl.showFrame(a)
    if(loop) {
        c.setLoopRegion(a,maxOf(a+RATE,r.span.until+RATE/2))
        c.playPause()
    }
    if(action=="Pitch" || action=="FX") {
        ui.open(SongPanel.Inspector(r.track,InspectorTab.Fx))
        if(action=="Pitch") ui.windows.openNote(r.track,r.clip,(r.span.from+r.span.until)/2)
        else if(r.action=="set") {
            // A previously reviewed insert can move when Tune is enabled.
            val pid=reviewed?.effects?.getOrNull(r.slot)?.pluginId
            val chain=current?.effects.orEmpty()
            val slot=if(chain.getOrNull(r.slot)?.pluginId==pid) r.slot
                else chain.indices.singleOrNull {chain[it].pluginId==pid}
            if(pid!=null && slot!=null) ui.windows.open(OpenFx(r.track,slot,pid))
        }
    }
    return true
}

@Composable
internal fun EngineerSurface(d:EngineerDesk,close:()->Unit,jump:(Advice,String)->Unit) {
    Column(Modifier.widthIn(max=920.dp).fillMaxWidth(.98f).fillMaxHeight(.96f)
        .background(Colors.panel).imePadding()) {
        Row(Modifier.fillMaxWidth().background(Colors.well).padding(8.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text("AI PRODUCER",style=MonoStyle.copy(color=Colors.accent),modifier=Modifier.weight(1f))
            if(d.busy) AppButton("Cancel",{d.cancel()})
            else Tool(R.drawable.lc_x,"Close",action=close)
        }
        if(d.progress.isNotEmpty() || d.usage.isNotEmpty() || d.lastApiError.isNotEmpty()) {
            var showErrTrace by remember(d.lastApiError,d.lastApiLogs.size) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().background(Colors.surface).padding(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                if(d.progress.isNotEmpty()) Text(d.progress,style=NameStyle)
                if(d.usage.isNotEmpty()) Text(d.usage,style=MonoDimStyle)
                if(!d.busy && d.lastApiError.isNotEmpty()) {
                    Text("Exact API error · "+d.lastApiError,style=MonoDimStyle)
                    if(d.lastApiLogs.isNotEmpty()) {
                        AppButton(if(showErrTrace) "Hide API attempt log (${d.lastApiLogs.size})" else "Show API attempt log (${d.lastApiLogs.size})",
                            {showErrTrace=!showErrTrace},padding=4.dp)
                        if(showErrTrace) {
                            Column(Modifier.fillMaxWidth().heightIn(max=160.dp).verticalScroll(rememberScrollState()),
                                verticalArrangement=Arrangement.spacedBy(2.dp)) {
                                d.lastApiLogs.forEach { entry -> Text(entry.formatLine(),style=MonoDimStyle) }
                            }
                        }
                    }
                }
            }
        }
        if(d.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth(),color=Colors.accent)
            Text("The project stays unchanged until the final review. Cancellation may wait for a local render.",Modifier.padding(16.dp),style=BodyStyle)
        } else {
            Segmented(listOf("Session","Report","Settings"),d.page,{d.stop();d.page=it},Modifier.fillMaxWidth())
            key(d.page,d.selected) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    when(d.page) {
                        0->SessionControls(d)
                        1->EngineeringReport(d,jump)
                        else->EngineerSettings(d)
                    }
                }
            }
        }
    }
}

@Composable private fun EngineerSettings(d:EngineerDesk) {
    var key by remember {mutableStateOf("")}
    Text("Gemini  /  Personal access",style=TitleStyle)
    Text(if(d.hasKey) "Encrypted key saved on this device." else "Use your own Google Gemini API key. Never paste it into session instructions.",style=BodyStyle)
    OutlinedTextField(key,{key=it},Modifier.fillMaxWidth(),label={Text(if(d.hasKey) "Replacement key" else "API key")},
        visualTransformation=PasswordVisualTransformation(),singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        AppButton("Save key",{d.key(key);key=""},enabled=key.isNotBlank(),filled=true)
        AppButton("Test connection",{d.test(false)},enabled=d.hasKey && d.limits()!=null)
        AppButton("Test audio connection",{d.test(true)},enabled=d.hasKey && d.limits()!=null)
        AppButton("Forget",{d.key("")},enabled=d.hasKey)
    }
    Text("Test connection sends text only. Test audio connection sends a 0.5 s synthetic tone (never your recordings) with the recommendation schema. Both use your saved key.",style=DimStyle)
    HorizontalDivider()
    AppButton("Discover Gemini models",{d.discover()},enabled=d.hasKey)
    Choice("Model",d.models,d.models.indexOf(d.code)) {d.chooseModel(d.models[it])}
    if(Model.supportsThinkingCode(d.code)) {
        val levels=listOf("Default","LOW","MEDIUM","HIGH")
        Choice("Thinking · test after changing",levels,levels.indexOf(d.thinking)) {d.chooseModel(d.code,levels[it])}
    }
    Text(if(d.checked) "Audio and structured response accepted in the last test."
        else "Candidate only. Test audio before use. Availability does not guarantee free access.",style=DimStyle)
    HorizontalDivider()
    Text("Reliability  /  retries, fallback & upload reuse",style=NameStyle)
    val fbOptions=d.fallbackOptions()
    val fbIndex=fbOptions.indexOfFirst { it.first==d.fallbackSetting }.coerceAtLeast(0)
    Choice("Fallback model (free-tier audio)",fbOptions.map { it.second },fbIndex) { d.chooseFallback(fbOptions[it].first) }
    Text("Active fallback chain: "+d.fallbackSummary()+". Automatically switches on sustained HTTP 503/429/404 and stays on the healthy model for the session. Global cap: max "+d.maxPerCallHttpAttempts()+" HTTP attempts/call, "+d.maxSessionHttpAttempts()+"/session.",style=DimStyle)
    val retryChoices=listOf(0 to "Off (0 retries)",2 to "2 retries (fast)",4 to "4 retries (recommended)",6 to "6 retries (patient)")
    val retryIndex=retryChoices.indexOfFirst { it.first==d.maxRetries }.let { if(it>=0) it else 2 }
    Choice("Auto-retry (exponential backoff)",retryChoices.map { it.second },retryIndex) { d.chooseMaxRetries(retryChoices[it].first) }
    Toggle(if(d.useFilesApi) "Reuse audio uploads (Gemini Files API: ON)" else "Reuse audio uploads (Gemini Files API: OFF)",
        d.useFilesApi,Colors.accent,{d.toggleFilesApi()})
    Text("Uploads audio > 64 KB once (stored 48 h free) and references it by fileUri to save upload bandwidth and reduce timeouts across retries and turns. Does NOT reduce model input tokens — stateless generateContent still counts audio tokens unless Google reports model context cache hits.",style=DimStyle)
    HorizontalDivider()
    Text("Holistic multipass refines the complete mix each pass, revisiting earlier decisions freely and retaining the best verified result.",style=BodyStyle)
    var count by remember {mutableStateOf(d.passes.toString())}
    OutlinedTextField(count,{v->if(v.length<=6 && v.all {it.isDigit()}) {
        count=v
        d.passes=v.toIntOrNull()?.coerceAtLeast(1) ?: 1
        d.rememberLimits()
    }},singleLine=true,label={Text("Holistic refinement passes per stage · minimum 1")})
    OutlinedTextField(d.cap,{d.cap=it;d.rememberLimits()},Modifier.fillMaxWidth(),singleLine=true,
        label={Text("Estimated USD ceiling · blank disables")},isError=d.limits()==null,
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
    val m=d.model
    if(!m.priced) Text("Unknown rates. Clear the ceiling only if you accept unestimated costs.",style=NameStyle) else
    Text("Budget rates per million tokens · USD "+m.input+" input / "+m.output+" output. Conservative estimates exclude free allowances. Google billing can differ. Use provider quotas too.",style=DimStyle)
    Text(d.totals(),style=MonoStyle)
}

@Composable private fun SessionControls(d:EngineerDesk) {
    var consent by remember {mutableStateOf(false)}
    val c=d.c
    val compare=d.task==Mission.Compare
    val master=d.task==Mission.Master
    val required=when(d.task) {
        Mission.Review->reviewRanges(if(d.focus) Span(c.song.loopStart,c.song.loopEnd) else Span(0,c.song.endFrame),d.tracks.size).size
        Mission.Both->2*(1+d.passes)
        Mission.Mix,Mission.Master,Mission.Refine->1+d.passes
        else->1
    }
    IndustrialDeck(Modifier.fillMaxWidth(),recessed=true) {
        Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Text(c.song.name,style=TitleStyle)
            Text(d.code+"   /   planned calls · "+required,style=MonoStyle)
            Text("Fallback: "+d.fallbackSummary()+"  ·  Cap: "+d.maxPerCallHttpAttempts()+"/call ("+d.maxSessionHttpAttempts()+"/session)  ·  Wire uploads: "+(if(d.useFilesApi) "Files API" else "Inline"),style=MonoDimStyle)
        }
    }
    Choice("Operation",Mission.entries.map {it.label},d.task.ordinal) {d.task=Mission.entries[it]}
    Text(when(d.task) {
        Mission.Review -> "Recommendations only · nothing applied without approval"
        Mission.Compare,Mission.Inspect -> "Analysis only"
        else -> "Automatic processing · accepted changes apply with undo"
    },style=NameStyle)
    if(compare) {
        val labels=d.clips.map { (t,id)->(c.song.track(t)?.name ?: "")+" #"+id }
        Choice("Take A",labels,d.first) {d.first=it}
        Choice("Take B",labels,d.second) {d.second=it}
        Text("Choose two clips on the timeline. Both are rendered dry in isolation.",style=DimStyle)
    } else if(!master) {
        Choice("Backing",listOf("Vocals only")+d.tracks.map {it.name+" #"+it.id},d.backing) {d.backing=it}
        Text("Other audio tracks are treated as vocals. Dry tracks include muted clips.",style=DimStyle)
    }
    OutlinedTextField(d.instruction,{d.instruction=it.take(1800)},Modifier.fillMaxWidth(),minLines=2,
        label={Text("Direction")},placeholder={Text("Bring the lead forward without losing its texture.")})
    Toggle(if(d.pitchLock) "Global AutoPitch locked" else "Global AutoPitch unlocked",d.pitchLock,Colors.accent,{d.pitchLock=!d.pitchLock})
    Toggle(if(d.vocalEdit) "AI note edits allowed" else "AI note edits blocked",d.vocalEdit,Colors.accent,{d.toggleVocalEdit()})
    Text("Note edits leave global controls alone. Automatic edits stay within the original note. Change melody manually in Vocal Editor.",style=DimStyle)
    if(c.song.loopEnd>c.song.loopStart) Toggle("Listen to loop only",d.focus,Colors.accent,{d.focus=!d.focus})
    Text(if(d.task==Mission.Review) "Reviews the entire selected range in synchronized windows. Timestamps are approximate."
        else "Sampled excerpts guide global changes. Use Review Vocal Performance for complete coverage. Local meters run on the full song.",style=DimStyle)
    if(!c.engineerIdle()) Text("Stop playback and finish recording or exporting first.",style=NameStyle)
    if(!d.model.priced && !d.checked) Text("Test audio in Settings before using a discovered model.",style=NameStyle)
    if(d.requests<required || d.limits()==null) Text("Increase the request limit or correct your budget in Settings.",style=NameStyle)
    if(!d.hasKey) Text("Save a Gemini key in Settings first.",style=NameStyle)
    AppButton("Review & start",{consent=true},Modifier.fillMaxWidth(),filled=true,
        enabled=d.hasKey && (d.model.priced || d.checked) && d.limits()!=null && d.requests>=required && c.engineerIdle() && d.tracks.isNotEmpty() &&
            (!compare || (d.clips.size>1 && d.first!=d.second)))
    if(consent) AlertDialog(onDismissRequest={consent=false},title={Text("Send audio to Google?")},
        text={Text("For this session Google Gemini receives mono excerpts of the mix and any trial renders"+
            (if(master) "" else if(compare) ", plus both chosen dry takes" else ", plus dry stems from all audio tracks, including muted vocals")+
            ". Also shared are track names, clip times, settings, measurements, instructions and recent report context. Google’s data terms apply. Free-tier data may be used to improve products. Only send material you may share.\n\nPlanned calls "+required+". Repairs or retries may add calls. Estimated USD limit "+d.cap.ifBlank {"off"}+" is not a billing guarantee."+
            (if(d.task==Mission.Review) " Recommendations only." else " Automatic modes apply accepted changes with undo."))},
        confirmButton={TextButton({consent=false;d.run()}) {Text("Send & run")}},
        dismissButton={TextButton({consent=false}) {Text("Cancel")}})
}

private fun stamp(frames:Long):String {
    val seconds=frames.toDouble()/RATE
    return "%02d:%04.1f".format(seconds.toInt()/60,seconds%60)
}

@Composable private fun EngineeringReport(d:EngineerDesk,jump:(Advice,String)->Unit) {
    var details by remember {mutableStateOf(false)}
    val report=d.report
    if(report==null) {Text("Run a session to see its report.",style=BodyStyle);return}
    Choice("History",d.sessions.map {Date(it.lastModified()).toString()},d.selected) {d.load(it)}
    Text("Listening assessment  /  Gemini",style=NameStyle)
    report.notes.filter {
        it.startsWith("Producer ") || it.startsWith("Paused at") ||
            it.startsWith("Mix · Assessment:") || it.startsWith("Master · Assessment:")
    }.forEach { Text(it,style=BodyStyle) }
    val sourceNotices=report.notes.filter {
        it.startsWith("Pre-existing source clipping") ||
            it.startsWith("Recoverable Float32 source overs") ||
            it.startsWith("Near-rail source samples") ||
            it.startsWith("Source intersample overs only")
    }
    if(sourceNotices.isNotEmpty()) {
        Text("Source audio headroom & clipping diagnostics",style=NameStyle)
        sourceNotices.forEach { Text(it,style=DimStyle) }
    }
    Text("Vocal review  /  approximate timing",style=NameStyle)
    if(report.regions.isEmpty()) Text("No verified clip locations returned. Unheard sections are unassessed.",style=DimStyle)
    var showDismissed by remember {mutableStateOf(false)}
    if(report.regions.any {d.state(it)=="Dismissed"}) AppButton(if(showDismissed) "Hide dismissed" else "Show dismissed",{showDismissed=!showDismissed})
    report.regions.filter {showDismissed || d.state(it)!="Dismissed"}.forEach {r->
        val t=report.versions.first().song.track(r.track)
        HorizontalDivider()
        Text(stamp(r.span.from)+" – "+stamp(r.span.until)+" · "+t?.name+" #"+r.track+" / clip "+r.clip,style=MonoStyle)
        key(r) {
            val status=d.state(r)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(r.topic,style=NameStyle)
                InsetReadoutBox(status,accentColor=Colors.accent)
            }
            Text(r.text,style=BodyStyle)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                AppButton("Go to clip",{jump(r,"Go")})
                AppButton("Loop phrase",{jump(r,"Loop")})
                AppButton("Vocal Editor",{jump(r,"Pitch")})
                AppButton("FX",{jump(r,"FX")})
            }
            var confirm by remember { mutableStateOf<Pair<String,org.paw.app.model.Song>?>(null) }
            var checking by remember {mutableStateOf(false)}
            val preview=if(status in listOf("Pending","Still needs attention","Deferred")) d.preview(r) else null
            if(preview!=null) {
                Text(preview.first,style=MonoStyle)
                AppButton("Review this change",{confirm=preview},filled=true)
            } else if(status=="Pending" && r.topic!="Review") Text("Manual review · use the editor or mixer. No automatic action available.",style=DimStyle)
            if(r.topic=="Slice" && r.action!="ride") Text("Proposed cuts %.3f – %.3f s. Listen first. Separate processing may change tails at cuts.".format(r.span.from.toDouble()/RATE,r.span.until.toDouble()/RATE),style=DimStyle)
            confirm?.let {proposal->
                AlertDialog(onDismissRequest={confirm=null},title={Text("Apply this change only?")},
                    text={Text(proposal.first+" on "+t?.name+". Original audio stays intact. Undo is available.")},
                    confirmButton={TextButton({confirm=null;d.applyOne(r,proposal.second)}) {Text("Apply")}},
                    dismissButton={TextButton({confirm=null}) {Text("Cancel")}})
            }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                AppButton("Recheck phrase",{checking=true},enabled=d.hasKey && d.limits()!=null && (d.model.priced || d.checked) && report.versions.first().file.isFile && d.c.engineerIdle())
                AppButton("I hear improvement",{d.mark(r,"Verified improved")})
                AppButton("Cannot verify",{d.mark(r,"Cannot verify")})
                AppButton("Addressed",{d.mark(r,"Manually addressed")})
                AppButton("Needs work",{d.mark(r,"Still needs attention")})
                AppButton("Defer",{d.mark(r,"Deferred")})
                AppButton(if(status=="Dismissed") "Reopen" else "Dismiss",{d.mark(r,if(status=="Dismissed") "Pending" else "Dismissed")})
            }
            if(checking) AlertDialog(onDismissRequest={checking=false},title={Text("Compare with Google Gemini?")},
                text={Text("Send earlier and current mix excerpts, dry tracks including muted clips, up to two seconds of context on each side, settings, measurements and review history to "+d.code+". Google terms apply. Free-tier data may be used to improve products. Charges may apply.")},
                confirmButton={TextButton({checking=false;d.run(r)}) {Text("Compare")}},
                dismissButton={TextButton({checking=false}) {Text("Cancel")}})
        }
    }
    Text("Versions  /  local full-song measurements",style=NameStyle)
    Text("Matched previews attenuate each cached print to the quietest integrated loudness. Switch versions to continue at the same position.",style=DimStyle)
    for(v in report.versions) {
        Text(v.name+"   %.1f LUFS   %.2f dBFS sample peak".format(v.reading.lufs,20*kotlin.math.log10(v.reading.peak.coerceAtLeast(1e-6))),style=MonoStyle)
        Text("Estimated peak %.2f dBTP  ·  %d near-rail frames".format(v.reading.estimatedPeakDB(),v.reading.clipped),style=DimStyle)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            AppButton(if(d.listening==v.name) "Stop" else "Listen",{d.audition(v)},enabled=v.file.isFile,filled=d.listening==v.name)
            AppButton("Restore settings",{d.restore(v)})
        }
        if(details) Text(v.reading.metrics,style=MonoDimStyle)
    }
    if(report.candidates.isNotEmpty()) {
        HorizontalDivider()
        Text("Safe rendered candidates  /  not auto-applied",style=NameStyle)
        Text("These candidates passed local headroom and level safety checks and can be auditioned loudness-matched or applied reversibly with Undo.",style=DimStyle)
        for(cand in report.candidates) {
            Text(cand.name+"   %.1f LUFS   %.2f dBFS sample peak".format(cand.reading.lufs,20*kotlin.math.log10(cand.reading.peak.coerceAtLeast(1e-6))),style=MonoStyle)
            Text("Estimated peak %.2f dBTP  ·  %d near-rail frames".format(cand.reading.estimatedPeakDB(),cand.reading.clipped),style=DimStyle)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                AppButton(if(d.listening==cand.name) "Stop" else "Listen",{d.audition(cand)},enabled=cand.file.isFile,filled=d.listening==cand.name)
                AppButton("Apply candidate",{d.restore(cand)})
            }
            if(details) Text(cand.reading.metrics,style=MonoDimStyle)
        }
    }
    val outcomeNotes=report.notes.filter { it.contains(" outcome · ") }
    if(outcomeNotes.isNotEmpty()) outcomeNotes.forEach { Text(it,style=MonoStyle) }
    Text(report.notes.lastOrNull().orEmpty(),style=MonoDimStyle)
    if(report.execution.hasActivity) {
        Text("Operation execution trace",style=NameStyle)
        Text(report.execution.summaryLine(),style=MonoDimStyle)
        if(report.execution.failureReasons.isNotEmpty()) {
            report.execution.failureReasons.take(8).forEach { reason ->
                Text("• "+reason,style=DimStyle)
            }
        }
    }
    if(report.apiLogs.isNotEmpty()) {
        val reported=report.apiLogs.filter { it.usageReported }
        val totalIn=reported.sumOf { it.inputTokens }
        val totalOut=reported.sumOf { it.outputTokens }
        val totalCached=reported.sumOf { it.cachedTokens }
        val httpAttempts=report.apiLogs.count { it.outcome!="deduplicated" }
        val unreportedFailed=report.apiLogs.filter { !it.usageReported && it.outcome!="deduplicated" }
        val estUnreportedIn=unreportedFailed.sumOf { it.estimatedInputTokens }
        val reused=report.apiLogs.sumOf { it.reusedUploads }
        val uploaded=report.apiLogs.sumOf { it.newUploads }
        val fallbacks=report.apiLogs.mapNotNull { it.fallbackFrom.takeIf { s -> s.isNotEmpty() }?.let { from -> "$from→${it.model}" } }.distinct()
        val dedups=report.apiLogs.count { it.outcome=="deduplicated" }
        Text("API & token usage log (${report.apiLogs.size} ${if(report.apiLogs.size==1) "entry" else "entries"})",style=NameStyle)
        Text(buildString {
            append("$httpAttempts HTTP attempt(s)")
            if(unreportedFailed.isNotEmpty()) append(" (${unreportedFailed.size} failed)")
            append(" · API-reported: $totalIn in / $totalOut out tok")
            if(totalCached>0) append(" ($totalCached model-cached)")
            if(dedups>0) append(" · $dedups local dedup")
            if(fallbacks.isNotEmpty()) append(" · fallback: ${fallbacks.joinToString(", ")}")
        },style=MonoDimStyle)
        if(unreportedFailed.isNotEmpty()) {
            Text("Failed HTTP usage unreported by API (${unreportedFailed.size} attempt(s); local rough est. ~$estUnreportedIn in tok, not confirmed billed).",style=DimStyle)
        }
        if(reused>0 || uploaded>0) {
            Text("Wire upload reuse (bandwidth only, not model token caching): $reused URI reused / $uploaded uploaded.",style=DimStyle)
        }
        report.apiLogs.take(if(details) report.apiLogs.size else 6).forEach { entry ->
            Text(entry.formatLine(),style=MonoDimStyle)
        }
        if(!details && report.apiLogs.size>6) {
            Text("+ ${report.apiLogs.size-6} more attempt(s) in Measurements & decision history.",style=DimStyle)
        }
    }
    Text("Accepted changes · "+report.changes.size,style=NameStyle)
    report.notes.filter {it.startsWith("Rejected ") || it.endsWith("retained the previous sound.")}.forEach {Text(it,style=DimStyle)}
    report.changes.forEach {Text(it,style=BodyStyle)}
    if(report.vocalEdits.isNotEmpty()) {
        Text("Vocal Editor note edits",style=NameStyle)
        for(status in VocalEditStatus.entries) {
            val rows=report.vocalEdits.filter {it.status==status}
            if(rows.isEmpty()) continue
            Text(status.label+" · "+rows.size,style=DimStyle)
            rows.forEach {r->
                HorizontalDivider()
                Text(stamp((r.startSec*RATE).toLong())+" – "+stamp((r.endSec*RATE).toLong())+" · "+r.trackName+" #"+r.trackId+" / clip "+r.clipId,style=MonoStyle)
                Text(r.correctionType+" · "+r.originalPitch+" → "+r.newPitch,style=BodyStyle)
                if(status==VocalEditStatus.AppliedAndVerified || status==VocalEditStatus.AppliedNotAudioVerified)
                    Text("state "+(if(r.stateVerified) "✓" else "✗")+" · saved "+(if(r.persistenceVerified) "✓" else "✗")+" · audio "+(if(r.audioVerified) "✓" else "✗"),style=DimStyle)
                if(r.detail.isNotBlank()) Text(r.detail,style=DimStyle)
            }
        }
    }
    AppButton(if(details) "Hide details" else "Measurements & decision history",{details=!details})
    if(details) {
        val last=report.versions.last()
        val first=report.versions.first()
        val current=d.c.song
        val options=remember(report,current,d.c.catalog) {rejections(first.song,last.song,current,d.c.catalog)}
        if(options.isNotEmpty()) Text("Reject a change  /  cached previews stay unchanged",style=NameStyle)
        options.forEach { (label,version)->
            AppButton(label,{if(current==d.c.song) d.restore(last.copy(name=label,song=version))},padding=6.dp)
        }
        if(report.execution.events.isNotEmpty()) {
            Text("Per-operation execution log (${report.execution.events.size})",style=NameStyle)
            report.execution.events.forEach { ev ->
                val why=if(ev.reason.isNotBlank()) " — ${ev.reason}" else ""
                Text("[${ev.stage} #${ev.index}] ${ev.status.label}: ${ev.summary}$why",style=MonoDimStyle)
            }
        }
        report.notes.drop(1).forEach {Text(it,style=BodyStyle)}
    }
}
