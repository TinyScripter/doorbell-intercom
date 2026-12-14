package de.kleinabersmart.doorbellintercom.baichuan.p2p

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pakete von Baichuan über UDP (Reolink-P2P). Drei Typen, alle Felder Little-Endian:
 * Discovery (Verbindungsaufbau, XML mit XOR verschleiert), Ack (Empfangsbestätigung) und Data
 * (ein Stück des Baichuan-Byte-Stroms).
 *
 * Portiert aus Neolink (crates/core/src/bcudp/{model,ser,de,crc,xml_crypto}.rs,
 * AGPL-3.0-or-later), siehe THIRD_PARTY_NOTICES.md.
 */
internal sealed class BcUdp {

    /** [tid] ist zugleich der Schlüssel-Offset der XOR-Verschleierung; Antworten tragen ihn mit. */
    data class Discovery(val tid: Int, val xml: String) : BcUdp()

    data class Ack(
        /** Beim Senden die Kamera-ID (did), beim Empfangen die eigene (cid). */
        val connectionId: Int,
        /** 0, oder -1 zusammen mit [packetId] -1: noch nichts empfangen. */
        val groupId: Int,
        /** Bis hier (einschließlich) ist alles lückenlos angekommen. */
        val packetId: Int,
        val latency: Int,
        /** Für jedes Paket nach [packetId]: 1 = angekommen, 0 = fehlt. */
        val received: ByteArray
    ) : BcUdp() {
        override fun equals(other: Any?) = other is Ack && connectionId == other.connectionId &&
            groupId == other.groupId && packetId == other.packetId && latency == other.latency &&
            received.contentEquals(other.received)

        override fun hashCode() = 31 * packetId + received.contentHashCode()

        companion object {
            fun empty(connectionId: Int) = Ack(connectionId, -1, -1, 0, ByteArray(0))
        }
    }

    class Data(val connectionId: Int, val packetId: Int, val payload: ByteArray) : BcUdp() {
        override fun equals(other: Any?) = other is Data && connectionId == other.connectionId &&
            packetId == other.packetId && payload.contentEquals(other.payload)

        override fun hashCode() = 31 * packetId + payload.contentHashCode()
        override fun toString() = "Data(connectionId=$connectionId, packetId=$packetId, ${payload.size} Bytes)"
    }

    fun encode(): ByteArray = when (this) {
        is Discovery -> {
            val body = xor(tid, xml.toByteArray(Charsets.UTF_8))
            buffer(DISCOVERY_HEADER + body.size)
                .putInt(MAGIC_DISCOVERY).putInt(body.size).putInt(1).putInt(tid).putInt(crc(body))
                .put(body).array()
        }
        is Ack -> buffer(ACK_HEADER + received.size)
            .putInt(MAGIC_ACK).putInt(connectionId).putInt(0).putInt(groupId).putInt(packetId)
            .putInt(latency).putInt(received.size).put(received).array()
        is Data -> buffer(DATA_HEADER + payload.size)
            .putInt(MAGIC_DATA).putInt(connectionId).putInt(0).putInt(packetId).putInt(payload.size)
            .put(payload).array()
    }

    companion object {
        const val MAGIC_DISCOVERY = 0x2a87cf3a
        const val MAGIC_ACK = 0x2a87cf20
        const val MAGIC_DATA = 0x2a87cf10
        const val DISCOVERY_HEADER = 20
        const val ACK_HEADER = 28
        const val DATA_HEADER = 20

        /** Größte UDP-Nutzlast, wie die offizielle App. */
        const val MTU = 1350
        const val MAX_DATA_PAYLOAD = MTU - DATA_HEADER

        private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

        /** Ein Datagramm; wirft bei unbekanntem oder beschädigtem Inhalt. */
        fun decode(data: ByteArray, length: Int = data.size): BcUdp {
            if (length < 4) throw IOException("BcUdp: Paket zu kurz ($length Bytes)")
            val buf = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
            return when (val magic = buf.int) {
                MAGIC_DISCOVERY -> {
                    need(length, DISCOVERY_HEADER)
                    val size = buf.size()
                    buf.int // immer 1
                    val tid = buf.int
                    val checksum = buf.int
                    need(length, DISCOVERY_HEADER + size)
                    val body = ByteArray(size).also { buf.get(it) }
                    if (crc(body) != checksum) throw IOException("BcUdp: Prüfsumme der Discovery falsch")
                    Discovery(tid, String(xor(tid, body), Charsets.UTF_8))
                }
                MAGIC_ACK -> {
                    need(length, ACK_HEADER)
                    val connectionId = buf.int
                    buf.int // immer 0
                    val groupId = buf.int
                    val packetId = buf.int
                    val latency = buf.int
                    val size = buf.size()
                    need(length, ACK_HEADER + size)
                    Ack(connectionId, groupId, packetId, latency, ByteArray(size).also { buf.get(it) })
                }
                MAGIC_DATA -> {
                    need(length, DATA_HEADER)
                    val connectionId = buf.int
                    buf.int // immer 0
                    val packetId = buf.int
                    val size = buf.size()
                    need(length, DATA_HEADER + size)
                    Data(connectionId, packetId, ByteArray(size).also { buf.get(it) })
                }
                else -> throw IOException("BcUdp: unbekannte Magic %08x".format(magic))
            }
        }

        /**
         * Längenfeld des Pakets. Vorzeichenbehaftet gelesen: ein negativer Wert (fremdes oder
         * manipuliertes Paket) käme sonst als NegativeArraySizeException durch, die die
         * Empfangs-Threads nicht als IOException abfangen.
         */
        private fun ByteBuffer.size(): Int =
            int.also { if (it < 0) throw IOException("BcUdp: ungültige Länge $it") }

        private fun need(length: Int, size: Int) {
            if (size < 0 || length < size) throw IOException("BcUdp: Paket unvollständig ($length < $size Bytes)")
        }

        private val XML_KEY = intArrayOf(
            0x1f2d3c4b, 0x5a6c7f8d, 0x38172e4b, 0x8271635a.toInt(),
            0x863f1a2b.toInt(), 0xa5c6f7d8.toInt(), 0x8371e1b4.toInt(), 0x17f2d3a5
        )

        /** Verschleierung der Discovery-XMLs; selbstinvers. Jedes Schlüsselwort plus [tid], als LE-Bytes zyklisch. */
        fun xor(tid: Int, data: ByteArray): ByteArray {
            val key = ByteArray(XML_KEY.size * 4)
            val keyBuf = ByteBuffer.wrap(key).order(ByteOrder.LITTLE_ENDIAN)
            for (word in XML_KEY) keyBuf.putInt(word + tid)
            return ByteArray(data.size) { i -> (data[i].toInt() xor key[i % key.size].toInt()).toByte() }
        }

        private val CRC_TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }

        /** CRC-32 (Polynom 0x04c11db7, gespiegelt) mit Startwert 0 und ohne Schluss-XOR. */
        fun crc(data: ByteArray): Int {
            var c = 0
            for (b in data) c = CRC_TABLE[(c xor b.toInt()) and 0xFF] xor (c ushr 8)
            return c
        }
    }
}
