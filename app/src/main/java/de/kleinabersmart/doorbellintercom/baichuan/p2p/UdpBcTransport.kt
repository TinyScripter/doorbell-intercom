package de.kleinabersmart.doorbellintercom.baichuan.p2p

import de.kleinabersmart.doorbellintercom.baichuan.BcTransport
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress

/**
 * Baichuan über Reolink-P2P: [connect] baut die Verbindung über die Reolink-Server auf
 * (P2pDiscovery), danach trägt BcUdpSession den Byte-Strom. Für BcConnection sieht das aus wie TCP.
 */
class UdpBcTransport internal constructor(
    private val uid: String,
    private val allowRelay: Boolean,
    private val servers: List<InetSocketAddress>?
) : BcTransport {

    constructor(uid: String, allowRelay: Boolean) : this(uid, allowRelay, null)

    private var discovery: P2pDiscovery? = null
    private var session: BcUdpSession? = null
    @Volatile private var closed = false

    /** Nach [connect]: direkt (map) oder über Reolinks Relay. */
    var mode: P2pMode? = null
        private set

    override fun connect(timeoutMs: Int) {
        val starting = P2pDiscovery(uid, allowRelay, servers)
        synchronized(this) {
            if (closed) throw IOException("P2P: abgebrochen")
            discovery = starting
        }
        val result = starting.connect(timeoutMs.toLong())
        val connected = BcUdpSession(result.socket, result.remote, result.clientId, result.cameraId)
        synchronized(this) {
            if (closed) {
                // Verbindung stand schon: der Kamera Bescheid geben (C2D_DISC), statt sie warten zu lassen.
                connected.close()
                throw IOException("P2P: abgebrochen")
            }
            session = connected
            mode = result.mode
        }
        connected.start()
    }

    private fun requireSession() = session ?: throw IOException("P2P: nicht verbunden")

    override val input: InputStream get() = requireSession().input
    override val output: OutputStream get() = requireSession().output

    override fun setReadTimeout(timeoutMs: Int) {
        session?.setReadTimeout(timeoutMs)
    }

    override val description: String
        get() = when (mode) {
            P2pMode.MAP -> "P2P direkt ${session?.remote}"
            P2pMode.RELAY -> "P2P-Relay ${session?.remote}"
            null -> "P2P"
        }

    /** Auch während [connect]: bricht dann den Verbindungsaufbau ab. */
    override fun close() {
        val (running, current) = synchronized(this) {
            closed = true
            discovery to session
        }
        running?.cancel()
        current?.close()
    }
}
