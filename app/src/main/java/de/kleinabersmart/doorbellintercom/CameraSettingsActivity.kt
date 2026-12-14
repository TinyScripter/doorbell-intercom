package de.kleinabersmart.doorbellintercom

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

    override val titleRes = R.string.section_camera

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
        config.cameraHost = state.host.trim()
        config.cameraBcPort = SettingsValidation.parsePort(state.bcPort, default = DEFAULT_BC_PORT, current = config.cameraBcPort)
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
        val host = state.host.trim()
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
        val input = CameraConnectionTest.Input(
            host = host,
            port = SettingsValidation.parsePort(state.bcPort, default = DEFAULT_BC_PORT, current = DEFAULT_BC_PORT),
            username = state.user.trim(),
            password = state.password,
            rtspPath = state.rtspPath,
            baichuanVideo = state.baichuanVideo,
        )
        uiState.value = state.copy(connectionTest = ConnectionTestUiState(running = true))
        val appContext = applicationContext
        lifecycleScope.launch {
            val steps = withContext(Dispatchers.IO) { CameraConnectionTest.run(appContext, input) }
            showTestResults(steps.map { ConnectionTestResult(it.ok, it.message) })
        }
    }

    private fun showTestResults(results: List<ConnectionTestResult>) {
        uiState.value = uiState.value.copy(connectionTest = ConnectionTestUiState(running = false, results = results))
    }

    private companion object {
        const val DEFAULT_BC_PORT = 9000
    }
}
