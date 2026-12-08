package de.kleinabersmart.doorbellintercom

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import de.kleinabersmart.doorbellintercom.ui.settings.RingLogItem
import de.kleinabersmart.doorbellintercom.ui.settings.RingLogScreen
import de.kleinabersmart.doorbellintercom.ui.settings.RingLogUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Klingel-Protokoll (AppConfig.ringLogEntries): die letzten Klingel-Ereignisse mit Weg und
 * Ergebnis, für die Fehlersuche bei "hat nicht geklingelt", und das Kamerabild beim Klingeln
 * (RingSnapshotStore). Kopieren, um es z. B. einem Fehlerbericht anzuhängen; Leeren löscht auch
 * die Bilder.
 *
 * Die Oberfläche ist Compose (RingLogScreen); die Einträge werden in onResume neu gelesen.
 */
class RingLogActivity : SettingsBaseActivity() {

    private val uiState = mutableStateOf(RingLogUiState())

    override val titleRes = R.string.section_ring_log

    override fun createContent(): @Composable () -> Unit {
        uiState.value = readState()
        // Reste aufräumen (Bilder ohne Eintrag); Dateizugriff nicht auf dem Haupt-Thread.
        lifecycleScope.launch(Dispatchers.IO) { config.deleteUnreferencedRingSnapshots() }
        return {
            RingLogScreen(
                state = uiState.value,
                onCopyClick = ::copyRingLog,
                onClearClick = ::clearRingLog,
                onNavigateUp = ::finish,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // Auch nach einem Klingeln, während die Seite im Hintergrund lag.
        uiState.value = readState()
    }

    /** Bilder nur, wenn die Datei schon (bzw. noch) da ist. */
    private fun readState() = RingLogUiState(
        config.ringLogEntries.map { entry ->
            RingLogItem(entry.text, entry.image?.let { RingSnapshotStore.existingFile(this, it) })
        }
    )

    private fun copyRingLog() {
        val text = uiState.value.entries.joinToString("\n") { item ->
            if (item.image != null) "${item.text}  $COPY_IMAGE_MARKER" else item.text
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.section_ring_log), text))
        // Ab Android 13 bestätigt das System das Kopieren selbst.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showToast(getString(R.string.toast_ring_log_copied))
        }
    }

    private fun clearRingLog() {
        config.clearRingLog()
        uiState.value = RingLogUiState()
    }

    private companion object {
        /** Hinweis im kopierten Text, dass es zu dem Eintrag ein Bild gibt (die Einträge sind deutsch). */
        const val COPY_IMAGE_MARKER = "(Bild)"
    }
}
