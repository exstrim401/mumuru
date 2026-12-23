package io.github.exstrim401.mumuru

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

private fun pcm(encoding: Int) = when (encoding) {
    AudioFormat.ENCODING_PCM_16BIT -> "PCM 16"
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24"
    AudioFormat.ENCODING_PCM_32BIT -> "PCM 32"
    AudioFormat.ENCODING_PCM_FLOAT -> "PCM float"
    AudioFormat.ENCODING_PCM_8BIT -> "PCM 8"
    else -> null
}

private fun audioFormatLabel(codec: String?, rate: Int, channels: Int) = listOfNotNull(
    codec, rate.takeIf { it > 0 }?.let { "$it Hz" }, channels.takeIf { it > 0 }?.let { "$it ch" }
).joinToString(" · ").ifBlank { null }

private fun encodingName(encoding: Int) = pcm(encoding) ?: when (encoding) {
    AudioFormat.ENCODING_MP3 -> "MP3"
    AudioFormat.ENCODING_AAC_LC, AudioFormat.ENCODING_AAC_HE_V1, AudioFormat.ENCODING_AAC_HE_V2,
    AudioFormat.ENCODING_AAC_ELD, AudioFormat.ENCODING_AAC_XHE -> "AAC"
    AudioFormat.ENCODING_OPUS -> "Opus"
    AudioFormat.ENCODING_AC3 -> "AC-3"
    AudioFormat.ENCODING_E_AC3 -> "E-AC-3"
    else -> null
}

internal data class UsbProfile(
    val name: String,
    val rates: List<Int>,
    val encodings: List<String>,
    val perfect: List<AudioFormat>?
)

internal fun usbProfiles(manager: AudioManager): List<UsbProfile> =
    manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isUsbOutput() }.map { device ->
        val supported = runCatching { manager.getSupportedMixerAttributes(device) }.getOrNull()
        UsbProfile(device.productName.toString(), device.sampleRates.sorted(),
            device.encodings.toList().mapNotNull(::pcm),
            supported?.filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                ?.map { it.format })
    }

internal class SourceAudioState {
    private var sourceId by mutableStateOf<String?>(null)
    private var selected by mutableStateOf<SourceAudio?>(null)
    var measured by mutableIntStateOf(0)
    val source: SourceAudio? get() = selected?.let {
        if (it.streaming && it.isAac)
            it.copy(currentBitrate = measured) else it
    }

    fun sourceFor(id: String) = source.takeIf { sourceId == id }

    fun updateSource(id: String?, value: SourceAudio?) {
        if (id != sourceId) {
            measured = 0
            selected = value
        } else if (value != null) {
            selected = value.withAacDetails(selected)
        }
        sourceId = id
    }
}

internal object AudioDiagnostics {
    private val input = SourceAudioState()
    val source get() = input.source
    fun sourceFor(id: String) = input.sourceFor(id)
    fun updateSource(id: String?, value: SourceAudio?) = input.updateSource(id, value)
    @Volatile private var track = WeakReference<AudioTrack>(null)
    @Volatile private var mixer = WeakReference<UsbMixer>(null)

    fun clear() {
        input.measured = 0
        updateSource(null, null)
        track.clear()
        mixer.get()?.clear()
        mixer.clear()
    }

