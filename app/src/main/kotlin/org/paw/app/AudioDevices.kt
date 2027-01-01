package org.paw.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

// AAudio does no device enumeration: this Kotlin layer enumerates available
// recording inputs and playback outputs with stable keys so input and output
// routes can be chosen, persisted, and verified independently.

data class UsbAudioDevice(
    val id: Int,
    val name: String,
    val isInput: Boolean,
    val sampleRates: List<Int>,
    val channelCounts: List<Int>,
    val encodings: List<String>,
) {
    val specLine: String
        get() {
            val ch = if (channelCounts.isEmpty()) "? ch"
            else channelCounts.joinToString("/") { "$it" } + " ch"
            val rates = if (sampleRates.isEmpty()) "any rate"
            else sampleRates.joinToString(" / ") {
                if (it % 1000 == 0) "${it / 1000}k" else "%.1fk".format(it / 1000.0)
            }
            val enc = if (encodings.isEmpty()) "" else " · " + encodings.joinToString(" / ")
            return "$ch · $rates$enc"
        }
}

private fun encodingName(encoding: Int): String = when (encoding) {
    AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
    AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
    AudioFormat.ENCODING_PCM_FLOAT -> "float"
    else -> "enc$encoding"
}

private fun AudioDeviceInfo.isUsb(): Boolean =
    type == AudioDeviceInfo.TYPE_USB_DEVICE ||
        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
        type == AudioDeviceInfo.TYPE_USB_ACCESSORY

private fun AudioDeviceInfo.toModel(isInput: Boolean) = UsbAudioDevice(
    id = id,
    name = productName.toString().ifBlank { "USB audio device" },
    isInput = isInput,
    sampleRates = sampleRates.toList().sorted(),
    channelCounts = channelCounts.toList().sorted(),
    encodings = encodings.map(::encodingName),
)

/** One selectable route endpoint in Audio I/O: "" = System Default, else a stable key. */
data class DeviceOption(
    val key: String,
    val label: String,
    val detail: String = "",
    val deviceId: Int = 0,
    val ambiguous: Boolean = false,
)

enum class InputKind { Usb, Wired, BuiltinMic, Bluetooth }

/**
 * A selectable recording input endpoint. [key] is persisted across sessions
 * using stable product name + optional address disambiguation.
 */
data class InputEndpoint(
    val id: Int,
    val name: String,
    val label: String,
    val key: String,
    val kind: InputKind,
    val address: String = "",
    val sampleRates: List<Int> = emptyList(),
    val channelCounts: List<Int> = emptyList(),
    val ambiguous: Boolean = false,
)

/**
 * What an output endpoint is. Ordinal order is the System Default preference
 * order when no explicit output has been chosen.
 */
enum class OutputKind { Usb, Wired, Bluetooth, Other, Speaker }

/**
 * A selectable playback endpoint. [key] is what gets persisted, so it must
 * survive a disconnect/reconnect cycle. Device ids do not: they are reassigned
 * per connection.
 */
data class OutputDevice(
    val id: Int,
    val name: String,
    val label: String,
    val key: String,
    val kind: OutputKind,
    val address: String = "",
    val sampleRates: List<Int> = emptyList(),
    val ambiguous: Boolean = false,
)

private fun inputKind(type: Int): InputKind? = when (type) {
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
    -> InputKind.Usb

    AudioDeviceInfo.TYPE_WIRED_HEADSET -> InputKind.Wired

    AudioDeviceInfo.TYPE_BUILTIN_MIC -> InputKind.BuiltinMic

    // Supported Bluetooth capture endpoints. Never auto-selected by default so
    // stereo A2DP playback stays out of Bluetooth call/SCO mode unless explicitly chosen.
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    -> InputKind.Bluetooth

    else -> null
}

private fun outputKind(type: Int): OutputKind? = when (type) {
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
    -> OutputKind.Usb

    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    -> OutputKind.Wired

    // SCO is deliberately absent: it is the 8/16 kHz call path, and opening it
    // drags the whole phone into communication routing.
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    -> OutputKind.Bluetooth

    AudioDeviceInfo.TYPE_HDMI,
    AudioDeviceInfo.TYPE_HDMI_ARC,
    AudioDeviceInfo.TYPE_DOCK,
    AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL,
    AudioDeviceInfo.TYPE_AUX_LINE,
    -> OutputKind.Other

    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputKind.Speaker

    // Earpiece, telephony, remote submix, bus: never a monitoring path.
    else -> null
}

internal fun routePairKey(inputKey: String, outputKey: String): String =
    "${inputKey.ifBlank { "default" }}->${outputKey.ifBlank { "default" }}"

internal fun isBluetoothOutputKey(outputKey: String): Boolean =
    outputKey.startsWith("bt:")

internal fun isUsbInputKey(inputKey: String): Boolean =
    inputKey.startsWith("usb:")

internal fun isBluetoothInputKey(inputKey: String): Boolean =
    inputKey.startsWith("bt_in:")

/**
 * Resolves a saved endpoint key against the currently connected endpoints.
 * Prefers exact key match; if an ambiguous base key matches multiple devices,
 * reports ambiguity explicitly rather than guessing silently.
 */
