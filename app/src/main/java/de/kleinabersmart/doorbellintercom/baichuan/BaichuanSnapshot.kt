package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.WeakHashMap

/**
 * Standbild (JPEG) über eine angemeldete [BcConnection] (Kommando 109 "Snap"). Ersetzt den
 * HTTP-Abruf, wo nur Baichuan zur Verfügung steht (z. B. über Reolink-P2P).
 *
 * Ablauf nach Neolink (bc_protocol/snap.rs, AGPL-3.0-or-later): Die Antwort nennt die Bildgröße,
 * die Bilddaten folgen als Binärnachrichten – oft mit einer neuen Nachrichtennummer, daher auch
 * nach Kommando abonniert. Code 200 = es folgt mehr, 201 = letztes Paket.
 *
 * Weil die Bilddaten nur am Kommando zu erkennen sind, läuft je Verbindung höchstens ein Abruf
 * gleichzeitig; ein zweiter (z. B. zweimal kurz hintereinander geklingelt) wartet auf den ersten.
 * Reste eines abgebrochenen Abrufs (verspätete Antwort, Bilddaten) verwirft [Receiver].
 */
object BaichuanSnapshot {

    private const val TAG = "BaichuanSnapshot"
    private const val CMD_SNAP = 109
    /** Obergrenze für ein Standbild; schützt vor unsinnigen Größenangaben (OutOfMemoryError). */
    internal const val MAX_PICTURE_BYTES = 10 * 1024 * 1024

    /** Eine Sperre je Verbindung; verschwindet mit ihr. */
    private val locks = WeakHashMap<BcConnection, Any>()

    private fun lockFor(connection: BcConnection): Any = synchronized(locks) { locks.getOrPut(connection) { Any() } }

    /** Blockiert bis zu [timeoutMs] je Nachricht; nicht auf dem Main-Thread aufrufen. */
    fun fetch(connection: BcConnection, channel: Int = 0, streamName: String = "main", timeoutMs: Long = 5000): ByteArray =
        synchronized(lockFor(connection)) { fetchLocked(connection, channel, streamName, timeoutMs) }

    /**
     * Sammelt die Nachrichten eines Abrufs. Unter der eigenen Nummer kommt die Antwort (und evtl.
     * Daten); über das Kommando-Abo nur Bilddaten, die nach dieser Antwort beginnen, und dann nur
     * unter der Nummer, mit der die ersten kamen. Alles andere – etwa die verspätete Antwort oder
     * die Bilddaten eines abgebrochenen früheren Abrufs – wird verworfen, statt ins Bild zu geraten.
     * Beide Abos werden auf dem Lese-Thread der Verbindung bedient, also nacheinander.
     */
    private class Receiver(private val msgNum: Int) {
        val messages = BcConnection.MessageQueue()
        @Volatile private var replied = false
        @Volatile private var dataMsgNum: Int? = null

        val own = object : BcConnection.Subscriber {
            override fun onMessage(message: BcConnection.Message) {
                replied = true
                messages.onMessage(message)
            }

            override fun onClosed(error: IOException?) = messages.onClosed(error)
        }

        val byCommand = object : BcConnection.Subscriber {
            override fun onMessage(message: BcConnection.Message) {
                val accepted = when {
                    !replied -> false
                    dataMsgNum != null -> message.msgNum == dataMsgNum
                    message.isBinary -> true.also { dataMsgNum = message.msgNum }
                    else -> false
                }
                if (accepted) {
                    messages.onMessage(message)
                } else {
                    Log.d(TAG, "Fremde Standbild-Nachricht verworfen (Nr. ${message.msgNum}, Code ${message.responseCode}, eigene Nr. $msgNum)")
                }
            }

            override fun onClosed(error: IOException?) = messages.onClosed(error)
        }
    }

    private fun fetchLocked(connection: BcConnection, channel: Int, streamName: String, timeoutMs: Long): ByteArray {
        val msgNum = connection.newMsgNum()
        val receiver = Receiver(msgNum)
        val messages = receiver.messages
        connection.subscribe(msgNum, setOf(CMD_SNAP), receiver.own)
        connection.subscribeCommand(CMD_SNAP, receiver.byCommand)
        val sentAt = connection.now()
        try {
            connection.send(
                cmdId = CMD_SNAP,
                channelId = channel,
                msgNum = msgNum,
                extension = BcXml.channelExtension(channel),
                payload = BcXml.snap(channel, streamName).toByteArray(Charsets.UTF_8)
            )
            val reply = messages.take(timeoutMs, "Standbild anfordern")
            BcConnection.checkResponse(reply)
            val expectedSize = BcXml.value(reply.xml, "pictureSize")?.toIntOrNull()
                ?: throw IOException("Baichuan: Standbild-Antwort ohne Größe (${reply.xml.take(200)})")
            if (expectedSize !in 0..MAX_PICTURE_BYTES) throw IOException("Baichuan: unplausible Standbild-Größe $expectedSize")

            val jpeg = ByteArrayOutputStream(expectedSize)
            while (true) {
                val part = messages.take(timeoutMs, "Standbild-Daten")
                BcConnection.checkResponse(part)
                if (part.isBinary) {
                    if (jpeg.size() + part.payload.size > MAX_PICTURE_BYTES) {
                        throw IOException("Baichuan: Standbild größer als $MAX_PICTURE_BYTES Bytes")
                    }
                    jpeg.write(part.payload)
                }
                if (part.responseCode == 201) break
            }
            if (jpeg.size() != expectedSize) {
                Log.w(TAG, "Standbild hat ${jpeg.size()} statt $expectedSize Bytes")
            }
            return jpeg.toByteArray()
        } catch (e: SocketTimeoutException) {
            connection.closeIfSilentSince(sentAt)
            throw e
        } finally {
            connection.unsubscribe(msgNum)
            connection.unsubscribeCommand(CMD_SNAP)
        }
    }
}
