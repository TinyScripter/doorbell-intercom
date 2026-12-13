package de.kleinabersmart.doorbellintercom.baichuan

/**
 * Alles, was für eine Baichuan-Verbindung zur Kamera nötig ist: Adresse im Heimnetz (oder über
 * VPN), Zugangsdaten und – für den Zugriff von unterwegs – die UID für Reolink-P2P.
 * Die App baut es aus AppConfig (AppConfig.cameraAccess()).
 */
data class CameraAccess(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val uid: String = "",
    val p2pEnabled: Boolean = false,
    /** Über Reolinks Relay-Server statt nur direkt; unterwegs fast immer nötig. */
    val p2pAllowRelay: Boolean = true
) {
    /** P2P ist eingeschaltet und die UID bekannt. */
    val canUseP2p: Boolean get() = p2pEnabled && uid.isNotBlank()

    /** Es gibt mindestens einen Weg zur Kamera. */
    val isConfigured: Boolean get() = host.isNotBlank() || canUseP2p

    override fun toString() = "CameraAccess(host=$host, port=$port, user=$username, uid=${uid.isNotBlank()}, p2p=$p2pEnabled, relay=$p2pAllowRelay)"
}

/** Über welchen Weg eine Verbindung zustande kam; die App zeigt das in der Statuszeile an. */
enum class CameraRoute {
    /** Direkt per TCP: im Heimnetz oder durch ein VPN. */
    LAN,
    /** Reolink-P2P, direkt zwischen Handy und Kamera (NAT-Durchstich). */
    P2P_DIRECT,
    /** Reolink-P2P über Reolinks Relay-Server (Daten AES-verschlüsselt). */
    P2P_RELAY;

    val isP2p: Boolean get() = this != LAN
}
