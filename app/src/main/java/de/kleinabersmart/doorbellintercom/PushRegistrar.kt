package de.kleinabersmart.doorbellintercom

import android.app.Activity
import android.content.Context
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush
import java.net.HttpURLConnection
import java.net.URL

/**
 * Meldet den UnifiedPush-Endpunkt dieses Geräts per HTTP-POST an den Registrierungs-Endpunkt
 * der AppDaemon-App (tools/homeassistant/appdaemon/doorbell_push.py), die damit beim
 * Klingeln allen registrierten Handys ein HTTP-POST schicken kann. Body:
 * {"device": "<Gerätename>", "endpoint": "<Endpoint-URL>", "p256dh": "…", "auth": "…"}.
 * Der Gerätename trennt mehrere Handys voneinander; wer sich mit demselben Namen erneut
 * meldet, ersetzt seinen alten Eintrag. Mit den Web-Push-Schlüsseln (p256dh, auth) kann
 * Home Assistant die Pushes verschlüsseln; ob es das tut, steht in der Antwort
 * ({"encryption": true}) und landet in AppConfig.pushEncryptionConfirmed.
 *
 * Den Endpunkt vergibt der Push-Verteiler (z. B. die ntfy-App) erst nach [ensureRegistered];
 * er kommt asynchron in DoorbellPushService.onNewEndpoint an und wird dort gemeldet.
 * Wird beim App-Start und nach dem Speichern der Einstellungen aufgerufen ([start]) –
 * so kommt der Endpunkt auch dann an, wenn der Endpunkt in Home Assistant erst später
 * eingerichtet wurde. Zum Entfernen gibt es [unregister]. Es nutzt ebenfalls POST, weil
 * AppDaemon für seine Endpunkte nur GET und POST zulässt (DELETE endet mit HTTP 405).
 */
object PushRegistrar {

    private const val TAG = "PushRegistrar"

    /** Wiederholungen von [sendWithRetry]: 30 s, 1 min, 2 min … bis 64 min, zusammen gut zwei Stunden. */
    private const val MAX_SEND_ATTEMPTS = 8
    private const val FIRST_RETRY_DELAY_MS = 30_000L

    /**
     * [code] ist der HTTP-Status oder -1, falls keine Antwort kam ([error] nennt dann den Grund).
     * [body] ist die Antwort des Endpunkts (bei Fehlern dessen Fehlermeldung).
     */
    data class Result(val code: Int, val error: String? = null, val body: String = "") {
        val success: Boolean get() = code in 200..299
    }

    /**
     * Wählt den Push-Verteiler (bei mehreren installierten fragt die Bibliothek nach) und
     * meldet die App dort an. [onNoDistributor] wird aufgerufen, wenn keiner installiert ist.
     */
    fun ensureRegistered(activity: Activity, onNoDistributor: (() -> Unit)? = null) {
        UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { success ->
            if (success) UnifiedPush.register(activity) else onNoDistributor?.invoke()
        }
    }

    /**
     * Anmelden beim Verteiler und den bekannten Endpunkt an Home Assistant melden – nur mit
     * Registrierungs-URL und nicht nach einem Abmelden durch den Nutzer (AppConfig.isPushUnregisteredByUser).
     * [onResult] wie bei [registerCurrentEndpoint] (Hintergrund-Thread).
     */
    fun start(activity: Activity, onResult: ((Result) -> Unit)? = null) {
        val config = AppConfig(activity)
        if (config.registrationUrl.isBlank() || config.isPushUnregisteredByUser) return
        ensureRegistered(activity)
        registerCurrentEndpoint(activity, onResult = onResult)
    }

    /**
     * [onResult] wird auf einem Hintergrund-Thread aufgerufen, nicht auf dem UI-Thread.
     * Ohne URL passiert nichts und es gibt auch kein Ergebnis. Ohne bekannten Endpunkt
     * (der Verteiler hat noch keinen vergeben) endet es mit einem Fehler-Ergebnis.
     */
    fun registerCurrentEndpoint(
        context: Context,
        url: String = AppConfig(context).registrationUrl,
        device: String = AppConfig(context).deviceName,
        onResult: ((Result) -> Unit)? = null
    ) {
        if (url.isBlank()) return
        if (AppConfig(context).pushEndpoint.isBlank()) {
            onResult?.invoke(Result(-1, context.getString(R.string.error_no_push_endpoint)))
            return
        }
        send(context, url, device, onResult)
    }

