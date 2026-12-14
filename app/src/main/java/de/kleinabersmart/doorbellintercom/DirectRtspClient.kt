package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Video (und, falls vorhanden, Ton) direkt per RTSP von der Kamera – nutzt
 * Googles offizielles ExoPlayer-RTSP-Modul (offener Standard, kein
 * Reverse-Engineering wie beim Baichuan-Protokoll). Kein go2rtc mehr nötig.
 *
 * Der Ton läuft über eine eigene RTSP-Verbindung (Sub-Stream, nur die Tonspur
 * wird abgespielt): In einem gemeinsamen Player wartet der Ton auf das Bild, das
 * bei der Klingel rund 0,4 s später ankommt – das verlängert die Verzögerung beim
 * Gegensprechen und damit das Echo. Scheitert die zweite Verbindung (z. B. von der Kamera
 * abgelehnt), läuft der Ton bis zum nächsten Neuaufbau über die Video-Verbindung; dauerhaft
 * nur, wenn ihr Ton nicht abspielbar ist (siehe [isFormatError]).
 *
 * Bei einem Live-Stream entspricht der Pufferinhalt der Verzögerung zum Live-Bild.
 * Wächst er (z. B. nach einem Aussetzer), spielt der Player etwas schneller ab,
 * bis er wieder beim Startpuffer angekommen ist (siehe catchUp).
 *
 * Bricht die Verbindung ab (Fehler des Video-Players oder Ende eines der Streams, z. B. WLAN-Aussetzer
 * oder Neustart der Kamera), wird mit wachsenden Pausen ([RETRY_FIRST_MS] bis [RETRY_MAX_MS])
 * neu verbunden, bis [stop] kommt; ExoPlayer selbst bleibt nach einem Fehler stehen.
 */
