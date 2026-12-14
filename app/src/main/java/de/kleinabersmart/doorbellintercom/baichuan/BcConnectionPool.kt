package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import de.kleinabersmart.doorbellintercom.baichuan.p2p.P2pMode
import de.kleinabersmart.doorbellintercom.baichuan.p2p.UdpBcTransport
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Eine gemeinsame Baichuan-Verbindung für Live-Bild, Gegensprechen und Standbild: Die Kamera nimmt
 * nur wenige Verbindungen an, über P2P kostet jede einen eigenen Verbindungsaufbau, und Reolinks
 * eigene App macht es genauso.
 *
 * [acquire] liefert eine bestehende, noch offene Verbindung zu derselben Kamera oder baut eine neue
 * auf (siehe CameraConnector: Heimnetz/VPN per TCP, sonst Reolink-P2P). Nach der letzten [Lease]
 * bleibt die Verbindung noch [LINGER_MS] offen – so übersteht sie den Wechsel in die Einstellungen,
 * und ein beim Klingeln vorgewärmter Aufbau ([prewarm]) ist beim Annehmen noch da.
 *
 * Blockiert beim Aufbau, also nicht auf dem Main-Thread aufrufen.
 */
object BcConnectionPool {

    private const val TAG = "BcConnectionPool"
    private const val LINGER_MS = 15_000L

    internal data class Key(val host: String, val port: Int, val username: String, val password: String, val uid: String) {
        /**
         * Dieselbe Kamera mit denselben Zugangsdaten. Eine leere UID passt zu jeder: Die UID wird oft
         * erst über die bestehende Verbindung gelernt (siehe [acquire]); danach soll die nächste
         * Anfrage, nun mit UID, dieselbe Verbindung nutzen statt eine zweite aufzubauen.
         */
        fun matches(other: Key): Boolean =
            host == other.host && port == other.port && username == other.username && password == other.password &&
                (uid == other.uid || uid.isBlank() || other.uid.isBlank())

        companion object {
            fun of(access: CameraAccess) = Key(access.host, access.port, access.username, access.password, access.uid)
        }
    }

    private class Entry(val key: Key, val connection: BcConnection, val route: CameraRoute) {
        var leases = 0
        var linger: ScheduledFuture<*>? = null
    }

