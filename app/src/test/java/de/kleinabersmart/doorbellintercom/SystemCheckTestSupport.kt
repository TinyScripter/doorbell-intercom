package de.kleinabersmart.doorbellintercom

import android.app.Application
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.robolectric.Shadows.shadowOf

/** Package of the fake UnifiedPush distributor ([installPushDistributor]). */
internal const val TEST_DISTRIBUTOR_PACKAGE = "io.heckel.ntfy"

private const val ACTION_UNIFIEDPUSH_REGISTER = "org.unifiedpush.android.distributor.REGISTER"

private fun installPackage(app: Application, packageName: String) {
    shadowOf(app.packageManager).installPackage(
        PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply { this.packageName = packageName }
        }
    )
}

/** A distributor app as UnifiedPush.getDistributors finds it (receiver for REGISTER). */
internal fun installPushDistributor(app: Application) {
    installPackage(app, TEST_DISTRIBUTOR_PACKAGE)
    val component = ComponentName(TEST_DISTRIBUTOR_PACKAGE, "$TEST_DISTRIBUTOR_PACKAGE.RegisterReceiver")
    val packageManager = shadowOf(app.packageManager)
    packageManager.addOrUpdateReceiver(
        ActivityInfo().apply {
            packageName = component.packageName
            name = component.className
            exported = true
            enabled = true
            applicationInfo = ApplicationInfo().apply { packageName = component.packageName }
        }
    )
    packageManager.addIntentFilterForReceiver(component, IntentFilter(ACTION_UNIFIEDPUSH_REGISTER))
}

internal fun installWireGuard(app: Application) = installPackage(app, WireGuardTunnel.WIREGUARD_PACKAGE)

/** Push endpoint known and confirmed by Home Assistant for the current settings. */
internal fun confirmPushRegistration(app: Application) {
    AppConfig(app).apply {
        pushEndpoint = "https://ntfy.example.com/upTest"
        confirmedPushRegistration = currentPushRegistration()
    }
}

/**
 * Makes the configuration-dependent checks of SystemCheck pass for whatever is configured (push
 * distributor, registration, WireGuard app and permission), so tests only see the system ones.
 * Call after the settings are seeded (the confirmed registration depends on them).
 */
internal fun satisfyConfigChecks(app: Application) {
    installPushDistributor(app)
    confirmPushRegistration(app)
    installWireGuard(app)
    shadowOf(app).grantPermissions(WireGuardTunnel.PERMISSION_CONTROL_TUNNELS)
}