@OptIn(UnstableApi::class) // DefaultLoadControl, RtspMediaSource, PlayerView-Einstellungen
class DirectRtspClient(
    private val context: Context,
    private val rtspUrl: String,
    private val playerView: PlayerView,
    private val keepAspectRatio: Boolean = true,
    private var muted: Boolean = false,
    private val startBufferMs: Int = AppConfig.VIDEO_START_BUFFER_DEFAULT_MS,
    private val rebufferMs: Int = AppConfig.VIDEO_REBUFFER_DEFAULT_MS,
    private val onConnected: () -> Unit = {},
    private val onError: (String) -> Unit = {}
) : LiveStream {
    /** Ein Player mit eigenem Nachhol-Zustand. */
    private class Stream(val player: ExoPlayer, val name: String, val targetBufferMs: Long) {
        var speed = 1f
        var stallsSinceStatus = 0
    }

    private var video: Stream? = null
    private var audio: Stream? = null
    /** Player, der den Ton ausgibt: der eigene Audio-Player oder – als Rückfall – der Video-Player. */
    private val soundPlayer: ExoPlayer? get() = (audio ?: video)?.player
    /** Eigene Ton-Verbindung versuchen; dauerhaft aus erst, wenn ihr Ton nicht abspielbar ist (Format). */
    private var separateAudio = true
    /**
     * Nur für den nächsten Aufbau Ton über die Video-Verbindung: die eigene Ton-Verbindung ist
     * gescheitert, z. B. weil die Kamera keine zweite Verbindung annimmt – oder nur kurz das WLAN
     * weg war. Ein späterer Neuaufbau versucht es deshalb wieder mit eigener Verbindung.
     */
    private var audioViaVideoOnce = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var catchUpTicks = 0
    private var ducked = false
    private var voiceCall = false
    /** Fokus selbst statt über ExoPlayer: der würde Musik anderer Apps dauerhaft beenden (AUDIOFOCUS_GAIN). */
    private val audioFocus = LiveAudioFocus(context) { mainHandler.post(::applyVolume) }

    /** Zwischen [start] und [stop]; danach keine Rückrufe und kein Neuaufbau mehr. */
    private var active = false
    /** [onConnected] für den aktuellen (Neu-)Aufbau schon gemeldet. */
    private var connectedReported = false
    private var retryDelayMs = RETRY_FIRST_MS

    private val reconnectRunnable = Runnable {
        if (!active) return@Runnable
        Log.d(TAG, "Verbinde neu")
        releasePlayers()
        startPlayers()
    }

    /** Reolink: Sub-Stream statt Main-Stream – die Kamera schickt das Video auch hier mit. */
    private val audioUrl = rtspUrl.substringBeforeLast('/') + "/" +
        rtspUrl.substringAfterLast('/').replace("_main", "_sub")

    private val unduckRunnable = Runnable {
        ducked = false
        Log.d(TAG, "Dämpfung aus")
        applyVolume()
    }

    private val catchUpRunnable = object : Runnable {
        override fun run() {
            catchUp()
            mainHandler.postDelayed(this, CATCH_UP_INTERVAL_MS)
        }
    }

    override fun start() {
        active = true
        retryDelayMs = RETRY_FIRST_MS
        startPlayers()
    }

    private fun startPlayers() {
        connectedReported = false
        val useSeparateAudio = separateAudio && !audioViaVideoOnce
        audioViaVideoOnce = false
        val videoPlayer = buildPlayer()
        val videoStream = Stream(videoPlayer, "Video", maxOf(startBufferMs.toLong(), MIN_VIDEO_TARGET_BUFFER_MS))
        video = videoStream
        if (useSeparateAudio) videoPlayer.disableTrackType(C.TRACK_TYPE_AUDIO)

        playerView.useController = false
        playerView.resizeMode = if (keepAspectRatio) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        playerView.player = videoPlayer

        videoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                countStall(videoStream, state)
                when (state) {
                    // Nur der erste READY je (Neu-)Aufbau: kurze BUFFERING-Phasen sind bei RTSP
                    // ständig, und jedes READY würde sonst die Statuszeile überschreiben.
                    Player.STATE_READY -> mainHandler.post {
                        if (!active || video !== videoStream || connectedReported) return@post
                        connectedReported = true
                        retryDelayMs = RETRY_FIRST_MS
                        onConnected()
                    }
                    // Ein Live-Stream endet nur, wenn die Kamera die Sitzung beendet.
                    Player.STATE_ENDED -> mainHandler.post {
                        if (active && video === videoStream) scheduleReconnect()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                mainHandler.post {
                    if (!active || video !== videoStream) return@post
                    onError(context.getString(R.string.status_rtsp_error, error.errorCodeName, error.message))
                    scheduleReconnect()
                }
            }
        })
        videoPlayer.play(rtspUrl)

        if (useSeparateAudio) {
            val audioPlayer = buildPlayer()
            val audioStream = Stream(audioPlayer, "Ton", maxOf(startBufferMs.toLong(), MIN_AUDIO_TARGET_BUFFER_MS))
            audio = audioStream
            audioPlayer.disableTrackType(C.TRACK_TYPE_VIDEO)
            audioPlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    countStall(audioStream, state)
                    // Wie beim Video: Die Kamera hat die Ton-Sitzung beendet, also neu verbinden.
                    if (state == Player.STATE_ENDED) mainHandler.post {
                        if (active && audio === audioStream) scheduleReconnect()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val permanent = isFormatError(error.errorCode)
                    Log.w(TAG, "Eigene Ton-Verbindung fehlgeschlagen (${error.errorCodeName}), Ton " +
                        if (permanent) "ab jetzt über die Video-Verbindung" else "vorerst über die Video-Verbindung", error)
                    // Nicht im Listener des Players freigeben, der gerade meldet.
                    mainHandler.post {
                        if (!active || audio !== audioStream) return@post
                        if (permanent) separateAudio = false else audioViaVideoOnce = true
                        // Sofort neu aufbauen; ein schon geplanter Neuaufbau (Video ebenfalls weg)
                        // würde sonst den neuen Aufbau gleich wieder abreißen.
                        mainHandler.removeCallbacks(reconnectRunnable)
                        releasePlayers()
                        startPlayers()
                    }
                }
            })
            audioPlayer.play(audioUrl)
        }

        // Stumm: Ton wird zwar mitgeladen, aber nicht ausgegeben (z. B. im
        // Klingelbildschirm, bevor der Anruf angenommen wurde).
        applyVolume()
        applyAudioAttributes()
        Log.d(TAG, if (useSeparateAudio) "Ton über eigene Verbindung: ${audioUrl.substringAfterLast('/')}" else "Ton über die Video-Verbindung")
        mainHandler.postDelayed(catchUpRunnable, CATCH_UP_INTERVAL_MS)
    }

    /** Neuaufbau nach [retryDelayMs]; die Pause wächst bis zum nächsten gelungenen Aufbau. */
    private fun scheduleReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable)
        Log.w(TAG, "Verbindung verloren, neuer Versuch in $retryDelayMs ms")
        mainHandler.postDelayed(reconnectRunnable, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)
    }

    private fun buildPlayer(): ExoPlayer {
        // Standard-LoadControl puffert 2,5 s vor dem Start – bei RTSP gibt es
        // keinen Live-Offset, der das begrenzt, und der Rückstand bleibt dauerhaft.
        // Min- und Max-Puffer sind bewusst groß: Sie begrenzen nur das Nachladen, und
        // ein pausiertes Nachladen würde die Daten im Socket stauen statt im Player.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ LOAD_BUFFER_MS,
                /* maxBufferMs = */ LOAD_BUFFER_MS,
                /* bufferForPlaybackMs = */ startBufferMs,
                /* bufferForPlaybackAfterRebufferMs = */ rebufferMs
            )
            .build()
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(AudioLevelMonitor()))
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                // Standard sind bis zu 250 ms Ton im AudioTrack – die kommen direkt auf die
                // Verzögerung (und damit aufs Echo) drauf. Nie kleiner als das Geräteminimum.
                .setAudioTrackBufferSizeProvider(
                    DefaultAudioTrackBufferSizeProvider.Builder()
                        .setMinPcmBufferDurationUs(AUDIO_TRACK_BUFFER_US)
                        .setMaxPcmBufferDurationUs(AUDIO_TRACK_BUFFER_US)
                        .build()
                )
                .build()
        }
        return ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .build()
    }

    private fun ExoPlayer.disableTrackType(trackType: Int) {
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(trackType, true)
            .build()
    }

    private fun ExoPlayer.play(url: String) {
        val mediaSource = RtspMediaSource.Factory()
            // TCP-interleaved statt UDP: robuster im LAN, kein separates Öffnen
            // von RTP-Ports/UDP-Firewall-Themen nötig.
            .setForceUseRtpTcp(true)
            .createMediaSource(MediaItem.fromUri(url))
        setMediaSource(mediaSource)
        prepare()
        playWhenReady = true
    }

    /** Kurze BUFFERING-Phasen kommen bei RTSP sehr häufig vor, die zählt nur der Status. */
    private fun countStall(stream: Stream, state: Int) {
        if (state == Player.STATE_BUFFERING) {
            stream.stallsSinceStatus++
        } else if (state != Player.STATE_READY) {
            Log.d(TAG, "${stream.name}: Zustand ${stateName(state)}, Puffer ${stream.player.totalBufferedDuration} ms")
        }
    }

    private fun catchUp() {
        val logStatus = ++catchUpTicks % STATUS_LOG_TICKS == 0
        listOfNotNull(video, audio).forEach { catchUp(it, logStatus) }
    }

    /** Holt Rückstand zum Live-Bild durch leicht beschleunigte Wiedergabe auf (Tonhöhe bleibt gleich). */
    private fun catchUp(stream: Stream, logStatus: Boolean) {
        val player = stream.player
        if (player.playbackState != Player.STATE_READY || !player.isPlaying) return
        val buffered = player.totalBufferedDuration
        val lag = buffered - stream.targetBufferMs
        if (logStatus) {
            Log.d(TAG, "${stream.name}: Puffer $buffered ms (Ziel ${stream.targetBufferMs} ms), " +
                "Geschwindigkeit ${stream.speed}, BUFFERING-Phasen ${stream.stallsSinceStatus}")
            stream.stallsSinceStatus = 0
        }
        val speed = catchUpSpeed(lag, stream.speed)
        if (speed != stream.speed) {
            Log.d(TAG, "${stream.name}: Puffer $buffered ms (Ziel ${stream.targetBufferMs} ms) → Geschwindigkeit $speed")
            stream.speed = speed
            player.playbackParameters = PlaybackParameters(speed)
        }
    }

    /** Ton ein-/ausschalten, ohne die Verbindung neu aufzubauen. */
    override fun setMuted(muted: Boolean) {
        this.muted = muted
        applyVolume()
    }

    /**
     * Ton leiser stellen, solange man selbst spricht: Die Klingel nimmt die eigene Stimme
     * aus ihrem Lautsprecher wieder auf, und ohne Dämpfung hört man sich verzögert selbst.
     * Dieses Echo kommt erst nach der Puffer- und Netzwerkverzögerung an, daher wird
     * erst danach wieder laut gestellt.
     */
    override fun setDucked(enabled: Boolean) {
        mainHandler.removeCallbacks(unduckRunnable)
        if (enabled) {
            if (!ducked) Log.d(TAG, "Dämpfung an")
            ducked = true
            applyVolume()
        } else if (ducked) {
            val delay = (soundPlayer?.totalBufferedDuration ?: 0L) + ECHO_DELAY_MARGIN_MS
            Log.d(TAG, "Dämpfung endet in $delay ms")
            mainHandler.postDelayed(unduckRunnable, delay)
        }
    }

    /**
     * Ton als Sprachanruf statt als Medium ausgeben: nötig, wenn das Klingeln als Anruf beim
     * System angemeldet ist (TelecomBridge) – nur dieser Audiopfad folgt dessen Routing
     * (Lautsprecher, Bluetooth) und gehört zur Echo-Unterdrückung des Anrufs. Lautstärke ist
     * dann die Anruflautstärke. Ohne Telecom bleibt es beim Medienton.
     */
    override fun setVoiceCall(enabled: Boolean) {
        if (voiceCall == enabled) return
        voiceCall = enabled
        Log.d(TAG, if (enabled) "Ton als Sprachanruf" else "Ton als Medium")
        applyAudioAttributes()
    }

    private fun applyAudioAttributes() {
        val attributes = if (voiceCall) {
            AudioAttributes.Builder()
                .setUsage(C.USAGE_VOICE_COMMUNICATION)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build()
        } else {
            AudioAttributes.DEFAULT
        }
        // Den Audio-Fokus verwaltet beim Anruf das System, sonst LiveAudioFocus (über applyVolume).
        soundPlayer?.setAudioAttributes(attributes, /* handleAudioFocus = */ false)
        applyVolume()
    }

    private fun applyVolume() {
        // Nur hier und in applyAudioAttributes ändert sich, ob der Ton als Medium zu hören ist.
        audioFocus.update(active && !muted && !voiceCall)
        soundPlayer?.volume = when {
            muted || audioFocus.lost -> 0f
            ducked -> DUCKED_VOLUME
            else -> 1f
        }
    }

    private fun stateName(state: Int) = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> state.toString()
    }

    override fun stop() {
        active = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(unduckRunnable)
        ducked = false
        audioFocus.update(audible = false)
        releasePlayers()
    }

    /** Gibt die Player frei; Zustände wie Stummschaltung und Tonart bleiben für den Neuaufbau. */
    private fun releasePlayers() {
        mainHandler.removeCallbacks(catchUpRunnable)
        playerView.player = null
        video?.player?.release()
        audio?.player?.release()
        video = null
        audio = null
    }

    companion object {
        /**
         * Wiedergabegeschwindigkeit für [lagMs] über dem Zielpuffer. Hysterese, damit nicht
         * ständig zwischen den Geschwindigkeiten gewechselt wird: beschleunigen ab
         * CATCH_UP_START_MS über dem Ziel, zurück auf normal erst, wenn das Ziel bis auf
         * CATCH_UP_STOP_MS erreicht ist; dazwischen bleibt [currentSpeed].
         */
        internal fun catchUpSpeed(lagMs: Long, currentSpeed: Float): Float = when {
            lagMs > CATCH_UP_FAST_MS -> CATCH_UP_SPEED_FAST
            lagMs > CATCH_UP_START_MS -> CATCH_UP_SPEED
            lagMs <= CATCH_UP_STOP_MS -> 1f
            else -> currentSpeed
        }

        /**
         * Fehler, der sich durch einen neuen Versuch nicht behebt: Ton nicht lesbar, nicht
         * dekodierbar oder nicht abspielbar (PlaybackException 3xxx–5xxx). Netzwerk- und
         * Verbindungsfehler (2xxx, z. B. WLAN-Aussetzer oder abgelehnte zweite Verbindung) zählen nicht.
         */
        internal fun isFormatError(errorCode: Int): Boolean =
            errorCode >= PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED &&
                errorCode < PlaybackException.ERROR_CODE_DRM_UNSPECIFIED

        private const val TAG = "DirectRtspClient"
        private const val RETRY_FIRST_MS = 2_000L
        private const val RETRY_MAX_MS = 15_000L
        private const val LOAD_BUFFER_MS = 5000
        private const val CATCH_UP_INTERVAL_MS = 500L
        private const val AUDIO_TRACK_BUFFER_US = 100_000
        // Das Video der Klingel lässt sich nicht unter ~550 ms Puffer drücken (gemessen 530–700 ms,
        // dabei ständig kurze BUFFERING-Phasen). Ein kleineres Ziel würde nur dauerhaft beschleunigen.
        private const val MIN_VIDEO_TARGET_BUFFER_MS = 600L
        // Der Puffer enthält auch den Ton im AudioTrack und kann nicht darunter sinken. Ein
        // kleineres Ziel würde dauerhaft beschleunigen und Aussetzer samt Nachpuffern auslösen.
        private const val MIN_AUDIO_TARGET_BUFFER_MS = AUDIO_TRACK_BUFFER_US / 1000 + 100L
        /** Alle 5 s (bei CATCH_UP_INTERVAL_MS = 500) den Pufferstand ins Log schreiben. */
        private const val STATUS_LOG_TICKS = 10
        private const val CATCH_UP_START_MS = 250L
        private const val CATCH_UP_STOP_MS = 50L
        // Ab hier schneller aufholen, z. B. nach einem Aussetzer.
        private const val CATCH_UP_FAST_MS = 500L
        private const val CATCH_UP_SPEED = 1.1f
        private const val CATCH_UP_SPEED_FAST = 1.25f
        /** Lautstärke während des eigenen Sprechens (etwa −26 dB). */
        private const val DUCKED_VOLUME = 0.05f
        /**
         * Verzögerung des Echos zusätzlich zum Player-Puffer (Senden, Wiedergabe und
         * RTSP-Kodierung in der Klingel). Gemessen wurden etwa 1,0–1,3 s; dazu kommt
         * die Nachlaufzeit der Sprecherkennung, damit ist bis ~1,9 s Luft.
         */
        private const val ECHO_DELAY_MARGIN_MS = 1500L
    }
}