internal fun <T> matchEndpointByKey(
    savedKey: String,
    items: List<T>,
    keyOf: (T) -> String,
): Pair<T?, Boolean> {
    if (savedKey.isBlank()) return null to false
    val exact = items.filter { keyOf(it) == savedKey }
    if (exact.size == 1) return exact.first() to false
    if (exact.size > 1) return exact.first() to true
    // Legacy key without address suffix matching one disambiguated device
    val base = savedKey.substringBefore('#')
    val prefixMatches = items.filter { keyOf(it).substringBefore('#') == base }
    return when (prefixMatches.size) {
        1 -> prefixMatches.first() to false
        0 -> null to false
        else -> prefixMatches.first() to true
    }
}

private fun buildInputEndpoints(
    rawInputs: List<AudioDeviceInfo>,
    outputProductNames: Set<String>,
): List<InputEndpoint> {
    data class Raw(
        val id: Int,
        val name: String,
        val kind: InputKind,
        val baseKey: String,
        val address: String,
        val rates: List<Int>,
        val channels: List<Int>,
    )
    val candidates = rawInputs.mapNotNull { info ->
        val kind = inputKind(info.type) ?: return@mapNotNull null
        val name = info.productName.toString().trim().ifBlank {
            when (kind) {
                InputKind.Usb -> "USB microphone"
                InputKind.Wired -> "Wired headset mic"
                InputKind.BuiltinMic -> "Phone microphone"
                InputKind.Bluetooth -> "Bluetooth mic"
            }
        }
        val baseKey = when (kind) {
            InputKind.BuiltinMic -> "mic"
            InputKind.Usb -> "usb:$name"
            InputKind.Wired -> "wired:$name"
            InputKind.Bluetooth -> "bt_in:$name"
        }
        val addr = runCatching { info.address.orEmpty().trim() }.getOrDefault("")
        Raw(
            id = info.id,
            name = name,
            kind = kind,
            baseKey = baseKey,
            address = addr,
            rates = info.sampleRates.toList().sorted(),
            channels = info.channelCounts.toList().sorted(),
        )
    }
    // Collapse multiple built-in mic capsules (bottom/top/back) to the primary one.
    val deduped = mutableListOf<Raw>()
    var sawBuiltin = false
    for (r in candidates) {
        if (r.kind == InputKind.BuiltinMic) {
            if (sawBuiltin) continue
            sawBuiltin = true
        }
        deduped += r
    }
    val counts = deduped.groupingBy { it.baseKey }.eachCount()
    return deduped.map { r ->
        val dup = (counts[r.baseKey] ?: 0) > 1
        val stableKey = when {
            !dup -> r.baseKey
            r.address.isNotBlank() -> "${r.baseKey}#${r.address}"
            else -> "${r.baseKey}#id${r.id}"
        }
        val dualEndpoint = r.kind != InputKind.BuiltinMic && r.name in outputProductNames
        val roleSuffix = when {
            r.kind == InputKind.Bluetooth -> " (BT mic)"
            dualEndpoint -> " (Mic)"
            else -> ""
        }
        val dupSuffix = if (dup) " [${r.address.ifBlank { "#${r.id}" }}]" else ""
        val displayLabel = if (r.kind == InputKind.BuiltinMic) "Phone microphone" else "${r.name}$roleSuffix$dupSuffix"
        InputEndpoint(
            id = r.id,
            name = r.name,
            label = displayLabel,
            key = stableKey,
            kind = r.kind,
            address = r.address,
            sampleRates = r.rates,
            channelCounts = r.channels,
            ambiguous = dup && r.address.isBlank(),
        )
    }.sortedBy { it.kind.ordinal }
}

