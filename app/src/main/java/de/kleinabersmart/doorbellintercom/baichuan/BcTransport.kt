package de.kleinabersmart.doorbellintercom.baichuan

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Byte-Strom zur Kamera, über den BcConnection die Baichuan-Nachrichten schickt. Heute nur
 * TCP; Reolink-P2P (Baichuan über UDP, siehe .idea/Reolink-P2P.md) kommt als weitere
 * Implementierung dazu, ohne dass sich darüber etwas ändert.
 */
interface BcTransport : Closeable {
    /** Blockiert bis zu [timeoutMs]; wirft eine IOException, wenn die Kamera nicht erreichbar ist. */
    fun connect(timeoutMs: Int)

    val input: InputStream
    val output: OutputStream

    /** Lese-Timeout in Millisekunden, 0 = unbegrenzt. */
    fun setReadTimeout(timeoutMs: Int)

    /** Für Log und Fehlermeldungen, z. B. "192.168.0.111:9000". */
    val description: String
}

/** Baichuan direkt per TCP (Port 9000), im Heimnetz oder durch ein VPN. */
class TcpBcTransport(private val host: String, private val port: Int = BaichuanCrypto.DEFAULT_PORT) : BcTransport {
    private val socket = Socket()

    override fun connect(timeoutMs: Int) {
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        // Kleine Pakete (Talk-Audio, Acks) sofort senden statt zu sammeln.
        socket.tcpNoDelay = true
        // Der Lese-Thread wartet ohne Timeout; so merkt das System eine still abgerissene
        // Verbindung wenigstens irgendwann (siehe auch BcConnection.closeIfSilentSince).
        socket.keepAlive = true
    }

    override val input: InputStream get() = socket.getInputStream()
    override val output: OutputStream get() = socket.getOutputStream()

    override fun setReadTimeout(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
    }

    override val description: String get() = "$host:$port"

    override fun close() = socket.close()
}
