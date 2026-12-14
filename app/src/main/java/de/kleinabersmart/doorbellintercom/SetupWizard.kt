package de.kleinabersmart.doorbellintercom

import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * Einrichtungsassistent: führt der Reihe nach durch alle Einstellungsseiten. Er kommt beim ersten
 * Start automatisch ([startOnFirstRun]) und lässt sich in den Einstellungen jederzeit erneut
 * aufrufen ([start]).
 *
 * Die Seiten sind die normalen Einstellungs-Activities; mit [EXTRA_STEP] im Intent zeigt
 * SettingsBaseActivity unten die Leiste mit Fortschritt, "Zurück" und "Weiter". "Weiter" startet
 * die nächste Seite obendrauf, "Zurück" (auch Pfeil und Zurück-Geste) schließt die aktuelle, so
 * landet man von selbst auf der vorigen. Gespeichert wird wie sonst auch beim Verlassen jeder
 * Seite. "Fertig" auf der letzten Seite schließt alle Seiten über [RESULT_FINISHED] nacheinander,
 * danach ist wieder zu sehen, von wo der Assistent gestartet wurde.
 */
object SetupWizard {

    const val EXTRA_STEP = "setup_wizard_step"

    /** Ergebnis einer Seite, wenn auf der letzten "Fertig" gewählt wurde. */
    const val RESULT_FINISHED = Activity.RESULT_FIRST_USER + 100

    private val STEPS: List<Class<out Activity>> = listOf(
        SetupWizardActivity::class.java,
        CameraSettingsActivity::class.java,
        RingingSettingsActivity::class.java,
        PushSettingsActivity::class.java,
        ConnectionsSettingsActivity::class.java,
        SetupCheckActivity::class.java,
    )

    val stepCount: Int get() = STEPS.size

    fun intent(context: Context, step: Int): Intent =
        Intent(context, STEPS[step]).putExtra(EXTRA_STEP, step)

    fun start(context: Context) {
        context.startActivity(intent(context, 0))
    }

    /**
     * Startet den Assistenten, wenn er auf diesem Gerät noch nie gezeigt wurde. Er gilt schon mit
     * dem Start als gezeigt: wer ihn abbricht, will ihn nicht bei jedem App-Start wiedersehen.
     *
     * Mit [launch] startet der Aufrufer die erste Seite selbst, z. B. über einen ActivityResult-Launcher,
     * um zu erfahren, wann der Assistent geschlossen ist und ob er mit "Fertig" endete ([RESULT_FINISHED]).
     */
    fun startOnFirstRun(context: Context, launch: (Intent) -> Unit = context::startActivity): Boolean {
        val config = AppConfig(context)
        if (config.setupWizardShown) return false
        config.setupWizardShown = true
        launch(intent(context, 0))
        return true
    }
}
