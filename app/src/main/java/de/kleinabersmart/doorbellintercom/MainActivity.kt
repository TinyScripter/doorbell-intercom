package de.kleinabersmart.doorbellintercom

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import de.kleinabersmart.doorbellintercom.ui.components.VideoLayer
import de.kleinabersmart.doorbellintercom.ui.components.inflateLivePlayerView
import de.kleinabersmart.doorbellintercom.ui.components.toggled
import de.kleinabersmart.doorbellintercom.ui.main.MainScreen
import de.kleinabersmart.doorbellintercom.ui.main.MainUiState
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Startbildschirm: zeigt direkt das Live-Bild und bietet die Gegensprechfunktion
 * an. Einstellungen sind über das Symbol (3 Punkte) oben rechts erreichbar
 * (siehe SettingsActivity).
 *
 * Video (inkl. Ton, falls die Kamera welchen über RTSP anbietet) kommt direkt
 * per RTSP von der Kamera (DirectRtspClient). Das Sprechen zur Klingel läuft
 * separat direkt per Baichuan-Protokoll (BaichuanTalkSession) – umgeht die
 * 3-5s-Latenz, die eine go2rtc/ffmpeg-Brücke dafür gehabt hätte.
 *
 * Die Oberfläche ist Compose (MainScreen); die Activity schreibt nur noch in [uiState]
 * statt in Views. Das Live-Bild bleibt ein PlayerView (siehe VideoLayer).
 */
class MainActivity : AppCompatActivity() {

    private val uiState = MutableStateFlow(MainUiState())
    private lateinit var liveView: LiveViewController
    private lateinit var intercom: IntercomControls
    private var openingSettings = false

    /**
     * Solange der Tunnel für die Rückkehr aus den Einstellungen offen bleibt: Wird die letzte
     * andere Activity der App gestoppt (z. B. „Home“ in den Einstellungen), gibt der
     * Hauptbildschirm den Tunnel frei – sonst bliebe er bis zum Sicherheits-Alarm offen.
     */
    private val leaveWatcher = object : Application.ActivityLifecycleCallbacks {
        private val started = mutableSetOf<Activity>()

        override fun onActivityStarted(activity: Activity) {
            if (activity !== this@MainActivity) started.add(activity)
        }

        override fun onActivityStopped(activity: Activity) {
            if (activity === this@MainActivity || !started.remove(activity) || started.isNotEmpty()) return
            stopLeaveWatcher()
            if (openingSettings) liveView.releaseVpn()
        }

        override fun onActivityDestroyed(activity: Activity) {
            started.remove(activity)
        }

        fun clear() = started.clear()

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
    private var watchingLeave = false

    /** Eine Berechtigungsabfrage läuft; eine zweite gleichzeitige verwirft Android. */
    private var permissionRequestRunning = false

    // Läuft das Live-Bild schon, passiert nichts; sonst startet es jetzt mit Mikrofon.
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionRequestRunning = false
            liveView.start()
        }

