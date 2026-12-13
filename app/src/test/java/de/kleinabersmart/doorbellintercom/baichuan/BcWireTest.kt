package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BcWireTest {

    @Test
    fun write_modernHeaderLayout() {
        val header = BcHeader(
            cmdId = 201, channelId = 1, streamType = 1, msgNum = 0x0302, responseCode = 0,
            messageClass = BcWire.CLASS_MODERN, bodyLen = 300, payloadOffset = 120
        )
        assertEquals(
            "f0debc0a" + // Magic
                "c9000000" + // cmd_id 201
                "2c010000" + // body_len 300
                "01" + "01" + "0203" + // Kanal, Stream-Typ, Nachrichtennummer (16 Bit LE)
                "0000" + // Antwortcode beim Senden
                "1464" + // message_class (24-Byte-Kopf)
                "78000000", // payload_offset 120
            BcWire.write(header).toHex()
        )
    }

    @Test
    fun write_nonceRequestLayout() {
        val header = BcHeader(1, 250, 0, 1, 0xdc12, BcWire.CLASS_LEGACY, 0)
        assertEquals("f0debc0a" + "01000000" + "00000000" + "fa" + "00" + "0100" + "12dc" + "1465", BcWire.write(header).toHex())
    }

    @Test
    fun readHeader_parsesWhatWriteWrites() {
        val header = BcHeader(202, 2, 1, 7, 0, BcWire.CLASS_MODERN, 64, 16)
        assertEquals(header, BcWire.readHeader(ByteArrayInputStream(BcWire.write(header))))
    }

    @Test
    fun readHeader_parses20ByteNonceReply() {
        val header = BcWire.readHeader(ByteArrayInputStream(response(messageClass = "1466", code = "12dd")))
        assertEquals(20, header.headerLen)
        assertEquals(0xdd12, header.responseCode)
        assertEquals(250, header.channelId)
        assertEquals(0, header.payloadOffset)
    }

    @Test
    fun readHeader_readsResponseCodeAndPayloadOffset() {
        val bytes = response(messageClass = "0000", code = "c800", bodyLen = 10) + "04000000".hexToBytes()
        val header = BcWire.readHeader(ByteArrayInputStream(bytes))
        assertEquals(200, header.responseCode)
        assertEquals(4, header.payloadOffset)
    }

    @Test
    fun readHeader_rejectsWrongMagic() {
        val bytes = response().also { it[0] = 0 }
        assertThrows(IOException::class.java) { BcWire.readHeader(ByteArrayInputStream(bytes)) }
    }

    @Test
    fun readHeader_rejectsUnknownMessageClass() {
        assertThrows(IOException::class.java) {
            BcWire.readHeader(ByteArrayInputStream(response(messageClass = "abcd")))
        }
    }

    @Test
    fun readHeader_rejectsNegativeOrHugeBodyLength() {
        for (bodyLen in listOf(-1, BcWire.MAX_BODY_LEN + 1)) {
            assertThrows(IOException::class.java) {
                BcWire.readHeader(ByteArrayInputStream(response(bodyLen = bodyLen)))
            }
        }
    }

    @Test
    fun readHeader_rejectsPayloadOffsetBeyondBody() {
        val bytes = response(messageClass = "0000", bodyLen = 4) + "05000000".hexToBytes()
        assertThrows(IOException::class.java) { BcWire.readHeader(ByteArrayInputStream(bytes)) }
    }

    @Test
    fun readHeader_failsOnTruncatedStream() {
        val bytes = response().copyOf(10)
        assertThrows(IOException::class.java) { BcWire.readHeader(ByteArrayInputStream(bytes)) }
    }

    /** 20-Byte-Antwort; bei message_class 1464/0000 folgen noch 4 Byte payload_offset. */
    private fun response(messageClass: String = "1466", code: String = "0000", bodyLen: Int = 10): ByteArray =
        "f0debc0a".hexToBytes() +
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(bodyLen).array() +
            "fa000000".hexToBytes() + code.hexToBytes() + messageClass.hexToBytes()
}
