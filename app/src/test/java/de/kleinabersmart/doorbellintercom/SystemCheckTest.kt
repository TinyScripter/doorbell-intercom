package de.kleinabersmart.doorbellintercom

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The configuration-dependent findings of SystemCheck: a way for rings to arrive (push or MQTT),
 * the push distributor and the registration with Home Assistant, and for the automatic VPN the
 * WireGuard app and its permission. The system checks themselves are all fine here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    shadows = [
        SettingsScreenshotTest.SystemCheckNotificationManagerShadow::class,
        SettingsScreenshotTest.SystemCheckPowerManagerShadow::class,
    ],
)
class SystemCheckTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val config get() = AppConfig(app)

    @Before
    fun setUp() {
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        SettingsScreenshotTest.SystemCheckNotificationManagerShadow.canUseFullScreenIntent = true
        SettingsScreenshotTest.SystemCheckPowerManagerShadow.ignoringBatteryOptimizations = true
        config.mqttFallbackEnabled = false
    }

    private fun titles() = SystemCheck.issues(app).map { it.title }

    @Test
    fun nothingConfigured_noRingPath_fixOpensPushSettings() {
        val issue = SystemCheck.issues(app).single()

        assertEquals(R.string.check_no_ring_path, issue.title)
        assertEquals(PushSettingsActivity::class.java.name, issue.fix(app).component?.className)
    }

    @Test
    fun mqttOnly_isEnough() {
        config.mqttFallbackEnabled = true
        config.mqttHost = "192.168.178.10"

        assertEquals(emptyList<Int>(), titles())
    }

    @Test
    fun mqttEnabledWithoutHost_noRingPath() {
        config.mqttFallbackEnabled = true

        assertEquals(listOf(R.string.check_no_ring_path), titles())
    }

    @Test
    fun push_withoutDistributor_suggestsNtfy() {
        config.registrationUrl = "https://ha.example.com/api/appdaemon/doorbell_push"

        val issue = SystemCheck.issues(app).single()

        assertEquals(R.string.check_no_distributor, issue.title)
        assertEquals("market://details?id=io.heckel.ntfy", issue.fix(app).data.toString())
        assertEquals("https://unifiedpush.org/users/distributors/", issue.fallback(app).data.toString())
    }

    @Test
    fun push_withDistributor_needsConfirmedRegistration() {
        config.registrationUrl = "https://ha.example.com/api/appdaemon/doorbell_push"
        installPushDistributor(app)

        assertEquals(listOf(R.string.check_push_not_registered), titles())

        confirmPushRegistration(app)
        assertEquals(emptyList<Int>(), titles())

        // Another device name or URL is not registered yet.
        config.deviceName = "Hallway tablet"
        assertEquals(listOf(R.string.check_push_not_registered), titles())
    }

    /** Deliberately unregistered: no permanent "not registered" finding (and no main-screen hint). */
    @Test
    fun push_unregisteredByUser_isNoFinding() {
        config.registrationUrl = "https://ha.example.com/api/appdaemon/doorbell_push"
        installPushDistributor(app)
        config.markPushUnregisteredByUser(config.registrationUrl, config.deviceName)

        // Without MQTT no ring can arrive at all: that is still reported.
        assertEquals(listOf(R.string.check_no_ring_path), titles())

        config.mqttFallbackEnabled = true
        config.mqttHost = "192.168.178.10"
        assertEquals(emptyList<Int>(), titles())

        // Another device name counts as a new setup, which registers again automatically.
        config.deviceName = "Hallway tablet"
        assertEquals(listOf(R.string.check_push_not_registered), titles())
    }

    @Test
    fun autoVpn_needsWireGuardAppThenPermission() {
        config.mqttFallbackEnabled = true
        config.mqttHost = "192.168.178.10"
        config.wireguardAutoVpn = true
        config.wireguardTunnel = "home"

        val missing = SystemCheck.issues(app).single()
        assertEquals(R.string.check_wireguard_missing, missing.title)
        assertEquals("market://details?id=com.wireguard.android", missing.fix(app).data.toString())

        installWireGuard(app)
        val permission = SystemCheck.issues(app).single()
        assertEquals(R.string.check_wireguard_permission, permission.title)
        assertEquals(ConnectionsSettingsActivity::class.java.name, permission.fix(app).component?.className)

        shadowOf(app).grantPermissions(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS)
        assertEquals(emptyList<Int>(), titles())
    }

    @Test
    fun autoVpnWithoutTunnelName_noVpnFindings() {
        config.mqttFallbackEnabled = true
        config.mqttHost = "192.168.178.10"
        config.wireguardAutoVpn = true

        assertEquals(emptyList<Int>(), titles())
    }

    @Test
    fun openFix_usesFallbackWithoutStore() {
        config.registrationUrl = "https://ha.example.com/api/appdaemon/doorbell_push"
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        // Robolectric checks for a matching activity: none for market:// here.
        shadowOf(app).checkActivities(true)
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, "https://unifiedpush.org/users/distributors/".toUri()),
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "com.android.browser"
                    name = "Browser"
                }
            },
        )

        SystemCheck.openFix(activity, SystemCheck.issues(app).single())

        assertEquals("https://unifiedpush.org/users/distributors/", shadowOf(activity).nextStartedActivity.data.toString())
    }
}
