package de.kleinabersmart.doorbellintercom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/**
 * Läuft dauerhaft im Vordergrund, hält die MQTT-Verbindung zum lokalen Broker
 * aber nur offen, wenn sie gebraucht wird:
 *
 * - Hängt das Handy in einem WLAN ohne Internet (Android konnte den Zugang
 *   nicht bestätigen), kann Home Assistant keinen Push schicken – dann
 *   übernimmt MQTT. Ob das WLAN das Heimnetz ist, entscheidet allein die
 *   Erreichbarkeit des Brokers, dafür ist kein SSID-Abgleich (und damit keine
 *   Standort-Berechtigung) nötig. Ist der Broker dort nach einigen Versuchen
 *   nie erreichbar (fremdes WLAN, z. B. im Auto), wird die Bindung gelöst –
 *   sonst liefen alle Verbindungen der App ins Leere –, und das Klingeln
 *   kommt per Push über Mobilfunk.
 * - Mit Internet kommt das Klingeln per Push, MQTT ist dann pausiert und der
 *   Dienst wartet nur ereignisgesteuert auf Netzwerkwechsel.
 * - Ist der Push gar nicht eingerichtet (keine Registrierungs-URL) oder kann er
 *   nicht ankommen (kein Endpunkt vom Verteiler, Meldung bei Home Assistant nicht
 *   bestätigt oder abgemeldet), läuft MQTT dauerhaft wie bisher. Ändert sich das,
 *   bewertet der Dienst den Modus neu (Listener auf AppConfig).
 *
 * Wichtig: Für Android-Akku-Optimierung eine Ausnahme für diese App
 * einrichten, sonst killt das System den Dienst im Hintergrund.
 */
class DoorbellForegroundService : Service() {

    /** [bindTo]: WLAN ohne Internet, an das der Prozess gebunden wird – oder null. */
    private data class Mode(val mqtt: Boolean, val bindTo: Network?)

    private var mqttClient: MqttClientWrapper? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var connectivityManager: ConnectivityManager

    // Wird nur auf dem Main-Thread gelesen/geschrieben (Callback läuft über handler).
    private val wifiNetworks = mutableMapOf<Network, NetworkCapabilities>()

    /**
     * WLANs ohne Internet, in denen der Broker nie erreichbar war – also nicht das Heimnetz.
     * Gilt, bis das WLAN getrennt wird oder der Dienst neu gestartet wird (App-Start,
     * Speichern der Einstellungen). Nur auf dem Main-Thread.
     */
    private val foreignNetworks = mutableSetOf<Network>()

    @Volatile
    private var current = Mode(mqtt = false, bindTo = null)

    private val applyModeRunnable = Runnable { applyMode(force = false) }

