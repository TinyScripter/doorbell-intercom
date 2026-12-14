package de.kleinabersmart.doorbellintercom.baichuan

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Dekodiert die Video-Frames des Baichuan-Streams mit MediaCodec direkt auf eine [Surface] und
 * zeigt sie im Takt der Kamera-Zeitstempel (siehe [PlayoutClock]); [jitterUs] Verzögerung fangen
 * Schwankungen im Netz ab. Selbst takten ist nötig, weil eine TextureView die Render-Zeitstempel
 * von MediaCodec ignoriert und jeden Frame sofort zeigt. Der Jitter-Puffer liegt dabei zum größten
 * Teil komprimiert vor dem Decoder: Der hat nur wenige Ausgabepuffer, die für eine Sekunde
 * Verzögerung nicht reichen; Frames gehen erst in den Decoder, wenn dort Platz ist oder sie bald fällig sind.
 *
 * Läuft auf einem eigenen Thread. Hängt die Wiedergabe hinterher (Decoder zu langsam, Netz-Stau),
 * wird bis zum nächsten I-Frame verworfen, statt eine wachsende Verzögerung mitzuschleppen.
 *
 * Wechselt der Stream (Neuaufbau über einen anderen Weg, z. B. Heimnetz → P2P und damit Haupt- →
 * Sub-Stream), kann sich Codec (H.265/H.264) oder Bildgröße ändern: dann wird der Decoder mit dem
 * nächsten I-Frame neu erstellt, statt ihm fremde Daten zu geben.
 */
