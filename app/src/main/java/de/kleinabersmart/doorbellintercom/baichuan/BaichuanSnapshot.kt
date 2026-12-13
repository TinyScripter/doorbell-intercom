package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Standbild (JPEG) über eine angemeldete [BcConnection] (Kommando 109 "Snap"). Ersetzt den
 * HTTP-Abruf, wo nur Baichuan zur Verfügung steht (z. B. über Reolink-P2P).
 *
 * Ablauf nach Neolink (bc_protocol/snap.rs, AGPL-3.0-or-later): Die Antwort nennt die Bildgröße,
 * die Bilddaten folgen als Binärnachrichten – oft mit einer neuen Nachrichtennummer, daher auch
 * nach Kommando abonniert. Code 200 = es folgt mehr, 201 = letztes Paket.
 */
object BaichuanSnapshot {

    private const val TAG = "BaichuanSnapshot"
    private const val CMD_SNAP = 109

    /** Blockiert bis zu [timeoutMs] je Nachricht; nicht auf dem Main-Thread aufrufen. */
    fun fetch(connection: BcConnection, channel: Int = 0, streamName: String = "main", timeoutMs: Long = 5000): ByteArray {
        val messages = BcConnection.MessageQueue()
        val msgNum = connection.newMsgNum()
        connection.subscribe(msgNum, setOf(CMD_SNAP), messages)
        connection.subscribeCommand(CMD_SNAP, messages)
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

            val jpeg = ByteArrayOutputStream(expectedSize)
            while (true) {
                val part = messages.take(timeoutMs, "Standbild-Daten")
                BcConnection.checkResponse(part)
                if (part.isBinary) jpeg.write(part.payload)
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
