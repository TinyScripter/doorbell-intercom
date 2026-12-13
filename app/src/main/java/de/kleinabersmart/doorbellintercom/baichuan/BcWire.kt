package de.kleinabersmart.doorbellintercom.baichuan

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Kopf einer Baichuan-Nachricht. Feldaufteilung wie in Neolink (bc/model.rs, bc/de.rs):
 * Kanal (1 Byte), Stream-Typ (1 Byte), Nachrichtennummer (16 Bit), Antwortcode, Klasse und
 * – nur bei den 24-Byte-Köpfen – die Länge des Extension-Teils am Anfang des Bodys.
 */
internal data class BcHeader(
    val cmdId: Int,
    val channelId: Int,
    val streamType: Int,
    val msgNum: Int,
    /** Beim Senden 0 (bzw. die gewünschte Verschlüsselung bei der Nonce-Anfrage), in Antworten z. B. 200. */
    val responseCode: Int,
    val messageClass: Int,
    val bodyLen: Int,
    /** Länge des Extension-XML am Anfang des Bodys; 0 bei 20-Byte-Köpfen. */
    val payloadOffset: Int = 0
) {
    val headerLen: Int get() = if (BcWire.hasPayloadOffset(messageClass)) 24 else 20
}

/** Lesen und Schreiben der Baichuan-Köpfe. Blockierendes I/O, nie auf dem Main-Thread. */
internal object BcWire {

    /** Bytes `f0 de bc 0a`, als Little-Endian-Int gelesen. */
    const val MAGIC = 0x0abcdef0

    /** Nonce-Anfrage des Clients (20 Byte). */
    const val CLASS_LEGACY = 0x6514
    /** Antwort auf die Nonce-Anfrage (20 Byte). */
    const val CLASS_LEGACY_REPLY = 0x6614
    /** Alle übrigen Anfragen (24 Byte). */
    const val CLASS_MODERN = 0x6414
    /** Übrige Antworten und Datenpakete der Kamera (24 Byte). */
    const val CLASS_MODERN_REPLY = 0x0000

    /**
     * Obergrenze für bodyLen. Ein I-Frame des Hauptstreams passt in ein paar hundert KB; ein
     * kaputter oder fremder Header soll keinen riesigen Puffer anlegen oder ewig lesen.
     */
    const val MAX_BODY_LEN = 4 shl 20

    fun hasPayloadOffset(messageClass: Int) = messageClass == CLASS_MODERN || messageClass == CLASS_MODERN_REPLY

    fun write(header: BcHeader): ByteArray {
        val bb = ByteBuffer.allocate(header.headerLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.putInt(header.cmdId)
        bb.putInt(header.bodyLen)
        bb.put(header.channelId.toByte())
        bb.put(header.streamType.toByte())
        bb.putShort(header.msgNum.toShort())
        bb.putShort(header.responseCode.toShort())
        bb.putShort(header.messageClass.toShort())
        if (header.headerLen == 24) bb.putInt(header.payloadOffset)
        return bb.array()
    }

    /** Liest und prüft einen Kopf (20 oder 24 Byte) von [inp]. */
    fun readHeader(inp: InputStream): BcHeader {
        val bb = ByteBuffer.wrap(readExactly(20, inp)).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        if (magic != MAGIC) throw IOException("Baichuan: ungültiger Magic-Header %08x".format(Integer.reverseBytes(magic)))
        val cmdId = bb.int
        val bodyLen = bb.int
        if (bodyLen !in 0..MAX_BODY_LEN) throw IOException("Baichuan: ungültige Body-Länge $bodyLen")
        val channelId = bb.get().toInt() and 0xFF
        val streamType = bb.get().toInt() and 0xFF
        val msgNum = bb.short.toInt() and 0xFFFF
        val responseCode = bb.short.toInt() and 0xFFFF
        val messageClass = bb.short.toInt() and 0xFFFF
        val payloadOffset = when (messageClass) {
            CLASS_LEGACY, CLASS_LEGACY_REPLY -> 0
            CLASS_MODERN, CLASS_MODERN_REPLY ->
                ByteBuffer.wrap(readExactly(4, inp)).order(ByteOrder.LITTLE_ENDIAN).int
            else -> throw IOException("Baichuan: nicht unterstützte message_class %04x".format(messageClass))
        }
        if (payloadOffset !in 0..bodyLen) throw IOException("Baichuan: ungültiger payload_offset $payloadOffset")
        return BcHeader(cmdId, channelId, streamType, msgNum, responseCode, messageClass, bodyLen, payloadOffset)
    }

    fun readExactly(n: Int, inp: InputStream): ByteArray {
        if (n == 0) return ByteArray(0)
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val read = inp.read(buf, off, n - off)
            if (read == -1) throw IOException("Baichuan: Verbindung geschlossen (nur $off von $n Bytes gelesen)")
            off += read
        }
        return buf
    }
}
