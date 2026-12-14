package de.kleinabersmart.doorbellintercom

import androidx.compose.runtime.Composable
import de.kleinabersmart.doorbellintercom.ui.settings.SetupWelcomeScreen

/**
 * Erste Seite des Einrichtungsassistenten (siehe SetupWizard): kurzer Überblick, dann geht es mit
 * "Weiter" durch die Einstellungsseiten. "Überspringen", Pfeil und Zurück-Geste beenden den Assistenten.
 */
class SetupWizardActivity : SettingsBaseActivity() {

    override val titleRes = R.string.setup_wizard_title

    override fun createContent(): @Composable () -> Unit = {
        SetupWelcomeScreen(onNavigateUp = ::finish)
    }
}
