package com.slalglel.citadelsweeperwear

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure-Kotlin offline PCM AudioTrack synthesizer for medieval watch SFX.
 * Zero external audio files, single background thread, safe cleanup on lifecycle destroy.
 */
class SoundEffects {
    private val sampleRate = 22050
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    var enabled: Boolean = true

    fun playReveal(cleared: Int) {
        if (!enabled) return
        if (cleared >= 5) {
            playAsync(buildChord(floatArrayOf(329.63f, 392.0f, 493.88f), 0.24f, 0.25f))
        } else {
            playAsync(buildSweep(410f, 220f, 0.06f, 0.28f))
        }
    }

    fun playFlag(added: Boolean) {
        if (!enabled) return
        if (added) {
            playAsync(buildSweep(520f, 680f, 0.075f, 0.24f))
        } else {
            playAsync(buildSweep(360f, 210f, 0.065f, 0.2f))
        }
    }

    fun playShield() {
        if (!enabled) return
        playAsync(buildChord(floatArrayOf(659.25f, 987.77f, 1318.5f), 0.34f, 0.3f))
    }

    fun playExplosion() {
        if (!enabled) return
        val len = (sampleRate * 0.42f).toInt()
        val pcm = ShortArray(len)
        val rng = Random(7)
        for (i in 0 until len) {
            val t = i.toFloat() / sampleRate
            val env = exp(-t * 6.5f)
            val rumble = sin(2.0 * PI * (115f - t * 80f).coerceAtLeast(30f) * t)
            val noise = rng.nextDouble(-1.0, 1.0)
            val sample = (rumble * 0.55 + noise * 0.45) * env * 0.55
            pcm[i] = (sample * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        playAsync(pcm)
    }

    fun playVictory() {
        if (!enabled) return
        val notes = floatArrayOf(392.0f, 523.25f, 659.25f, 783.99f, 1046.5f)
        val noteDur = 0.095f
        val totalLen = (sampleRate * (notes.size * noteDur + 0.18f)).toInt()
        val pcm = ShortArray(totalLen)
        notes.forEachIndexed { idx, freq ->
            val start = (idx * noteDur * sampleRate).toInt()
            val durSamples = ((if (idx == notes.lastIndex) 0.28f else 0.14f) * sampleRate).toInt()
            for (j in 0 until durSamples) {
                val pos = start + j
                if (pos >= totalLen) break
                val t = j.toFloat() / sampleRate
                val env = exp(-t * 5.2f)
                val v = sin(2.0 * PI * freq * t) * env * 0.28
                val mixed = pcm[pos].toInt() + (v * Short.MAX_VALUE).toInt()
                pcm[pos] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        playAsync(pcm)
    }

    fun playClick() {
        if (!enabled) return
        playAsync(buildSweep(490f, 310f, 0.04f, 0.16f))
    }

    fun release() {
        executor.shutdownNow()
    }

    private fun buildSweep(fStart: Float, fEnd: Float, durationSec: Float, volume: Float): ShortArray {
        val len = (sampleRate * durationSec).toInt().coerceAtLeast(1)
        val pcm = ShortArray(len)
        var phase = 0.0
        for (i in 0 until len) {
            val progress = i.toFloat() / len
            val freq = fStart + (fEnd - fStart) * progress
            phase += 2.0 * PI * freq / sampleRate
            val env = exp(-progress * 4.5f)
            pcm[i] = (sin(phase) * env * volume * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return pcm
    }

    private fun buildChord(freqs: FloatArray, durationSec: Float, volume: Float): ShortArray {
        val len = (sampleRate * durationSec).toInt().coerceAtLeast(1)
        val pcm = ShortArray(len)
        for (i in 0 until len) {
            val t = i.toFloat() / sampleRate
            val env = exp(-t * 6.0f)
            var sum = 0.0
            for (f in freqs) sum += sin(2.0 * PI * f * t)
            sum /= freqs.size
            pcm[i] = (sum * env * volume * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return pcm
    }

    private fun playAsync(pcm: ShortArray) {
        try {
            executor.execute {
                var track: AudioTrack? = null
                try {
                    val bufBytes = pcm.size * 2
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep((pcm.size * 1000L / sampleRate) + 40L)
                } catch (_: Throwable) {
                    // Gracefully ignore when audio device is unavailable on watch/DND
                } finally {
                    try {
                        track?.stop()
                    } catch (_: Throwable) {}
                    try {
                        track?.release()
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
            // Executor already shut down
        }
    }
}
