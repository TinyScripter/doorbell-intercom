package de.kleinabersmart.doorbellintercom

import android.util.Log
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Hauptweg fürs Klingeln über UnifiedPush, zusätzlich zu MQTT: funktioniert auch,
 * wenn der MQTT-Dienst nicht läuft (z. B. vom System beendet) oder das Handy nicht
 * im WLAN ist.
 *
 * Gesendet wird von der AppDaemon-App in Home Assistant
 * (tools/homeassistant/appdaemon/doorbell_push.py) als einfaches HTTP-POST an die
 * Endpoint-URL dieses Geräts, die PushRegistrar vorher bei ihr registriert hat.
 * Der Body ist JSON mit "type" = "doorbell_ring" bzw. "doorbell_answered" und der
 * Ring-ID "id" (fehlt bei älteren Versionen der AppDaemon-App).
 * Der Push-Verteiler (z. B. die ntfy-App) reicht ihn an diesen Dienst weiter.
 *
 * Verschlüsselung (RFC 8291): Die Bibliothek entschlüsselt selbst (PushMessage.decrypted).
 * Hat Home Assistant bei der Registrierung bestätigt, dass es verschlüsselt, werden
 * unverschlüsselte Nachrichten verworfen – die Endpoint-URL allein reicht dann nicht mehr,
 * um ein Klingeln vorzutäuschen oder per "answered" stummzuschalten.
 *
 * Achtung: notify.mobile_app aus Home Assistant reicht dafür nicht – das geht
 * an die Companion-App, nicht an diese App.
 */
class DoorbellPushService : PushService() {

    override fun onMessage(message: PushMessage, instance: String) {
        if (!message.decrypted && AppConfig(this).pushEncryptionConfirmed) {
            Log.w(TAG, "Unverschlüsselte Push-Nachricht verworfen")
            appContainer.callController.onRejectedPush()
            return
        }
        val text = String(message.content, Charsets.UTF_8)
        val data = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Push-Nachricht ist kein JSON: $text")
            return
        }
        val type = data.optString("type")
        Log.i(TAG, "Push-Nachricht empfangen (type=$type)")

        val calls = appContainer.callController
        val ringId = data.optStringOrNull("id")
        when (type) {
            // Verschlüsselt ist die ID nicht fälschbar: dann zu alte Klingeln (wieder eingespielt) verwerfen.
            "doorbell_ring" -> calls.onRing(ringId, source = RingSource.PUSH, rejectStale = message.decrypted)
            // Ein anderes Handy hat angenommen.
            "doorbell_answered" -> calls.answeredElsewhere(ringId, data.optStringOrNull("answered_by"))
        }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val config = AppConfig(this)
        config.pushEndpoint = endpoint.url
        // Fehlen bei Verteilern ohne Web-Push-Unterstützung: dann bleibt es unverschlüsselt.
        config.pushPublicKey = endpoint.pubKeySet?.pubKey.orEmpty()
        config.pushAuthSecret = endpoint.pubKeySet?.auth.orEmpty()
        // Vom Nutzer abgemeldet: der neue Endpunkt wird erst mit der nächsten Anmeldung gemeldet.
        if (config.isPushUnregisteredByUser) return
        // Kommt oft im Hintergrund an, evtl. ohne Verbindung zu Home Assistant: wiederholen.
        PushRegistrar.sendWithRetry(this)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(TAG, "Anmeldung beim Push-Verteiler fehlgeschlagen: $reason")
    }

    /**
     * Der Verteiler hat die App abgemeldet (z. B. dort entfernt). Die Bibliothek vergisst dabei den
     * Verteiler, ohne Activity lässt er sich nicht neu wählen: das holt der nächste App-Start nach
     * (PushRegistrar.start), bis dahin meldet SystemCheck die fehlende Registrierung.
     */
    override fun onUnregistered(instance: String) {
        Log.w(TAG, "Vom Push-Verteiler abgemeldet")
        AppConfig(this).pushEndpoint = ""
    }

    private companion object {
        const val TAG = "DoorbellPushService"
    }
}
