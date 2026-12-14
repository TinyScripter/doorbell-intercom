package de.kleinabersmart.doorbellintercom

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsEntry
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SystemCheckIssueUi
import de.kleinabersmart.doorbellintercom.ui.settings.createQrBitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Hauptseite der Einstellungen: Einrichtungsassistent (SetupWizard), Liste der Unterseiten (Kamera, Klingel, Push, weitere
 * Verbindungen, Klingel-Protokoll, Über / Lizenzen) und die Sicherung. Gespeichert wird in den Unterseiten
 * beim Verlassen; kehrt eine mit Änderungen zurück, erscheint hier ein Toast.
 *
 * Die Oberfläche ist Compose (SettingsScreen); die Activity schreibt nur in [uiState].
 */
class SettingsActivity : SettingsBaseActivity() {

    private val uiState = MutableStateFlow(SettingsUiState())

    override val titleRes = R.string.toolbar_settings_title

    private val sectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                showToast(getString(R.string.toast_settings_saved))
            }
        }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) exportSettings(uri)
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSettings(uri)
        }

    // Je nach Build-Variante (play/free) eine andere Implementierung, siehe src/play und src/free.
    private val qrScanner = QrScanner(
        activity = this,
        onResult = ::confirmQrImport,
        onError = { showStatus(R.string.status_qr_failed) },
        onCameraPermissionMissing = { showStatus(R.string.status_qr_camera_permission) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Nach dem Neuerzeugen (Dunkelmodus, Sprache): offene Rückfrage, Statuszeile und QR-Dialog wiederherstellen.
        if (savedInstanceState != null) {
            val pending = savedInstanceState.getString(STATE_PENDING_QR_IMPORT)
            val status = savedInstanceState.getInt(STATE_STATUS_MESSAGE).takeIf { it != 0 }
            // Ein inzwischen eingetroffenes Scan-Ergebnis (QrScanner) nicht überschreiben.
            uiState.update { it.copy(pendingQrImport = it.pendingQrImport ?: pending, statusMessage = it.statusMessage ?: status) }
            if (savedInstanceState.getBoolean(STATE_QR_SHOWN)) showQrCode()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = uiState.value
        state.pendingQrImport?.let { outState.putString(STATE_PENDING_QR_IMPORT, it) }
        state.statusMessage?.let { outState.putInt(STATE_STATUS_MESSAGE, it) }
        // Das Bild selbst nicht: es lässt sich aus den Einstellungen neu erzeugen.
        outState.putBoolean(STATE_QR_SHOWN, state.qrCode != null)
    }

    override fun createContent(): @Composable () -> Unit = {
        val state by uiState.collectAsStateWithLifecycle()
        SettingsScreen(
            state = state,
            onNavigateUp = ::finish,
            onEntryClick = ::openEntry,
            onIssueClick = ::openFix,
            onExportClick = { exportLauncher.launch(EXPORT_FILE_NAME) },
            onImportClick = { importLauncher.launch(IMPORT_MIME_TYPES) },
            onShowQrClick = ::showQrCode,
            onScanQrClick = { qrScanner.scan() },
            onQrDialogDismiss = { uiState.update { it.copy(qrCode = null) } },
            onQrImportConfirm = ::confirmPendingQrImport,
            onQrImportDismiss = { uiState.update { it.copy(pendingQrImport = null) } },
        )
    }

    private fun openEntry(entry: SettingsEntry) {
        val target = when (entry) {
            // Ohne Ergebnis: der Assistent speichert Seite für Seite und endet wieder hier.
            SettingsEntry.SetupWizard -> return SetupWizard.start(this)
            SettingsEntry.Camera -> CameraSettingsActivity::class.java
            SettingsEntry.Ringing -> RingingSettingsActivity::class.java
            SettingsEntry.Push -> PushSettingsActivity::class.java
            SettingsEntry.Connections -> ConnectionsSettingsActivity::class.java
            SettingsEntry.RingLog -> RingLogActivity::class.java
            SettingsEntry.About -> AboutActivity::class.java
        }
        sectionLauncher.launch(Intent(this, target))
    }

    /**
     * Die Aktion hängt nur von der Art des Befunds ab (eindeutiger Titel), daher wird sie beim
     * Tippen frisch aus SystemCheck geholt statt im UI-Zustand gehalten. Ist der Befund inzwischen
     * behoben, passiert nichts; die Liste ist beim nächsten onResume aktuell.
     */
    private fun openFix(issue: SystemCheckIssueUi) {
        SystemCheck.issues(this).firstOrNull { it.title == issue.title }?.let { SystemCheck.openFix(this, it) }
    }

    private fun showQrCode() {
        val bitmap = try {
            createQrBitmap(config.exportToQrPayload())
        } catch (e: Exception) {
            Log.w(TAG, "QR-Code konnte nicht erzeugt werden", e)
            showStatus(R.string.status_qr_failed)
            return
        }
        uiState.update { it.copy(qrCode = bitmap.asImageBitmap()) }
    }

    private fun confirmQrImport(payload: String) {
        uiState.update { it.copy(pendingQrImport = payload) }
    }

    private fun confirmPendingQrImport() {
        val payload = uiState.value.pendingQrImport ?: return
        uiState.update { it.copy(pendingQrImport = null) }
        applyImportedQr(payload)
    }

    private fun applyImportedQr(payload: String) {
        val rejected = try {
            config.importFromQrPayload(payload)
        } catch (e: Exception) {
            Log.w(TAG, "Einstellungen konnten nicht aus dem QR-Code importiert werden", e)
            showStatus(R.string.status_settings_import_failed)
            return
        }
        onSettingsImported(rejected)
    }

    override fun onResume() {
        super.onResume()
        // Auch nach der Rückkehr aus den Systemeinstellungen, in denen etwas behoben wurde.
        showSystemCheck()
    }

    private fun showSystemCheck() {
        val issues = SystemCheck.issues(this).map { SystemCheckIssueUi(it.title, it.summary) }
        uiState.update { it.copy(issues = issues) }
    }

    private fun showStatus(@StringRes message: Int) {
        uiState.update { it.copy(statusMessage = message) }
    }

    // Export und Import laufen im prozessweiten appScope (AppContainer, IO): der gewählte
    // Speicherort kann ein langsamer Cloud-Anbieter sein, und ein Drehen oder Verlassen der Seite
    // währenddessen darf die Datei nicht halb schreiben oder den Import verwerfen. Nur die Anzeige
    // danach hängt an der Seite; ist sie weg, holt MainActivity Dienst und Push-Meldung beim nächsten Start nach.

    private fun exportSettings(uri: Uri) {
        val json = config.exportToJson()
        val resolver = applicationContext.contentResolver
        val write = appContainer.appScope.async {
            try {
                val stream = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Kein Schreibzugriff auf $uri")
                stream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Einstellungen konnten nicht exportiert werden", e)
                false
            }
        }
        lifecycleScope.launch {
            showStatus(if (write.await()) R.string.status_settings_exported else R.string.status_settings_export_failed)
        }
    }

    private fun importSettings(uri: Uri) {
        val app = applicationContext
        val import = appContainer.appScope.async {
            try {
                val stream = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Kein Lesezugriff auf $uri")
                val json = stream.use { it.readBytes().toString(Charsets.UTF_8) }
                AppConfig(app).importFromJson(json)
            } catch (e: Exception) {
                Log.w(TAG, "Einstellungen konnten nicht importiert werden", e)
                null
            }
        }
        lifecycleScope.launch {
            val rejected = import.await()
            if (rejected != null) onSettingsImported(rejected) else showStatus(R.string.status_settings_import_failed)
        }
    }

    /** [rejected]: Einstellungen, deren Wert in der Datei ungültig war (siehe AppConfig.importFromJson). */
    private fun onSettingsImported(rejected: Set<String>) {
        DoorbellForegroundService.startOrStop(this)
        PushRegistrar.start(this)
        if (rejected.isNotEmpty()) Log.w(TAG, "Import: ungültige Werte nicht übernommen: $rejected")
        showStatus(if (rejected.isEmpty()) R.string.status_settings_imported else R.string.status_settings_imported_invalid_ports)
        // Die Befunde hängen an den Einstellungen (Klingelweg, Auto-VPN); sonst bis zum nächsten onResume veraltet.
        showSystemCheck()
    }

    private companion object {
        const val TAG = "SettingsActivity"
        const val EXPORT_FILE_NAME = "doorbell-intercom-settings.json"
        const val STATE_PENDING_QR_IMPORT = "pending_qr_import"
        const val STATE_STATUS_MESSAGE = "status_message"
        const val STATE_QR_SHOWN = "qr_shown"

        // Manche Dateimanager melden .json-Dateien nicht als application/json.
        val IMPORT_MIME_TYPES = arrayOf("application/json", "application/octet-stream", "text/plain")
    }
}
