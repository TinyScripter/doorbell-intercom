package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Live-Bild und -Ton über eine angemeldete [BcConnection] (Kommando 3 "Preview"). Die Kamera
 * schickt danach fortlaufend Binärdaten unter derselben Nachrichtennummer; [BcMediaParser]
 * macht daraus Frames, die [onMedia] auf dem Lese-Thread der Verbindung erhält.
 *
 * Kommandos, Handles und Stream-Typen nach Neolink (bc_protocol/stream.rs, AGPL-3.0-or-later),
 * siehe THIRD_PARTY_NOTICES.md. Blockierendes I/O, nicht auf dem Main-Thread aufrufen.
 */
class BaichuanVideoStream(
    private val connection: BcConnection,
    private val stream: Stream = Stream.SUB,
    private val channel: Int = 0,
    onMedia: (BcMedia) -> Unit,
    /** Verbindung beendet, ohne dass [stop] aufgerufen wurde. */
    private val onEnded: (IOException?) -> Unit = {}
) {
    enum class Stream(val xmlName: String, val headerStreamType: Int, val handle: Int) {
        MAIN("mainStream", 0, 0),
        SUB("subStream", 1, 256)
    }

    private val parser = BcMediaParser(onMedia)
    private val replies = BcConnection.MessageQueue()
    private var msgNum = -1
    @Volatile private var replyReceived = false
    @Volatile private var stopped = false

    /** Wie viele Bytes der Parser zum Wiederfinden eines Paketanfangs überspringen musste. */
    val skippedBytes: Long get() = parser.skippedBytes

    /** Startet den Stream und wartet auf die Zusage der Kamera. */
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
                if (!stopped) onEnded(error)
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
            replies.take(BcConnection.REQUEST_TIMEOUT_MS, "Live-Bild starten")
        } catch (e: SocketTimeoutException) {
            stopped = true
            connection.unsubscribe(msgNum)
            connection.closeIfSilentSince(sentAt)
            throw e
        }
        if (reply.responseCode != 200) {
            connection.unsubscribe(msgNum)
            throw BaichuanApiError(reply.responseCode, CMD_VIDEO)
        }
        Log.d(TAG, "Live-Bild ${stream.xmlName} läuft (Nachricht $msgNum)")
    }

    /** Beendet den Stream; die Verbindung bleibt für Gegensprechen und Standbild offen. */
    fun stop() {
        if (stopped || msgNum < 0) return
        stopped = true
        if (connection.isOpen) {
            try {
                connection.send(
                    cmdId = CMD_VIDEO_STOP,
                    channelId = channel,
                    msgNum = msgNum,
                    extension = null,
                    payload = BcXml.preview(channel, stream.handle, null).toByteArray(Charsets.UTF_8),
                    streamType = stream.headerStreamType
                )
                // Auf die Bestätigung warten: Bis dahin können noch Videodaten mit dieser Nummer kommen.
                while (replies.take(STOP_TIMEOUT_MS, "Live-Bild beenden").cmdId != CMD_VIDEO_STOP) continue
            } catch (e: IOException) {
                Log.w(TAG, "Stopp des Live-Bilds nicht bestätigt: ${e.message}")
            }
        }
        connection.unsubscribe(msgNum)
        Log.d(TAG, "Live-Bild beendet, übersprungene Bytes: ${parser.skippedBytes}")
    }

    companion object {
        private const val TAG = "BaichuanVideoStream"
        const val CMD_VIDEO = 3
        const val CMD_VIDEO_STOP = 4
        private const val STOP_TIMEOUT_MS = 2000L
    }
}
