package de.kleinabersmart.doorbellintercom

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/**
 * Reicht den Ton der Klingel unverändert durch und protokolliert, wann er laut
 * wird (siehe [LoudnessLog]). Für den RTSP-Player (ExoPlayer).
 */
@OptIn(UnstableApi::class)
class AudioLevelMonitor : BaseAudioProcessor() {

    private val log = LoudnessLog()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        log.onSamples(inputBuffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer())
        replaceOutputBuffer(size).put(inputBuffer).flip()
    }
}

/**
 * Protokolliert, wann der Ton der Klingel laut wird. Zusammen mit "Sprechen erkannt" im Log von
 * BaichuanTalkSession lässt sich so ablesen, wie lange das Echo der eigenen Stimme bis zurück ins
 * Handy braucht. Liest [onSamples] nur, verändert nichts.
 */
class LoudnessLog {
    private var loud = false
    private var lastLoudAt = 0L

    fun onSamples(samples: ShortBuffer) {
        var peak = 0
        while (samples.hasRemaining()) peak = maxOf(peak, kotlin.math.abs(samples.get().toInt()))

        val now = SystemClock.elapsedRealtime()
        if (peak >= LOUD_PEAK_THRESHOLD) lastLoudAt = now
        val nowLoud = now - lastLoudAt < LOUD_HANGOVER_MS
        if (nowLoud != loud) {
            loud = nowLoud
            Log.d(TAG, "Klingel-Ton laut: $loud (Spitze $peak)")
        }
    }

    private companion object {
        // Tag wie bisher, damit Log-Filter weiter passen.
        const val TAG = "AudioLevelMonitor"
        const val LOUD_PEAK_THRESHOLD = 1000
        const val LOUD_HANGOVER_MS = 400L
    }
}
