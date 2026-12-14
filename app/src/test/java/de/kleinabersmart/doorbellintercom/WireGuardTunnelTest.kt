package de.kleinabersmart.doorbellintercom

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Notbremse-Alarm des Tunnels: trennt nur, wenn ihn in diesem Prozess niemand mehr braucht. */
@RunWith(RobolectricTestRunner::class)
class WireGuardTunnelTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppConfig(context).apply {
            wireguardAutoVpn = true
            wireguardTunnel = "wg0"
            // Ohne Kamera-Host kehrt prepare gleich nach dem Eintragen des Besitzers zurück.
            cameraHost = ""
        }
    }

    private fun downBroadcasts() =
        shadowOf(context as Application).broadcastIntents.count { it.action == ACTION_TUNNEL_DOWN }

    private fun fireSafetyAlarm() =
        CallActionReceiver().onReceive(context, Intent(CallActionReceiver.ACTION_VPN_SAFETY_DISCONNECT))

    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java))

    @Test
    fun safetyAlarm_whileStillInUse_isPostponed_andReleaseDisconnects() {
        val owner = Any()
        runBlocking { WireGuardTunnel.prepare(context, owner) {} }

        fireSafetyAlarm()

        assertEquals(0, downBroadcasts())
        assertNotNull(alarms.nextScheduledAlarm)

        // Der Tunnel gilt danach als von der App aufgebaut: das Freigeben trennt ihn und löscht den Alarm.
        WireGuardTunnel.release(context, owner)
        assertEquals(1, downBroadcasts())
        assertNull(alarms.nextScheduledAlarm)
    }

    @Test
    fun safetyAlarm_withoutOwners_disconnects() {
        fireSafetyAlarm()

        assertEquals(1, downBroadcasts())
    }

    private companion object {
        const val ACTION_TUNNEL_DOWN = "com.wireguard.android.action.SET_TUNNEL_DOWN"
    }
}
