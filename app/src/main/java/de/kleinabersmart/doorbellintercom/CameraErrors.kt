package de.kleinabersmart.doorbellintercom

import android.content.Context
import de.kleinabersmart.doorbellintercom.baichuan.BaichuanAuthError
import de.kleinabersmart.doorbellintercom.baichuan.p2p.P2pException

/** Verständliche Statustexte für Fehler beim Verbindungsaufbau zur Kamera (Heimnetz oder P2P). */
object CameraErrors {

    fun message(context: Context, error: Throwable): String = when {
        error is BaichuanAuthError -> context.getString(R.string.status_baichuan_auth_failed)
        error is P2pException -> context.getString(
            when (error.reason) {
                P2pException.Reason.SERVERS_UNREACHABLE -> R.string.status_p2p_servers_unreachable
                P2pException.Reason.CAMERA_NOT_REGISTERED -> R.string.status_p2p_camera_not_registered
                P2pException.Reason.CONNECT_FAILED -> R.string.status_p2p_connect_failed
            }
        )
        else -> context.getString(R.string.status_baichuan_failed, error.message ?: error.javaClass.simpleName)
    }
}
