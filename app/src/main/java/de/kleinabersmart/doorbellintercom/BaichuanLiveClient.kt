package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanAuthError
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanVideoStream
import de.kleinabersmart.doorbellintercom.baichuan.BcAudioPlayer
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import de.kleinabersmart.doorbellintercom.baichuan.BcMedia
import de.kleinabersmart.doorbellintercom.baichuan.BcVideoRenderer
import de.kleinabersmart.doorbellintercom.baichuan.CameraAccess
import de.kleinabersmart.doorbellintercom.baichuan.CameraRoute
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Live-Bild und Ton über das Baichuan-Protokoll statt RTSP: dieselbe Verbindung wie beim
 * Gegensprechen (BcConnectionPool) – im Heimnetz per TCP, von unterwegs über Reolink-P2P. Bild per
 * MediaCodec in die TextureView des [playerView], Ton per AudioTrack.
 *
 * Über P2P läuft immer der Sub-Stream (wenig Bandbreite über das Relay). Reißt die Verbindung ab
 * oder kommen [STALL_TIMEOUT_MS] lang keine Daten (z. B. Wechsel WLAN ↔ Mobilfunk), wird neu
 * verbunden – dabei wählt der Pool den Weg neu.
 *
 * Der PlayerView bleibt ohne Player; Seitenverhältnis und Abdeckung (Shutter) setzt diese Klasse
 * selbst, Zoom (PinchZoomController) arbeitet unverändert auf der TextureView.
 */
