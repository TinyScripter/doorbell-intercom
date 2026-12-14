package de.kleinabersmart.doorbellintercom

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionsSettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionsSettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsValidation

/**
 * Einstellungen: weitere Verbindungen (Türöffner-Webhook, WireGuard-VPN, Reolink-P2P).
 *
 * Die Oberfläche ist Compose (ConnectionsSettingsScreen); der Zustand liegt als Snapshot-State in
 * der Activity, damit [saveFieldsIntoConfig] und die Berechtigungsabfrage ihn synchron lesen können.
 */
class ConnectionsSettingsActivity : SettingsSectionActivity() {

    private val uiState = mutableStateOf(ConnectionsSettingsUiState())
    /** UID beim Öffnen der Seite; war sie leer, überschreibt ein leeres Feld keine inzwischen gelernte. */
    private var initialUid = ""
    private var uidLearningStarted = false

    override val titleRes = R.string.section_connections

    private val wireguardPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            showToast(getString(
                if (granted) R.string.status_vpn_permission_granted else R.string.status_vpn_permission_denied
            ))
        }

    override fun createContent(): @Composable () -> Unit {
        initialUid = config.cameraUid
        uiState.value = ConnectionsSettingsUiState(
            doorOpenUrl = config.doorOpenUrl,
            wireguardAutoVpn = config.wireguardAutoVpn,
            wireguardTunnel = config.wireguardTunnel,
            silentWhenUnreachable = config.silentWhenUnreachable,
            p2pEnabled = config.p2pEnabled,
            cameraUid = config.cameraUid,
            p2pAllowRelay = config.p2pAllowRelay,
        )
        return {
            ConnectionsSettingsScreen(
                state = uiState.value,
                onStateChange = { uiState.value = it },
                onWireguardAutoVpnChange = { checked ->
                    uiState.value = uiState.value.copy(wireguardAutoVpn = checked)
                    requestWireguardPermissionIfNeeded()
                },
                onNavigateUp = ::finish,
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Auto-VPN kann per Import an sein, ohne dass die Berechtigung je erfragt wurde. Nicht nach
        // dem Neuerzeugen (die Abfrage läuft dann schon oder wurde eben beantwortet) und nicht ohne
        // WireGuard: die unbekannte Berechtigung lehnt Android sofort ab, bei jedem Öffnen mit Toast.
        // Fehlt WireGuard, meldet das SystemCheck; das Einschalten des Schalters fragt weiterhin.
        if (savedInstanceState == null && isWireGuardInstalled()) requestWireguardPermissionIfNeeded()
    }

    private fun isWireGuardInstalled(): Boolean =
        try {
            // Sichtbar dank <queries> im Manifest.
            packageManager.getPackageInfo(WireGuardTunnel.WIREGUARD_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    override fun saveFieldsIntoConfig() {
        val state = uiState.value
        // Ungültig (Fehler unter dem Feld): wie bei den Ports bleibt der gespeicherte Wert.
        config.doorOpenUrl = SettingsValidation.parseUrl(state.doorOpenUrl, current = config.doorOpenUrl)
        config.wireguardAutoVpn = state.wireguardAutoVpn
        config.wireguardTunnel = state.wireguardTunnel.trim()
        config.silentWhenUnreachable = state.silentWhenUnreachable
        config.p2pEnabled = state.p2pEnabled
        // UIDs stehen auf dem Aufkleber in Großbuchstaben; Leerzeichen vom Abtippen weg.
        val uid = state.cameraUid.filterNot(Char::isWhitespace).uppercase()
        if (uid.isNotEmpty() || initialUid.isNotEmpty()) config.cameraUid = uid
        config.p2pAllowRelay = state.p2pAllowRelay
        learnUidIfMissing()
    }

    override fun saveFieldTexts(outState: Bundle) {
        outState.putString(STATE_FIELD_DOOR_OPEN_URL, uiState.value.doorOpenUrl)
    }

    override fun restoreFieldTexts(savedState: Bundle) {
        val state = uiState.value
        uiState.value = state.copy(doorOpenUrl = savedState.getString(STATE_FIELD_DOOR_OPEN_URL) ?: state.doorOpenUrl)
    }

    /** P2P an, aber UID unbekannt: im Heimnetz kurz über Baichuan nachfragen (BcConnectionPool). */
    private fun learnUidIfMissing() {
        if (uidLearningStarted) return
        if (!config.p2pEnabled || config.cameraUid.isNotBlank() || config.cameraHost.isBlank()) return
        uidLearningStarted = true
        val appContext = applicationContext
        BcConnectionPool.prewarm(config.cameraAccess().copy(p2pEnabled = false), holdMs = 0) { uid ->
            // Auf dem UI-Thread, damit kein persist() zwischen Speichern und neuem Vergleichsstand liegt.
            runOnUiThread {
                AppConfig(appContext).cameraUid = uid
                if (isDestroyed) return@runOnUiThread
                // Ins Feld übernehmen, sofern dort inzwischen nichts eingetippt wurde.
                if (uiState.value.cameraUid.isBlank()) {
                    uiState.value = uiState.value.copy(cameraUid = uid)
                }
                // Gelernt, nicht eingetragen: kein "gespeichert" beim Verlassen der Seite.
                acceptAutomaticChanges()
            }
        }
    }

    /** WireGuard stuft CONTROL_TUNNELS als "gefährlich" ein, die Berechtigung muss daher zur Laufzeit erteilt werden. */
    private fun requestWireguardPermissionIfNeeded() {
        if (!uiState.value.wireguardAutoVpn) return
        if (checkSelfPermission(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS) == PackageManager.PERMISSION_GRANTED) return
        wireguardPermissionLauncher.launch(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS)
    }

    private companion object {
        const val STATE_FIELD_DOOR_OPEN_URL = "field_door_open_url"
    }
}
