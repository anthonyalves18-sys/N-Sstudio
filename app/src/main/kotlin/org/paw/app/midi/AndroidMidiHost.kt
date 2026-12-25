package org.paw.app.midi

import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONObject

data class DiscoveredMidiPort(
    val portId: String,
    val deviceId: Int,
    val deviceName: String,
    val manufacturer: String,
    val product: String,
    val portName: String,
    val portIndex: Int,
    val isInputToHost: Boolean, // true = hardware sends TO NôS Studio (MidiOutputPort on device)
    val role: AkaiPortRole,
    val connected: Boolean,
)

/**
 * Optional Android USB MIDI host using android.media.midi (API 31-32 + API 33+ byte-stream).
 *
 * - Never claims USB audio devices or alters Android audio routing.
 * - Handles attach, detach, and reconnect without duplicate listeners or leaked ports.
 * - Emits safe All-Notes-Off when any input device disconnects.
 * - Keeps external Note/CC Out and MIDI Thru OFF by default (opt-in only, anti-loop guarded).
 * - Exposes [injectSimulatedBytes] exercising the exact same parser + router path for tests.
 */
class AndroidMidiHost(
    private val context: Context,
    val router: MpkControlRouter = MpkControlRouter(),
    private val onOutcome: (RoutedMidiOutcome) -> Unit,
    private val onDevicesChanged: (List<DiscoveredMidiPort>) -> Unit = {},
    private val onSync: (Float?, MidiRealTimeKind?) -> Unit = { _, _ -> },
    private val onDeviceDisconnected: (String) -> Unit = {},
) {
    private val midiAvailable: Boolean =
        context.packageManager?.hasSystemFeature(PackageManager.FEATURE_MIDI) == true
    private val manager: MidiManager? =
        if (midiAvailable) context.getSystemService(Context.MIDI_SERVICE) as? MidiManager else null

    private val handler = Handler(Looper.getMainLooper())
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NosMidiHost").apply { isDaemon = true }
    }

    private val openDevices = ConcurrentHashMap<Int, MidiDevice>()
    private val openOutputPorts = ConcurrentHashMap<String, MidiOutputPort>()
    private val openInputPorts = ConcurrentHashMap<String, MidiInputPort>()
    private val parsersByPort = ConcurrentHashMap<String, MidiStreamParser>()
    private val discoveredPorts = ConcurrentHashMap<String, DiscoveredMidiPort>()

    @Volatile var midiThruEnabled: Boolean = false
    @Volatile var externalOutPortId: String = ""
    @Volatile var started: Boolean = false
        private set

    private var deviceCallback: MidiManager.DeviceCallback? = null

    val clock = MidiClockEngine(
        sendRaw = { bytes -> sendExternalRaw(bytes) },
        onExternalTempo = { onSync(it, null) },
        onExternalTransport = { onSync(null, it) },
        onClockLost = { onSync(null, null) },
    )

    fun start() {
        if (started) return
        started = true
        loadSavedProfile()
        val mgr = manager ?: return

        val cb = object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(device: MidiDeviceInfo) {
                attachDevice(device)
            }

            override fun onDeviceRemoved(device: MidiDeviceInfo) {
                detachDevice(device.id)
            }
        }
        deviceCallback = cb

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mgr.registerDeviceCallback(MidiManager.TRANSPORT_MIDI_BYTE_STREAM, callbackExecutor, cb)
            val existing = mgr.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM)
            for (info in existing) attachDevice(info)
        } else {
            @Suppress("DEPRECATION")
            mgr.registerDeviceCallback(cb, handler)
            @Suppress("DEPRECATION")
            val existing = mgr.devices
            for (info in existing) attachDevice(info)
        }
        publishDevices()
    }

    fun stop() {
        if (!started) return
        started = false
        clock.onTransportStop()
        clock.shutdown()
        deviceCallback?.let { cb ->
            runCatching { manager?.unregisterDeviceCallback(cb) }
        }
        deviceCallback = null
        for (port in openOutputPorts.values) runCatching { port.close() }
        for (port in openInputPorts.values) runCatching { port.close() }
        for (dev in openDevices.values) runCatching { dev.close() }
        openOutputPorts.clear()
        openInputPorts.clear()
        openDevices.clear()
        parsersByPort.clear()
        discoveredPorts.clear()
        publishDevices()
    }

    fun listPorts(): List<DiscoveredMidiPort> =
        discoveredPorts.values.sortedWith(compareBy({ it.deviceName }, { it.portIndex }, { !it.isInputToHost }))

    fun setPortRole(portId: String, role: AkaiPortRole) {
        router.resetInput()
        val nextRoles = router.profile.portRoles + (portId to role)
        router.profile = router.profile.copy(portRoles = nextRoles)
        discoveredPorts[portId]?.let { existing ->
            discoveredPorts[portId] = existing.copy(role = role)
        }
        saveProfile()
        publishDevices()
    }

    fun saveProfile() {
        runCatching {
            val dir = File(context.filesDir, "midi_profiles").apply { mkdirs() }
            val safe = router.profile.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            File(dir, "$safe.json").writeText(router.profile.toJson().toString(2))
        }
    }

    fun loadSavedProfile(profileId: String = router.profile.id): Boolean {
        val f = File(File(context.filesDir, "midi_profiles"), "${profileId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.json")
        if (!f.exists()) return false
        return runCatching {
            router.profile = MidiMappingProfile.fromJson(JSONObject(f.readText()))
            true
        }.getOrDefault(false)
    }

    /** Sends raw MIDI bytes to the explicitly chosen outbound port (opt-in only). */
    fun sendExternalRaw(bytes: ByteArray, portId: String = externalOutPortId) {
        if (portId.isEmpty() || bytes.isEmpty()) return
        val outPort = openInputPorts[portId] ?: return
        runCatching { outPort.send(bytes, 0, bytes.size) }
    }

    /**
     * Simulated/replay byte injection exercising the EXACT same MidiStreamParser
     * and MpkControlRouter pipeline as live Android MidiReceiver hardware callbacks.
     */
    fun injectSimulatedBytes(
        portId: String,
        portName: String,
        portIndex: Int,
        bytes: ByteArray,
        offset: Int = 0,
        count: Int = bytes.size - offset,
        timestampNs: Long = System.nanoTime(),
    ) {
        val parser = parsersByPort.getOrPut(portId) { MidiStreamParser() }
        parser.feed(bytes, offset, count, timestampNs) { parsed ->
            val outcome = router.route(portId, portName, portIndex, parsed)
            if (outcome is RoutedMidiOutcome.ClockRealTime) {
                clock.onIncomingRealTime(outcome.kind, outcome.timestampNs)
            }
            if (midiThruEnabled && externalOutPortId.isNotEmpty() && externalOutPortId.split(":").getOrNull(1) != portId.split(":").getOrNull(1) &&
                outcome is RoutedMidiOutcome.MusicalEvent
            ) {
                sendExternalRaw(parsed.rawBytes, externalOutPortId)
            }
            onOutcome(outcome)
        }
    }

    fun simulateHotDisconnect(deviceName: String) {
        parsersByPort.clear()
        router.resetInput()
        onDeviceDisconnected(deviceName)
    }

    private fun attachDevice(info: MidiDeviceInfo) {
        val mgr = manager ?: return
        if (openDevices.containsKey(info.id)) return // Guard against duplicate attach listeners
        val props = info.properties
        val mfg = props.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER).orEmpty()
        val prod = props.getString(MidiDeviceInfo.PROPERTY_PRODUCT).orEmpty()
        val name = props.getString(MidiDeviceInfo.PROPERTY_NAME).orEmpty()
            .ifBlank { listOf(mfg, prod).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "MIDI Device #${info.id}" } }

        mgr.openDevice(info, { device ->
            if (device == null || !started) return@openDevice
            if (openDevices.putIfAbsent(info.id, device) != null) {
                runCatching { device.close() }
                return@openDevice
            }
            for (portInfo in info.ports) {
                val pIdx = portInfo.portNumber
                val pName = portInfo.name.orEmpty().ifBlank { "$name Port ${pIdx + 1}" }
                if (portInfo.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT) {
                    // Device OUTPUT sends MIDI bytes INTO Android host
                    val portId = "in:${info.id}:$pIdx"
                    val role = router.roleForPort(portId, pName, pIdx)
                    val outPort = device.openOutputPort(pIdx)
                    if (outPort != null) {
                        val receiver = object : MidiReceiver() {
                            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                                injectSimulatedBytes(portId, pName, pIdx, msg, offset, count, timestamp)
                            }
                        }
                        outPort.connect(receiver)
                        openOutputPorts[portId] = outPort
                        discoveredPorts[portId] = DiscoveredMidiPort(
                            portId, info.id, name, mfg, prod, pName, pIdx, true, role, connected = true,
                        )
                    }
                } else if (portInfo.type == MidiDeviceInfo.PortInfo.TYPE_INPUT) {
                    // Device INPUT receives MIDI bytes FROM Android host (e.g., Clock / DIN Out)
                    val portId = "out:${info.id}:$pIdx"
                    val role = router.roleForPort(portId, pName, pIdx)
                    val inPort = device.openInputPort(pIdx)
                    if (inPort != null) {
                        openInputPorts[portId] = inPort
                        discoveredPorts[portId] = DiscoveredMidiPort(
                            portId, info.id, name, mfg, prod, pName, pIdx, false, role, connected = true,
                        )
                    }
                }
            }
            publishDevices()
        }, handler)
    }

    private fun detachDevice(deviceId: Int) {
        val dev = openDevices.remove(deviceId)
        val removedName = discoveredPorts.values.firstOrNull { it.deviceId == deviceId }?.deviceName ?: "MIDI Device"
        val toCloseOut = openOutputPorts.keys.filter { it.startsWith("in:$deviceId:") }
        for (k in toCloseOut) {
            runCatching { openOutputPorts.remove(k)?.close() }
            parsersByPort.remove(k)
            discoveredPorts.remove(k)
        }
        val toCloseIn = openInputPorts.keys.filter { it.startsWith("out:$deviceId:") }
        for (k in toCloseIn) {
            runCatching { openInputPorts.remove(k)?.close() }
            if (externalOutPortId == k) externalOutPortId = ""
            discoveredPorts.remove(k)
        }
        runCatching { dev?.close() }
        router.resetInput()
        onDeviceDisconnected(removedName)
        publishDevices()
    }

    private fun publishDevices() {
        onDevicesChanged(listPorts())
    }
}
