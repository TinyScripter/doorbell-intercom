package de.kleinabersmart.doorbellintercom

import androidx.activity.ComponentActivity
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * QR-Scanner der Variante "free": zxing-android-embedded, ganz ohne Play Services. Die
 * Bibliothek bringt die Kamera-Berechtigung mit und fragt sie vor dem Scan selbst an.
 * Gegenstück der Variante "play" liegt in src/play (gleiche Schnittstelle).
 *
 * Muss während der Initialisierung der Activity erzeugt werden (wie ein ActivityResult-Launcher).
 * Damit setOrientationLocked(false) greift, gibt src/free/AndroidManifest.xml der CaptureActivity
 * "fullSensor" statt des festen Querformats der Bibliothek.
 */
class QrScanner(
    activity: ComponentActivity,
    private val onResult: (String) -> Unit,
    private val onError: () -> Unit,
    private val onCameraPermissionMissing: () -> Unit = onError,
) {
    private val launcher = activity.registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        when {
            contents != null -> onResult(contents)
            // Kamera-Berechtigung verweigert: statt des leeren Dialogs der Bibliothek eine eigene Meldung.
            result.originalIntent?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true ->
                onCameraPermissionMissing()
            // Sonst hat der Nutzer den Scan abgebrochen – kein Fehler.
        }
    }

    fun scan() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setOrientationLocked(false)
            .setBeepEnabled(false)
            .setPrompt("")
            .addExtra(Intents.Scan.SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false)
        try {
            launcher.launch(options)
        } catch (_: Exception) {
            onError()
        }
    }
}
