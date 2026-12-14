package de.kleinabersmart.doorbellintercom

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Löst den Türöffner über einen einfachen HTTP-POST an eine frei
 * konfigurierbare Webhook-URL aus (z. B. eine Home-Assistant-Webhook-
 * Automation). Läuft im prozessweiten appScope (AppContainer), damit die Tür
 * auch aufgeht, wenn der Bildschirm direkt danach schließt ("Tür öffnen und
 * auflegen", Knopf in der Benachrichtigung); das Ergebnis kommt auf dem
 * Main-Thread.
 */
object DoorOpenClient {

    fun trigger(context: Context, url: String, onResult: (success: Boolean, message: String) -> Unit) {
        val appContext = context.applicationContext
        appContext.appContainer.appScope.launch {
            val (success, message) = post(appContext, url)
            withContext(Dispatchers.Main) { onResult(success, message) }
        }
    }

    private fun post(context: Context, url: String): Pair<Boolean, String> =
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                val code = connection.responseCode
                val success = code in 200..299
                success to if (success) {
                    context.getString(R.string.status_door_opened)
                } else {
                    context.getString(R.string.status_door_open_http_error, code)
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            false to context.getString(R.string.status_door_open_failed, e.message)
        }
}