internal class BcVideoRenderer(
    jitterUs: Long,
    /** Neue Bildgröße (ohne Ränder), auf dem Decoder-Thread. */
    private val onVideoSize: (width: Int, height: Int) -> Unit,
    /**
     * Der Decoder scheitert wiederholt, ohne ein Bild zu zeigen (z. B. Codec oder Auflösung vom
     * Gerät nicht unterstützt); einmal je Fehlerserie, auf dem Decoder-Thread.
     */
    private val onDecoderFailed: () -> Unit = {}
) {
    private class Frame(val video: BcMedia.Video, val presentAtUs: Long)

    private val clock = PlayoutClock(jitterUs)
    private val queue = LinkedBlockingQueue<Frame>(MAX_QUEUED_FRAMES)
    /** Schützt den Decoder: [setSurface] gibt ihn vom Main-Thread aus frei, bevor die Surface verschwindet. */
    private val codecLock = Any()
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    /** Dekodierte, noch nicht fällige Bilder: Index des Ausgabepuffers und Anzeigezeit. */
    private val decoded = ArrayDeque<Pair<Int, Long>>()
    private val bufferInfo = MediaCodec.BufferInfo()
    private var pending: Frame? = null
    @Volatile private var waitForKeyFrame = true
    @Volatile private var running = false
    private var thread: Thread? = null
    // Vom Lese-Thread gesetzt (onInfo), vom Decoder-Thread gelesen.
    @Volatile private var width = DEFAULT_WIDTH
    @Volatile private var height = DEFAULT_HEIGHT
    /** Womit der laufende Decoder konfiguriert wurde. */
    private var configuredCodec: BcMedia.VideoCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    /** Decoder-Fehler seit dem letzten gezeigten Bild. */
    private var failures = 0
    private var dropped = 0
    private var rendered = 0
    private var late = 0
    private var lastStatsAt = 0L

    fun start() {
        running = true
        thread = Thread(::loop, "BaichuanVideo").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(STOP_TIMEOUT_MS)
        thread = null
        synchronized(codecLock) { releaseCodec() }
        queue.clear()
        Log.d(TAG, "Video beendet: $rendered gezeigt, $late verspätet, $dropped verworfen")
    }

    /** Neue Ausgabefläche oder null, wenn sie verschwindet; dann wird der Decoder sofort freigegeben. */
    fun setSurface(surface: Surface?) {
        synchronized(codecLock) {
            releaseCodec()
            this.surface = surface
            waitForKeyFrame = true
            failures = 0
        }
    }

    /** Stream-Infos vom Anfang des Streams: Größe für die Decoder-Konfiguration. */
    fun onInfo(info: BcMedia.Info) {
        if (info.width > 0 && info.height > 0) {
            width = info.width
            height = info.height
        }
    }

    /** Vom Lese-Thread der Verbindung; nach [stop] ohne Wirkung. */
    fun submit(video: BcMedia.Video) {
        if (!running) return
        val now = SystemClock.elapsedRealtimeNanos() / 1000
        val frame = Frame(video, clock.schedule(video.microseconds, now))
        if (waitForKeyFrame && !video.keyFrame) {
            dropped++
            return
        }
        if (video.keyFrame) waitForKeyFrame = false
        if (!queue.offer(frame)) {
            // Der Decoder kommt nicht hinterher: alles verwerfen und beim nächsten I-Frame neu ansetzen.
            dropped += queue.size + 1
            queue.clear()
            waitForKeyFrame = true
            Log.w(TAG, "Video-Rückstau, verwerfe bis zum nächsten I-Frame")
        }
    }

    private fun loop() {
        while (running) {
            val frame = pending ?: queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
            pending = null
            var holding = false
            synchronized(codecLock) {
                try {
                    if (frame != null) {
                        if (!readyToFeed(frame)) {
                            pending = frame
                            holding = true
                        } else if (!feed(frame)) {
                            pending = frame
                        }
                    }
                    drain()
                    renderDue()
                    logStats()
                } catch (e: Exception) {
                    // z. B. Surface verschwunden oder Decoder-Fehler: neu konfigurieren beim nächsten I-Frame.
                    Log.w(TAG, "Video-Decoder-Fehler: ${e.message}")
                    releaseCodec()
                    pending = null
                    waitForKeyFrame = true
                    if (++failures == MAX_FAILURES) onDecoderFailed()
                }
            }
            // Frame noch nicht fällig: kurz warten statt im Kreis zu laufen.
            if (holding) Thread.sleep(POLL_MS)
        }
    }

    /**
     * Unter [codecLock]. Ein Frame geht in den Decoder, solange dessen zurückgehaltene Bilder
     * [MAX_HELD_OUTPUTS] nicht erreichen oder er bald gezeigt werden muss; sonst wartet er
     * komprimiert in der Warteschlange (Teil des Jitter-Puffers).
     */
    private fun readyToFeed(frame: Frame): Boolean {
        if (codec == null || decoded.size < MAX_HELD_OUTPUTS) return true
        val now = SystemClock.elapsedRealtimeNanos() / 1000
        return frame.presentAtUs - now <= FEED_LEAD_US
    }

    /** False, wenn der Decoder gerade keinen Eingabepuffer frei hat; der Frame bleibt dann liegen. */
    private fun feed(frame: Frame): Boolean {
        if (codec != null && needsNewDecoder(frame.video)) {
            Log.i(TAG, "Stream geändert ($configuredCodec ${configuredWidth}x$configuredHeight → " +
                "${frame.video.codec} ${width}x$height), Decoder wird neu erstellt")
            releaseCodec()
        }
        var decoder = codec
        if (decoder == null) {
            val target = surface
            if (target == null || !frame.video.keyFrame) {
                dropped++
                return true
            }
            decoder = configure(frame.video, target) ?: run {
                dropped++
                return true
            }
        }
        val index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) return false
        val input: ByteBuffer = decoder.getInputBuffer(index) ?: return false
        val data = frame.video.data
        if (data.size > input.capacity()) {
            Log.w(TAG, "Frame zu groß für den Decoder (${data.size} > ${input.capacity()} Bytes)")
            decoder.queueInputBuffer(index, 0, 0, frame.presentAtUs, 0)
            waitForKeyFrame = true
            dropped++
            return true
        }
        input.clear()
        input.put(data)
        val flags = if (frame.video.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        decoder.queueInputBuffer(index, 0, data.size, frame.presentAtUs, flags)
        return true
    }

    /**
     * Anderer Codec: sofort (ab dem nächsten I-Frame dekodieren). Andere Bildgröße laut Stream-Infos:
     * erst am I-Frame, an dem der neue Stream beginnt.
     */
    private fun needsNewDecoder(video: BcMedia.Video): Boolean =
        video.codec != configuredCodec ||
            (video.keyFrame && (width != configuredWidth || height != configuredHeight))

    private fun configure(keyFrame: BcMedia.Video, target: Surface): MediaCodec? {
        val config = NalUnits.codecConfig(keyFrame.codec, keyFrame.data)
        if (config == null) {
            Log.w(TAG, "I-Frame ohne Codec-Konfiguration (SPS/PPS), warte auf den nächsten")
            return null
        }
        val format = MediaFormat.createVideoFormat(keyFrame.codec.mimeType, width, height).apply {
            config.forEachIndexed { i, csd -> setByteBuffer("csd-$i", ByteBuffer.wrap(csd)) }
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, MIN_INPUT_SIZE))
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Echtzeit
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val decoder = MediaCodec.createDecoderByType(keyFrame.codec.mimeType)
        try {
            decoder.configure(format, target, null, 0)
            decoder.start()
        } catch (e: Exception) {
            decoder.release()
            throw e
        }
        codec = decoder
        configuredCodec = keyFrame.codec
        configuredWidth = format.getInteger(MediaFormat.KEY_WIDTH)
        configuredHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
        Log.d(TAG, "Decoder ${decoder.name} für ${keyFrame.codec} ${configuredWidth}x$configuredHeight gestartet")
        return decoder
    }

    private fun drain() {
        val decoder = codec ?: return
        while (true) {
            val index = decoder.dequeueOutputBuffer(bufferInfo, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportSize(decoder.outputFormat)
                index >= 0 -> decoded.addLast(index to bufferInfo.presentationTimeUs)
                else -> return
            }
        }
    }

    /** Zeigt fällige Bilder; zu viele zurückgehaltene würden den Decoder blockieren. */
    private fun renderDue() {
        val decoder = codec ?: return
        val now = SystemClock.elapsedRealtimeNanos() / 1000
        while (decoded.isNotEmpty()) {
            val (index, presentAt) = decoded.first()
            if (presentAt > now && decoded.size <= MAX_HELD_OUTPUTS) return
            decoded.removeFirst()
            if (presentAt < now - LATE_US) late++
            decoder.releaseOutputBuffer(index, true)
            rendered++
            failures = 0
        }
    }

    private fun logStats() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatsAt < STATS_INTERVAL_MS) return
        if (lastStatsAt != 0L) {
            Log.d(TAG, "Video: $rendered gezeigt, $late verspätet, $dropped verworfen, Warteschlange ${queue.size}")
        }
        lastStatsAt = now
    }

    private fun reportSize(format: MediaFormat) {
        var w = format.getInteger(MediaFormat.KEY_WIDTH)
        var h = format.getInteger(MediaFormat.KEY_HEIGHT)
        if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
            w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        }
        Log.d(TAG, "Bildgröße ${w}x$h")
        onVideoSize(w, h)
    }

    private fun releaseCodec() {
        val decoder = codec ?: return
        codec = null
        decoded.clear()
        try {
            decoder.stop()
        } catch (_: Exception) {
            // Schon in einem Fehlerzustand; release räumt trotzdem auf.
        }
        decoder.release()
    }

    private companion object {
        const val TAG = "BcVideoRenderer"
        const val DEFAULT_WIDTH = 1920
        const val DEFAULT_HEIGHT = 1080
        const val MIN_INPUT_SIZE = 1 shl 20
        /** Etwa 3 s bei 20 Bildern/s. */
        const val MAX_QUEUED_FRAMES = 60
        const val MAX_HELD_OUTPUTS = 4
        /** So weit vor der Anzeigezeit muss ein Frame spätestens in den Decoder (Dekodierzeit). */
        const val FEED_LEAD_US = 100_000L
        const val POLL_MS = 5L
        const val INPUT_TIMEOUT_US = 5_000L
        const val LATE_US = 50_000L
        const val STOP_TIMEOUT_MS = 1000L
        const val STATS_INTERVAL_MS = 10_000L
        /** Fehler in Folge (je ein I-Frame), ab denen das Bild als dauerhaft gestört gemeldet wird. */
        const val MAX_FAILURES = 3
    }
}