    // Observe Media3's own AudioTrack without creating a second playback stream.
    @androidx.annotation.OptIn(UnstableApi::class)
    fun renderers(context: Context, usb: UsbMixer): DefaultRenderersFactory = object : FlacRenderers(context, { input.measured = it }) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
            mixer = WeakReference(usb)
            val manager = context.getSystemService(AudioManager::class.java)
            val delegate = AudioTrackAudioOutputProvider.Builder(context)
                .setAudioTrackBuilderModifier { builder, config ->
                    // Some vendors expose high-rate wired mixer paths as deep-buffer outputs.
                    if (config.sampleRate >= 88200 &&
                        manager.jackRoute(config.audioAttributes.platformAudioAttributes) != null) {
                        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
                    }
                }.build()
            lateinit var sink: IntegerPcmSink
            var mixedFailure: OutputMode? = null
            val provider = object : AudioOutputProvider by delegate {
                override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioTrackAudioOutput {
                    val spec = PcmSpec(config.sampleRate, config.encoding, config.channelMask)
                    val mode = usb.status(null)
                    val reason = sink.fallbackReason(config.encoding,
                        if (mode == OutputMode.SYSTEM) mixedFailure ?: mode else mode)
                    val requested = if (reason != null) {
                        usb.clear(reason)
                        false
                    } else usb.configure(config.audioAttributes.platformAudioAttributes, spec)
                    val output = try {
                        delegate.getAudioOutput(config)
                    } catch (failure: AudioOutputProvider.InitializationException) {
                        if (!requested) throw failure
                        usb.clear(OutputMode.REJECTED)
                        delegate.getAudioOutput(config)
                    }
                    track = WeakReference(output.audioTrack)
                    return output
                }

                override fun release() {
                    usb.clear()
                    delegate.release()
                }
            }
            val fallback = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioOutputProvider(provider).build()
            sink = IntegerPcmSink(fallback, open = open@{ format, sessionId, perfect ->
                val attributes = fallback.audioAttributes
                val mask = if (format.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val spec = PcmSpec(format.sampleRate, format.pcmEncoding, mask)
                if (perfect && !usb.configure(attributes.platformAudioAttributes, spec)) return@open null
                val wired = if (perfect) null else manager.jackRoute(attributes.platformAudioAttributes)
                var accepted = false
                var failure = OutputMode.TRACK_FAILED
                try {
                    val config = delegate.getOutputConfig(AudioOutputProvider.FormatConfig.Builder(format)
                        .setAudioAttributes(attributes).setAudioSessionId(sessionId)
                        .setEnableHighResolutionPcmOutput(true).build())
                    val direct = delegate.getAudioOutput(config)
                    if (!spec.matches(direct.audioTrack.format.pcmSpec()) ||
                        (wired != null && manager.jackRoute(attributes.platformAudioAttributes)?.id != wired.id)) {
                        failure = OutputMode.TRACK_MISMATCH
                        direct.release()
                        return@open null
                    }
                    track = WeakReference(direct.audioTrack)
                    accepted = true
                    direct
                } catch (_: AudioOutputProvider.ConfigurationException) {
                    null
                } catch (_: AudioOutputProvider.InitializationException) {
                    null
                } catch (_: RuntimeException) {
                    null
                } finally {
                    if (!accepted) {
                        if (perfect) usb.clear(failure) else mixedFailure = failure
                    }
                }
            }, clear = { usb.clear() }, preferPerfect = {
                mixedFailure = null
                usb.clear()
                usb.enabled(fallback.audioAttributes.platformAudioAttributes)
            })
            return sink
        }
    }

    data class Snapshot(
        val format: String? = null, val route: String? = null, val mode: OutputMode = OutputMode.SYSTEM,
        val encoding: Int? = null, val channels: Int? = null
    ) {
        fun badge(): String? {
            if (mode == OutputMode.WIRED) return format?.let { "AudioTrack · $it" }
            if (mode != OutputMode.MATCHED) return null
            return listOfNotNull("USB Bit-perfect", encoding?.let(::pcm)).joinToString(" · ")
        }
    }

    fun snapshot(): Snapshot {
        val active = track.get()?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        val output = active?.format?.let { audioFormatLabel(encodingName(it.encoding), it.sampleRate, it.channelCount) }
        val input = source
        val currentMode = mixer.get()?.status(active) ?: OutputMode.SYSTEM
        val route = active?.routedDevice
        val mode = when {
            currentMode == OutputMode.SYSTEM && route != null && isJackType(route.type) -> OutputMode.WIRED
            input?.codec == "audio/flac" && (input.bits ?: 0) > 16 &&
                active?.audioFormat == AudioFormat.ENCODING_PCM_16BIT && input.channels in 1..2 &&
                currentMode == OutputMode.MATCHED -> OutputMode.DECODER_16
            else -> currentMode
        }
        return Snapshot(output, route?.productName?.toString(), mode, active?.audioFormat, active?.channelCount)
    }
}

