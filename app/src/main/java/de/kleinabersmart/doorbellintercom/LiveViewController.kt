package de.kleinabersmart.doorbellintercom

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.PlayerView
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanVideoStream
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import de.kleinabersmart.doorbellintercom.baichuan.CameraRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Live-Bild für Haupt- und Klingelbildschirm: baut außerhalb des Heimnetzes zuerst den
 * VPN-Tunnel auf (siehe WireGuardTunnel), danach den Stream – per RTSP (DirectRtspClient) oder per
 * Baichuan (BaichuanLiveClient): wenn eingestellt, und immer dann, wenn die Kamera nur über
 * Reolink-P2P erreichbar ist.
 *
 * [start] gehört in onStart, [stop] in onStop. Den Tunnel gibt erst [releaseVpn] frei – der
 * Hauptbildschirm behält ihn beim Wechsel in die Einstellungen, der Klingelbildschirm bis
 * zum Schließen.
 */
class LiveViewController(
    private val activity: AppCompatActivity,
    private val playerView: PlayerView,
    private val onStatus: (String) -> Unit,
    /** Ob „Verbinde…“, „Verbunden“ und „Kamera nicht eingerichtet“ gemeldet werden; der Klingelbildschirm zeigt stattdessen „Es klingelt“. */
    private val reportConnection: Boolean,
    muted: Boolean = false,
    /**
     * Bei jedem gelungenen (Neu-)Aufbau, auch ohne [reportConnection]: Der Klingelbildschirm ersetzt
     * damit eine zuvor gemeldete Fehler- oder VPN-Meldung wieder durch seinen Anrufstatus.
     */
    private val onConnected: () -> Unit = {}
) {
    /** Eigenes Token statt der Activity: WireGuardTunnel hält es, solange der Tunnel gebraucht wird. */
    private val vpnOwner = Any()
    private var client: LiveStream? = null
    private var job: Job? = null

    /** Ton des Live-Bilds; gilt auch für einen erst später gestarteten Stream. */
    var muted: Boolean = muted
        set(value) {
            field = value
            client?.setMuted(value)
        }

    /** Ton als Sprachanruf (siehe DirectRtspClient.setVoiceCall); gilt auch für einen später gestarteten Stream. */
    var voiceCall: Boolean = false
        set(value) {
            field = value
            client?.setVoiceCall(value)
        }

    fun start() {
        if (job?.isActive == true || client != null) return
        // Abbruch in stop(): Wer den Bildschirm während des Tunnel-Aufbaus verlässt, startet keinen Stream mehr.
        job = activity.lifecycleScope.launch {
            WireGuardTunnel.prepare(activity.applicationContext, vpnOwner) {
                onStatus(activity.getString(R.string.status_vpn_connecting))
            }
            startStream()
        }
    }

    private suspend fun startStream() {
        val config = AppConfig(activity)
        val access = config.cameraAccess()
        if (!access.isConfigured) {
            if (reportConnection) onStatus(activity.getString(R.string.status_camera_not_configured))
            return
        }
        if (reportConnection) onStatus(activity.getString(R.string.status_connecting))
        // RTSP gibt es über P2P nicht: Ist die Kamera nicht direkt erreichbar, läuft das Bild über Baichuan.
        val useBaichuan = config.baichuanVideo || (access.canUseP2p &&
            (config.cameraHost.isBlank() || !withContext(Dispatchers.IO) { WireGuardTunnel.isReachable(config.cameraHost) }))
        client = if (useBaichuan) {
            val appContext = activity.applicationContext
            BaichuanLiveClient(
                context = activity,
                access = access,
                preferredStream = if (config.baichuanStreamIsSub) BaichuanVideoStream.Stream.SUB else BaichuanVideoStream.Stream.MAIN,
                playerView = playerView,
                keepAspectRatio = config.keepAspectRatio,
                muted = muted,
                jitterBufferMs = config.videoStartBufferMs,
                onConnected = { route ->
                    if (reportConnection) onStatus(activity.getString(connectedText(route)))
                    onConnected()
                },
                onReconnecting = { if (reportConnection) onStatus(activity.getString(R.string.status_reconnecting)) },
                onError = onStatus,
                onUidLearned = { uid -> AppConfig(appContext).cameraUid = uid }
            )
        } else {
            DirectRtspClient(
                context = activity,
                rtspUrl = config.rtspUrl(),
                playerView = playerView,
                keepAspectRatio = config.keepAspectRatio,
                muted = muted,
                startBufferMs = config.videoStartBufferMs,
                rebufferMs = config.videoRebufferMs,
                onConnected = {
                    if (reportConnection) onStatus(activity.getString(R.string.status_connected))
                    onConnected()
                },
                onError = onStatus
            )
        }.also {
            // Vor dem Start: sonst holte sich der Ton als Medium kurz den Audio-Fokus, obwohl er zum Anruf gehört.
            it.setVoiceCall(voiceCall)
            it.start()
        }
        // Live-Bild per RTSP im Heimnetz, P2P an, UID noch unbekannt: kurz über Baichuan nachfragen.
        if (!useBaichuan && access.p2pEnabled && access.uid.isBlank()) {
            val appContext = activity.applicationContext
            BcConnectionPool.prewarm(access.copy(p2pEnabled = false), holdMs = 0) { uid -> AppConfig(appContext).cameraUid = uid }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        client?.stop()
        client = null
    }

    /** Dämpft den Ton, während man ins Mikrofon spricht (siehe IntercomControls). */
    fun setDucked(ducked: Boolean) {
        client?.setDucked(ducked)
    }

    private fun connectedText(route: CameraRoute) = when (route) {
        CameraRoute.LAN -> R.string.status_connected
        CameraRoute.P2P_DIRECT -> R.string.status_connected_p2p_direct
        CameraRoute.P2P_RELAY -> R.string.status_connected_p2p_relay
    }

    fun releaseVpn() {
        WireGuardTunnel.release(activity.applicationContext, vpnOwner)
    }
}
