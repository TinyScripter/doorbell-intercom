package de.kleinabersmart.doorbellintercom

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import de.kleinabersmart.doorbellintercom.ui.settings.PushSettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.PushSettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsValidation

/**
 * Einstellungen: Push (UnifiedPush), MQTT-Fallback und Benachrichtigung bei Annahme durch ein anderes Telefon.
 *
 * Die Oberfläche ist Compose (PushSettingsScreen); der Zustand liegt als Snapshot-State in der
 * Activity, damit [saveFieldsIntoConfig] und die Registrierung ihn synchron lesen können.
 */
class PushSettingsActivity : SettingsSectionActivity() {

    private val uiState = mutableStateOf(PushSettingsUiState())

    override val titleRes = R.string.section_push_settings

    override fun createContent(): @Composable () -> Unit {
        uiState.value = PushSettingsUiState(
            registrationUrl = config.registrationUrl,
            deviceName = config.deviceName,
            mqttFallbackEnabled = config.mqttFallbackEnabled,
            mqttHost = config.mqttHost,
            mqttPort = config.mqttPort.toString(),
            mqttUser = config.mqttUsername,
            mqttPassword = config.mqttPassword,
            mqttTopic = config.mqttTopic,
            notifyAnsweredElsewhere = config.notifyAnsweredElsewhere,
        )
        return {
            PushSettingsScreen(
                state = uiState.value,
                onStateChange = { uiState.value = it },
                onRegisterClick = ::registerDevice,
                onUnregisterClick = ::unregisterDevice,
                onNavigateUp = ::finish,
            )
        }
    }

    override fun saveFieldsIntoConfig() {
        val state = uiState.value
        // Ungültige Adressen (Fehler unter dem Feld) überschreiben wie bei den Ports den gespeicherten Wert nicht.
        config.registrationUrl = SettingsValidation.parseUrl(state.registrationUrl, current = config.registrationUrl)
        // Leer lassen gilt als "Standardname": AppConfig erzeugt dann einmalig einen und behält ihn.
        config.deviceName = state.deviceName.trim()
        config.mqttHost = SettingsValidation.parseHost(state.mqttHost, current = config.mqttHost)
        config.mqttPort = SettingsValidation.parsePort(state.mqttPort, default = AppConfig.DEFAULT_MQTT_PORT, current = config.mqttPort)
        config.mqttUsername = state.mqttUser.trim()
        config.mqttPassword = state.mqttPassword
        config.mqttTopic = state.mqttTopic.trim()
        config.mqttFallbackEnabled = state.mqttFallbackEnabled
        config.notifyAnsweredElsewhere = state.notifyAnsweredElsewhere
    }

    // Ungültige Eingaben speichert saveFieldsIntoConfig nicht; ohne diese Sicherung zeigte die Seite
    // nach dem Neuerzeugen (Drehen, Dunkelmodus) den gespeicherten Wert und die Eingabe wäre weg.
    override fun saveFieldTexts(outState: Bundle) {
        val state = uiState.value
        outState.putString(STATE_REGISTRATION_URL, state.registrationUrl)
        outState.putString(STATE_MQTT_HOST, state.mqttHost)
        outState.putString(STATE_MQTT_PORT, state.mqttPort)
    }

    override fun restoreFieldTexts(savedState: Bundle) {
        val state = uiState.value
        uiState.value = state.copy(
            registrationUrl = savedState.getString(STATE_REGISTRATION_URL) ?: state.registrationUrl,
            mqttHost = savedState.getString(STATE_MQTT_HOST) ?: state.mqttHost,
            mqttPort = savedState.getString(STATE_MQTT_PORT) ?: state.mqttPort,
        )
    }

    /**
     * Nutzt die Werte aus den Feldern, auch wenn sie noch nicht gespeichert sind. Ein leerer
     * Gerätename gilt wie beim Speichern als Standardname (AppConfig.deviceName).
     */
    private fun registerDevice() {
        val url = uiState.value.registrationUrl.trim()
        if (!checkRegistrationUrl(url)) return
        val device = uiState.value.deviceName.trim().ifEmpty {
            // Erzeugt den Standardnamen einmalig und behält ihn; das spätere Speichern des leeren
            // Felds ergibt denselben Namen, unter dem jetzt gemeldet wird.
            config.deviceName = ""
            config.deviceName
        }
        // Ausdrücklich gemeldet: ein früheres Abmelden hält die automatische Meldung nicht mehr auf.
        config.clearPushUnregisteredByUser()
        // Ohne Endpunkt zuerst beim Push-Verteiler anmelden; der Endpunkt kommt asynchron
        // und wird dann von DoorbellPushService gemeldet.
        if (config.pushEndpoint.isBlank()) {
            showToast(getString(R.string.status_push_setting_up))
            PushRegistrar.ensureRegistered(this) {
                showToast(getString(R.string.status_no_push_distributor))
            }
            return
        }
        PushRegistrar.registerCurrentEndpoint(this, url, device) { result ->
            runOnUiThread {
                showToast(if (result.success) {
                    // PushRegistrar hat die Antwort schon ausgewertet.
                    getString(
                        if (config.pushEncryptionConfirmed) R.string.status_device_registered
                        else R.string.status_device_registered_unencrypted,
                        result.code
                    )
                } else {
                    getString(R.string.status_device_register_failed, describe(result))
                })
            }
        }
    }

    /**
     * Meldet ab, was Home Assistant kennt: die zuletzt bestätigte Meldung, sonst die gespeicherten
     * Werte – nicht die Felder, deren (noch ungespeicherter) Name dort nie gemeldet war.
     */
    private fun unregisterDevice() {
        val savedUrl = config.registrationUrl
        val savedDevice = config.deviceName
        val (url, device) = config.confirmedPushTarget ?: (savedUrl to savedDevice)
        if (!checkRegistrationUrl(url)) return
        PushRegistrar.unregister(this, url, device) { result ->
            // Sonst meldete PushRegistrar.start (App-Start, Speichern der Einstellungen) das Gerät gleich
            // wieder an – und zwar mit den gespeicherten Werten, daher diese merken.
            if (result.success) AppConfig(applicationContext).markPushUnregisteredByUser(savedUrl, savedDevice)
            runOnUiThread {
                showToast(if (result.success) {
                    getString(R.string.status_device_unregistered_stays)
                } else {
                    getString(R.string.status_device_unregister_failed, describe(result))
                })
            }
        }
    }

    private fun checkRegistrationUrl(url: String): Boolean {
        if (url.isNotBlank()) return true
        showToast(getString(R.string.status_register_url_missing))
        return false
    }

    private fun describe(result: PushRegistrar.Result): String =
        result.error ?: getString(R.string.error_http_code, result.code)

    private companion object {
        const val STATE_REGISTRATION_URL = "field_registration_url"
        const val STATE_MQTT_HOST = "field_mqtt_host"
        const val STATE_MQTT_PORT = "field_mqtt_port"
    }
}
