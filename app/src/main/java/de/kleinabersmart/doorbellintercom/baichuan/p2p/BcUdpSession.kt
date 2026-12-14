package de.kleinabersmart.doorbellintercom.baichuan.p2p

import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Zuverlässiger Byte-Strom über eine ausgehandelte P2P-Verbindung (siehe P2pDiscovery): Ausgehende
 * Daten werden in Data-Pakete zerlegt und bis zur Bestätigung alle 500 ms neu gesendet, eingehende
 * nach Paketnummer sortiert und lückenlos an [input] geliefert. Alle 10 ms geht ein Ack an die
 * Kamera wie bei der offiziellen App; ohne diese Acks bricht die Kamera die Verbindung ab. Jede
 * Sekunde hält ein Heartbeat die NAT-Zuordnung offen.
 *
 * Socket und Timer laufen auf eigenen Threads mit hoher Priorität, unabhängig davon, wie schnell
 * die Baichuan-Ebene liest.
 *
 * Ablauf nach Neolink (bc_protocol/connection/udpsource.rs, AGPL-3.0-or-later).
 */
internal class BcUdpSession(
    private val socket: DatagramSocket,
    val remote: InetSocketAddress,
    private val clientId: Int,
    private val cameraId: Int,
    private val inactivityTimeoutMs: Long = INACTIVITY_TIMEOUT_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {

    private val lock = Any()
    /** Eigene, noch unbestätigte Pakete nach Nummer (vorzeichenlos). */
    private val unacked = TreeMap<Long, BcUdp.Data>()
    private var nextSendId = 0L
    /** Empfangene Pakete hinter einer Lücke. */
    private val pending = TreeMap<Long, ByteArray>()
    private var nextWanted = 0L
    private val latency = AckLatency()

    private val incoming = LinkedBlockingQueue<Any>()
    private val closed = AtomicBoolean(false)
    @Volatile private var closeReason: IOException? = null
    @Volatile private var readTimeoutMs = 0
    @Volatile private var lastReceivedAt = 0L
    @Volatile private var sendFailing = false
    /**
     * Fest angelegt statt in [start] gefüllt: [close] kann von einem anderen Thread mitten in [start]
     * kommen (z. B. Abbruch des Verbindungsaufbaus), eine wachsende Liste wäre dann nicht sicher.
     */
    private val threads = listOf(
        Thread(::receiveLoop, "BcUdpReceive").apply { priority = Thread.MAX_PRIORITY; isDaemon = true },
        Thread(::timerLoop, "BcUdpTimer").apply { priority = Thread.MAX_PRIORITY; isDaemon = true }
    )
    private val started = AtomicBoolean(false)

    /** Wird einmal aufgerufen, wenn die Verbindung von selbst endet (nicht nach [close]). */
    @Volatile var onFailed: ((IOException) -> Unit)? = null

    val input: InputStream = SessionInput()
    val output: OutputStream = SessionOutput()

    /** Einmal; nach [close] ohne Wirkung (die Threads endeten ohnehin sofort). */
    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        lastReceivedAt = clock()
        threads.forEach(Thread::start)
    }

    fun setReadTimeout(timeoutMs: Int) {
        readTimeoutMs = timeoutMs
    }

    // ---- Empfangen ----

    private fun receiveLoop() {
        val buffer = ByteArray(RECEIVE_BUFFER)
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.soTimeout = SOCKET_POLL_MS
            while (!closed.get()) {
                // Bei jedem Durchlauf prüfen: Fremde oder unlesbare Pakete dürfen den Timeout nicht aufhalten.
                if (clock() - lastReceivedAt > inactivityTimeoutMs) {
                    throw IOException("P2P: seit ${inactivityTimeoutMs / 1000} s keine Daten von der Kamera")
                }
                try {
                    packet.setLength(buffer.size)
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (packet.socketAddress != remote) continue
                // Auch eine RuntimeException beim Lesen eines einzelnen Pakets verwirft nur dieses.
                val decoded = try {
                    BcUdp.decode(buffer, packet.length)
                } catch (e: Exception) {
                    Log.d(TAG, "Unlesbares Paket verworfen: ${e.message}")
                    continue
                }
                if (handle(decoded)) lastReceivedAt = clock()
            }
        } catch (e: IOException) {
            fail(e)
        }
    }

    /** Verarbeitet [packet]; true, wenn es zu dieser Verbindung gehört (zählt als Lebenszeichen). */
    internal fun handle(packet: BcUdp): Boolean = when (packet) {
        is BcUdp.Data -> (packet.connectionId == clientId).also { if (it) onData(packet) }
        is BcUdp.Ack -> (packet.connectionId == clientId).also { if (it) onAck(packet) }
        is BcUdp.Discovery -> {
            // Ohne cid/did (z. B. manche Heartbeats) gilt sie als unsere; mit fremder cid oder did nicht –
            // dann beendet auch ein Disconnect nicht diese Verbindung (z. B. ein verspäteter einer früheren).
            val ours = (P2pXml.int(packet.xml, "cid") ?: clientId) == clientId &&
                (P2pXml.int(packet.xml, "did") ?: cameraId) == cameraId
            if (ours) {
                when (P2pXml.type(packet.xml)) {
                    "D2C_DISC" -> fail(IOException("P2P: Kamera hat die Verbindung beendet"))
                    "R2C_DISC" -> fail(IOException("P2P: Reolink-Relay hat die Verbindung beendet"))
                    else -> Unit // D2C_HB u. a.
                }
            }
            ours
        }
    }

    private fun onData(data: BcUdp.Data) {
        val id = data.packetId.toLong() and MASK
        synchronized(lock) {
            if (id < nextWanted) return
            if (id == nextWanted) {
                deliver(data.payload)
                while (true) deliver(pending.remove(nextWanted) ?: break)
            } else if (pending.size < MAX_PENDING) {
                pending[id] = data.payload
            }
        }
    }

    /** Unter [lock]. */
    private fun deliver(payload: ByteArray) {
        nextWanted++
        if (payload.isNotEmpty()) incoming.put(payload)
    }

    private fun onAck(ack: BcUdp.Ack) {
        synchronized(lock) {
            if (ack.packetId != -1) {
                val upTo = ack.packetId.toLong() and MASK
                unacked.headMap(upTo, true).clear()
                ack.received.forEachIndexed { i, flag ->
                    if (flag.toInt() != 0) unacked.remove(upTo + 1 + i)
                }
            }
            latency.onAck(clock())
        }
    }

    /** Ack wie Neolink build_send_ack: lückenlos bis nextWanted − 1, danach eine Bitliste. */
    internal fun buildAck(): BcUdp.Ack = synchronized(lock) {
        if (nextWanted == 0L) return BcUdp.Ack.empty(cameraId)
        val received = if (pending.isEmpty()) ByteArray(0) else {
            // Begrenzt, damit das Ack in ein Datagramm passt.
            val size = (pending.lastKey() - nextWanted + 1).coerceAtMost(MAX_ACK_ENTRIES.toLong()).toInt()
            ByteArray(size) { i -> if (pending.containsKey(nextWanted + i)) 1 else 0 }
        }
        BcUdp.Ack(cameraId, 0, (nextWanted - 1).toInt(), latency.value, received)
    }

    // ---- Senden ----

    private fun timerLoop() {
        var nextResend = clock() + RESEND_MS
        var nextHeartbeat = clock()
        try {
            while (!closed.get()) {
                sendPacket(buildAck())
                val now = clock()
                if (now >= nextResend) {
                    nextResend = now + RESEND_MS
                    val resend = synchronized(lock) { unacked.values.toList() }
                    resend.forEach(::sendPacket)
                }
                if (now >= nextHeartbeat) {
                    nextHeartbeat = now + HEARTBEAT_MS
                    sendPacket(BcUdp.Discovery(Random.nextInt(256), P2pXml.c2dHb(clientId, cameraId)))
                }
                Thread.sleep(ACK_INTERVAL_MS)
            }
        } catch (_: InterruptedException) {
            // close()
        }
    }

    /** Zerlegt [data] in Data-Pakete, merkt sie zum Neusenden vor und schickt sie sofort. */
    internal fun sendData(data: ByteArray) {
        if (closed.get()) throw closeReason ?: IOException("P2P: Verbindung geschlossen")
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + BcUdp.MAX_DATA_PAYLOAD, data.size)
            val packet = synchronized(lock) {
                BcUdp.Data(cameraId, nextSendId.toInt(), data.copyOfRange(offset, end)).also {
                    unacked[nextSendId] = it
                    nextSendId = (nextSendId + 1) and MASK
                }
            }
            sendPacket(packet)
            offset = end
        }
    }

    private fun sendPacket(packet: BcUdp) {
        val bytes = packet.encode()
        try {
            socket.send(DatagramPacket(bytes, bytes.size, remote))
            sendFailing = false
        } catch (e: IOException) {
            // Z. B. Netzwechsel; bleibt es dabei, endet die Verbindung über den Empfangs-Timeout.
            // Nur der erste Fehler einer Serie ins Log, Acks gehen alle 10 ms raus.
            if (!closed.get() && !sendFailing) Log.d(TAG, "Senden fehlgeschlagen: ${e.message}")
            sendFailing = true
        }
    }

    // ---- Ende ----

    private fun fail(error: IOException) {
        if (!closed.compareAndSet(false, true)) return
        Log.w(TAG, "P2P-Verbindung zu $remote beendet: ${error.message}")
        closeReason = error
        incoming.put(error)
        shutdownThreads()
        onFailed?.invoke(error)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeReason = IOException("P2P: Verbindung geschlossen")
        // Der Kamera Bescheid geben, damit sie den Platz sofort freigibt.
        repeat(DISCONNECT_REPEATS) {
            sendPacketQuietly(BcUdp.Discovery(Random.nextInt(256), P2pXml.c2dDisc(clientId, cameraId)))
        }
        incoming.put(closeReason!!)
        shutdownThreads()
    }

    private fun sendPacketQuietly(packet: BcUdp) {
        val bytes = packet.encode()
        try {
            socket.send(DatagramPacket(bytes, bytes.size, remote))
        } catch (_: IOException) {
            // Beim Schließen egal.
        }
    }

    private fun shutdownThreads() {
        threads.filter { it !== Thread.currentThread() }.forEach(Thread::interrupt)
        socket.close()
    }

    private inner class SessionInput : InputStream() {
        private var current: ByteArray? = null
        private var position = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var chunk = current
            if (chunk == null || position >= chunk.size) {
                val timeout = readTimeoutMs
                val next = if (timeout > 0) {
                    incoming.poll(timeout.toLong(), TimeUnit.MILLISECONDS)
                        ?: throw SocketTimeoutException("P2P: keine Antwort in $timeout ms")
                } else {
                    incoming.take()
                }
                if (next is IOException) {
                    incoming.put(next) // Folgende Leseversuche scheitern genauso.
                    throw next
                }
                chunk = next as ByteArray
                current = chunk
                position = 0
            }
            val n = minOf(len, chunk.size - position)
            System.arraycopy(chunk, position, b, off, n)
            position += n
            return n
        }
    }

    /** Sammelt bis [flush]; BcConnection schreibt Kopf, Extension und Inhalt einzeln und flusht dann. */
    private inner class SessionOutput : OutputStream() {
        private val buffer = ByteArrayOutputStream()

        override fun write(b: Int) {
            buffer.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            buffer.write(b, off, len)
        }

        override fun flush() {
            if (buffer.size() == 0) return
            val data = buffer.toByteArray()
            buffer.reset()
            sendData(data)
        }
    }

    /**
     * Mittlerer Abstand zwischen empfangenen Acks in Mikrosekunden, jede Sekunde neu berechnet;
     * die offizielle App schickt einen solchen Wert mit (Neolink AckLatency).
     */
    private class AckLatency {
        private var lastAckAt = 0L
        private var sum = 0L
        private var count = 0
        private var windowStart = 0L
        var value = 0
            private set

        fun onAck(now: Long) {
            if (lastAckAt != 0L) {
                sum += (now - lastAckAt) * 1000
                count++
            }
            lastAckAt = now
            if (windowStart == 0L) windowStart = now
            if (now - windowStart > 1000 && count > 0) {
                value = (sum / count).toInt()
                sum = 0
                count = 0
                windowStart = now
            }
        }
    }

    companion object {
        private const val TAG = "BcUdpSession"
        private const val MASK = 0xFFFFFFFFL
        const val ACK_INTERVAL_MS = 10L
        const val RESEND_MS = 500L
        const val HEARTBEAT_MS = 1000L
        /** Wie Neolink: 10 s ohne Paket von der Kamera beenden die Verbindung. */
        const val INACTIVITY_TIMEOUT_MS = 10_000L
        private const val SOCKET_POLL_MS = 200
        private const val RECEIVE_BUFFER = 64 * 1024
        private const val MAX_PENDING = 4096
        private const val MAX_ACK_ENTRIES = BcUdp.MTU - BcUdp.ACK_HEADER
        private const val DISCONNECT_REPEATS = 3
    }
}
