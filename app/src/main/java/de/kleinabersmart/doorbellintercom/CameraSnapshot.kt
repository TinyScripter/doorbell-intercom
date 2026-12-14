package de.kleinabersmart.doorbellintercom

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanSnapshot
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import de.kleinabersmart.doorbellintercom.baichuan.CameraAccess
import java.net.HttpURLConnection
import java.net.URL

/**
 * Holt ein Standbild der Kamera – für das Vorschaubild in der Klingel-Benachrichtigung. Über die
 * Reolink-HTTP-API (cmd=Snap, HTTP muss in der Kamera aktiviert sein) oder über die gemeinsame
 * Baichuan-Verbindung: wenn das Live-Bild über Baichuan läuft und als Ausweg von unterwegs über
 * Reolink-P2P. Blockiert, daher nur aus einem Hintergrund-Thread aufrufen.
 */
object CameraSnapshot {

    private const val TAG = "CameraSnapshot"
    private const val TIMEOUT_MS = 3000
    /** Je Nachricht; über P2P etwas großzügiger. */
    private const val BAICHUAN_TIMEOUT_MS = 5000L

    /** Breite, auf die das Bild höchstens verkleinert wird; mehr zeigt eine Benachrichtigung nicht an. */
    private const val MAX_WIDTH = 1024

    fun fetch(config: AppConfig): Bitmap? {
        val access = config.cameraAccess()
        if (!access.isConfigured) return null
        if (config.baichuanVideo || config.cameraHost.isBlank()) return fetchBaichuan(access)
        return fetchHttp(config.cameraHost, config.cameraUsername, config.cameraPassword)
            ?: if (access.canUseP2p) fetchBaichuan(access) else null
    }

    private fun fetchBaichuan(access: CameraAccess): Bitmap? = try {
        BcConnectionPool.acquire(access)
            .use { lease -> decodeScaled(BaichuanSnapshot.fetch(lease.connection, timeoutMs = BAICHUAN_TIMEOUT_MS)) }
            .also { if (it == null) Log.w(TAG, "Standbild: Baichuan-Antwort ist kein Bild") }
    } catch (e: Exception) {
        Log.w(TAG, "Standbild über Baichuan nicht abrufbar: ${e.message}")
        null
    }

    /** Über die Reolink-HTTP-API; auch für den Verbindungstest mit noch nicht gespeicherten Werten. */
    fun fetchHttp(host: String, username: String, password: String): Bitmap? {
        val url = Uri.Builder()
            .scheme("http")
            .encodedAuthority(AppConfig.urlHost(host))
            .path("cgi-bin/api.cgi")
            .appendQueryParameter("cmd", "Snap")
            .appendQueryParameter("channel", "0")
            // Zufallswert gegen zwischengespeicherte Bilder
            .appendQueryParameter("rs", System.currentTimeMillis().toString())
            .appendQueryParameter("user", username)
            .appendQueryParameter("password", password)
            .build()
            .toString()
        return try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            try {
                val code = connection.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Standbild: HTTP $code")
                    return null
                }
                // Bei falschen Zugangsdaten antwortet die Kamera mit HTTP 200 und JSON – das dekodiert zu null.
                val bytes = connection.inputStream.use { it.readBytes() }
                val bitmap = decodeScaled(bytes)
                if (bitmap == null) Log.w(TAG, "Standbild: Antwort ist kein Bild")
                bitmap
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Standbild nicht abrufbar: ${e.message}")
            null
        }
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= MAX_WIDTH) sampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize })
    }
}
