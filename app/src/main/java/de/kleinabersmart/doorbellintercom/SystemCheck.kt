package de.kleinabersmart.doorbellintercom

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import org.unifiedpush.android.connector.UnifiedPush

/**
 * Prüft Voraussetzungen, ohne die das Klingeln nicht (zuverlässig) ankommt, und kennt die
 * Einstellung, in der sich das jeweils beheben lässt (System, App-Store oder eigene
 * Einstellungsseite). Angezeigt in den Einstellungen (Karte "Einrichtung prüfen"), auf der
 * letzten Seite des Einrichtungsassistenten und als Hinweis auf dem Hauptbildschirm.
 */
object SystemCheck {

    private const val TAG = "SystemCheck"

    /** Bekanntester UnifiedPush-Verteiler; im App-Store vorgeschlagen, wenn keiner installiert ist. */
    private const val NTFY_PACKAGE = "io.heckel.ntfy"
    private const val DISTRIBUTORS_URL = "https://unifiedpush.org/users/distributors/"
    private const val WIREGUARD_INSTALL_URL = "https://www.wireguard.com/install/"

    /**
     * [fix] öffnet die passende Einstellung; fehlt sie (Hersteller-Anpassung, kein App-Store),
     * nimmt [openFix] stattdessen [fallback].
     */
    class Issue(
        @param:StringRes val title: Int,
        @param:StringRes val summary: Int,
        val fallback: (Context) -> Intent = ::appInfo,
        val fix: (Context) -> Intent,
    )

    fun issues(context: Context): List<Issue> {
        val config = AppConfig(context)
        val issues = mutableListOf<Issue>()
        issues += ringPathIssues(context, config)
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            issues += Issue(R.string.check_notifications_off, R.string.check_notifications_off_summary) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, it.packageName)
            }
        }
        // Ab Android 14 eine Sonderberechtigung, die der Nutzer (oder Play) entziehen kann:
        // ohne sie öffnet sich der Klingelbildschirm bei gesperrtem Display nicht.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
        ) {
            issues += Issue(R.string.check_full_screen_off, R.string.check_full_screen_off_summary) {
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, packageUri(it))
            }
        }
        if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
            // App-Info statt ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS: Letzteres braucht eine
            // Berechtigung, die Google Play nur wenigen App-Arten erlaubt.
            issues += Issue(R.string.check_battery_optimized, R.string.check_battery_optimized_summary) {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(it))
            }
        }
        issues += vpnIssues(context, config)
        return issues
    }

    /**
     * Wie das Klingeln aufs Handy kommt: Push (UnifiedPush über einen Verteiler wie ntfy, bei Home
     * Assistant gemeldet) oder MQTT. Fehlt beides, erfährt das Handy nie vom Klingeln.
     */
    private fun ringPathIssues(context: Context, config: AppConfig): List<Issue> {
        // Bewusst abgemeldet ("Abmelden") gilt wie kein Push: kein Dauerbefund "nicht gemeldet"
        // samt Hinweis auf dem Startbildschirm. Fehlt dann auch MQTT, bleibt "kein Klingel-Weg".
        val pushConfigured = config.registrationUrl.isNotBlank() && !config.isPushUnregisteredByUser
        val mqttConfigured = config.mqttFallbackEnabled && config.mqttHost.isNotBlank()
        if (!pushConfigured) {
            return if (mqttConfigured) {
                emptyList()
            } else {
                listOf(Issue(R.string.check_no_ring_path, R.string.check_no_ring_path_summary, ::pushSettings, ::pushSettings))
            }
        }
        if (UnifiedPush.getDistributors(context).isEmpty()) {
            return listOf(
                Issue(R.string.check_no_distributor, R.string.check_no_distributor_summary, fallback = { web(DISTRIBUTORS_URL) }) {
                    store(NTFY_PACKAGE)
                }
            )
        }
        if (!config.isPushRegistrationConfirmed) {
            return listOf(Issue(R.string.check_push_not_registered, R.string.check_push_not_registered_summary, ::pushSettings, ::pushSettings))
        }
        return emptyList()
    }

    /** Auto-VPN braucht die WireGuard-App und die Erlaubnis, sie zu steuern. */
    private fun vpnIssues(context: Context, config: AppConfig): List<Issue> {
        if (!WireGuardTunnel.isAutoVpnConfigured(config)) return emptyList()
        if (!isWireGuardInstalled(context)) {
            return listOf(
                Issue(R.string.check_wireguard_missing, R.string.check_wireguard_missing_summary, fallback = { web(WIREGUARD_INSTALL_URL) }) {
                    store(WireGuardTunnel.WIREGUARD_PACKAGE)
                }
            )
        }
        if (context.checkSelfPermission(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS) != PackageManager.PERMISSION_GRANTED) {
            // Die Seite "Weitere Verbindungen" fragt beim Öffnen nach, solange Auto-VPN an ist.
            return listOf(
                Issue(R.string.check_wireguard_permission, R.string.check_wireguard_permission_summary) {
                    Intent(it, ConnectionsSettingsActivity::class.java)
                }
            )
        }
        return emptyList()
    }

    /** Öffnet die passende Einstellung; fehlt sie, [Issue.fallback]. */
    fun openFix(context: Context, issue: Issue) {
        try {
            context.startActivity(issue.fix(context))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Einstellung nicht vorhanden, öffne Ausweichziel", e)
            try {
                context.startActivity(issue.fallback(context))
            } catch (e2: ActivityNotFoundException) {
                Log.w(TAG, "Auch das Ausweichziel fehlt", e2)
            }
        }
    }

    /** Sichtbar dank <queries> im Manifest. */
    private fun isWireGuardInstalled(context: Context): Boolean =
        try {
            context.packageManager.getPackageInfo(WireGuardTunnel.WIREGUARD_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    private fun pushSettings(context: Context) = Intent(context, PushSettingsActivity::class.java)

    /** App-Store-Eintrag; market:// öffnen Play Store und F-Droid gleichermaßen. */
    private fun store(packageName: String) = Intent(Intent.ACTION_VIEW, "market://details?id=$packageName".toUri())

    private fun web(url: String) = Intent(Intent.ACTION_VIEW, url.toUri())

    private fun appInfo(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

    private fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)
}