    /** Push-Endpunkt oder Meldung bei Home Assistant geändert: ggf. MQTT starten oder pausieren. */
    private val configListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> scheduleModeUpdate() }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiNetworks[network] = caps
            scheduleModeUpdate()
        }

        override fun onLost(network: Network) {
            wifiNetworks.remove(network)
            foreignNetworks.remove(network)
            scheduleModeUpdate()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForeground(NOTIFICATION_ID, buildServiceNotification(getString(R.string.service_checking_network)))

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        // INTERNET entfernen, damit auch WLANs gemeldet werden, die Android
        // bereits als "kein Internet" eingestuft hat.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, wifiCallback, handler)
        AppConfig(this).registerChangeListener(configListener)
    }

    // Wird bei jedem start() aufgerufen (auch nach "Speichern" in den Einstellungen),
    // onCreate dagegen nur einmal – daher hier neu verbinden, damit geänderte
    // Zugangsdaten sofort greifen.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handler.removeCallbacks(applyModeRunnable)
        // Geänderte Broker-Daten könnten ein bisher "fremdes" WLAN doch erreichbar machen.
        foreignNetworks.clear()
        applyMode(force = true)
        return START_STICKY
    }

    /** WLAN, über das kein Push ankommen kann; Captive Portals sind fremde Hotspots. */
    private fun offlineWifi(): Network? = wifiNetworks.entries.firstOrNull { (network, caps) ->
        network !in foreignNetworks &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
    }?.key

    private fun desiredMode(): Mode {
        val offline = offlineWifi()
        val config = AppConfig(this)
        // Nur eine URL reicht nicht: ohne Endpunkt oder bestätigte Meldung kommt kein Push an.
        val pushWorks = config.registrationUrl.isNotBlank() && config.isPushRegistrationConfirmed
        return Mode(mqtt = offline != null || !pushWorks, bindTo = offline)
    }

    // Entprellt: Ein frisch verbundenes WLAN ist kurz "unbestätigt", und kurze
    // Internet-Aussetzer sollen kein ständiges Verbinden/Trennen auslösen. Beim
    // Zurückschalten länger warten – CallController filtert Doppel-Klingeln
    // aus, eine Überlappung beider Wege schadet also nicht.
    private fun scheduleModeUpdate() {
        handler.removeCallbacks(applyModeRunnable)
        val target = desiredMode()
        if (target == current) return
        val boundNetworkGone = current.bindTo != null && current.bindTo !in wifiNetworks
        val delayMs = when {
            boundNetworkGone -> 0L
            target.bindTo != null -> ACTIVATE_DELAY_MS
            current.bindTo != null -> DEACTIVATE_DELAY_MS
            else -> 0L
        }
        handler.postDelayed(applyModeRunnable, delayMs)
    }

    private fun applyMode(force: Boolean) {
        val target = desiredMode()
        if (target == current && !force) return
        Log.i(TAG, "Modus: $current -> $target")

        mqttClient?.disconnect()
        mqttClient = null

        // Ohne Bindung schickt Android bei aktiven mobilen Daten auch Verbindungen
        // ins LAN (Broker, Kamera, Webhooks) über Mobilfunk, wo sie scheitern.
        if (target.bindTo != current.bindTo) {
            connectivityManager.bindProcessToNetwork(target.bindTo)
        }
        current = target

        if (target.mqtt) {
            connectMqtt()
        } else {
            updateNotification(getString(R.string.service_standby_push))
        }
    }

    private fun connectMqtt() {
        val config = AppConfig(this)
        if (config.mqttHost.isBlank()) {
            updateNotification(getString(R.string.service_mqtt_not_configured))
            return
        }
        updateNotification(withReason(getString(R.string.service_mqtt_connecting)))

        val boundNetwork = current.bindTo
        mqttClient = MqttClientWrapper(
            context = this,
            host = config.mqttHost,
            port = config.mqttPort,
            username = config.mqttUsername,
            password = config.mqttPassword,
            onMessage = { topic, payload ->
                Log.i(TAG, "MQTT-Nachricht auf $topic empfangen: \"$payload\"")
                onMqttMessage(payload)
            },
            onConnectionChanged = { connected ->
                updateNotification(
                    withReason(
                        getString(
                            if (connected) R.string.service_mqtt_connected
                            else R.string.service_mqtt_disconnected
                        )
                    )
                )
            },
            onConnectFailed = { reason, retryInSeconds ->
                updateNotification(
                    withReason(
                        if (retryInSeconds != null) {
                            getString(R.string.service_mqtt_failed_retry, reason, retryInSeconds.toInt())
                        } else {
                            getString(R.string.service_mqtt_gave_up, reason)
                        }
                    )
                )
            },
            // Ohne Bindung (Push nicht eingerichtet) ist MQTT der einzige Weg: nie aufgeben.
            maxAttemptsUntilFirstConnect = if (boundNetwork != null) MAX_ATTEMPTS_OFFLINE_WIFI else null,
            onGaveUp = { handler.post { onBrokerUnreachable(boundNetwork) } }
        )
        mqttClient?.connect(config.mqttTopic)
    }

    private fun onMqttMessage(payload: String) {
        val calls = appContainer.callController
        when (val message = parseMqttMessage(payload)) {
            is MqttMessage.Ring -> calls.onRing(message.id, source = RingSource.MQTT)
            is MqttMessage.Answered -> {
                // Die Meldung geht an alle auf dem Topic, auch an das Handy, das angenommen hat.
                if (message.answeredBy != null && message.answeredBy == AppConfig(this).deviceName) {
                    Log.i(TAG, "Eigene Annahme per MQTT zurückbekommen – ignoriert")
                } else {
                    calls.answeredElsewhere(message.id, message.answeredBy)
                }
            }
        }
    }

    /** Der Broker war im gebundenen WLAN nie erreichbar: kein Heimnetz, Bindung lösen. */
    private fun onBrokerUnreachable(network: Network?) {
        if (network == null || current.bindTo != network) return
        Log.i(TAG, "Broker im WLAN ohne Internet nicht erreichbar – kein Heimnetz, löse Bindung")
        foreignNetworks.add(network)
        applyMode(force = false)
        if (!current.mqtt) updateNotification(getString(R.string.service_offline_wifi_not_home))
    }

    private fun withReason(text: String): String {
        val reason = if (current.bindTo != null) getString(R.string.service_reason_offline_wifi) else "MQTT"
        return "$reason – $text"
    }

    private fun buildServiceNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID_SERVICE)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildServiceNotification(text))
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID_SERVICE,
                getString(R.string.channel_service_status),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    override fun onDestroy() {
        handler.removeCallbacks(applyModeRunnable)
        AppConfig(this).unregisterChangeListener(configListener)
        connectivityManager.unregisterNetworkCallback(wifiCallback)
        mqttClient?.disconnect()
        mqttClient = null
        if (current.bindTo != null) connectivityManager.bindProcessToNetwork(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Inhalt einer MQTT-Nachricht auf dem Klingel-Topic, siehe [parseMqttMessage]. */
    sealed interface MqttMessage {
        data class Ring(val id: String?) : MqttMessage
        data class Answered(val id: String?, val answeredBy: String?) : MqttMessage
    }

    companion object {
        /**
         * Nur {"type": "doorbell_answered", …} (von der AppDaemon-App mit "mqtt_topic") meldet die
         * Annahme auf einem anderen Handy; alles andere klingelt wie bisher – auch die alte Payload
         * "ring" und JSON ohne oder mit anderem "type".
         */
        fun parseMqttMessage(payload: String): MqttMessage {
            val json = runCatching { JSONObject(payload) }.getOrNull()
            if (json?.optString("type") == "doorbell_answered") {
                return MqttMessage.Answered(json.optStringOrNull("id"), json.optStringOrNull("answered_by"))
            }
            return MqttMessage.Ring(CallController.ringIdFromPayload(payload))
        }

        private const val TAG = "DoorbellForegroundService"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID_SERVICE = "doorbell_service"
        private const val ACTIVATE_DELAY_MS = 10_000L
        private const val DEACTIVATE_DELAY_MS = 30_000L
        /** Fehlversuche, nach denen ein WLAN ohne Internet nicht als Heimnetz gilt. */
        private const val MAX_ATTEMPTS_OFFLINE_WIFI = 3

        fun startOrStop(context: Context) {
            val intent = Intent(context, DoorbellForegroundService::class.java)
            if (!AppConfig(context).mqttFallbackEnabled) {
                context.stopService(intent)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