    // Mit "Fertig" hat die letzte Seite des Assistenten schon nach den Berechtigungen gefragt.
    // Nach "Überspringen" oder Zurück kam sie nie dran: dann jetzt fragen, sonst fehlen
    // Mikrofon und Benachrichtigungen bis zum nächsten Kaltstart.
    private val setupWizardLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != SetupWizard.RESULT_FINISHED) requestRuntimePermissions()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Vor den Controllern erzeugt, die sofort eine echte Instanz brauchen; Compose zeigt ihn nur an.
        val playerView = inflateLivePlayerView(this)
        PinchZoomController.attach(playerView)

        liveView = LiveViewController(
            activity = this,
            playerView = playerView,
            onStatus = ::showStatus,
            reportConnection = true
        )
        intercom = IntercomControls(
            context = this,
            onStatus = ::showStatus,
            onTalkStatus = { message -> uiState.update { it.copy(talkStatusText = message) } },
            onTalkStateChanged = { talking ->
                uiState.update { it.copy(talking = talking, talkStatusText = if (talking) it.talkStatusText else "") }
            },
            onSpeakingChanged = liveView::setDucked
        )

        setContent {
            val state by uiState.collectAsStateWithLifecycle()
            DoorbellTheme {
                MainScreen(
                    state = state,
                    onToggleTalk = { intercom.toggleTalk() },
                    // Erst schieben, dann öffnen: ein versehentlicher Tap soll die Tür nicht öffnen.
                    onDoorOpenClick = ::toggleDoorSlider,
                    onDoorConfirmed = { intercom.openDoor() },
                    onDoorDismiss = ::hideDoorSlider,
                    onOpenSettings = ::openSettings,
                    video = { VideoLayer(playerView) },
                )
            }
        }

        // Beim ersten Start führt der Einrichtungsassistent durch die Einstellungen und fragt auf
        // seiner letzten Seite selbst nach den Berechtigungen; zwei Abfragen gleichzeitig wären verwirrend.
        // Endet er vorher, fragt setupWizardLauncher.
        // Nur beim ersten Erzeugen: nach einem Neuerzeugen (Dunkelmodus, Sprache) wurde schon gefragt bzw.
        // läuft der Assistent noch; eine offene Abfrage liefert ihr Ergebnis an die neue Instanz.
        // Was dann noch fehlt, zeigt der SystemCheck-Hinweis; gefragt wird wieder beim nächsten Kaltstart.
        if (savedInstanceState == null && !SetupWizard.startOnFirstRun(this, setupWizardLauncher::launch)) {
            requestRuntimePermissions()
        }
        // Hintergrunddienst für den MQTT-Fallback, sofern in den Einstellungen aktiv.
        DoorbellForegroundService.startOrStop(this)
        // Beim Push-Verteiler anmelden und den Endpunkt an Home Assistant melden (falls Registrierungs-URL konfiguriert).
        // onResume hat den Hinweis schon vor der Antwort geprüft; gelingt die Meldung, ggf. wieder ausblenden.
        PushRegistrar.start(this) { result ->
            if (result.success) lifecycleScope.launch { hideSystemCheckHintIfResolved() }
        }
    }

    private fun openSettings() {
        // Der Tunnel bleibt beim Wechsel in die Einstellungen bestehen – aber nur, solange die App sichtbar ist.
        openingSettings = true
        if (!watchingLeave) {
            watchingLeave = true
            application.registerActivityLifecycleCallbacks(leaveWatcher)
        }
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun stopLeaveWatcher() {
        if (!watchingLeave) return
        watchingLeave = false
        application.unregisterActivityLifecycleCallbacks(leaveWatcher)
        leaveWatcher.clear()
    }

    override fun onResume() {
        super.onResume()
        // In onResume, damit auch die Antwort auf die Berechtigungsabfrage berücksichtigt wird.
        showSystemCheckHint()
    }

    /**
     * Fehlt eine Voraussetzung fürs Klingeln, ein Hinweis mit Weg in die Einstellungen (siehe
     * SystemCheck), sofern er in den Klingel-Einstellungen nicht abgeschaltet ist.
     */
    private fun showSystemCheckHint() {
        val hasIssues = AppConfig(this).showSystemCheckHint && SystemCheck.issues(this).isNotEmpty()
        uiState.update {
            if (hasIssues) {
                it.copy(showSystemCheckHint = true, systemCheckHintRequest = it.systemCheckHintRequest + 1)
            } else {
                it.copy(showSystemCheckHint = false)
            }
        }
    }

    /** Blendet den Hinweis aus, wenn nichts mehr fehlt; zeigt ihn aber nicht erneut an. */
    private fun hideSystemCheckHintIfResolved() {
        if (uiState.value.showSystemCheckHint && SystemCheck.issues(this).isEmpty()) {
            uiState.update { it.copy(showSystemCheckHint = false) }
        }
    }

    override fun onStart() {
        super.onStart()
        openingSettings = false
        stopLeaveWatcher()
        uiState.update { it.copy(talking = false) }
        liveView.start()
    }

    override fun onStop() {
        super.onStop()
        intercom.stopTalk()
        hideDoorSlider()
        liveView.stop()
        if (!openingSettings) liveView.releaseVpn()
    }

    override fun onDestroy() {
        stopLeaveWatcher()
        // Das Token gehört zu dieser Instanz: ohne Freigabe bliebe es für immer in WireGuardTunnel.
        liveView.releaseVpn()
        super.onDestroy()
    }

    /** Ein zweiter Tap auf "Tür öffnen" blendet den Slider wieder aus. */
    private fun toggleDoorSlider() {
        val label = getString(R.string.slide_to_open)
        val action = getString(R.string.btn_door_open)
        uiState.update { it.copy(doorConfirm = it.doorConfirm.toggled(label, action)) }
    }

    private fun hideDoorSlider() {
        uiState.update { it.copy(doorConfirm = null) }
    }

    private fun showStatus(message: String) {
        uiState.update { it.copy(statusText = message) }
    }

    private fun requestRuntimePermissions() {
        if (permissionRequestRunning) return
        val missing = RuntimePermissions.missing(this)
        if (missing.isEmpty()) return
        permissionRequestRunning = true
        permissionLauncher.launch(missing)
    }
}
