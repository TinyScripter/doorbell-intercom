package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Live-Bild und -Ton über eine angemeldete [BcConnection] (Kommando 3 "Preview"). Die Kamera
 * schickt danach fortlaufend Binärdaten unter derselben Nachrichtennummer; [BcMediaParser]
 * macht daraus Frames, die [onMedia] auf dem Lese-Thread der Verbindung erhält.
 *
 * Die Kamera unterscheidet Streams nur nach Kanal und Handle. Zeigen zwei Bildschirme dasselbe
 * Live-Bild über dieselbe (geteilte) Verbindung, z. B. beim Wechsel vom Haupt- zum
 * Klingelbildschirm, teilen sie sich deshalb einen Kamera-Stream: Der erste fordert ihn an, der
 * letzte beendet ihn. Ein eigener Preview-Befehl mit demselben Handle würde sonst vom Stopp des
 * anderen mit beendet.
 *
 * Kommandos, Handles und Stream-Typen nach Neolink (bc_protocol/stream.rs, AGPL-3.0-or-later),
 * siehe THIRD_PARTY_NOTICES.md. Blockierendes I/O, nicht auf dem Main-Thread aufrufen.
 */
class BaichuanVideoStream(
    private val connection: BcConnection,
    private val stream: Stream = Stream.SUB,
    private val channel: Int = 0,
    private val onMedia: (BcMedia) -> Unit,
    /** Stream oder Verbindung beendet, ohne dass [stop] aufgerufen wurde. */
    private val onEnded: (IOException?) -> Unit = {},
    /** Wartezeit auf die Zusage der Kamera; nur Tests kürzen sie. */
    private val startTimeoutMs: Long = BcConnection.REQUEST_TIMEOUT_MS
) {
    enum class Stream(val xmlName: String, val headerStreamType: Int, val handle: Int) {
        MAIN("mainStream", 0, 0),
        SUB("subStream", 1, 256)
    }

    private val key = Key(connection, channel, stream)
    private var entry: Entry? = null
    private var shared: Shared? = null
    @Volatile private var stopped = false

    /** Wie viele Bytes der Parser zum Wiederfinden eines Paketanfangs überspringen musste. */
    val skippedBytes: Long get() = shared?.parser?.skippedBytes ?: 0

    /**
     * Startet den Stream und wartet auf die Zusage der Kamera; läuft er für einen anderen
     * Bildschirm schon, kommen die Daten sofort (ab dem nächsten I-Frame).
     */
    fun start() {
        check(entry == null) { "schon gestartet" }
        val e = acquireEntry(key)
        try {
            synchronized(e.lock) {
                val running = e.shared?.takeIf { it.running }
                val target = running ?: Shared(connection, stream, channel, startTimeoutMs)
                // Vor dem Start eintragen, sonst ginge das erste I-Frame verloren.
                target.listeners.add(this)
                if (running != null) {
                    // Endete die Verbindung gerade zwischen Prüfung und Eintragen, käme das Ende bei
                    // diesem Empfänger nie an (die Benachrichtigung lief schon): dann gleich scheitern.
                    if (!target.running) {
                        target.listeners.remove(this)
                        throw IOException("Baichuan: Live-Bild endete beim Beitreten")
                    }
                    target.lastInfo?.let(onMedia)
                    Log.d(TAG, "Live-Bild ${stream.xmlName} läuft schon (Nachricht ${target.msgNum}), ${target.listeners.size} Empfänger")
                } else {
                    try {
                        target.start()
                    } catch (t: Throwable) {
                        target.listeners.remove(this)
                        throw t
                    }
                    e.shared = target
                }
                shared = target
            }
        } catch (t: Throwable) {
            releaseEntry(key, e)
            throw t
        }
        entry = e
    }

    /** Beendet den Empfang; den Kamera-Stream nur, wenn niemand sonst ihn nutzt. Die Verbindung bleibt offen. */
    fun stop() {
        if (stopped) return
        stopped = true
        val e = entry ?: return
        val s = shared ?: return
        synchronized(e.lock) {
            s.listeners.remove(this)
            if (s.listeners.isEmpty()) {
                s.stop()
                if (e.shared === s) e.shared = null
            }
        }
        releaseEntry(key, e)
    }

    /**
     * Der Stream liefert nichts mehr, obwohl die Verbindung lebt: ihn bei der Kamera beenden, damit
     * der nächste [start] ihn neu anfordert. Die anderen Empfänger erhalten [onEnded] und verbinden
     * ebenfalls neu; der Aufrufer selbst nicht.
     */
    fun invalidate() {
        val e = entry ?: return
        val s = shared ?: return
        val others = synchronized(e.lock) {
            if (e.shared === s) e.shared = null
            s.stop()
            s.listeners.filter { it !== this }
        }
        others.forEach { it.end(null) }
    }

    private fun end(error: IOException?) {
        if (!stopped) onEnded(error)
    }

    private data class Key(val connection: BcConnection, val channel: Int, val stream: Stream)

    /** Schützt Start und Stopp eines Kamera-Streams; [refs] zählt die Nutzer der Entry. */
    private class Entry {
        val lock = Any()
        var shared: Shared? = null
        var refs = 0
    }

    /** Ein Kamera-Stream mit allen Bildschirmen, die ihn zeigen. */
    private class Shared(
        private val connection: BcConnection,
        private val stream: Stream,
        private val channel: Int,
        private val startTimeoutMs: Long
    ) {
        val listeners = CopyOnWriteArrayList<BaichuanVideoStream>()
        val parser = BcMediaParser(::dispatch)
        private val replies = BcConnection.MessageQueue()
        var msgNum = -1
            private set
        @Volatile private var replyReceived = false
        @Volatile private var stopped = false
        @Volatile private var ended = false
        /** Für später dazukommende Empfänger: Bildgröße vom Anfang des Streams. */
        @Volatile var lastInfo: BcMedia.Info? = null
            private set

        val running: Boolean get() = !stopped && !ended && connection.isOpen

        private fun dispatch(media: BcMedia) {
            if (media is BcMedia.Info) lastInfo = media
            for (listener in listeners) listener.onMedia(media)
        }

        fun start() {
            msgNum = connection.newMsgNum()
            connection.subscribe(msgNum, setOf(CMD_VIDEO, CMD_VIDEO_STOP), object : BcConnection.Subscriber {
                override fun onMessage(message: BcConnection.Message) {
                    // Die erste Nachricht ist die Antwort auf den Start, auch wenn schon Daten darin stecken.
                    if (!replyReceived || message.cmdId == CMD_VIDEO_STOP) {
                        replyReceived = true
                        replies.onMessage(message)
                    }
                    if (message.isBinary && !stopped) parser.feed(message.payload)
                }

                override fun onClosed(error: IOException?) {
                    replies.onClosed(error)
                    ended = true
                    if (!stopped) listeners.forEach { it.end(error) }
                }
            })
            val sentAt = connection.now()
            connection.send(
                cmdId = CMD_VIDEO,
                channelId = channel,
                msgNum = msgNum,
                extension = null,
                payload = BcXml.preview(channel, stream.handle, stream.xmlName).toByteArray(Charsets.UTF_8),
                streamType = stream.headerStreamType
            )
            val reply = try {
                replies.take(startTimeoutMs, "Live-Bild starten")
            } catch (e: SocketTimeoutException) {
                stopped = true
                connection.closeIfSilentSince(sentAt)
                // Lebt die Verbindung, kam die Zusage vielleicht nur zu spät: Ohne Stopp schickte die
                // Kamera das Bild weiter, das niemand mehr abnimmt. Nicht auf die Bestätigung warten.
                sendStop()
                connection.unsubscribe(msgNum)
                throw e
            }
            if (reply.responseCode != 200) {
                // Abgelehnt: es läuft kein Stream, also beim Stopp auch keine Bestätigung abwarten.
                stopped = true
                connection.unsubscribe(msgNum)
                throw BaichuanApiError(reply.responseCode, CMD_VIDEO)
            }
            Log.d(TAG, "Live-Bild ${stream.xmlName} läuft (Nachricht $msgNum)")
        }

        fun stop() {
            if (stopped || msgNum < 0) return
            stopped = true
            if (sendStop()) {
                try {
                    // Auf die Bestätigung warten: Bis dahin können noch Videodaten mit dieser Nummer kommen.
                    while (replies.take(STOP_TIMEOUT_MS, "Live-Bild beenden").cmdId != CMD_VIDEO_STOP) continue
                } catch (e: IOException) {
                    Log.w(TAG, "Stopp des Live-Bilds nicht bestätigt: ${e.message}")
                }
            }
            connection.unsubscribe(msgNum)
            Log.d(TAG, "Live-Bild beendet, übersprungene Bytes: ${parser.skippedBytes}")
        }

        /** Schickt den Stopp-Befehl, falls die Verbindung noch lebt; true, wenn er raus ist. */
        private fun sendStop(): Boolean {
            if (!connection.isOpen || ended) return false
            return try {
                connection.send(
                    cmdId = CMD_VIDEO_STOP,
                    channelId = channel,
                    msgNum = msgNum,
                    extension = null,
                    payload = BcXml.preview(channel, stream.handle, null).toByteArray(Charsets.UTF_8),
                    streamType = stream.headerStreamType
                )
                true
            } catch (e: IOException) {
                Log.w(TAG, "Stopp des Live-Bilds nicht gesendet: ${e.message}")
                false
            }
        }
    }

    companion object {
        private const val TAG = "BaichuanVideoStream"
        const val CMD_VIDEO = 3
        const val CMD_VIDEO_STOP = 4
        private const val STOP_TIMEOUT_MS = 2000L

        private val entries = HashMap<Key, Entry>()

        private fun acquireEntry(key: Key): Entry = synchronized(entries) {
            entries.getOrPut(key, ::Entry).also { it.refs++ }
        }

        private fun releaseEntry(key: Key, entry: Entry) = synchronized(entries) {
            if (--entry.refs == 0 && entries[key] === entry) entries.remove(key)
        }
    }
}
