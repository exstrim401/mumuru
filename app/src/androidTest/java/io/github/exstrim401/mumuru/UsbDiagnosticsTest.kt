package io.github.exstrim401.mumuru

import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioMixerAttributes
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*

class UsbDiagnosticsTest {
    @Test fun rejectOrdinaryAndIndexOnlyMixerProfiles() {
        val stereo = AudioFormat.Builder().setSampleRate(96_000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val ordinary = AudioMixerAttributes.Builder(stereo).build()
        val indexed = AudioFormat.Builder().setSampleRate(96_000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelIndexMask(3).build()
        val perfectIndexed = AudioMixerAttributes.Builder(indexed)
            .setMixerBehavior(AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT).build()
        assertNull(matchingMode(listOf(ordinary, perfectIndexed), stereo.pcmSpec()))
        val perfect = AudioMixerAttributes.Builder(stereo)
            .setMixerBehavior(AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT).build()
        assertEquals(perfect, matchingMode(listOf(ordinary, perfect), stereo.pcmSpec()))
    }

    @Test fun readUsbMixerCapabilities() {
        val test = InstrumentationRegistry.getInstrumentation()
        val manager = test.targetContext.getSystemService(AudioManager::class.java)
        val profiles = usbProfiles(manager)
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        val route = manager.getAudioDevicesForAttributes(media).filter { it.isUsbOutput() }
        val exact = route.singleOrNull()?.let {
            matchingMode(manager.getSupportedMixerAttributes(it),
                PcmSpec(96_000, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO))
        } != null
        val summary = profiles.joinToString("; ") { profile ->
            val modes = profile.perfect?.groupBy { it.encoding }?.mapValues { (_, formats) ->
                formats.map { it.sampleRate }.distinct().sorted()
            }
            "${profile.name}: ${profile.encodings}, bit-perfect = $modes"
        }
        test.sendStatus(2, Bundle().apply {
            putString("stream", "USB: ${summary.ifEmpty { "none" }}; media route: ${route.size}; exact 96 kHz: $exact\n")
        })
    }
}