    /** Nutzungsrecht an der gemeinsamen Verbindung; [close] gibt es zurück (mehrfach unschädlich). */
    class Lease internal constructor(
        val connection: BcConnection,
        val route: CameraRoute,
        private val onRelease: () -> Unit
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) onRelease()
        }
    }

    /** Hält Zustandsänderungen kurz; [connectLock] serialisiert den (langsamen) Aufbau. */
    private val lock = Any()
    private val connectLock = Any()
    private var current: Entry? = null
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "BcPoolTimer").apply { isDaemon = true } }

    /**
     * Gemeinsame Verbindung zu [access]. [onUidLearned] bekommt die UID der Kamera, falls sie noch
     * fehlt und die Verbindung über das Heimnetz läuft (für P2P von unterwegs).
     */
    fun acquire(access: CameraAccess, onUidLearned: ((String) -> Unit)? = null): Lease {
        if (!access.isConfigured) throw IOException("Kamera nicht eingerichtet")
        val key = Key.of(access)
        // Wer gleichzeitig dieselbe Kamera braucht, wartet hier, statt eine zweite Verbindung aufzubauen.
        synchronized(connectLock) {
            synchronized(lock) { reuse(key, access)?.let { return it } }
            val (connection, route) = CameraConnector.connect(access)
            val entry = Entry(key, connection, route).also { it.leases = 1 }
            val replaced = synchronized(lock) { current.also { current = entry } }
            // Eine ältere, unbenutzte Verbindung (andere Zugangsdaten, abgerissen) gleich schließen;
            // eine noch benutzte schließt ihr letzter Nutzer.
            if (replaced != null && replaced.leases == 0) {
                replaced.linger?.cancel(false)
                replaced.connection.close()
            }
            Log.i(TAG, "Neue Verbindung: $route über ${connection.description} (${connection.encryption})")
            if (route == CameraRoute.LAN && access.uid.isBlank() && onUidLearned != null) learnUid(connection, onUidLearned)
            return lease(entry)
        }
    }

    /**
     * Baut die Verbindung im Hintergrund auf und hält sie [holdMs] lang, z. B. solange es klingelt:
     * Über P2P dauert der Aufbau rund eine Sekunde, die soll nicht erst beim Annehmen anfallen.
     */
    fun prewarm(access: CameraAccess, holdMs: Long, onUidLearned: ((String) -> Unit)? = null) {
        if (!access.isConfigured) return
        Thread({
            try {
                val lease = acquire(access, onUidLearned)
                Log.d(TAG, "Vorgewärmt (${lease.route}), halte ${holdMs / 1000} s")
                timer.schedule({ lease.close() }, holdMs, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                // Nur ein Vorgriff: auch ein unerwarteter Fehler darf hier nicht die App beenden.
                Log.w(TAG, "Vorwärmen fehlgeschlagen: ${e.message}")
            }
        }, "BcPrewarm").apply { isDaemon = true; start() }
    }

    /** Unter [lock]. */
    private fun reuse(key: Key, access: CameraAccess): Lease? {
        val entry = current ?: return null
        if (!entry.key.matches(key) || !entry.connection.isOpen) return null
        // P2P inzwischen ausgeschaltet (oder nur noch direkt erlaubt): nicht weiter über Reolink.
        if (entry.route.isP2p && !access.canUseP2p) return null
        if (entry.route == CameraRoute.P2P_RELAY && !access.p2pAllowRelay) return null
        entry.leases++
        entry.linger?.cancel(false)
        entry.linger = null
        Log.d(TAG, "Verbindung (${entry.route}) geteilt, ${entry.leases} Nutzer")
        return lease(entry)
    }

    private fun lease(entry: Entry) = Lease(entry.connection, entry.route) { release(entry) }

    private fun release(entry: Entry) {
        synchronized(lock) {
            if (--entry.leases > 0) return
            if (current === entry && entry.connection.isOpen) {
                entry.linger = timer.schedule({ closeIfIdle(entry) }, LINGER_MS, TimeUnit.MILLISECONDS)
                return
            }
            if (current === entry) current = null
        }
        entry.connection.close()
    }

    private fun closeIfIdle(entry: Entry) {
        synchronized(lock) {
            if (entry.leases > 0) return
            if (current === entry) current = null
        }
        Log.d(TAG, "Verbindung (${entry.route}) ungenutzt, schließe")
        entry.connection.close()
    }

    private fun learnUid(connection: BcConnection, onUidLearned: (String) -> Unit) {
        Thread({
            try {
                connection.requestUid()?.let {
                    Log.i(TAG, "UID der Kamera gelesen (${it.length} Zeichen)")
                    onUidLearned(it)
                }
            } catch (e: Exception) {
                // Hintergrund-Thread ohne Aufrufer: nichts davon soll die App beenden.
                Log.w(TAG, "UID nicht lesbar: ${e.message}")
            }
        }, "BcUid").apply { isDaemon = true; start() }
    }
}

/**
 * Baut eine angemeldete Verbindung auf: per TCP zur Adresse im Heimnetz (oder durch ein VPN) und,
 * falls eingeschaltet, parallel über Reolink-P2P. TCP bekommt einen kleinen Vorsprung; der erste
 * Erfolg gewinnt, der andere Versuch wird verworfen. Zu Hause gewinnt so immer das Heimnetz, von
 * unterwegs kostet der vergebliche TCP-Versuch keine Zeit.
 */
internal object CameraConnector {

