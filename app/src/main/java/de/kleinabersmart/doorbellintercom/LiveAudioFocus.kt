package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Audio-Fokus für den Ton des Live-Bilds als Medium (Hauptbildschirm, Klingelbildschirm ohne
 * TelecomBridge): Solange er zu hören ist, AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK – Musik anderer
 * Apps wird leiser und läuft danach weiter. Verliert er den Fokus (Telefonat, andere App spielt
 * ab), meldet [onLostChanged], und der Aufrufer schaltet stumm, bis er zurückkommt. Als
 * Sprachanruf verwaltet das System den Fokus; dann [update] mit false.
 *
 * Nach einem dauerhaften Verlust (AUDIOFOCUS_LOSS, z. B. Musik per Play-Taste am Headset) gibt das
 * System den Fokus nie von selbst zurück. Dann beobachtet die Klasse die laufenden Wiedergaben und
 * fordert den Fokus neu an, sobald eine Medien-Wiedergabe endet (die Zahl der aktiven Spieler unter
 * das Höchste seit dem Verlust fällt).
 */
internal class LiveAudioFocus(context: Context, private val onLostChanged: () -> Unit) {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
        .setOnAudioFocusChangeListener(::onFocusChange, mainHandler)
        .build()
    private var requested = false
    /** Nach einem dauerhaften Verlust: höchste Zahl aktiver Medien-Spieler seit dem Verlust, sonst null. */
    private var maxPlayersSinceLoss: Int? = null
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = onPlaybackChanged(configs)
    }

    /** Fokus verloren: Ton stumm schalten. */
    @Volatile
    var lost = false
        private set

    /** [audible]: Ton ist zu hören (nicht stumm) und läuft als Medium. */
    @Synchronized
    fun update(audible: Boolean) {
        if (audible == requested) return
        requested = audible
        if (audible) {
            // Abgelehnt (z. B. während eines Telefonats): trotzdem abspielen wie bisher.
            val result = audioManager.requestAudioFocus(request)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) Log.d(TAG, "Audio-Fokus nicht erhalten ($result)")
        } else {
            stopWatching()
            audioManager.abandonAudioFocusRequest(request)
            setLost(false)
        }
    }

    @Synchronized
    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                stopWatching()
                setLost(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> setLost(true)
            AudioManager.AUDIOFOCUS_LOSS -> {
                setLost(true)
                if (requested && maxPlayersSinceLoss == null) {
                    // Die andere App startet ihren Spieler oft erst nach dieser Meldung: daher das Höchste verfolgen.
                    maxPlayersSinceLoss = mediaPlayers(audioManager.activePlaybackConfigurations)
                    audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
                }
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: das System dämpft selbst.
        }
    }

    @Synchronized
    private fun onPlaybackChanged(configs: List<AudioPlaybackConfiguration>) {
        val max = maxPlayersSinceLoss ?: return
        val players = mediaPlayers(configs)
        if (players >= max) {
            maxPlayersSinceLoss = players
            return
        }
        stopWatching()
        if (!requested) return
        val result = audioManager.requestAudioFocus(request)
        Log.d(TAG, "Andere Wiedergabe beendet, Audio-Fokus neu angefordert ($result)")
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) setLost(false)
    }

    private fun stopWatching() {
        if (maxPlayersSinceLoss == null) return
        maxPlayersSinceLoss = null
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
    }

    private fun mediaPlayers(configs: List<AudioPlaybackConfiguration>) = configs.count {
        val usage = it.audioAttributes.usage
        usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME || usage == AudioAttributes.USAGE_UNKNOWN
    }

    private fun setLost(value: Boolean) {
        if (lost == value) return
        Log.d(TAG, if (value) "Audio-Fokus verloren, stumm" else "Audio-Fokus zurück")
        lost = value
        onLostChanged()
    }

    private companion object {
        const val TAG = "LiveAudioFocus"
    }
}
