package de.kleinabersmart.doorbellintercom.baichuan.p2p

import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/** Wie eine P2P-Verbindung zustande kam: direkt (NAT-Durchstich) oder über Reolinks Relay-Server. */
enum class P2pMode { MAP, RELAY }

/** Warum der P2P-Verbindungsaufbau scheiterte; die App zeigt dazu jeweils einen eigenen Text. */
class P2pException(val reason: Reason, message: String) : IOException(message) {
    enum class Reason {
        /** Kein Reolink-Server erreichbar (kein Internet, DNS, Firewall). */
        SERVERS_UNREACHABLE,
        /** Reolink kennt die UID nicht oder die Kamera ist dort nicht angemeldet (offline). */
        CAMERA_NOT_REGISTERED,
        /** Angemeldet, aber weder direkt noch (falls erlaubt) über das Relay kam eine Verbindung zustande. */
        CONNECT_FAILED
    }
}

/**
 * Baut eine P2P-Verbindung zur Kamera mit der UID [uid] auf, so wie die offizielle App:
 * 1. UID bei den Reolink-Servern (p2p*.reolink.com, UDP 9999) nachschlagen → Register- und Relay-Server.
 * 2. Beim Register-Server anmelden (C2R_C) → Sitzungs-ID und Adressen der Kamera.
 * 3. Gleichzeitig direkt ("map", Kamera meldet sich mit D2C_T) und – falls [allowRelay] – über das
 *    Relay (C2D_T) verbinden; der erste Erfolg gewinnt.
 * 4. Dem Register-Server bestätigen (C2R_CFM, im Hintergrund).
 *
 * Nur IPv4 wie Neolink. Server-Namen werden auf IPv4 aufgelöst; liefert ein IPv6-only-Netz mit
 * DNS64 nur synthetische Adressen (64:ff9b::/96), wird die IPv4-Adresse daraus gewonnen. Gesendet
 * wird über den Dual-Stack-Socket, im Mobilfunk also über 464XLAT.
 *
 * Ablauf und Nachrichten nach Neolink (bc_protocol/connection/discovery.rs, AGPL-3.0-or-later).
 * Blockiert; nicht auf dem Main-Thread aufrufen.
 */