    /** Meldet den gespeicherten Endpunkt samt Web-Push-Schlüsseln an [url]. */
    fun send(context: Context, url: String, device: String, onResult: ((Result) -> Unit)? = null) {
        if (url.isBlank()) return
        val config = AppConfig(context)
        val body = JSONObject().put("device", device).put("endpoint", config.pushEndpoint)
        if (config.pushPublicKey.isNotBlank() && config.pushAuthSecret.isNotBlank()) {
            body.put("p256dh", config.pushPublicKey).put("auth", config.pushAuthSecret)
        }
        val registration = config.currentPushRegistration(url, device)
        post(context, url, body.toString()) { result ->
            if (result.success) {
                // Für SystemCheck: diese Werte kennt Home Assistant jetzt.
                config.confirmedPushRegistration = registration
                // Ältere AppDaemon-Versionen antworten ohne "encryption": dann unverschlüsselt.
                val encrypted = runCatching { JSONObject(result.body).optBoolean("encryption") }.getOrDefault(false)
                config.pushEncryptionConfirmed = encrypted
                Log.i(TAG, "Registriert, Pushes ${if (encrypted) "verschlüsselt" else "unverschlüsselt"}")
            }
            onResult?.invoke(result)
        }
    }

    /**
     * Wie [send] mit den gespeicherten Werten, aber ohne Antwort (Home Assistant nicht erreichbar,
     * etwa unterwegs bei einer URL nur im Heimnetz) oder bei Serverfehler mit wachsendem Abstand
     * erneut – solange die Werte noch aktuell und unbestätigt sind. Für neue Endpunkte aus dem
     * Hintergrund (DoorbellPushService); endet der Prozess vorher, holt [start] es beim App-Start nach.
     */
    fun sendWithRetry(context: Context, attempt: Int = 1) {
        val appContext = context.applicationContext
        val config = AppConfig(appContext)
        val registration = config.currentPushRegistration()
        send(appContext, config.registrationUrl, config.deviceName) { result ->
            val retryable = result.code == -1 || result.code >= 500
            if (result.success || !retryable || attempt >= MAX_SEND_ATTEMPTS) return@send
            appContext.appContainer.appScope.launch {
                delay(FIRST_RETRY_DELAY_MS shl (attempt - 1))
                // Inzwischen anders gemeldet (Einstellungen, neuer Endpunkt): dieser Versuch ist überholt.
                val current = AppConfig(appContext)
                if (current.currentPushRegistration() == registration && !current.isPushRegistrationConfirmed &&
                    !current.isPushUnregisteredByUser
                ) {
                    sendWithRetry(appContext, attempt + 1)
                }
            }
        }
    }

    /** Entfernt dieses Gerät aus der Geräteliste in Home Assistant. */
    fun unregister(context: Context, url: String, device: String, onResult: ((Result) -> Unit)? = null) {
        if (url.isBlank()) return
        val body = JSONObject().put("device", device).put("action", "unregister").toString()
        post(context, url, body) { result ->
            // Nur die bestätigte Meldung vergessen, wenn genau sie (URL und Name, gleich mit welchem
            // Endpunkt) abgemeldet wurde – nicht bei einem abweichenden Gerätenamen oder einer anderen URL.
            val config = AppConfig(context)
            if (result.success && config.confirmedPushTarget == (url to device)) {
                config.confirmedPushRegistration = ""
            }
            onResult?.invoke(result)
        }
    }

    /**
     * Meldet Home Assistant, dass dieses Gerät den Anruf angenommen hat – die anderen
     * Handys hören daraufhin auf zu klingeln (Push "doorbell_answered"). Mit [ringId] beenden
     * sie nur dieses Klingeln, nicht ein inzwischen neues.
     */
    fun reportAnswered(context: Context, ringId: String?) {
        val config = AppConfig(context)
        if (config.registrationUrl.isBlank()) return
        val body = JSONObject().put("device", config.deviceName).put("action", "answered")
            .apply { if (ringId != null) put("id", ringId) }
            .toString()
        post(context, config.registrationUrl, body, null)
    }

    /**
     * Im prozessweiten appScope (AppContainer): die Meldung soll auch ankommen, wenn der
     * Bildschirm, der sie ausgelöst hat, gleich wieder schließt. [onResult] läuft dort (IO).
     */
    private fun post(context: Context, url: String, body: String, onResult: ((Result) -> Unit)?) {
        context.applicationContext.appContainer.appScope.launch {
            val result = try {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = connection.responseCode
                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val response = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                    // Ohne Query-Teil loggen: dort kann das Geheimnis (?key=...) stehen.
                    Log.i(TAG, "Registrierungs-Endpunkt ${url.substringBefore('?')}: HTTP $code")
                    Result(code, body = response)
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Registrierungs-Endpunkt nicht erreichbar", e)
                Result(-1, e.message ?: e.javaClass.simpleName)
            }
            onResult?.invoke(result)
        }
    }
}
