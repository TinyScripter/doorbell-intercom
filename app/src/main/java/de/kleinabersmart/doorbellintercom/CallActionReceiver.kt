package de.kleinabersmart.doorbellintercom

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Buttons und Wegwischen der Klingel-Benachrichtigung sowie "Auflegen" in der Benachrichtigung
 * zum laufenden Gespräch (siehe IncomingCallNotifier und CallController); außerdem der
 * Notbremse-Alarm des VPN-Tunnels (siehe WireGuardTunnel), damit kein weiterer Empfänger nötig ist.
 */
class CallActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_DECLINE -> context.appContainer.callController.decline(RingSource.NOTIFICATION)
            // Wegwischen oder System-Timeout; was davon, entscheidet der Controller.
            ACTION_DISMISS -> context.appContainer.callController.onRingNotificationDismissed()
            ACTION_OPEN_DOOR -> openDoor(context)
            ACTION_HANG_UP -> {
                context.appContainer.callController.hangUp()
                // Auch wenn das Gespräch schon vorbei war (z. B. Prozess inzwischen neu gestartet).
                IncomingCallNotifier.cancelOngoing(context)
            }
            ACTION_VPN_SAFETY_DISCONNECT -> WireGuardTunnel.onSafetyAlarm(context.applicationContext, intent)
        }
    }

    private fun openDoor(context: Context) {
        val appContext = context.applicationContext
        appContext.appContainer.callController.doorOpened(RingSource.NOTIFICATION)
        val url = AppConfig(appContext).doorOpenUrl
        if (url.isBlank()) return
        // Hält den Prozess am Leben, bis der Webhook geantwortet hat.
        val pendingResult = goAsync()
        DoorOpenClient.trigger(appContext, url) { _, message ->
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
            pendingResult.finish()
        }
    }

    companion object {
        const val ACTION_DECLINE = "de.kleinabersmart.doorbellintercom.action.DECLINE"
        const val ACTION_DISMISS = "de.kleinabersmart.doorbellintercom.action.DISMISS"
        const val ACTION_OPEN_DOOR = "de.kleinabersmart.doorbellintercom.action.OPEN_DOOR"
        const val ACTION_HANG_UP = "de.kleinabersmart.doorbellintercom.action.HANG_UP"
        const val ACTION_VPN_SAFETY_DISCONNECT = "de.kleinabersmart.doorbellintercom.action.VPN_SAFETY_DISCONNECT"

        fun pendingIntent(context: Context, action: String): PendingIntent =
            PendingIntent.getBroadcast(
                context, 0, Intent(context, CallActionReceiver::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
    }
}
