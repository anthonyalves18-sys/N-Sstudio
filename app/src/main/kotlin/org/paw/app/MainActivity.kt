package org.paw.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import org.paw.app.ui.StudioScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.paw.app.model.InputDevice
import org.paw.app.model.InputOption
import org.paw.app.model.ProjectStore
import org.paw.app.ui.OptionsScreen
import org.paw.app.ui.ProjectListScreen
import org.paw.app.ui.SongScreen

private sealed interface Nav {
    data object Projects : Nav
    data object Song : Nav

    /** Settings, opened from the song list or from inside a song. */
    data class Options(val fromSong: Boolean) : Nav
}

private const val KEEP_AWAKE_WINDOW_MS = 5 * 60_000L

class MainActivity : ComponentActivity() {

    /** Bumped by every touch; the five-minute keep-awake counts from here. */
    private var lastInteractionMs by mutableLongStateOf(SystemClock.uptimeMillis())

    override fun onUserInteraction() {
        lastInteractionMs = SystemClock.uptimeMillis()
    }

    /**
     * Bumped when the app returns to the foreground having let its streams go.
     * A key of the stream-opening effect, so returning reopens on whatever is
     * connected now.
     */
    private var foregroundEpoch by mutableStateOf(0)
    private var streamsReleased = false
    private val lifecycleStateBuf = LongArray(ENGINE_STATE_SLOTS)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ProjectStore(applicationContext)
        val prefs = AppPrefs.of(this)

