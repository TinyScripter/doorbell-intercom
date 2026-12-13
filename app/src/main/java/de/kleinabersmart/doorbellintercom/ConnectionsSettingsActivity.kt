package de.kleinabersmart.doorbellintercom

import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionsSettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.ConnectionsSettingsUiState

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
        // Auto-VPN kann per Import an sein, ohne dass die Berechtigung je erfragt wurde.
        requestWireguardPermissionIfNeeded()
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

    override fun saveFieldsIntoConfig() {
        val state = uiState.value
        config.doorOpenUrl = state.doorOpenUrl.trim()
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

    /** P2P an, aber UID unbekannt: im Heimnetz kurz über Baichuan nachfragen (BcConnectionPool). */
    private fun learnUidIfMissing() {
        if (uidLearningStarted) return
        if (!config.p2pEnabled || config.cameraUid.isNotBlank() || config.cameraHost.isBlank()) return
        uidLearningStarted = true
        val appContext = applicationContext
        BcConnectionPool.prewarm(config.cameraAccess().copy(p2pEnabled = false), holdMs = 0) { uid ->
            AppConfig(appContext).cameraUid = uid
            // Ins Feld übernehmen, sofern dort inzwischen nichts eingetippt wurde.
            runOnUiThread {
                if (!isDestroyed && uiState.value.cameraUid.isBlank()) {
                    uiState.value = uiState.value.copy(cameraUid = uid)
                }
            }
        }
    }

    /** WireGuard stuft CONTROL_TUNNELS als "gefährlich" ein, die Berechtigung muss daher zur Laufzeit erteilt werden. */
    private fun requestWireguardPermissionIfNeeded() {
        if (!uiState.value.wireguardAutoVpn) return
        if (checkSelfPermission(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS) == PackageManager.PERMISSION_GRANTED) return
        wireguardPermissionLauncher.launch(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS)
    }
}
