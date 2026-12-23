package io.github.exstrim401.mumuru

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import androidx.core.content.edit

internal fun AudioDeviceInfo.isUsbOutput() = isSink && when (type) {
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> true
    else -> false
}

internal fun isJackType(type: Int) = type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
    type == AudioDeviceInfo.TYPE_WIRED_HEADSET

private val mediaAttributes by lazy {
    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
}

internal fun AudioManager.jackRoute(attributes: AudioAttributes = mediaAttributes): AudioDeviceInfo? = runCatching {
    getAudioDevicesForAttributes(attributes).singleOrNull()?.takeIf { it.isSink && isJackType(it.type) }
}.getOrNull()

internal data class PcmSpec(val rate: Int, val encoding: Int, val mask: Int) {
    fun matches(other: PcmSpec) = rate > 0 && mask != 0 && encoding > 0 && this == other
}

internal fun AudioFormat.pcmSpec() = PcmSpec(sampleRate, encoding, channelMask)

internal fun matchingMode(formats: List<AudioMixerAttributes>, spec: PcmSpec) =
    formats.firstOrNull {
        it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
            spec.matches(it.format.pcmSpec())
    }

internal fun Context.audioPreferences() = getSharedPreferences("usb_playback", Context.MODE_PRIVATE)

internal fun Context.prefersPerfect(deviceName: String) =
    deviceName.isNotBlank() && audioPreferences().getBoolean(digest(deviceName), false)

internal fun Context.setPerfect(deviceName: String, enabled: Boolean) {
    audioPreferences().edit { putBoolean(digest(deviceName), enabled) }
}

internal enum class OutputMode(val label: Int) {
    WIRED(R.string.system_mixer),
    SYSTEM(R.string.system_mixer),
    UNSUPPORTED(R.string.mixer_unsupported),
    PROCESSING(R.string.mixer_processing),
    DECODER_16(R.string.mixer_decoder_16),
    TRACK_FAILED(R.string.mixer_track_failed),
    TRACK_MISMATCH(R.string.mixer_track_mismatch),
    REJECTED(R.string.mixer_rejected),
    REQUESTED(R.string.mixer_requested),
    MATCHED(R.string.mixer_matched),
    UNVERIFIED(R.string.mixer_unverified)
}

/** Owns only the preference requested by this playback service. */
internal class UsbMixer(private val context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private data class Request(val attributes: AudioAttributes, val device: AudioDeviceInfo, val spec: PcmSpec)
    private var request: Request? = null
    private var mode = OutputMode.SYSTEM

    fun enabled(attributes: AudioAttributes): Boolean = runCatching {
        val device = manager.getAudioDevicesForAttributes(attributes).singleOrNull()
        device != null && device.isUsbOutput() && context.prefersPerfect(device.productName.toString())
    }.getOrDefault(false)

    @Synchronized
    fun configure(attributes: AudioAttributes, spec: PcmSpec): Boolean {
        clear()
        if (attributes.usage != AudioAttributes.USAGE_MEDIA) return false
        try {
            val device = manager.getAudioDevicesForAttributes(attributes).singleOrNull() ?: return false
            if (!device.isUsbOutput() || !context.prefersPerfect(device.productName.toString())) return false
            val profile = matchingMode(manager.getSupportedMixerAttributes(device), spec)
            if (profile == null) {
                mode = OutputMode.UNSUPPORTED
                return false
            }
            if (manager.setPreferredMixerAttributes(attributes, device, profile)) {
                request = Request(attributes, device, spec)
                mode = OutputMode.REQUESTED
                return true
            }
        } catch (_: RuntimeException) {
            // The USB device may disappear between discovery and the request.
        }
        mode = OutputMode.REJECTED
        return false
    }

    @Synchronized
    fun status(track: AudioTrack?): OutputMode {
        val active = request ?: return mode
        if (track == null || track.playState != AudioTrack.PLAYSTATE_PLAYING) return OutputMode.REQUESTED
        return runCatching {
            val preferred = manager.getPreferredMixerAttributes(active.attributes, active.device)
            if (track.routedDevice?.id == active.device.id &&
                active.spec.matches(track.format.pcmSpec()) &&
                preferred?.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                active.spec.matches(preferred.format.pcmSpec())
            ) OutputMode.MATCHED else OutputMode.UNVERIFIED
        }.getOrDefault(OutputMode.UNVERIFIED)
    }

    @Synchronized
    fun clear(next: OutputMode = OutputMode.SYSTEM) {
        request?.let {
            runCatching { manager.clearPreferredMixerAttributes(it.attributes, it.device) }
        }
        request = null
        mode = next
    }
}
