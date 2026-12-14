package de.kleinabersmart.doorbellintercom

import android.os.Bundle

/**
 * Unterseite der Einstellungen ohne Speichern-Button: Änderungen werden beim Verlassen der
 * Seite übernommen (siehe [persist]). Hat sich dabei etwas geändert, liefert die Seite
 * RESULT_OK zurück, und die Hauptseite zeigt "gespeichert".
 */
abstract class SettingsSectionActivity : SettingsBaseActivity() {

    private var baseline = ""
    private var changedInSession = false

    /** Schreibt die Werte aus den Feldern in [config]. */
    protected abstract fun saveFieldsIntoConfig()

    /**
     * Sichert den Text der geprüften Felder (Host, Port, URL) für das Neuerzeugen der Seite (Drehen,
     * Dunkelmodus). Ungültige Eingaben übernimmt [saveFieldsIntoConfig] nicht in [config]; ohne
     * Sicherung zeigte die neue Seite wieder den gespeicherten Wert, und Eingabe samt Fehler wären weg.
     */
    protected open fun saveFieldTexts(outState: Bundle) {}

    /** Gegenstück zu [saveFieldTexts]; läuft nach createContent, vor dem ersten Speichern. */
    protected open fun restoreFieldTexts(savedState: Bundle) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        changedInSession = savedInstanceState?.getBoolean(STATE_CHANGED) ?: false
        // Gültige Eingaben stehen schon in config (onPause der alten Instanz), ungültige ändern dort nichts.
        savedInstanceState?.let(::restoreFieldTexts)
        // Beim Laden werden Werte auf die Schrittweite der Regler gerundet usw.; das soll
        // nicht als Änderung des Nutzers gelten, daher wird der Stand erst danach gemerkt.
        saveFieldsIntoConfig()
        baseline = snapshot()
    }

    /** Einstellungen samt Gerätedaten (Gerätename, Klingelton), siehe AppConfig.snapshot. */
    private fun snapshot() = config.snapshot()

    /**
     * Nach einem Wert, den die Seite ohne Zutun des Nutzers gespeichert hat (z. B. die im Hintergrund
     * gelernte UID): gilt nicht als Änderung, sonst "gespeichert" und Neustart des Dienstes ohne Grund.
     * Zwischen zwei [persist] ändert sich [config] sonst nicht, daher geht dabei nichts verloren.
     */
    protected fun acceptAutomaticChanges() {
        baseline = snapshot()
    }

    /**
     * Auch bei onPause (z. B. beim Öffnen des Klingelton-Dialogs oder wenn die App im
     * Hintergrund beendet wird), nicht nur beim Schließen der Seite.
     */
    private fun persist() {
        saveFieldsIntoConfig()
        val current = snapshot()
        if (current == baseline) return
        baseline = current
        changedInSession = true
        DoorbellForegroundService.startOrStop(this)
        PushRegistrar.start(this)
    }

    override fun onPause() {
        super.onPause()
        persist()
    }

    override fun finish() {
        persist()
        setResult(if (changedInSession) RESULT_OK else RESULT_CANCELED)
        super.finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CHANGED, changedInSession)
        saveFieldTexts(outState)
    }

    private companion object {
        const val STATE_CHANGED = "changed_in_session"
    }
}