@OptIn(UnstableApi::class) // PlayerView.videoSurfaceView
class BaichuanLiveClient(
    private val context: Context,
    private val access: CameraAccess,
    /** Im Heimnetz; über P2P immer SUB. */
    private val preferredStream: BaichuanVideoStream.Stream,
    private val playerView: PlayerView,
    private val keepAspectRatio: Boolean = true,
    muted: Boolean = false,
    /** Jitter-Puffer des Bilds (siehe PlayoutClock). */
    jitterBufferMs: Int = AppConfig.VIDEO_START_BUFFER_DEFAULT_MS,
    /** Erstes Bild da, mit dem Weg der Verbindung (für die Statuszeile). */
    private val onConnected: (CameraRoute) -> Unit = {},
    /** Verbindung abgerissen, es wird neu verbunden. */
    private val onReconnecting: () -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val onUidLearned: ((String) -> Unit)? = null
) : LiveStream {

    private val mainHandler = Handler(Looper.getMainLooper())
    /** Verbindungsaufbau und -abbau blockieren; nacheinander auf einem eigenen Thread. */
    private val worker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "BaichuanLive") }
    private val audio = BcAudioPlayer(muted)
    private val video = BcVideoRenderer(jitterBufferMs * 1000L) { w, h -> mainHandler.post { applyVideoSize(w, h) } }

    // Nur auf dem Worker-Thread.
    private var lease: BcConnectionPool.Lease? = null
    private var videoStream: BaichuanVideoStream? = null
    /** Zählt Verbindungen; Meldungen einer älteren Verbindung werden ignoriert. */
    @Volatile private var generation = 0
    private var retryDelayMs = RETRY_FIRST_MS
    @Volatile private var lastMediaAt = 0L
    @Volatile private var route: CameraRoute? = null

    @Volatile private var stopped = false
    // Nur auf dem Main-Thread.
    private var firstFrameShown = false
    private var surface: Surface? = null

    private val textureView: TextureView? get() = playerView.videoSurfaceView as? TextureView
    private val contentFrame: AspectRatioFrameLayout?
        get() = playerView.findViewById(androidx.media3.ui.R.id.exo_content_frame)
    private val shutter: View? get() = playerView.findViewById(androidx.media3.ui.R.id.exo_shutter)

    private val unduckRunnable = Runnable {
        Log.d(TAG, "Dämpfung aus")
        audio.ducked = false
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = attachSurface(texture)

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            detachSurface()
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            if (firstFrameShown || stopped) return
            firstFrameShown = true
            shutter?.visibility = View.INVISIBLE
            route?.let(onConnected)
        }
    }

    override fun start() {
        playerView.useController = false
        playerView.player = null
        playerView.resizeMode = if (keepAspectRatio) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        val view = textureView
        if (view == null) {
            // view_live_player.xml legt surface_type="texture_view" fest.
            onError(context.getString(R.string.status_baichuan_failed, "keine TextureView"))
            return
        }
        view.surfaceTextureListener = surfaceListener
        view.surfaceTexture?.let(::attachSurface)
        video.start()
        audio.start()
        worker.execute(::connect)
        worker.scheduleWithFixedDelay(::checkStall, STALL_CHECK_MS, STALL_CHECK_MS, TimeUnit.MILLISECONDS)
    }

    /** Auf dem Worker. */
    private fun connect() {
        if (stopped) return
        val myGeneration = ++generation
        try {
            val acquired = BcConnectionPool.acquire(access, onUidLearned)
            lease = acquired
            if (stopped) return
            route = acquired.route
            val stream = if (acquired.route.isP2p) BaichuanVideoStream.Stream.SUB else preferredStream
            val started = BaichuanVideoStream(
                connection = acquired.connection,
                stream = stream,
                onMedia = ::onMedia,
                onEnded = { error ->
                    Log.w(TAG, "Live-Bild beendet: ${error?.message}")
                    // Kommt auf dem Lese-Thread; nach stop() nimmt der Worker nichts mehr an.
                    if (!stopped) {
                        try {
                            worker.execute { if (myGeneration == generation) reconnect() }
                        } catch (_: RejectedExecutionException) {
                        }
                    }
                }
            )
            videoStream = started
            lastMediaAt = SystemClock.elapsedRealtime()
            started.start()
            retryDelayMs = RETRY_FIRST_MS
            Log.d(TAG, "Live-Bild ${stream.xmlName} über ${acquired.route} (${acquired.connection.description})")
            // Nach einem Neuaufbau ist das Bild schon sichtbar; Status trotzdem aktualisieren.
            if (firstFrameShown) mainHandler.post { if (!stopped) onConnected(acquired.route) }
        } catch (e: BaichuanAuthError) {
            Log.w(TAG, "Anmeldung abgelehnt", e)
            teardown()
            postError(CameraErrors.message(context, e))
        } catch (e: Exception) {
            Log.w(TAG, "Live-Bild fehlgeschlagen: ${e.message}")
            teardown()
            postError(CameraErrors.message(context, e))
            scheduleRetry()
        }
    }

    /** Auf dem Worker: alte Verbindung aufgeben und sofort neu aufbauen (scheitert das, mit Pausen). */
    private fun reconnect() {
        if (stopped) return
        teardown()
        mainHandler.post { if (!stopped) onReconnecting() }
        connect()
    }

    private fun scheduleRetry() {
        if (stopped) return
        val delay = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)
        Log.d(TAG, "Neuer Versuch in $delay ms")
        worker.schedule(::connect, delay, TimeUnit.MILLISECONDS)
    }

    /** Auf dem Worker: Stream abmelden und die Verbindung zurückgeben. */
    private fun teardown() {
        generation++
        videoStream?.let {
            videoStream = null
            try {
                it.stop()
            } catch (e: Exception) {
                Log.d(TAG, "Stream-Stopp: ${e.message}")
            }
        }
        lease?.close()
        lease = null
    }

    /**
     * Auf dem Worker. Kommen keine Daten mehr, ohne dass die Verbindung endet (z. B. das WLAN ist
     * weg, TCP merkt es erst nach Minuten), die Verbindung schließen – das löst den Neuaufbau aus.
     */
    private fun checkStall() {
        val current = lease ?: return
        if (stopped || videoStream == null) return
        val silentFor = SystemClock.elapsedRealtime() - lastMediaAt
        if (silentFor < STALL_TIMEOUT_MS) return
        Log.w(TAG, "Seit $silentFor ms keine Daten über ${current.route}, verbinde neu")
        current.connection.close()
    }

    /** Auf dem Lese-Thread der Verbindung. */
    private fun onMedia(media: BcMedia) {
        lastMediaAt = SystemClock.elapsedRealtime()
        when (media) {
            is BcMedia.Video -> video.submit(media)
            is BcMedia.Info -> {
                Log.d(TAG, "Stream: ${media.width}x${media.height}, ${media.fps} Bilder/s")
                video.onInfo(media)
            }
            is BcMedia.Aac, is BcMedia.Adpcm -> audio.submit(media)
        }
    }

    private fun postError(message: String) = mainHandler.post { if (!stopped) onError(message) }

    private fun attachSurface(texture: SurfaceTexture) {
        if (stopped) return
        surface?.release()
        surface = Surface(texture).also(video::setSurface)
    }

    private fun detachSurface() {
        video.setSurface(null)
        surface?.release()
        surface = null
    }

    private fun applyVideoSize(width: Int, height: Int) {
        if (stopped || width <= 0 || height <= 0) return
        contentFrame?.setAspectRatio(width.toFloat() / height)
    }

    override fun setMuted(muted: Boolean) {
        audio.muted = muted
    }

    override fun setVoiceCall(enabled: Boolean) {
        if (audio.voiceCall == enabled) return
        Log.d(TAG, if (enabled) "Ton als Sprachanruf" else "Ton als Medium")
        audio.voiceCall = enabled
    }

    /** Wie DirectRtspClient.setDucked: Ende erst, wenn das Echo der eigenen Stimme durch ist. */
    override fun setDucked(enabled: Boolean) {
        mainHandler.removeCallbacks(unduckRunnable)
        if (enabled) {
            if (!audio.ducked) Log.d(TAG, "Dämpfung an")
            audio.ducked = true
        } else if (audio.ducked) {
            val delay = audio.bufferedMs + ECHO_DELAY_MARGIN_MS
            Log.d(TAG, "Dämpfung endet in $delay ms")
            mainHandler.postDelayed(unduckRunnable, delay)
        }
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        mainHandler.removeCallbacks(unduckRunnable)
        textureView?.let { if (it.surfaceTextureListener === surfaceListener) it.surfaceTextureListener = null }
        detachSurface()
        shutter?.visibility = View.VISIBLE
        // Erst den Stream abmelden (wartet auf die Kamera), dann die Decoder anhalten.
        worker.execute {
            try {
                teardown()
            } finally {
                video.stop()
                audio.stop()
            }
        }
        worker.shutdown()
    }

    private companion object {
        const val TAG = "BaichuanLiveClient"
        /** Wie im RTSP-Player; die Kodierung in der Klingel bleibt gleich, nur unser Puffer ist kleiner. */
        const val ECHO_DELAY_MARGIN_MS = 1500L
        const val STALL_CHECK_MS = 2_000L
        /** Die Kamera schickt mindestens 10 Bilder/s; 6 s Stille heißt: Verbindung tot. */
        const val STALL_TIMEOUT_MS = 6_000L
        const val RETRY_FIRST_MS = 2_000L
        const val RETRY_MAX_MS = 15_000L
    }
}
