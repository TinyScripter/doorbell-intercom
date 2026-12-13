package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BcPlaybackTest {

    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F)
    private val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
    private val idr = byteArrayOf(0x65, 0x11, 0x22)

    private fun annexB(vararg units: ByteArray, longStartCode: Boolean = true): ByteArray =
        units.fold(ByteArray(0)) { acc, unit ->
            acc + (if (longStartCode) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 1)) + unit
        }

    @Test
    fun `split finds units with three- and four-byte start codes`() {
        val frame = annexB(sps, pps) + annexB(idr, longStartCode = false)
        val units = NalUnits.split(frame).map { frame.copyOfRange(it.first, it.last + 1) }
        assertEquals(3, units.size)
        assertArrayEquals(sps, units[0])
        assertArrayEquals(pps, units[1])
        assertArrayEquals(idr, units[2])
    }

    @Test
    fun `h264 codec config is SPS and PPS with start codes`() {
        val config = NalUnits.codecConfig(BcMedia.VideoCodec.H264, annexB(sps, pps, idr))!!
        assertEquals(2, config.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + sps, config[0])
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + pps, config[1])
    }

    @Test
    fun `codec config is null without PPS`() {
        assertNull(NalUnits.codecConfig(BcMedia.VideoCodec.H264, annexB(sps, idr)))
    }

    @Test
    fun `h265 codec config joins VPS SPS and PPS`() {
        val vps = byteArrayOf(0x40, 0x01, 0x0C)
        val hSps = byteArrayOf(0x42, 0x01, 0x01)
        val hPps = byteArrayOf(0x44, 0x01, 0xC1.toByte())
        val config = NalUnits.codecConfig(BcMedia.VideoCodec.H265, annexB(vps, hSps, hPps, byteArrayOf(0x26, 0x01)))!!
        assertEquals(1, config.size)
        assertArrayEquals(annexB(vps, hSps, hPps), config[0])
    }

    @Test
    fun `playout keeps camera spacing despite network jitter`() {
        val clock = PlayoutClock(delayUs = 100_000)
        // Frames alle 100 ms, Ankunft schwankt um bis zu 80 ms.
        val first = clock.schedule(rawPtsUs = 1_000_000, nowUs = 50_000_000)
        val second = clock.schedule(rawPtsUs = 1_100_000, nowUs = 50_180_000)
        val third = clock.schedule(rawPtsUs = 1_200_000, nowUs = 50_200_000)
        assertEquals(50_100_000, first)
        assertEquals(50_200_000, second)
        assertEquals(50_300_000, third)
    }

    @Test
    fun `earlier arrival lowers the delay immediately`() {
        val clock = PlayoutClock(delayUs = 100_000)
        clock.schedule(rawPtsUs = 0, nowUs = 10_000_000)
        // 30 ms schneller als der erste Frame.
        assertEquals(10_170_000, clock.schedule(rawPtsUs = 100_000, nowUs = 10_070_000))
    }

    @Test
    fun `persistently later arrival is adopted after a window`() {
        val clock = PlayoutClock(delayUs = 100_000, windowUs = 1_000_000)
        clock.schedule(rawPtsUs = 0, nowUs = 0)
        var last = 0L
        // Ab jetzt 200 ms später als zu Beginn, 2 s lang.
        for (i in 1..20) last = clock.schedule(rawPtsUs = i * 100_000L, nowUs = i * 100_000L + 200_000)
        assertEquals(2_000_000L + 200_000 + 100_000, last)
    }

    @Test
    fun `32-bit timestamp wrap continues smoothly`() {
        val clock = PlayoutClock(delayUs = 0)
        val wrap = 1L shl 32
        val before = clock.schedule(rawPtsUs = wrap - 50_000, nowUs = 100_000_000)
        val after = clock.schedule(rawPtsUs = 50_000, nowUs = 100_100_000)
        assertEquals(100_000, after - before)
    }

    @Test
    fun `timestamp jump resets the clock`() {
        val clock = PlayoutClock(delayUs = 100_000)
        clock.schedule(rawPtsUs = 500_000_000, nowUs = 1_000_000)
        // Kamera beginnt neu bei 0.
        assertEquals(1_200_000, clock.schedule(rawPtsUs = 0, nowUs = 1_100_000))
    }

    @Test
    fun `adts header of the doorbell audio`() {
        // AAC-LC, 16 kHz (Index 8), mono, wie von der Klingel gemessen.
        val header = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x60, 0x40, 0x10, 0x1F, 0xFC.toByte())
        val parsed = AdtsHeader.parse(header)!!
        assertEquals(16000, parsed.sampleRate)
        assertEquals(1, parsed.channels)
        assertEquals(2, parsed.objectType)
        assertEquals(7, parsed.headerSize)
        // AAC-LC (2), Index 8, mono: 00010 1000 0001 000
        assertArrayEquals(byteArrayOf(0x14, 0x08), parsed.audioSpecificConfig())
    }

    @Test
    fun `adts header with crc is nine bytes`() {
        val header = byteArrayOf(0xFF.toByte(), 0xF0.toByte(), 0x60, 0x40, 0x10, 0x1F, 0xFC.toByte(), 0, 0)
        assertEquals(9, AdtsHeader.parse(header)!!.headerSize)
    }

    @Test
    fun `non adts data is rejected`() {
        assertNull(AdtsHeader.parse(byteArrayOf(0x12, 0x34, 0x56, 0x78, 0, 0, 0)))
    }
}
