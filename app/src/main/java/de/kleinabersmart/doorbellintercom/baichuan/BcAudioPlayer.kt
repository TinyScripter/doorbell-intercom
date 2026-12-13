package de.kleinabersmart.doorbellintercom.baichuan

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import de.kleinabersmart.doorbellintercom.LoudnessLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Spielt den Ton des Baichuan-Streams (AAC mit ADTS-Kopf, siehe [AdtsHeader]) über MediaCodec und einen kleinen
 * AudioTrack ab, sobald er ankommt – ohne Abgleich mit dem Bild: Beim Gegensprechen zählt jede
 * Millisekunde, ein paar Millisekunden Versatz zum Bild fallen dagegen nicht auf.
 *
 * Staut sich Ton (Netz-Aussetzer, danach kommt alles auf einmal), werden die ältesten Frames
 * verworfen, damit die Verzögerung nicht dauerhaft wächst. Läuft auf einem eigenen Thread.
 */
internal class BcAudioPlayer(muted: Boolean) {

    private val queue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED_FRAMES)
    @Volatile private var running = false
    private var thread: Thread? = null
    private var codec: MediaCodec? = null
    @Volatile private var track: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackChannels = 0
    private val bufferInfo = MediaCodec.BufferInfo()
    private val loudness = LoudnessLog()
    private var pcm = ByteArray(0)
    private var dropped = 0
    @Volatile private var received = 0
    private var decodedFrames = 0
    private var lastStatsAt = 0L
    private var warnedAdpcm = false

    @Volatile var muted: Boolean = muted
        set(value) {
            field = value
            applyVolume()
        }
    @Volatile var ducked: Boolean = false
        set(value) {
            field = value
            applyVolume()
        }
    /** Wird auf dem Ton-Thread übernommen (AudioTrack neu anlegen). */
    @Volatile var voiceCall: Boolean = false
    private var trackVoiceCall = false

    /** Ungefähre Verzögerung des Tons im Handy (Warteschlange plus AudioTrack), in Millisekunden. */
    val bufferedMs: Long get() = queue.size * FRAME_MS + TRACK_BUFFER_MS

    fun start() {
        running = true
        thread = Thread(::loop, "BaichuanAudio").apply { start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread?.join(STOP_TIMEOUT_MS)
        thread = null
        queue.clear()
        if (dropped > 0) Log.d(TAG, "Ton: $dropped Frames verworfen")
    }

    /** Vom Lese-Thread der Verbindung. */
    fun submit(media: BcMedia) {
        when (media) {
            is BcMedia.Aac -> {
                received++
                while (!queue.offer(media.data)) {
                    queue.poll()
                    dropped++
                }
            }
            is BcMedia.Adpcm -> if (!warnedAdpcm) {
                warnedAdpcm = true
                Log.w(TAG, "ADPCM-Ton der Kamera wird noch nicht abgespielt")
            }
            else -> Unit
        }
    }

    private fun loop() {
        try {
            while (running) {
                val frame = queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    trimBacklog()
                    decode(frame)
                }
                drain()
                logStats()
            }
        } catch (_: InterruptedException) {
            // stop()
        } catch (e: Exception) {
            Log.w(TAG, "Ton-Wiedergabe beendet: ${e.message}")
        } finally {
            release()
        }
    }

    private fun logStats() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatsAt < STATS_INTERVAL_MS) return
        if (lastStatsAt != 0L) {
            Log.d(TAG, "Ton: $received empfangen, $decodedFrames dekodiert, $dropped verworfen, Warteschlange ${queue.size}")
        }
        lastStatsAt = now
    }

    /** Hält höchstens MAX_BACKLOG_FRAMES vor; der Rest ist nach einem Stau nur noch Verzögerung. */
    private fun trimBacklog() {
        if (queue.size <= MAX_BACKLOG_FRAMES) return
        var n = 0
        while (queue.size > TARGET_BACKLOG_FRAMES) {
            queue.poll()
            n++
        }
        dropped += n
        Log.d(TAG, "Ton-Rückstau: $n Frames (${n * FRAME_MS} ms) verworfen")
    }

    private fun decode(frame: ByteArray) {
        val decoder = codec ?: configure(frame) ?: return
        // Ohne ADTS-Kopf; der Decoder kennt die Konfiguration aus csd-0.
        val header = AdtsHeader.parse(frame)
        if (header == null) {
            dropped++
            return
        }
        val index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            dropped++
            return
        }
        val input = decoder.getInputBuffer(index) ?: return
        val size = frame.size - header.headerSize
        input.clear()
        input.put(frame, header.headerSize, size)
        decoder.queueInputBuffer(index, 0, size, 0, 0)
    }

    private fun configure(frame: ByteArray): MediaCodec? {
        val adts = AdtsHeader.parse(frame)
        if (adts == null) {
            dropped++
            return null
        }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, adts.sampleRate, adts.channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(adts.audioSpecificConfig()))
            setInteger(MediaFormat.KEY_AAC_PROFILE, adts.objectType)
        }
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        decoder.configure(format, null, null, 0)
        decoder.start()
        codec = decoder
        Log.d(TAG, "Ton: ${decoder.name}, AAC ${adts.sampleRate} Hz, ${adts.channels} Kanal/Kanäle")
        return decoder
    }

    private fun drain() {
        val decoder = codec ?: return
        while (true) {
            val index = decoder.dequeueOutputBuffer(bufferInfo, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return
            val output = decoder.getOutputBuffer(index)
            if (output != null && bufferInfo.size > 0) {
                decodedFrames++
                val format = decoder.outputFormat
                play(
                    output, bufferInfo.offset, bufferInfo.size,
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                )
            }
            decoder.releaseOutputBuffer(index, false)
        }
    }

    private fun play(output: ByteBuffer, offset: Int, size: Int, sampleRate: Int, channels: Int) {
        val target = trackFor(sampleRate, channels)
        if (pcm.size < size) pcm = ByteArray(size)
        output.position(offset)
        output.get(pcm, 0, size)
        loudness.onSamples(ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.nativeOrder()).asShortBuffer())
        // Blockiert, bis Platz im (kleinen) AudioTrack ist; das taktet die Schleife.
        target.write(pcm, 0, size)
    }

    private fun trackFor(sampleRate: Int, channels: Int): AudioTrack {
        val existing = track
        if (existing != null && sampleRate == trackSampleRate && channels == trackChannels && voiceCall == trackVoiceCall) {
            return existing
        }
        existing?.let {
            track = null
            it.release()
        }
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val wanted = (sampleRate * channels * 2 * TRACK_BUFFER_MS / 1000).toInt()
        val attributes = if (voiceCall) {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        } else {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        }
        val created = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, wanted))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        trackSampleRate = sampleRate
        trackChannels = channels
        trackVoiceCall = voiceCall
        track = created
        applyVolume()
        created.play()
        Log.d(TAG, "AudioTrack ${sampleRate} Hz, Puffer ${created.bufferSizeInFrames} Frames, " +
            if (trackVoiceCall) "als Sprachanruf" else "als Medium")
        return created
    }

    private fun applyVolume() {
        track?.setVolume(
            when {
                muted -> 0f
                ducked -> DUCKED_VOLUME
                else -> 1f
            }
        )
    }

    private fun release() {
        codec?.let {
            try {
                it.stop()
            } catch (_: Exception) {
                // release räumt trotzdem auf.
            }
            it.release()
        }
        codec = null
        track?.let {
            track = null
            it.release()
        }
    }

    private companion object {
        const val TAG = "BcAudioPlayer"
        /** 1024 Samples bei 16 kHz. */
        const val FRAME_MS = 64L
        const val TRACK_BUFFER_MS = 100L
        const val MAX_QUEUED_FRAMES = 64
        /** Ab hier (~380 ms) wird gekürzt ... */
        const val MAX_BACKLOG_FRAMES = 6
        /** ... auf ~130 ms. */
        const val TARGET_BACKLOG_FRAMES = 2
        const val POLL_MS = 10L
        const val STATS_INTERVAL_MS = 10_000L
        const val INPUT_TIMEOUT_US = 10_000L
        const val STOP_TIMEOUT_MS = 1000L
        /** Wie im RTSP-Player: etwa −26 dB. */
        const val DUCKED_VOLUME = 0.05f
    }
}
