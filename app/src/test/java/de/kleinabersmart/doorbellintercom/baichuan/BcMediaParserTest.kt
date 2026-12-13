package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BcMediaParserTest {

    private val received = mutableListOf<BcMedia>()
    private val parser = BcMediaParser { received += it }

    @Test
    fun parsesInfoVideoAndAudioInOneChunk() {
        val frame = ByteArray(13) { it.toByte() }
        parser.feed(info(480, 640, 15) + iFrame("H264", frame, micros = 1234, extraHeader = 8) + aac(ByteArray(5) { 7 }))

        assertEquals(3, received.size)
        assertEquals(BcMedia.Info(480, 640, 15), received[0])
        val video = received[1] as BcMedia.Video
        assertEquals(BcMedia.VideoCodec.H264, video.codec)
        assertTrue(video.keyFrame)
        assertEquals(1234L, video.microseconds)
        assertArrayEquals(frame, video.data)
        assertArrayEquals(ByteArray(5) { 7 }, (received[2] as BcMedia.Aac).data)
    }

    @Test
    fun reassemblesPacketSplitAcrossChunks() {
        val frame = ByteArray(1000) { (it * 3).toByte() }
        val bytes = pFrame("H265", frame, micros = 99)
        for (chunk in bytes.toList().chunked(97)) parser.feed(chunk.toByteArray())

        assertEquals(1, received.size)
        val video = received[0] as BcMedia.Video
        assertEquals(BcMedia.VideoCodec.H265, video.codec)
        assertEquals(false, video.keyFrame)
        assertArrayEquals(frame, video.data)
    }

    @Test
    fun parsesAdpcmWithoutSubHeader() {
        val block = ByteArray(4 + 160) { it.toByte() } // 4 Byte Prädiktor + Samples
        parser.feed(adpcm(block))
        assertArrayEquals(block, (received.single() as BcMedia.Adpcm).data)
    }

    @Test
    fun skipsGarbageUntilNextPacket() {
        val frame = ByteArray(8) { 1 }
        parser.feed(ByteArray(11) { 0x55 } + iFrame("H264", frame))
        assertArrayEquals(frame, (received.single() as BcMedia.Video).data)
        assertEquals(11L, parser.skippedBytes)
    }

    @Test
    fun recoversFromCorruptHeader() {
        val good = ByteArray(4) { 9 }
        // Gültige Magic, aber unbekannter Codec: Paket verwerfen, nächstes finden.
        val corrupt = iFrame("XXXX", ByteArray(4))
        parser.feed(corrupt + pFrame("H264", good))
        assertArrayEquals(good, (received.single() as BcMedia.Video).data)
    }

    @Test
    fun waitsForMissingBytes() {
        val bytes = iFrame("H264", ByteArray(100))
        parser.feed(bytes.copyOf(50))
        assertTrue(received.isEmpty())
        parser.feed(bytes.copyOfRange(50, bytes.size))
        assertEquals(1, received.size)
    }

    // ---- Paketbau (Layout wie Neolink bcmedia/ser.rs) ----

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun pad(size: Int) = ByteArray((8 - size % 8) % 8)

    private fun info(width: Int, height: Int, fps: Int): ByteArray =
        le(32).putInt(BcMediaParser.MAGIC_INFO_V2).putInt(32).putInt(width).putInt(height)
            .put(0).put(fps.toByte()).put(ByteArray(12)).putShort(0).array()

    private fun video(magic: Int, codec: String, data: ByteArray, micros: Int, extraHeader: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(le(4).putInt(magic).array())
        out.write(codec.toByteArray(Charsets.US_ASCII))
        out.write(le(16).putInt(data.size).putInt(extraHeader).putInt(micros).putInt(0).array())
        out.write(ByteArray(extraHeader))
        out.write(data)
        out.write(pad(data.size))
        return out.toByteArray()
    }

    private fun iFrame(codec: String, data: ByteArray, micros: Int = 0, extraHeader: Int = 0) =
        video(BcMediaParser.MAGIC_IFRAME_FIRST, codec, data, micros, extraHeader)

    private fun pFrame(codec: String, data: ByteArray, micros: Int = 0) =
        video(BcMediaParser.MAGIC_PFRAME_FIRST, codec, data, micros, 0)

    private fun aac(data: ByteArray): ByteArray =
        le(8).putInt(BcMediaParser.MAGIC_AAC).putShort(data.size.toShort()).putShort(data.size.toShort()).array() +
            data + pad(data.size)

    private fun adpcm(block: ByteArray): ByteArray {
        val payloadSize = block.size + 4
        return le(12).putInt(BcMediaParser.MAGIC_ADPCM).putShort(payloadSize.toShort()).putShort(payloadSize.toShort())
            .putShort(0x0100).putShort((block.size / 2).toShort()).array() + block + pad(payloadSize)
    }
}
