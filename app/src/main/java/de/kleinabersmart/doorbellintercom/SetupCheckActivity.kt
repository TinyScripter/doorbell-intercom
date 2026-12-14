package de.kleinabersmart.doorbellintercom

import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import de.kleinabersmart.doorbellintercom.ui.settings.SetupCheckScreen
import de.kleinabersmart.doorbellintercom.ui.settings.SystemCheckIssueUi

/**
 * Letzte Seite des Einrichtungsassistenten (siehe SetupWizard): fragt die Laufzeit-Berechtigungen
 * ab (Mikrofon, Benachrichtigungen, ggf. WireGuard; siehe RuntimePermissions) und zeigt, was dem Systemcheck noch fehlt, jeweils mit Weg in
 * die passende Systemeinstellung. "Fertig" schließt den Assistenten.
 */
class SetupCheckActivity : SettingsBaseActivity() {

    private val issues = mutableStateOf(emptyList<SystemCheckIssueUi>())

    override val titleRes = R.string.setup_check_title

    // Das Ergebnis selbst ist egal: die Befunde werden in onResume ohnehin neu ermittelt.
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun createContent(): @Composable () -> Unit = {
        SetupCheckScreen(
            issues = issues.value,
            onIssueClick = ::openFix,
            onNavigateUp = ::finish,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Beim ersten Start fragt MainActivity nicht selbst, solange der Assistent läuft.
        if (savedInstanceState == null) requestRuntimePermissions()
    }

    override fun onResume() {
        super.onResume()
        // Auch nach der Rückkehr aus den Systemeinstellungen oder der Berechtigungsabfrage.
        issues.value = SystemCheck.issues(this).map { SystemCheckIssueUi(it.title, it.summary) }
    }

    private fun openFix(issue: SystemCheckIssueUi) {
        SystemCheck.issues(this).firstOrNull { it.title == issue.title }?.let { SystemCheck.openFix(this, it) }
    }

    private fun requestRuntimePermissions() {
        val missing = RuntimePermissions.missing(this)
        if (missing.isNotEmpty()) permissionLauncher.launch(missing)
    }
}
