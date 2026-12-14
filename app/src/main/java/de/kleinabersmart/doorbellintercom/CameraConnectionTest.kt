package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.util.Log
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanAuthError
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanSnapshot
import de.kleinabersmart.doorbellintercom.baichuan.BcConnection
import de.kleinabersmart.doorbellintercom.baichuan.TcpBcTransport
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsValidation

/**
 * Verbindungstest der Kamera-Einstellungen ("Verbindung testen"): prüft mit den eingetragenen,
 * noch nicht gespeicherten Werten nacheinander, was die App später braucht:
 *  1. Baichuan-Anmeldung (Gegensprechen, ggf. Live-Bild) und dabei die UID für Reolink-P2P,
 *  2. Live-Bild: per RTSP DESCRIBE den Pfad bzw. bei Baichuan-Video ein Standbild darüber,
 *  3. bei RTSP zusätzlich das Standbild über HTTP, das beim Klingeln ins Protokoll kommt.
 *
 * Nur direkt (Heimnetz oder VPN), nicht über P2P, und mit einer eigenen, kurzen Verbindung statt
 * der gemeinsamen aus BcConnectionPool: getestet werden ja gerade andere Zugangsdaten.
 *
 * Blockiert einige Sekunden; nur aus einem Hintergrund-Thread aufrufen.
 */
object CameraConnectionTest {

    private const val TAG = "CameraConnectionTest"
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val SNAPSHOT_TIMEOUT_MS = 5000L

    data class Input(
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val rtspPath: String,
        val baichuanVideo: Boolean,
    ) {
        companion object {
            /**
             * Aus den (noch nicht gespeicherten) Feldern der Seite, mit denselben Standardwerten wie
             * die App (AppConfig): leerer Benutzer = "admin", leerer Pfad = Haupt-Stream, leerer Port
             * = 9000. Sonst meldete der Test Fehler, die es mit den gespeicherten Werten nicht gibt.
             * [host] und [port] müssen schon geprüft sein (SettingsValidation).
             */
            fun fromFields(
                host: String,
                port: String,
                username: String,
                password: String,
                rtspPath: String,
                baichuanVideo: Boolean,
            ) = Input(
                host = SettingsValidation.normalizeHost(host),
                port = SettingsValidation.parsePort(
                    port,
                    default = AppConfig.DEFAULT_CAMERA_BC_PORT,
                    current = AppConfig.DEFAULT_CAMERA_BC_PORT,
                ),
                username = AppConfig.effectiveCameraUsername(username),
                password = password,
                rtspPath = AppConfig.effectiveCameraRtspPath(rtspPath),
                baichuanVideo = baichuanVideo,
            )
        }
    }

    /** Ein Ergebnis, fertig formuliert für die Anzeige. */
    data class Step(val ok: Boolean, val message: String)

    /** Alle Schritte und die dabei gelesene UID der Kamera unter [Input.host] (null, falls keine). */
    data class Report(val steps: List<Step>, val uid: String?)

    fun run(context: Context, input: Input): Report {
        val steps = mutableListOf<Step>()
        // Falsche Zugangsdaten gelten auch für RTSP und HTTP: dann nicht weiter testen.
        val baichuan = testBaichuan(context, input, steps)
        if (baichuan.credentialsAccepted && !input.baichuanVideo) {
            steps += testRtsp(context, input)
            steps += testHttpSnapshot(context, input)
        }
        return Report(steps, baichuan.uid)
    }

    private class BaichuanOutcome(val credentialsAccepted: Boolean, val uid: String? = null)

    /** credentialsAccepted false, wenn die Kamera die Zugangsdaten abgelehnt hat. */
    private fun testBaichuan(context: Context, input: Input, steps: MutableList<Step>): BaichuanOutcome {
        var uid: String? = null
        try {
            BcConnection(TcpBcTransport(input.host, input.port), input.username, input.password).use { connection ->
                connection.open(CONNECT_TIMEOUT_MS)
                steps += Step(true, context.getString(R.string.test_login_ok, input.port))
                uid = runCatching { connection.requestUid() }
                    .onFailure { Log.d(TAG, "UID nicht abrufbar: ${it.message}") }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.also { steps += Step(true, context.getString(R.string.test_uid, it)) }
                if (input.baichuanVideo) steps += testBaichuanSnapshot(context, connection)
            }
        } catch (e: BaichuanAuthError) {
            Log.i(TAG, "Zugangsdaten abgelehnt", e)
            steps += Step(false, context.getString(R.string.test_login_auth_failed))
            return BaichuanOutcome(credentialsAccepted = false)
        } catch (e: Exception) {
            Log.i(TAG, "Baichuan nicht erreichbar", e)
            steps += Step(false, context.getString(R.string.test_login_unreachable, input.host, input.port, describe(e)))
        }
        return BaichuanOutcome(credentialsAccepted = true, uid = uid)
    }

    private fun testBaichuanSnapshot(context: Context, connection: BcConnection): Step =
        try {
            val bytes = BaichuanSnapshot.fetch(connection, timeoutMs = SNAPSHOT_TIMEOUT_MS)
            if (bytes.isEmpty()) {
                Step(false, context.getString(R.string.test_snapshot_bc_failed, context.getString(R.string.test_snapshot_empty)))
            } else {
                Step(true, context.getString(R.string.test_snapshot_bc_ok))
            }
        } catch (e: Exception) {
            Step(false, context.getString(R.string.test_snapshot_bc_failed, describe(e)))
        }

    private fun testRtsp(context: Context, input: Input): Step {
        val path = input.rtspPath.trim().trimStart('/')
        val result = RtspProbe.describe(input.host, path, input.username, input.password)
        return when (result.outcome) {
            RtspProbe.Outcome.OK -> Step(true, context.getString(R.string.test_rtsp_ok, path))
            RtspProbe.Outcome.NOT_FOUND -> Step(false, context.getString(R.string.test_rtsp_not_found, path))
            RtspProbe.Outcome.UNAUTHORIZED -> Step(false, context.getString(R.string.test_rtsp_unauthorized))
            RtspProbe.Outcome.UNREACHABLE -> Step(false, context.getString(R.string.test_rtsp_unreachable))
            RtspProbe.Outcome.FAILED -> Step(false, context.getString(R.string.test_rtsp_failed, result.detail))
        }
    }

    private fun testHttpSnapshot(context: Context, input: Input): Step =
        if (CameraSnapshot.fetchHttp(input.host, input.username, input.password) != null) {
            Step(true, context.getString(R.string.test_snapshot_http_ok))
        } else {
            Step(false, context.getString(R.string.test_snapshot_http_failed))
        }

    private fun describe(e: Exception): String = e.message ?: e.javaClass.simpleName
}
