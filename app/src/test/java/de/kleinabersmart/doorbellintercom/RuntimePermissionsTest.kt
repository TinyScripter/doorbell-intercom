package de.kleinabersmart.doorbellintercom

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Which runtime permissions the start screen and the setup assistant ask for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RuntimePermissionsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun freshInstall_microphoneAndNotifications() {
        assertArrayEquals(
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
            RuntimePermissions.missing(app),
        )
    }

    @Test
    fun autoVpnConfigured_alsoWireGuard() {
        AppConfig(app).apply {
            wireguardAutoVpn = true
            wireguardTunnel = "home"
        }

        assertEquals(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS, RuntimePermissions.missing(app).last())
    }

    @Test
    fun granted_notAskedAgain() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS), RuntimePermissions.missing(app))
    }
}
