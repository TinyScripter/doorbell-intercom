package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Ein Eintrag im Klingel-Protokoll (AppConfig.ringLogEntries): der Text wie bisher (Zeitpunkt,
 * Weg, Ergebnis) und optional der Dateiname des Standbilds, das beim Klingeln aufgenommen wurde
 * (siehe [RingSnapshotStore]). Der Name steht schon fest, bevor das Bild geladen ist; fehlt die
 * Datei (Kamera nicht erreichbar), gibt es zu diesem Eintrag eben kein Bild.
 */
data class RingLogEntry(val text: String, val image: String? = null) {

    companion object {
        private const val KEY_TEXT = "text"
        private const val KEY_IMAGE = "image"

        fun encode(entries: List<RingLogEntry>): String {
            val array = JSONArray()
            for (entry in entries) {
                val obj = JSONObject().put(KEY_TEXT, entry.text)
                if (entry.image != null) obj.put(KEY_IMAGE, entry.image)
                array.put(obj)
            }
            return array.toString()
        }

        /**
         * Liest beide Formate: das JSON-Array von [encode] und das frühere Format (bis 1.0.2),
         * eine Textzeile pro Eintrag ohne Bild. Die Zeilen beginnen mit dem Zeitstempel, nie mit "[".
         */
        fun decode(raw: String?): List<RingLogEntry> {
            if (raw.isNullOrBlank()) return emptyList()
            if (!raw.startsWith("[")) {
                return raw.split("\n").filter { it.isNotBlank() }.map { RingLogEntry(it) }
            }
            return runCatching {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { index ->
                    val obj = array.optJSONObject(index) ?: return@mapNotNull null
                    RingLogEntry(obj.optString(KEY_TEXT), obj.optStringOrNull(KEY_IMAGE))
                }
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * Ablage der Standbilder zum Klingel-Protokoll. Liegt in noBackupFilesDir: Bilder von Besuchern
 * gehören weder ins Android-Backup noch in den Einstellungs-Export. Die Bilder rotieren mit den
 * Einträgen (AppConfig.appendRingLogEntry löscht das Bild eines herausfallenden Eintrags).
 */
object RingSnapshotStore {

    private const val TAG = "RingSnapshotStore"
    private const val DIR = "ring_snapshots"
    private const val JPEG_QUALITY = 85
    private const val TEMP_SUFFIX = ".tmp"
    /** Älter ist eine Temp-Datei ein Rest (z. B. Absturz während [save]), jünger wird sie evtl. noch geschrieben. */
    private const val TEMP_MAX_AGE_MS = 5 * 60 * 1000L

    /** Dateiname des Bilds zu einem Klingeln um [rangAt] (System.currentTimeMillis). */
    fun fileNameFor(rangAt: Long): String = "ring_$rangAt.jpg"

    /** Die Bilddatei zu [name], oder null, wenn sie (noch) nicht existiert oder der Name ungültig ist. */
    fun existingFile(context: Context, name: String): File? =
        fileOrNull(context, name)?.takeIf { it.isFile }

    /**
     * Speichert [bitmap] als JPEG unter [name]. Erst in eine temporäre Datei, dann umbenannt, damit
     * das Protokoll nie ein halb geschriebenes Bild liest. Blockiert, nur aus einem Hintergrund-Thread.
     */
    fun save(context: Context, name: String, bitmap: Bitmap): Boolean {
        val target = fileOrNull(context, name) ?: return false
        val temp = File(target.parentFile, name + TEMP_SUFFIX)
        return try {
            target.parentFile?.mkdirs()
            FileOutputStream(temp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            temp.renameTo(target).also { if (!it) temp.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "Standbild nicht gespeichert: ${e.message}")
            temp.delete()
            false
        }
    }

    fun delete(context: Context, name: String) {
        fileOrNull(context, name)?.delete()
    }

    fun deleteAll(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    /**
     * Löscht alle Bilder, auf die kein Eintrag mehr verweist. Fängt seltene Reste ab, z. B. wenn ein
     * Eintrag schon herausgefallen war, bevor sein Bild fertig geladen war. Temp-Dateien, die [save]
     * vielleicht gerade schreibt, bleiben; erst ältere gelten als Rest.
     */
    fun deleteUnreferenced(context: Context, referenced: Set<String>, now: Long = System.currentTimeMillis()) {
        dir(context).listFiles()?.forEach { file ->
            val inProgress = file.name.endsWith(TEMP_SUFFIX) && now - file.lastModified() < TEMP_MAX_AGE_MS
            if (file.name !in referenced && !inProgress) file.delete()
        }
    }

    private fun dir(context: Context) = File(context.noBackupFilesDir, DIR)

    /** Nur einfache Dateinamen, damit ein manipulierter Eintrag nicht aus dem Ordner herausführt. */
    private fun fileOrNull(context: Context, name: String): File? =
        if (name.isBlank() || name != File(name).name || name.startsWith(".")) null else File(dir(context), name)
}
