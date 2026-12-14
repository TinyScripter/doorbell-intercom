package de.kleinabersmart.doorbellintercom

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import de.kleinabersmart.doorbellintercom.ui.settings.CameraSettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.CameraSettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionTestResult
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionTestUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsValidation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Einstellungen: Kamera (Adresse, Zugangsdaten, Video, Mikrofon) und Verbindungstest
 * (CameraConnectionTest) mit den eingetragenen, noch nicht gespeicherten Werten.
 *
 * Die Oberfläche ist Compose (CameraSettingsScreen). Der Zustand liegt als Snapshot-State in der
 * Activity, damit [saveFieldsIntoConfig] ihn jederzeit synchron lesen kann (direkt nach onCreate,
 * in onPause und in finish), unabhängig davon, ob schon gezeichnet wurde.
 */
class CameraSettingsActivity : SettingsSectionActivity() {

    private val uiState = mutableStateOf(CameraSettingsUiState())

    /** Vom Verbindungstest gelesene UID samt Host, für den sie gilt (siehe [saveFieldsIntoConfig]). */
    private var testedUid: Pair<String, String>? = null

    override val titleRes = R.string.section_camera

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Nach dem Neuerzeugen (Dunkelmodus, Sprache) die Testergebnisse wieder zeigen; ein laufender
        // Test endet mit der alten Instanz und lässt sich neu starten.
        if (savedInstanceState == null) return
        val host = savedInstanceState.getString(STATE_TESTED_HOST)
        val uid = savedInstanceState.getString(STATE_TESTED_UID)
        if (host != null && uid != null) testedUid = host to uid
        val ok = savedInstanceState.getBooleanArray(STATE_TEST_OK) ?: return
        val messages = savedInstanceState.getStringArrayList(STATE_TEST_MESSAGES) ?: return
        showTestResults(ok.zip(messages) { o, m -> ConnectionTestResult(o, m) })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        testedUid?.let { (host, uid) ->
            outState.putString(STATE_TESTED_HOST, host)
            outState.putString(STATE_TESTED_UID, uid)
        }
        val results = uiState.value.connectionTest.results
        if (results.isNotEmpty()) {
            outState.putBooleanArray(STATE_TEST_OK, results.map { it.ok }.toBooleanArray())
            outState.putStringArrayList(STATE_TEST_MESSAGES, ArrayList(results.map { it.message }))
        }
    }

    override fun createContent(): @Composable () -> Unit {
        uiState.value = loadFromConfig()
        return {
            CameraSettingsScreen(
                state = uiState.value,
                onStateChange = { uiState.value = it },
                onTestConnection = ::testConnection,
                onNavigateUp = ::finish,
            )
        }
    }

    private fun loadFromConfig(): CameraSettingsUiState {
        // Auf die Schrittweiten der Regler (100 %, 50 bzw. 100 ms) runden und begrenzen.
        val micGain = ((config.micGainPercent + 50) / 100 * 100).coerceIn(100, 2000)
        val startBuffer = ((config.videoStartBufferMs + 25) / 50 * 50)
            .coerceIn(AppConfig.VIDEO_START_BUFFER_MIN_MS, AppConfig.VIDEO_START_BUFFER_MAX_MS)
        val rebuffer = ((config.videoRebufferMs + 50) / 100 * 100)
            .coerceIn(AppConfig.VIDEO_REBUFFER_MIN_MS, AppConfig.VIDEO_REBUFFER_MAX_MS)
        return CameraSettingsUiState(
            host = config.cameraHost,
            bcPort = config.cameraBcPort.toString(),
            user = config.cameraUsername,
            password = config.cameraPassword,
            rtspPath = config.cameraRtspPath,
            baichuanVideo = config.baichuanVideo,
            keepAspectRatio = config.keepAspectRatio,
            micGainPercent = micGain,
            duckWhileTalking = config.duckWhileTalking,
            videoStartBufferMs = startBuffer,
            videoRebufferMs = rebuffer,
        )
    }

    override fun saveFieldsIntoConfig() {
        val state = uiState.value
        // Ungültig (Fehler unter dem Feld): wie bei den Ports bleibt der gespeicherte Host.
        val host = SettingsValidation.parseHost(state.host, current = config.cameraHost)
        val learnedUid = testedUid?.takeIf { it.first == host }?.second
        if (learnedUid != null) {
            config.cameraUid = learnedUid
        } else if (config.cameraHost.isNotEmpty() && host.isNotEmpty() && host != config.cameraHost) {
            // Andere Kamera (oder Adresse): die UID der alten führte P2P weiter zu ihr, und
            // BcConnectionPool lernt nur nach, solange keine gespeichert ist. Ein geleerter Host
            // heißt dagegen „nur noch P2P“ – ohne Host ließe sich die UID nicht neu lernen.
            config.cameraUid = ""
        }
        config.cameraHost = host
        config.cameraBcPort = SettingsValidation.parsePort(state.bcPort, default = AppConfig.DEFAULT_CAMERA_BC_PORT, current = config.cameraBcPort)
        config.cameraUsername = state.user.trim()
        config.cameraPassword = state.password
        config.cameraRtspPath = state.rtspPath.trim().trimStart('/')
        config.baichuanVideo = state.baichuanVideo
        config.keepAspectRatio = state.keepAspectRatio
        config.micGainPercent = state.micGainPercent
        config.duckWhileTalking = state.duckWhileTalking
        config.videoStartBufferMs = state.videoStartBufferMs
        config.videoRebufferMs = state.videoRebufferMs
    }

    private fun testConnection() {
        val state = uiState.value
        if (state.connectionTest.running) return
        val host = SettingsValidation.normalizeHost(state.host)
        val inputError = when {
            host.isEmpty() -> R.string.test_host_missing
            SettingsValidation.hostError(host) != null || SettingsValidation.portError(state.bcPort) != null ->
                R.string.test_input_invalid
            else -> null
        }
        if (inputError != null) {
            showTestResults(listOf(ConnectionTestResult(false, getString(inputError))))
            return
        }
        val input = CameraConnectionTest.Input.fromFields(
            host = host,
            port = state.bcPort,
            username = state.user,
            password = state.password,
            rtspPath = state.rtspPath,
            baichuanVideo = state.baichuanVideo,
        )
        uiState.value = state.copy(connectionTest = ConnectionTestUiState(running = true))
        val appContext = applicationContext
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) { CameraConnectionTest.run(appContext, input) }
            // Gespeichert wird die UID mit dem Host beim Verlassen der Seite (saveFieldsIntoConfig).
            report.uid?.let { testedUid = host to it }
            showTestResults(report.steps.map { ConnectionTestResult(it.ok, it.message) })
        }
    }

    private fun showTestResults(results: List<ConnectionTestResult>) {
        uiState.value = uiState.value.copy(connectionTest = ConnectionTestUiState(running = false, results = results))
    }

    // Ungültige Eingaben speichert saveFieldsIntoConfig nicht; ohne diese Sicherung zeigte die Seite
    // nach dem Neuerzeugen (Drehen, Dunkelmodus) den gespeicherten Wert und die Eingabe wäre weg.
    override fun saveFieldTexts(outState: Bundle) {
        outState.putString(STATE_FIELD_HOST, uiState.value.host)
        outState.putString(STATE_FIELD_BC_PORT, uiState.value.bcPort)
    }

    override fun restoreFieldTexts(savedState: Bundle) {
        val state = uiState.value
        uiState.value = state.copy(
            host = savedState.getString(STATE_FIELD_HOST) ?: state.host,
            bcPort = savedState.getString(STATE_FIELD_BC_PORT) ?: state.bcPort,
        )
    }

    private companion object {
        const val STATE_FIELD_HOST = "field_camera_host"
        const val STATE_FIELD_BC_PORT = "field_camera_bc_port"
        const val STATE_TESTED_HOST = "tested_host"
        const val STATE_TESTED_UID = "tested_uid"
        const val STATE_TEST_OK = "test_ok"
        const val STATE_TEST_MESSAGES = "test_messages"
    }
}
