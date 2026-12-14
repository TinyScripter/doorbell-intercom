package de.kleinabersmart.doorbellintercom

import android.util.Log
import androidx.activity.ComponentActivity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.lang.ref.WeakReference

/**
 * QR-Scanner der Variante "play": ML Kit Code Scanner über die Play Services. Die Kamera
 * gehört dabei den Play Services, die App braucht keine eigene Kamera-Berechtigung.
 * Gegenstück der Variante "free" liegt in src/free (gleiche Schnittstelle).
 *
 * Muss während der Initialisierung der Activity erzeugt werden (wie ein ActivityResult-Launcher).
 * Anders als ein ActivityResult-Launcher hängt das Ergebnis des Scanners an der Instanz, die ihn
 * gestartet hat: wird die Activity währenddessen neu erzeugt (Dunkelmodus, Sprache), geht es
 * deshalb an die jeweils neueste Instanz, notfalls erst, sobald sie entsteht.
 */
class QrScanner(
    private val activity: ComponentActivity,
    private val onResult: (String) -> Unit,
    private val onError: () -> Unit,
    // Nur in "free": hier gehört die Kamera den Play Services, die App fragt keine Berechtigung an.
    @Suppress("UNUSED_PARAMETER") onCameraPermissionMissing: () -> Unit = onError,
) {
    init {
        latest = WeakReference(this)
        pending?.let { deliver ->
            pending = null
            deliver(this)
        }
    }

    fun scan() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(activity, options).startScan()
            .addOnSuccessListener { barcode ->
                val payload = barcode.rawValue
                deliver { if (payload != null) it.onResult(payload) else it.onError() }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "QR-Code konnte nicht gescannt werden", e)
                deliver { it.onError() }
            }
    }

    private companion object {
        const val TAG = "QrScanner"

        /** Zuletzt erzeugte Instanz (schwach, damit keine beendete Activity festgehalten wird). */
        var latest: WeakReference<QrScanner>? = null

        /** Ergebnis, das ankam, als die alte Instanz schon zerstört und die neue noch nicht da war. */
        var pending: ((QrScanner) -> Unit)? = null

        fun deliver(action: (QrScanner) -> Unit) {
            val last = latest?.get() ?: return
            when {
                !last.activity.isDestroyed -> action(last)
                // Nur beim Neuerzeugen aufheben; eine verlassene Seite soll nicht später damit aufgehen.
                last.activity.isChangingConfigurations -> pending = action
            }
        }
    }
}