private fun buildOutputEndpoints(
    rawOutputs: List<AudioDeviceInfo>,
    inputProductNames: Set<String>,
): List<OutputDevice> {
    data class Raw(
        val id: Int,
        val name: String,
        val kind: OutputKind,
        val baseKey: String,
        val address: String,
        val rates: List<Int>,
    )
    val candidates = rawOutputs.mapNotNull { info ->
        val kind = outputKind(info.type) ?: return@mapNotNull null
        val name = info.productName.toString().trim().ifBlank {
            when (kind) {
                OutputKind.Usb -> "USB audio output"
                OutputKind.Wired -> "Wired headphones"
                OutputKind.Bluetooth -> "Bluetooth stereo"
                OutputKind.Other -> "Line out"
                OutputKind.Speaker -> "Phone speaker"
            }
        }
        // "phone" and "usb:<name>" and "bt:<name>" preserve existing install preferences.
        val baseKey = when (kind) {
            OutputKind.Speaker -> "phone"
            OutputKind.Usb -> "usb:$name"
            OutputKind.Wired -> "wired"
            OutputKind.Bluetooth -> "bt:$name"
            OutputKind.Other -> "out:$name"
        }
        val addr = runCatching { info.address.orEmpty().trim() }.getOrDefault("")
        Raw(
            id = info.id,
            name = name,
            kind = kind,
            baseKey = baseKey,
            address = addr,
            rates = info.sampleRates.toList().sorted(),
        )
    }
    // Keep one built-in speaker entry and collapse duplicate A2DP/BLE profiles for same key+address.
    val deduped = candidates.distinctBy { if (it.kind == OutputKind.Speaker) "phone" else "${it.baseKey}|${it.address}" }
    val counts = deduped.groupingBy { it.baseKey }.eachCount()
    return deduped.map { r ->
        val dup = (counts[r.baseKey] ?: 0) > 1
        val stableKey = when {
            !dup -> r.baseKey
            r.address.isNotBlank() -> "${r.baseKey}#${r.address}"
            else -> "${r.baseKey}#id${r.id}"
        }
        val dualEndpoint = r.kind != OutputKind.Speaker && r.name in inputProductNames
        val roleSuffix = when {
            r.kind == OutputKind.Bluetooth -> " (Stereo)"
            dualEndpoint -> " (Output)"
            else -> ""
        }
        val dupSuffix = if (dup) " [${r.address.ifBlank { "#${r.id}" }}]" else ""
        val displayLabel = if (r.kind == OutputKind.Speaker) "Phone speaker" else "${r.name}$roleSuffix$dupSuffix"
        OutputDevice(
            id = r.id,
            name = r.name,
            label = displayLabel,
            key = stableKey,
            kind = r.kind,
            address = r.address,
            sampleRates = r.rates,
            ambiguous = dup && r.address.isBlank(),
        )
    }.sortedBy { it.kind.ordinal }
}

/** Every connected recording input endpoint, distinguishing input vs output of dual-function hardware. */
fun inputDevices(am: AudioManager): List<InputEndpoint> {
    val rawIn = am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
    val outNames = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { outputKind(it.type) != null }
        .map { it.productName.toString().trim() }
        .filter { it.isNotEmpty() }
        .toSet()
    return buildInputEndpoints(rawIn, outNames)
}

/** Every connected playback endpoint, in System Default preference order. */
fun outputDevices(am: AudioManager): List<OutputDevice> {
    val rawOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
    val inNames = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { inputKind(it.type) != null }
        .map { it.productName.toString().trim() }
        .filter { it.isNotEmpty() }
        .toSet()
    return buildOutputEndpoints(rawOut, inNames)
}

// Explicit built-in device ids: with a USB interface attached Android routes
// "default" (id 0) to it, so choosing the phone's speaker or mic needs the
// real device id.
fun builtinSpeakerId(am: AudioManager): Int =
    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.id ?: 0

fun builtinMicId(am: AudioManager): Int =
    am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.id ?: 0

fun usbAudioDevices(am: AudioManager): List<UsbAudioDevice> =
    am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isUsb() }.map { it.toModel(true) } +
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isUsb() }.map { it.toModel(false) }

/** Available USB devices, recording inputs, and playback outputs. */
data class AudioEndpoints(
    val usb: List<UsbAudioDevice> = emptyList(),
    val inputs: List<InputEndpoint> = emptyList(),
    val outputs: List<OutputDevice> = emptyList(),
)

@Composable
fun rememberAudioEndpoints(): AudioEndpoints {
    val context = LocalContext.current
    var endpoints by remember { mutableStateOf(AudioEndpoints()) }
    DisposableEffect(Unit) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun read() = AudioEndpoints(usbAudioDevices(am), inputDevices(am), outputDevices(am))
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                endpoints = read()
            }

            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                endpoints = read()
            }
        }
        am.registerAudioDeviceCallback(callback, null)
        endpoints = read()
        onDispose { am.unregisterAudioDeviceCallback(callback) }
    }
    return endpoints
}

enum class RouteMatchStatus(val label: String) {
    Verified("Verified"),
    Pending("Pending verification"),
    Missing("Disconnected"),
    Mismatch("Route mismatch"),
    Inactive("Not open"),
}

data class RouteDiagnosticsSnapshot(
    val requestedInputKey: String = "",
    val requestedInputLabel: String = "System Default",
    val requestedInputDeviceId: Int = 0,
    val requestedOutputKey: String = "",
    val requestedOutputLabel: String = "System Default",
    val requestedOutputDeviceId: Int = 0,
    val activeInputDeviceId: Int = 0,
    val activeInputLabel: String = "Not open",
    val activeOutputDeviceId: Int = 0,
    val activeOutputLabel: String = "Not open",
    val inputStatus: RouteMatchStatus = RouteMatchStatus.Pending,
    val outputStatus: RouteMatchStatus = RouteMatchStatus.Pending,
    val inputAmbiguous: Boolean = false,
    val outputAmbiguous: Boolean = false,
    val outSampleRate: Int = 0,
    val outHwSampleRate: Int = 0,
    val inSampleRate: Int = 0,
    val inHwSampleRate: Int = 0,
    val outBurstFrames: Int = 0,
    val inBurstFrames: Int = 0,
    val measuredOutMs: Float = -1f,
    val measuredInMs: Float = -1f,
    val measuredTotalMs: Float = -1f,
    val driftPpm: Float = 0f,
    val alignment: AlignmentPlan? = null,
    val lastError: String = "",
)