internal class P2pDiscovery(
    private val uid: String,
    private val allowRelay: Boolean,
    private val servers: List<InetSocketAddress>? = null,
    private val hostNames: List<String> = P2P_HOSTS,
    private val lookupPort: Int = LOOKUP_PORT
) {
    class Result(
        val socket: DatagramSocket,
        val remote: InetSocketAddress,
        val clientId: Int,
        val cameraId: Int,
        val mode: P2pMode
    )

    private class Registration(
        val register: InetSocketAddress,
        val clientId: Int,
        val sid: Int,
        val dmap: InetSocketAddress?,
        val relay: InetSocketAddress?
    )

    private class Waiter(val match: (BcUdp.Discovery, InetSocketAddress) -> Any?) {
        val results = LinkedBlockingQueue<Any>()
    }

    private lateinit var socket: DatagramSocket
    private val waiters = CopyOnWriteArrayList<Waiter>()
    private val receiving = AtomicBoolean(false)
    private var receiver: Thread? = null
    /** Von [cancel] gesetzt; alle Warteschleifen prüfen es. */
    private val cancelled = AtomicBoolean(false)

    /**
     * Bricht einen laufenden [connect] ab (z. B. weil das Heimnetz schneller war); [connect] wirft
     * dann eine IOException, ohne die Kamera über Reolink zu kontaktieren.
     */
    fun cancel() {
        cancelled.set(true)
    }

    /** Wirft [P2pException] (oder eine andere IOException bei Socket-Fehlern) nach höchstens [timeoutMs]. */
    fun connect(timeoutMs: Long): Result {
        val deadline = now() + timeoutMs
        socket = bindSocket()
        receiving.set(true)
        receiver = Thread(::receiveLoop, "P2pDiscovery").apply { isDaemon = true; start() }
        var success = false
        try {
            val result = run(deadline)
            success = true
            return result
        } finally {
            stopReceiver()
            if (!success) socket.close()
        }
    }

    private fun run(deadline: Long): Result {
        val started = now()
        val lookups = lookup(deadline)
        Log.d(TAG, "UID nachgeschlagen nach ${now() - started} ms (${lookups.size} Register-Server)")
        var lastError: P2pException? = null
        var attempt = 0
        // Reolink aktualisiert die Anmeldung erst bei Bedarf; die ersten Versuche können scheitern.
        while (now() < deadline) {
            checkCancelled()
            val (register, relay) = lookups[attempt++ % lookups.size]
            val registration = try {
                register(register, relay, deadline)
            } catch (e: P2pException) {
                lastError = e
                Log.d(TAG, "Anmeldung gescheitert: ${e.message}")
                sleep(minOf(REGISTER_RETRY_MS, remaining(deadline)))
                continue
            }
            Log.d(TAG, "Angemeldet nach ${now() - started} ms (dmap=${registration.dmap != null}, relay=${registration.relay != null})")
            checkCancelled()
            val result = establish(registration, deadline)
            Log.i(TAG, "P2P-Verbindung (${result.mode}) nach ${now() - started} ms über ${result.remote}")
            confirmInBackground(registration, result)
            return result
        }
        throw lastError ?: P2pException(P2pException.Reason.CAMERA_NOT_REGISTERED, "P2P: Anmeldung bei Reolink nicht möglich")
    }

    // ---- 1. UID nachschlagen ----

    /** (Register, Relay) der antwortenden Server, der schnellste zuerst; wirft, wenn keiner antwortet. */
    private fun lookup(deadline: Long): List<Pair<InetSocketAddress, InetSocketAddress>> {
        val addresses = servers ?: resolveServers(deadline)
        if (addresses.isEmpty()) throw P2pException(P2pException.Reason.SERVERS_UNREACHABLE, "P2P: Reolink-Server nicht auflösbar (Internet?)")
        val found = mutableListOf<Pair<InetSocketAddress, InetSocketAddress>>()
        val seen = mutableSetOf<InetSocketAddress>()
        val waiter = addWaiter { packet, _ ->
            if (P2pXml.type(packet.xml) != "M2C_Q_R") return@addWaiter null
            val register = P2pXml.address(packet.xml, "reg") ?: return@addWaiter null
            val relay = P2pXml.address(packet.xml, "relay") ?: return@addWaiter null
            register to relay
        }
        val requests = addresses.map { BcUdp.Discovery(newTid(), P2pXml.c2mQ(uid)) to it }
        try {
            val lookupDeadline = minOf(deadline, now() + LOOKUP_TIMEOUT_MS)
            while (now() < lookupDeadline && !cancelled.get()) {
                requests.forEach { (packet, address) -> send(packet, address) }
                val first = waiter.results.poll(minOf(RESEND_MS, remaining(lookupDeadline)), TimeUnit.MILLISECONDS)
                if (first != null) {
                    @Suppress("UNCHECKED_CAST")
                    val pair = first as Pair<InetSocketAddress, InetSocketAddress>
                    if (seen.add(pair.first)) found.add(pair)
                    // Kurz weitere Antworten sammeln; sie dienen als Ausweichserver.
                    while (true) {
                        @Suppress("UNCHECKED_CAST")
                        val more = waiter.results.poll(LOOKUP_EXTRA_WAIT_MS, TimeUnit.MILLISECONDS)
                            as Pair<InetSocketAddress, InetSocketAddress>? ?: break
                        if (seen.add(more.first)) found.add(more)
                    }
                    return found
                }
            }
        } finally {
            removeWaiter(waiter)
        }
        checkCancelled()
        throw P2pException(P2pException.Reason.SERVERS_UNREACHABLE, "P2P: kein Reolink-Server antwortet")
    }

    private fun resolveServers(deadline: Long): List<InetSocketAddress> {
        val pool = Executors.newFixedThreadPool(hostNames.size.coerceIn(1, 12))
        try {
            val futures = hostNames.map { host -> pool.submit<List<InetSocketAddress>> {
                try {
                    InetAddress.getAllByName(host).mapNotNull(::toIpv4).distinct().map { InetSocketAddress(it, lookupPort) }
                } catch (_: IOException) {
                    emptyList()
                }
            } }
            val waitUntil = minOf(deadline, now() + RESOLVE_TIMEOUT_MS)
            return futures.flatMap { future ->
                try {
                    future.get(remaining(waitUntil).coerceAtLeast(1), TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    emptyList()
                }
            }.distinct()
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- 2. Beim Register-Server anmelden ----

    private fun register(register: InetSocketAddress, lookupRelay: InetSocketAddress, deadline: Long): Registration {
        val clientId = Random.nextInt()
        val local = InetSocketAddress(localAddressToward(register), socket.localPort)
        val request = BcUdp.Discovery(newTid(), P2pXml.c2rC(uid, local, lookupRelay, clientId))
        val reply = retrySend(request, register, minOf(deadline, now() + REGISTER_TIMEOUT_MS)) { packet, _ ->
            if (P2pXml.type(packet.xml) != "R2C_C_R") return@retrySend null
            val xml = packet.xml
            // Vor den Adressen prüfen: Eine Absage kommt meist ganz ohne Adressen.
            val rsp = P2pXml.int(xml, "rsp") ?: 0
            if (rsp == -1 || rsp == -3) return@retrySend P2pException(
                P2pException.Reason.CAMERA_NOT_REGISTERED,
                "P2P: Kamera bei Reolink nicht erreichbar (rsp $rsp, UID falsch oder Kamera offline)"
            )
            val dev = P2pXml.address(xml, "dev")
            val dmap = P2pXml.address(xml, "dmap")
            val relay = P2pXml.address(xml, "relay")
            if (dev == null && dmap == null && relay == null) return@retrySend null
            val sid = P2pXml.int(xml, "sid") ?: return@retrySend null
            Registration(register, clientId, sid, dmap, relay)
        } ?: throw P2pException(P2pException.Reason.CAMERA_NOT_REGISTERED, "P2P: Register-Server antwortet nicht")
        if (reply is P2pException) throw reply
        return reply as Registration
    }

    // ---- 3. Verbinden: direkt (map) und über das Relay ----

    private fun establish(registration: Registration, deadline: Long): Result {
        val outcome = LinkedBlockingQueue<Any>()
        val done = AtomicBoolean(false)
        val flows = mutableListOf<Thread>()
        // Ein zweiter, nicht benutzter Weg wird bewusst nicht per C2D_DISC abgemeldet: Direktweg und
        // Relay tragen dieselbe cid/did, die Abmeldung könnte auch den gewählten Weg beenden.
        // Die Kamera meldet sich für den direkten Weg selbst (D2C_T); dafür gleich lauschen.
        val mapWaiter = addWaiter { packet, from ->
            val xml = packet.xml
            if (P2pXml.type(xml) != "D2C_T" || P2pXml.value(xml, "conn") != "map") return@addWaiter null
            if (P2pXml.int(xml, "cid") != registration.clientId || P2pXml.int(xml, "sid") != registration.sid) return@addWaiter null
            if (registration.dmap != null && from != registration.dmap) return@addWaiter null
            Triple(from, packet.tid, P2pXml.int(xml, "did") ?: return@addWaiter null)
        }
        flows += Thread({
            try {
                val (from, tid, did) = mapWaiter.results.poll(remaining(deadline), TimeUnit.MILLISECONDS)
                    as Triple<*, *, *>? ?: return@Thread
                if (done.get()) return@Thread
                val confirm = BcUdp.Discovery(tid as Int, P2pXml.c2dA(registration.sid, "map", registration.clientId, did as Int))
                val ok = retrySend(confirm, from as InetSocketAddress, deadline, done) { packet, _ ->
                    if (isCfm(packet, "map", registration) && P2pXml.int(packet.xml, "did") == did) true else null
                }
                if (ok != null) outcome.put(Result(socket, from, registration.clientId, did, P2pMode.MAP))
            } catch (_: InterruptedException) {
            }
        }, "P2pMap")
        val relay = registration.relay
        if (allowRelay && relay != null) {
            flows += Thread({
                try {
                    // Wie Neolink: dem direkten Weg einen kleinen Vorsprung lassen.
                    Thread.sleep(RELAY_DELAY_MS)
                    if (done.get()) return@Thread
                    val request = BcUdp.Discovery(newTid(), P2pXml.c2dT(registration.sid, "relay", registration.clientId))
                    val reply = retrySend(request, relay, deadline, done) { packet, from ->
                        if (isCfm(packet, "relay", registration)) from to (P2pXml.int(packet.xml, "did") ?: return@retrySend null) else null
                    }
                    if (reply != null) {
                        @Suppress("UNCHECKED_CAST")
                        val (from, did) = reply as Pair<InetSocketAddress, Int>
                        outcome.put(Result(socket, from, registration.clientId, did, P2pMode.RELAY))
                    }
                } catch (_: InterruptedException) {
                }
            }, "P2pRelay")
        }
        flows.forEach(Thread::start)
        try {
            var result: Result? = null
            while (result == null && now() < deadline && !cancelled.get()) {
                result = outcome.poll(minOf(RESEND_MS, remaining(deadline)), TimeUnit.MILLISECONDS) as Result?
            }
            done.set(true)
            checkCancelled()
            return result ?: throw P2pException(
                P2pException.Reason.CONNECT_FAILED,
                if (allowRelay) "P2P: weder direkt noch über das Relay erreichbar" else "P2P: direkt nicht erreichbar (Relay nicht erlaubt)"
            )
        } finally {
            done.set(true)
            removeWaiter(mapWaiter)
            flows.forEach(Thread::interrupt)
        }
    }

    private fun isCfm(packet: BcUdp.Discovery, conn: String, registration: Registration): Boolean {
        val xml = packet.xml
        return P2pXml.type(xml) == "D2C_CFM" && P2pXml.value(xml, "conn") == conn &&
            P2pXml.int(xml, "cid") == registration.clientId && P2pXml.int(xml, "sid") == registration.sid
    }

    // ---- 4. Bestätigen ----

    private fun confirmInBackground(registration: Registration, result: Result) {
        val conn = if (result.mode == P2pMode.MAP) "map" else "relay"
        val packet = BcUdp.Discovery(newTid(), P2pXml.c2rCfm(registration.sid, conn, registration.clientId, result.cameraId))
        // Neolink wartet hierauf gut 2 s; die Verbindung steht aber schon.
        Thread({
            try {
                repeat(CONFIRM_REPEATS) {
                    send(packet, registration.register)
                    Thread.sleep(RESEND_MS)
                }
            } catch (_: Exception) {
                // Socket inzwischen geschlossen: egal.
            }
        }, "P2pConfirm").apply { isDaemon = true; start() }
    }

    // ---- Socket ----

    private fun receiveLoop() {
        val buffer = ByteArray(8 * 1024)
        val packet = DatagramPacket(buffer, buffer.size)
        while (receiving.get()) {
            try {
                packet.setLength(buffer.size)
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (receiving.get()) Log.w(TAG, "Empfang beendet: ${e.message}")
                return
            }
            // Jedes fremde oder kaputte Paket nur verwerfen, auch bei einer RuntimeException:
            // der Socket ist unverbunden, im Heimnetz kann ihn jedes Gerät erreichen.
            val decoded = try {
                BcUdp.decode(buffer, packet.length) as? BcUdp.Discovery ?: continue
            } catch (_: Exception) {
                continue
            }
            val from = packet.socketAddress as InetSocketAddress
            for (waiter in waiters) {
                val match = try {
                    waiter.match(decoded, from)
                } catch (_: Exception) {
                    null
                }
                if (match != null) waiter.results.put(match)
            }
        }
    }

    private fun stopReceiver() {
        receiving.set(false)
        receiver?.join(RECEIVE_POLL_MS * 3L)
        receiver = null
        waiters.clear()
    }

    private fun addWaiter(match: (BcUdp.Discovery, InetSocketAddress) -> Any?) = Waiter(match).also { waiters += it }
    private fun removeWaiter(waiter: Waiter) {
        waiters -= waiter
    }

    /** Sendet [packet] alle 500 ms, bis [match] etwas liefert, [deadline] erreicht oder [cancel] gesetzt ist. */
    private fun retrySend(
        packet: BcUdp.Discovery,
        to: InetSocketAddress,
        deadline: Long,
        cancel: AtomicBoolean = AtomicBoolean(false),
        match: (BcUdp.Discovery, InetSocketAddress) -> Any?
    ): Any? {
        val waiter = addWaiter { reply, from -> if (reply.tid == packet.tid) match(reply, from) else null }
        try {
            while (now() < deadline && !cancel.get() && !cancelled.get()) {
                send(packet, to)
                waiter.results.poll(minOf(RESEND_MS, remaining(deadline)), TimeUnit.MILLISECONDS)?.let { return it }
            }
            return null
        } finally {
            removeWaiter(waiter)
        }
    }

    private fun checkCancelled() {
        if (cancelled.get()) throw IOException("P2P: abgebrochen")
    }

    private fun send(packet: BcUdp, to: InetSocketAddress) {
        val bytes = packet.encode()
        try {
            socket.send(DatagramPacket(bytes, bytes.size, to))
        } catch (e: IOException) {
            Log.d(TAG, "Senden an $to fehlgeschlagen: ${e.message}")
        }
    }

    private fun bindSocket(): DatagramSocket {
        // Wie die offizielle App ein zufälliger Port aus 53500–53999.
        repeat(BIND_ATTEMPTS) {
            try {
                return DatagramSocket(Random.nextInt(PORT_FIRST, PORT_LAST + 1)).apply { soTimeout = RECEIVE_POLL_MS }
            } catch (_: SocketException) {
                // Belegt, nächster Versuch.
            }
        }
        return DatagramSocket().apply { soTimeout = RECEIVE_POLL_MS }
    }

    companion object {
        private const val TAG = "P2pDiscovery"
        val P2P_HOSTS = listOf("p2p.reolink.com") + (1..11).map { "p2p$it.reolink.com" }
        const val LOOKUP_PORT = 9999
        private const val PORT_FIRST = 53500
        private const val PORT_LAST = 53999
        private const val BIND_ATTEMPTS = 20
        private const val RECEIVE_POLL_MS = 100
        private const val RESEND_MS = 500L
        private const val RESOLVE_TIMEOUT_MS = 5_000L
        private const val LOOKUP_TIMEOUT_MS = 8_000L
        private const val LOOKUP_EXTRA_WAIT_MS = 150L
        private const val REGISTER_TIMEOUT_MS = 5_000L
        private const val REGISTER_RETRY_MS = 1_000L
        private const val RELAY_DELAY_MS = 500L
        private const val CONFIRM_REPEATS = 5

        private fun now() = System.nanoTime() / 1_000_000
        private fun remaining(deadline: Long) = (deadline - now()).coerceAtLeast(0)
        private fun sleep(ms: Long) = Thread.sleep(ms)
        private fun newTid() = Random.nextInt(1, 256)

        /** IPv4 direkt; IPv6 aus dem NAT64-Präfix 64:ff9b::/96 wird zur eingebetteten IPv4. */
        internal fun toIpv4(address: InetAddress): Inet4Address? = when (address) {
            is Inet4Address -> address
            is Inet6Address -> {
                val bytes = address.address
                val nat64 = bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
                    bytes[2] == 0xff.toByte() && bytes[3] == 0x9b.toByte() && (4..11).all { bytes[it] == 0.toByte() }
                if (nat64) InetAddress.getByAddress(bytes.copyOfRange(12, 16)) as Inet4Address else null
            }
            else -> null
        }

        /**
         * Eigene IPv4-Adresse auf dem Weg zu [target] (Neolink: erste IPv4-Schnittstelle). Ein
         * verbundener UDP-Socket verrät sie, ohne etwas zu senden; im Mobilfunk mit 464XLAT ist das
         * die CLAT-Adresse. Reolink braucht sie nur für den direkten Weg im selben Netz.
         */
        internal fun localAddressToward(target: InetSocketAddress): InetAddress {
            try {
                DatagramSocket().use { probe ->
                    probe.connect(target)
                    toIpv4(probe.localAddress)?.takeIf { !it.isAnyLocalAddress }?.let { return it }
                }
            } catch (_: IOException) {
            }
            return NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address }
                ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        }
    }
}
