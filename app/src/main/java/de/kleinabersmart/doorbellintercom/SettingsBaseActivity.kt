package de.kleinabersmart.doorbellintercom

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import de.kleinabersmart.doorbellintercom.ui.settings.SetupWizardFrame
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme

/**
 * Gemeinsame Basis der Einstellungs-Hauptseite und aller Unterseiten: Titel, [config] und
 * Toast-Anzeige. Die Oberfläche kommt aus Compose ([createContent]); Leiste mit Zurück-Pfeil und
 * Scrollbereich liefert jede Seite über SettingsScaffold, der Pfeil ruft finish() wie die
 * Zurück-Geste (und liefert so auch das Ergebnis).
 *
 * Als Seite des Einrichtungsassistenten (SetupWizard.EXTRA_STEP im Intent) kommt unten dessen
 * Leiste dazu; "Zurück" schließt die Seite wie der Pfeil, "Weiter" öffnet die nächste.
 */
abstract class SettingsBaseActivity : AppCompatActivity() {

    protected lateinit var config: AppConfig
    private var toast: Toast? = null
    private val toastHandler = Handler(Looper.getMainLooper())

    @get:StringRes
    protected abstract val titleRes: Int

    /**
     * Legt den Zustand der Seite an und liefert ihren Inhalt. Läuft in onCreate, nachdem [config]
     * gesetzt ist, und damit vor dem ersten Speichern in SettingsSectionActivity: der Zustand muss
     * hier schon vollständig (aus [config]) vorliegen, nicht erst beim ersten Zeichnen.
     */
    protected abstract fun createContent(): @Composable () -> Unit

    /** Position im Einrichtungsassistenten, -1 außerhalb davon. */
    private val wizardStep: Int
        get() = intent.getIntExtra(SetupWizard.EXTRA_STEP, -1)

    /** Mit "Fertig" beendet: die Seite meldet [SetupWizard.RESULT_FINISHED] an die vorige. */
    private var wizardFinished = false

    /** Verhindert, dass ein schneller Doppeltipp auf "Weiter" die nächste Seite zweimal öffnet. */
    private var nextStepOpen = false

    private val nextStepLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            nextStepOpen = false
            if (result.resultCode == SetupWizard.RESULT_FINISHED) finishWizard()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Fenstertitel weiterhin setzen: TalkBack sagt ihn beim Öffnen der Seite an.
        setTitle(titleRes)
        config = AppConfig(this)
        nextStepOpen = savedInstanceState?.getBoolean(STATE_NEXT_STEP_OPEN) ?: false
        val content = createContent()
        val step = wizardStep
        setContent {
            DoorbellTheme {
                if (step < 0) {
                    content()
                } else {
                    SetupWizardFrame(
                        step = step,
                        stepCount = SetupWizard.stepCount,
                        onBack = ::finish,
                        onNext = ::openNextWizardStep,
                        content = content,
                    )
                }
            }
        }
    }

    private fun openNextWizardStep() {
        val next = wizardStep + 1
        if (next >= SetupWizard.stepCount) {
            finishWizard()
            return
        }
        if (nextStepOpen) return
        nextStepOpen = true
        nextStepLauncher.launch(SetupWizard.intent(this, next))
    }

    private fun finishWizard() {
        wizardFinished = true
        finish()
    }

    /** Nach dem Ergebnis der Unterseiten (SettingsSectionActivity), damit "Fertig" es überschreibt. */
    override fun finish() {
        if (wizardFinished) setResult(SetupWizard.RESULT_FINISHED)
        super.finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_NEXT_STEP_OPEN, nextStepOpen)
    }

    /**
     * Kurze Einblendung, die nach 3 s wieder verschwindet. Toast.LENGTH_LONG dauert ca. 3,5 s und
     * lässt sich nicht einstellen, daher wird sie vorzeitig abgebrochen. Eine neue Meldung ersetzt die alte.
     */
    protected fun showToast(message: String) {
        toast?.cancel()
        toastHandler.removeCallbacksAndMessages(null)
        val newToast = Toast.makeText(this, message, Toast.LENGTH_LONG)
        toast = newToast
        newToast.show()
        toastHandler.postDelayed({ newToast.cancel() }, TOAST_DURATION_MS)
    }

    private companion object {
        const val TOAST_DURATION_MS = 3000L
        const val STATE_NEXT_STEP_OPEN = "wizard_next_step_open"
    }
}
