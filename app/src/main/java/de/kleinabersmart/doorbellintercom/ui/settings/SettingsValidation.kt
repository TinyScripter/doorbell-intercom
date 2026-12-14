package de.kleinabersmart.doorbellintercom.ui.settings

import androidx.annotation.StringRes
import de.kleinabersmart.doorbellintercom.R
import java.net.URI
import java.net.URISyntaxException

/**
 * Prüfung der Eingabefelder: liefert den Fehlertext, der unter dem Feld erscheint, oder null.
 * Leere Felder gelten nie als Fehler (leer = Standardwert bzw. Funktion nicht genutzt).
 */
object SettingsValidation {

    val PORT_RANGE = 1..65535

    /** Ziffern sind durch das Feld schon sichergestellt; geprüft wird nur der Bereich. */
    @StringRes
    fun portError(text: String): Int? {
        if (text.isBlank()) return null
        val port = text.trim().toIntOrNull()
        return if (port != null && port in PORT_RANGE) null else R.string.error_port_range
    }

    /**
     * Wert für die Einstellungen: leer = [default], ungültig = [current] (bleibt, wie er war; der
     * Fehler steht ja unter dem Feld), sonst der eingegebene Port.
     */
    fun parsePort(text: String, default: Int, current: Int): Int {
        if (text.isBlank()) return default
        if (portError(text) != null) return current
        return text.trim().toInt()
    }

    /**
     * Nur IP-Adresse oder Hostname: kein Schema (http://), kein Port und kein Pfad, keine
     * Leerzeichen. IPv6-Adressen (mehrere Doppelpunkte) sind erlaubt.
     */
    @StringRes
    fun hostError(text: String): Int? {
        val host = text.trim()
        if (host.isEmpty()) return null
        val invalid = "://" in host ||
            host.any { it == '/' || it == '@' || it.isWhitespace() } ||
            host.count { it == ':' } == 1
        return if (invalid) R.string.error_host_invalid else null
    }

    /** Vollständige http(s)-Adresse mit Host, wie sie der HTTP-Aufruf braucht. */
    @StringRes
    fun urlError(text: String): Int? {
        val url = text.trim()
        if (url.isEmpty()) return null
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return R.string.error_url_invalid
        }
        val scheme = uri.scheme?.lowercase()
        return if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) null else R.string.error_url_invalid
    }
}
