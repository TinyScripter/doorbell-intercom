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
     * Host zum Speichern: ohne Leerzeichen am Rand und IPv6 ohne eckige Klammern – die setzt
     * AppConfig.urlHost erst beim Bau einer URL; für Sockets stören sie.
     */
    fun normalizeHost(text: String): String = text.trim().removeSurrounding("[", "]")

    /** Wie [parsePort]: leer bleibt leer, ungültig = [current], sonst der normalisierte Host. */
    fun parseHost(text: String, current: String): String {
        if (text.isBlank()) return ""
        if (hostError(text) != null) return current
        return normalizeHost(text)
    }

    /** Wie [parsePort]: leer bleibt leer, ungültig = [current], sonst die Adresse ohne Leerzeichen am Rand. */
    fun parseUrl(text: String, current: String): String {
        if (text.isBlank()) return ""
        if (urlError(text) != null) return current
        return text.trim()
    }

    /**
     * Nur IP-Adresse oder Hostname: kein Schema (http://), kein Port und kein Pfad, keine
     * Leerzeichen. IPv6-Adressen (mehrere Doppelpunkte, auch in eckigen Klammern) sind erlaubt,
     * aber kein Port hinter der Klammer ("[fe80::1]:9000").
     */
    @StringRes
    fun hostError(text: String): Int? {
        val host = text.trim()
        if (host.isEmpty()) return null
        val bracketed = host.startsWith('[') && host.endsWith(']')
        val bare = if (bracketed) host.substring(1, host.length - 1) else host
        val invalid = "://" in host ||
            bare.isEmpty() ||
            bare.any { it == '/' || it == '@' || it == '[' || it == ']' || it.isWhitespace() } ||
            bare.count { it == ':' } == 1 ||
            // Klammern nur um IPv6-Adressen.
            (bracketed && ':' !in bare)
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
        // uri.host ist bei Hostnamen mit Unterstrich (home_assistant) null, obwohl der Aufruf
        // funktioniert; dann zählt, dass überhaupt ein Host (Authority ohne Port) dasteht.
        val host = uri.host ?: uri.rawAuthority?.substringAfterLast('@')?.substringBefore(':')
        return if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) null else R.string.error_url_invalid
    }
}
