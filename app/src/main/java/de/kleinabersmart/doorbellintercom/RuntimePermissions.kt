package de.kleinabersmart.doorbellintercom

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Laufzeit-Berechtigungen der App, gemeinsam für Startbildschirm und Einrichtungsassistent. */
object RuntimePermissions {

    /**
     * Noch nicht erteilte Berechtigungen: Mikrofon, ab Android 13 Benachrichtigungen und – ist
     * Auto-VPN eingerichtet – die WireGuard-Steuerung. Letztere fehlt z. B. nach einem
     * Einstellungs-Import in eine neu installierte Variante: Auto-VPN ist dann schon an, die
     * Berechtigung aber nie erfragt worden, und ohne sie bleibt der Tunnel still aus.
     */
    fun missing(context: Context): Array<String> {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (WireGuardTunnel.isAutoVpnConfigured(AppConfig(context))) {
            needed += WireGuardTunnel.PERMISSION_CONTROL_TUNNELS
        }
        return needed.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }
}