        setContent {
            MaterialTheme(colorScheme = StudioScheme) {
                val desktop=remember { getSharedPreferences("studio-desktop",0) }
                var starting by remember { mutableStateOf(true) }
                var copying by remember { mutableStateOf(false) }
                val desktopScope=androidx.compose.runtime.rememberCoroutineScope()
                var scale by remember { mutableStateOf(desktop.getInt("scale",100).coerceIn(75,150)) }
                var nav by remember { mutableStateOf<Nav>(Nav.Projects) }
                var controller by remember { mutableStateOf<SongController?>(null) }
                // Empty until songs from older installs have moved out of the
                // private folder: one opened mid-copy would be removed under
                // its own controller.
                var entries by remember { mutableStateOf(emptyList<ProjectStore.Entry>()) }
                var songsReady by remember { mutableStateOf(false) }
                // Held here, not in the song screen, so a visit to Settings
                // comes back to the same mode, panel and view.
                val songUi = remember(controller) { org.paw.app.ui.SongUi() }
                val songTimeline = remember(controller) { org.paw.app.ui.TimelineState() }
                // Read after the list shows, so a slow card never holds it up.
                var summaries by remember { mutableStateOf(emptyMap<File, ProjectStore.Summary>()) }
                LaunchedEffect(entries) {
                    summaries = withContext(Dispatchers.IO) {
                        entries.mapNotNull { e -> store.summary(e.dir)?.let { e.dir to it } }.toMap()
                    }
                }
                LaunchedEffect(Unit) {
                    launch(Dispatchers.IO) {
                        runCatching {
                            assets.open("guitars/nos_guitars.nsgb").use { it.readBytes() }
                        }.onSuccess { bytes ->
                            Engine.loadGuitarBankBytes(bytes)
                        }
                    }
                    val failed = withContext(Dispatchers.IO) { store.migrate() }
                    entries = store.list()
                    songsReady = true
                    if (failed > 0) {
                        Toast.makeText(
                            this@MainActivity,
                            "$failed song(s) could not be moved to Documents/NôS Studio",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }

                // A recorder must not die to the lock screen mid-take, so a
                // busy transport always holds the screen. Past that, On holds
                // it for good and FiveMinutes until five minutes after the
                // last touch, so a forgotten phone stops draining.
                val keepAwakeMode = prefs.keepAwakeMode
                val keepFlag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                LaunchedEffect(keepAwakeMode) {
                    when (keepAwakeMode) {
                        KeepAwakeMode.On -> window.addFlags(keepFlag)
                        KeepAwakeMode.Off -> window.clearFlags(keepFlag)
                        KeepAwakeMode.FiveMinutes -> while (true) {
                            val c = controller
                            val busy = c != null && (
                                c.status.transport != TRANSPORT_STOPPED ||
                                    c.status.recording || c.status.recPending
                                )
                            val deadline = lastInteractionMs + KEEP_AWAKE_WINDOW_MS
                            val now = SystemClock.uptimeMillis()
                            if (busy || now < deadline) {
                                window.addFlags(keepFlag)
                                delay(if (busy) 1_000L else deadline - now)
                            } else {
                                window.clearFlags(keepFlag)
                                // Sleep until the next touch brings the hold back.
                                snapshotFlow { lastInteractionMs }.first {
                                    it + KEEP_AWAKE_WINDOW_MS > SystemClock.uptimeMillis()
                                }
                            }
                        }
                    }
                }
                val endpoints = rememberAudioEndpoints()
                val devices = endpoints.usb
                val usbInputs = remember(devices) { devices.filter { it.isInput } }

                var hasMic by remember { mutableStateOf(hasMicPermission()) }
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted -> hasMic = granted }

                fun openSong(dir: File) {
                    if(copying) return
                    if(controller?.projectDir==dir) return
                    val song = runCatching { store.load(dir) }.getOrNull()
                    if (song == null) {
                        // Both the manifest and its backup failed to parse.
                        Toast.makeText(
                            this, "Can't open ${dir.name}: song file unreadable",
                            Toast.LENGTH_LONG,
                        ).show()
                        return
                    }
                    if(controller?.canLeave()==false) return
                    controller?.stop()
                    desktop.edit().putString("last",dir.absolutePath).apply()
                    // The controller owns its coroutines; nothing song-scoped
                    // runs on the composition scope.
                    controller = SongController(applicationContext, store, dir, song).also {
                        it.start()
                    }
                    nav = Nav.Song
                }

                fun newProject() {
                    if(copying) return
                    if(controller?.canLeave()==false) return
                    runCatching {
                        val created=store.createIdea(usbInputs.firstOrNull()?.let { InputDevice.Usb(it.name) },false)
                        entries=store.list()
                        openSong(store.dirFor(created.name))
                    }.onFailure { Toast.makeText(this@MainActivity,"Cannot create project. Check storage.",Toast.LENGTH_LONG).show() }
                }
                LaunchedEffect(songsReady) {
                    if(!songsReady || !starting) return@LaunchedEffect
                    val recent=desktop.getString("last",null)
                    val chosen=withContext(Dispatchers.IO) {
                        entries.sortedByDescending { it.dir.absolutePath==recent }
                            .firstOrNull { runCatching { store.load(it.dir) }.getOrNull()!=null }
                    }
                    if(chosen==null) newProject() else openSong(chosen.dir)
                    starting=false
                }
                LaunchedEffect(controller) {
                    val current=controller ?: return@LaunchedEffect
                    val prefix=current.projectDir.absolutePath
                    songUi.mode=org.paw.app.ui.SongMode.entries.getOrNull(desktop.getInt(prefix+"/mode",0)) ?: org.paw.app.ui.SongMode.Tracks
                    songUi.laneSize=desktop.getInt(prefix+"/size",1).coerceIn(0,2)
                    songTimeline.originFrame=desktop.getLong(prefix+"/origin",0).coerceAtLeast(0)
                    current.selectedTrack=desktop.getInt(prefix+"/track",-1).takeIf { id -> current.song.tracks.any { it.id==id } }
                    snapshotFlow { listOf(songUi.mode.ordinal,songUi.laneSize,current.selectedTrack,songTimeline.originFrame) }
                        .collectLatest {
                            delay(300)
                            desktop.edit().putInt(prefix+"/mode",songUi.mode.ordinal).putInt(prefix+"/size",songUi.laneSize)
                                .putInt(prefix+"/track",current.selectedTrack ?: -1).putLong(prefix+"/origin",songTimeline.originFrame).apply()
                        }
                }

                // The input stream follows the armed tracks' chosen device;
                // the output follows the master-screen choice.
                val inputOptions = remember(devices) {
                    usbInputs.map { InputOption(InputDevice.Usb(it.name), it.name) } +
                        InputOption(InputDevice.Mic, "Phone mic")
                }
                // Wired and Bluetooth are monitoring paths like any other, so
                // every connected playback endpoint is listed, not only the
                // interfaces.
                val outputOptions = remember(endpoints.outputs) {
                    endpoints.outputs.map { DeviceOption(it.key, it.name) }
                }
                LaunchedEffect(controller, inputOptions, outputOptions) {
                    controller?.inputOptions = inputOptions
                    controller?.outputOptions = outputOptions
                }

                // A track's saved device resolves against what is actually
                // connected; AnyUsb takes the first interface.
                fun resolve(dev: InputDevice): InputDevice? = when (dev) {
                    InputDevice.Mic -> InputDevice.Mic
                    InputDevice.AnyUsb, is InputDevice.Usb -> usbInputs.firstOrNull {
                        dev == InputDevice.AnyUsb || dev == InputDevice.Usb(it.name)
                    }?.let { InputDevice.Usb(it.name) }
                    InputDevice.None -> null
                }

                val chosenInput = controller?.let { c ->
                    c.song.tracks
                        .filter { it.armed && it.inputDevice != InputDevice.None && it.inputMode != 0 }
                        .firstNotNullOfOrNull { resolve(it.inputDevice) }
                } ?: usbInputs.firstOrNull()?.let { InputDevice.Usb(it.name) } ?: InputDevice.Mic

                // The saved route resolves against what is connected; AUTO
                // takes the first in preference order (interface, wired,
                // Bluetooth, then the speaker). A route that has gone away
                // falls back to AUTO rather than to the speaker.
                val outPref = controller?.outputDevice ?: ""
                val outDevice = endpoints.outputs.firstOrNull { it.key == outPref }
                    ?: endpoints.outputs.firstOrNull()

                fun reopenStreams(c: SongController) {
                    val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                    // Explicit ids only: Android routes "default" to whatever
                    // USB device is attached, which is what a user picking
                    // their headphones means to override.
                    val outId = outDevice?.id ?: builtinSpeakerId(am)
                    val inId = if (chosenInput == InputDevice.Mic) builtinMicId(am)
                    else usbInputs.first { InputDevice.Usb(it.name) == chosenInput }.id
                    c.openStreams(inId, outId, chosenInput, outDevice?.key ?: "phone")
                }
                val deviceIds = remember(devices) { devices.map { it.id } }
                LaunchedEffect(
                    controller, chosenInput, outDevice?.id, hasMic, deviceIds, foregroundEpoch,
                ) {
                    val c = controller ?: return@LaunchedEffect
                    if (!hasMic) {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        return@LaunchedEffect
                    }
                    reopenStreams(c)
                    // A yanked cable flags deviceLost; reopen on the devices we
                    // still have. Watched as a flow, not as a composition read:
                    // this is the nav root, and it must not re-execute per poll.
                    snapshotFlow { c.status.deviceLost }.collect { lost ->
                        if (lost) reopenStreams(c)
                    }
                }
                LaunchedEffect(controller?.lastExport) {
                    controller?.lastExport?.let { uri ->
                        shareWav(uri)
                        controller?.lastExport = null
                    }
                }

                if(starting) return@MaterialTheme
                when (val here = nav) {
                    Nav.Projects -> ProjectListScreen(
                        entries = entries,
                        summaries = summaries,
                        loading = !songsReady,
                        onOpen = { openSong(it.dir) },
                        onCreate = { newProject() },
                        onRename = { entry, newName ->
                            store.rename(entry.dir, newName).also { renamed ->
                                if (renamed) org.paw.app.ui.TrackColors(this@MainActivity,entry.dir.absolutePath)
                                    .relocate(store.dirFor(newName.trim()).absolutePath)
                                entries = store.list()
                            }
                        },
                        onDelete = { entry, keepTakes ->
                            store.delete(entry.dir, keepTakes)
                            org.paw.app.ui.TrackColors(this@MainActivity,entry.dir.absolutePath).relocate(null)
                            entries = store.list()
                        },
                        onOpenSettings = { nav = Nav.Options(fromSong = false) },
                    )

                    Nav.Song -> {
                        val c = controller
                        if (c == null) {
                            nav = Nav.Projects
                        } else {
                            fun library() {
                                if(copying || !c.canLeave()) return
                                c.stop()
                                Engine.closeStreams()
                                controller=null
                                entries=store.list()
                                nav=Nav.Projects
                            }
                            BackHandler { library() }
                            val density=androidx.compose.ui.platform.LocalDensity.current
                            androidx.compose.runtime.CompositionLocalProvider(
                                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                                    density.density*scale/100f,density.fontScale)) {
                            androidx.compose.runtime.key(c) {
                            SongScreen(
                                controller=c,ui=songUi,tl=songTimeline,onBack={library()},
                                files=org.paw.app.ui.StudioFiles(
                                    recent=entries.filter { it.dir!=c.projectDir }.take(6),
                                    open={openSong(it.dir)},create={newProject()},scale=scale,
                                    resize={scale=it;desktop.edit().putInt("scale",it).apply()},
                                    saveAs={ name ->
                                        if(!copying && c.canLeave()) {
                                            c.message="Copying project…"
                                            copying=true
                                            desktopScope.launch {
                                                try {
                                                    val source=c.song
                                                    val dest=withContext(Dispatchers.IO) { store.saveAs(c.projectDir,source,name) }
                                                    c.colors.relocate(dest.absolutePath,keepSource=true)
                                                    copying=false
                                                    if(c===controller && c.song==source) openSong(dest)
                                                    entries=store.list()
                                                } catch(e:Exception) {
                                                    c.message="Save as failed. Check name and storage."
                                                } finally { copying=false }
                                            }
                                        }
                                    }),
                                onOpenSettings = { nav = Nav.Options(fromSong = true) },
                                onRename = { newName ->
                                    // The song is its folder: close it, rename, open it again.
                                    val dir = c.projectDir
                                    if (copying || !c.canLeave()) false else if (newName == c.song.name || store.exists(newName)) {
                                        newName == c.song.name
                                    } else {
                                        c.stop()
                                        Engine.closeStreams()
                                        controller = null
                                        val ok = store.rename(dir, newName)
                                        if (ok) c.colors.relocate(store.dirFor(newName.trim()).absolutePath)
                                        openSong(if (ok) store.dirFor(newName) else dir)
                                        ok
                                    }
                                },
                            )
                            }
                            if(copying) androidx.compose.material3.AlertDialog(onDismissRequest={},title={androidx.compose.material3.Text("Copying project…")},confirmButton={})
                            }
                        }
                    }

                    is Nav.Options -> {
                        val c = controller.takeIf { here.fromSong }
                        val back = { nav = if (c != null) Nav.Song else Nav.Projects }
                        BackHandler { back() }
                        // A JNI call that takes the engine's control lock:
                        // read it once per route, not once per recomposition.
                        val latencyFrames = remember(c?.activeOutputRoute) {
                            c?.let {
                                Latency.frames(
                                    this@MainActivity,
                                    it.activeOutputRoute,
                                    Engine.routeLatencyFrames(),
                                )
                            } ?: 0L
                        }
                        OptionsScreen(
                            prefs = prefs,
                            songsPath = "Internal storage / Documents / NôS Studio",
                            effectsPath = File(getExternalFilesDir(null), "effects").absolutePath,
                            onBack = back,
                            backLabel = if (c != null) "Song" else "Songs",
                            controller = c,
                            latencyMs = latencyFrames * 1000f / org.paw.app.model.SAMPLE_RATE,
                        )
                    }
                }
            }
        }
    }

    private fun shareWav(uri: android.net.Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share mixdown"))
    }

    private fun hasMicPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    override fun onStart() {
        super.onStart()
        if (streamsReleased) {
            streamsReleased = false
            foregroundEpoch++
        }
    }

    /**
     * Let the hardware go when we leave the foreground. An exclusive stream
     * held open on an explicit device id pins the platform's routing there for
     * everything else on the phone, so a backgrounded PAW would force
     * every other app onto whatever it last opened.
     *
     * Rotation does not come through here (configChanges keeps the activity
     * alive), and neither does a take in progress: closing a live capture
     * stream would truncate the recording, so a busy transport keeps its
     * streams and the routing that goes with them.
     */
    override fun onStop() {
        super.onStop()
        Engine.engineState(lifecycleStateBuf)
        val open = lifecycleStateBuf[ST_OUTPUT_OPEN] != 0L
        val busy = lifecycleStateBuf[ST_TRANSPORT] != TRANSPORT_STOPPED.toLong() ||
            lifecycleStateBuf[ST_RECORDING] != 0L ||
            lifecycleStateBuf[ST_REC_PENDING] != 0L
        if (!open || busy) return
        Engine.closeStreams()
        streamsReleased = true
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            Engine.engineShutdown()
        }
    }
}