@Composable
internal fun DiagnosticsDialog(close: () -> Unit) {
    val context = LocalContext.current
    val unknown = stringResource(R.string.unknown)
    var profiles by remember { mutableStateOf<List<UsbProfile>?>(null) }
    var track by remember { mutableStateOf(AudioDiagnostics.Snapshot()) }
    LaunchedEffect(context) {
        val audio = context.getSystemService(AudioManager::class.java)
        while (true) {
            withContext(Dispatchers.IO) {
                usbProfiles(audio) to AudioDiagnostics.snapshot()
            }.let { (usb, output) ->
                profiles = usb
                track = output
            }
            delay(1500)
        }
    }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.diagnostics), style = MaterialTheme.typography.titleLarge)
                Field(R.string.source_format, AudioDiagnostics.source?.label() ?: unknown)
                Field(R.string.track_format, track.format ?: unknown)
                Field(R.string.route, track.route ?: unknown)
                Text(stringResource(track.mode.label), style = MaterialTheme.typography.bodyMedium)
                if (AudioDiagnostics.source?.channels == 1 && track.channels == 2 && track.mode == OutputMode.MATCHED) {
                    Text(stringResource(R.string.dual_mono), style = MaterialTheme.typography.bodySmall)
                }
                if (AudioDiagnostics.source?.encoding == AudioFormat.ENCODING_PCM_FLOAT &&
                    track.encoding == AudioFormat.ENCODING_PCM_32BIT && track.mode == OutputMode.MATCHED) {
                    Text(stringResource(R.string.float_conversion), style = MaterialTheme.typography.bodySmall)
                }
                Text(stringResource(R.string.mixer_note), style = MaterialTheme.typography.bodySmall)
                if (profiles?.isEmpty() == true) {
                    HorizontalDivider()
                    Text(stringResource(R.string.no_usb))
                }
                profiles?.forEach { usb ->
                    HorizontalDivider()
                    Text(usb.name, style = MaterialTheme.typography.titleMedium)
                    PerfectSwitch(usb.name)
                    Field(R.string.usb_formats, usb.encodings.joinToString().ifBlank { unknown })
                    Field(R.string.usb_rates, usb.rates.joinToString().ifBlank { unknown })
                    val modes = usb.perfect?.groupBy { pcm(it.encoding) to it.channelCount }
                    Field(R.string.perfect_support, when {
                        modes == null -> unknown
                        modes.isEmpty() -> stringResource(R.string.unavailable)
                        else -> modes.map { (key, formats) ->
                            "${key.first ?: unknown} · ${key.second} ch\n" +
                                formats.map { it.sampleRate }.distinct().sorted().joinToString()
                        }.joinToString("\n")
                    })
                }
                TextButton(onClick = close) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
private fun PerfectSwitch(name: String) {
    val context = LocalContext.current
    var enabled by remember(name) { mutableStateOf(context.prefersPerfect(name)) }
    var confirm by remember(name) { mutableStateOf(false) }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(stringResource(R.string.prefer_perfect), Modifier.weight(1f))
        Switch(enabled, { checked ->
            if (checked) confirm = true else {
                context.setPerfect(name, false)
                enabled = false
            }
        }, enabled = name.isNotBlank())
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.prefer_perfect)) },
        text = { Text(stringResource(R.string.volume_warning, name)) },
        confirmButton = {
            TextButton({
                context.setPerfect(name, true)
                enabled = true
                confirm = false
            }) { Text(stringResource(R.string.enable_perfect)) }
        },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
private fun Field(label: Int, value: String) {
    Column {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(value)
    }
}