    private const val TAG = "CameraConnector"
    private const val LAN_CONNECT_TIMEOUT_MS = 5_000
    /** Mit P2P als Alternative muss TCP nicht so lange warten. */
    private const val LAN_CONNECT_TIMEOUT_WITH_P2P_MS = 3_000
    private const val P2P_HEAD_START_MS = 300L
    private const val P2P_TIMEOUT_MS = 25_000

    private sealed class Attempt {
        class Success(val connection: BcConnection, val route: CameraRoute) : Attempt()
        class Failure(val lan: Boolean, val error: Exception) : Attempt()
    }

    fun connect(access: CameraAccess): Pair<BcConnection, CameraRoute> {
        val results = LinkedBlockingQueue<Attempt>()
        val won = AtomicBoolean(false)
        var attempts = 0
        /** Laufender P2P-Aufbau, um ihn abzubrechen, sobald das Heimnetz gewonnen hat. */
        val p2pTransport = AtomicReference<UdpBcTransport?>()

        fun attempt(name: String, lan: Boolean, delayMs: Long, open: () -> Pair<BcConnection, CameraRoute>) {
            attempts++
            Thread({
                try {
                    if (delayMs > 0) Thread.sleep(delayMs)
                    if (won.get()) {
                        results.put(Attempt.Failure(lan, IOException("nicht mehr nötig")))
                        return@Thread
                    }
                    val (connection, route) = open()
                    if (won.compareAndSet(false, true)) {
                        results.put(Attempt.Success(connection, route))
                    } else {
                        Log.d(TAG, "$name zu spät, verworfen")
                        connection.close()
                        results.put(Attempt.Failure(lan, IOException("verworfen")))
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "$name fehlgeschlagen: ${e.message}")
                    results.put(Attempt.Failure(lan, e))
                }
            }, "Connect-$name").apply { isDaemon = true; start() }
        }

        if (access.host.isNotBlank()) {
            attempt("LAN", lan = true, delayMs = 0) {
                val connection = BcConnection(TcpBcTransport(access.host, access.port), access.username, access.password)
                connection.open(if (access.canUseP2p) LAN_CONNECT_TIMEOUT_WITH_P2P_MS else LAN_CONNECT_TIMEOUT_MS)
                connection to CameraRoute.LAN
            }
        }
        if (access.canUseP2p) {
            attempt("P2P", lan = false, delayMs = if (access.host.isNotBlank()) P2P_HEAD_START_MS else 0) {
                val transport = UdpBcTransport(access.uid, access.p2pAllowRelay)
                p2pTransport.set(transport)
                if (won.get()) throw IOException("nicht mehr nötig")
                val connection = BcConnection(transport, access.username, access.password)
                connection.open(P2P_TIMEOUT_MS)
                connection to if (transport.mode == P2pMode.MAP) CameraRoute.P2P_DIRECT else CameraRoute.P2P_RELAY
            }
        }

        var lanError: Exception? = null
        var p2pError: Exception? = null
        repeat(attempts) {
            when (val result = results.take()) {
                is Attempt.Success -> {
                    // Ein noch laufender P2P-Aufbau soll die Kamera nicht mehr über Reolink kontaktieren.
                    if (result.route == CameraRoute.LAN) p2pTransport.get()?.close()
                    return result.connection to result.route
                }
                is Attempt.Failure -> {
                    // Falsche Zugangsdaten gelten für jeden Weg: nicht auf den anderen warten.
                    if (result.error is BaichuanAuthError) {
                        won.set(true)
                        p2pTransport.get()?.close()
                        throw result.error
                    }
                    if (result.lan) lanError = result.error else p2pError = result.error
                }
            }
        }
        // Von unterwegs ist der P2P-Fehler aussagekräftiger als "Heimnetz nicht erreichbar".
        val error = p2pError ?: lanError ?: IOException("Kamera nicht erreichbar")
        throw error as? IOException ?: IOException(error.message, error)
    }
}
