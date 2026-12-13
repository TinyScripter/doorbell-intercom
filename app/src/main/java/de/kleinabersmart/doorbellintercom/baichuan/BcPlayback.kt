package de.kleinabersmart.doorbellintercom.baichuan

import kotlin.math.abs

/**
 * Hilfen für die Wiedergabe des Baichuan-Streams, ohne Android-Abhängigkeiten (Unit-Tests):
 * NAL-Units zerlegen, Frames takten und den ADTS-Kopf des Tons lesen.
 */
internal object NalUnits {

    /** Start (nach dem Startcode) und Ende jeder NAL-Unit in einem Annex-B-Frame. */
    fun split(data: ByteArray): List<IntRange> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexed { index, start ->
            var end = if (index + 1 < starts.size) starts[index + 1] - 3 else data.size
            // Vierstelliger Startcode (00 00 00 01) und Füllnullen gehören nicht zur Unit.
            while (end > start && data[end - 1].toInt() == 0) end--
            start until end
        }
    }

    private fun h264Type(data: ByteArray, unit: IntRange) = data[unit.first].toInt() and 0x1F
    private fun h265Type(data: ByteArray, unit: IntRange) = (data[unit.first].toInt() shr 1) and 0x3F

    /**
     * Codec-Konfiguration für MediaCodec aus einem I-Frame, jeweils mit Startcode: H.264 liefert
     * SPS und PPS als csd-0 und csd-1, H.265 VPS, SPS und PPS zusammen als csd-0. Null, wenn
     * etwas fehlt.
     */
    fun codecConfig(codec: BcMedia.VideoCodec, frame: ByteArray): List<ByteArray>? {
        val units = split(frame).filter { !it.isEmpty() }
        fun find(type: Int, typeOf: (ByteArray, IntRange) -> Int) =
            units.firstOrNull { typeOf(frame, it) == type }?.let { START_CODE + frame.copyOfRange(it.first, it.last + 1) }
        return when (codec) {
            BcMedia.VideoCodec.H264 -> {
                val sps = find(7, ::h264Type) ?: return null
                val pps = find(8, ::h264Type) ?: return null
                listOf(sps, pps)
            }
            BcMedia.VideoCodec.H265 -> {
                val vps = find(32, ::h265Type) ?: return null
                val sps = find(33, ::h265Type) ?: return null
                val pps = find(34, ::h265Type) ?: return null
                listOf(vps + sps + pps)
            }
        }
    }

    private val START_CODE = byteArrayOf(0, 0, 0, 1)
}

/**
 * Taktet Video-Frames nach den Zeitstempeln der Kamera statt nach ihrer Ankunft: Netzwerk-Schwankungen
 * würden sonst als Ruckeln sichtbar. Jeder Frame erscheint um [delayUs] später als der bisher schnellste
 * Transport es erlaubt hätte; das ist der Jitter-Puffer und zugleich die zusätzliche Verzögerung.
 *
 * Kommen Frames früher an als erwartet (Netz wieder schneller, Uhr der Kamera geht vor), sinkt die
 * Verzögerung sofort. Kommen sie über ein ganzes Fenster ([windowUs]) später an, wird der neue
 * Rückstand übernommen, statt jeden Frame verspätet zu zeigen. Nicht threadsicher.
 */
internal class PlayoutClock(
    private val delayUs: Long,
    private val windowUs: Long = 2_000_000L,
    /** Größere Sprünge gelten als neuer Stream (Zeitstempel der Kamera neu gestartet). */
    private val resetUs: Long = 3_000_000L
) {
    private var started = false
    private var lastRawPts = 0L
    private var wrapBase = 0L
    /** Ankunftszeit minus Zeitstempel des bisher schnellsten Frames. */
    private var offset = 0L
    private var windowStart = 0L
    private var windowMin = Long.MAX_VALUE

    /**
     * Zeitpunkt (in der Zeitbasis von [nowUs]), zu dem der Frame mit dem Kamera-Zeitstempel
     * [rawPtsUs] (32 Bit, läuft über) gezeigt werden soll.
     */
    fun schedule(rawPtsUs: Long, nowUs: Long): Long {
        val pts = unwrap(rawPtsUs)
        val transit = nowUs - pts
        if (!started || abs(transit - offset) > resetUs) {
            started = true
            offset = transit
            windowStart = nowUs
            windowMin = transit
        } else {
            if (transit < offset) offset = transit
            windowMin = minOf(windowMin, transit)
            if (nowUs - windowStart >= windowUs) {
                // Das ganze Fenster über später als erwartet: dauerhaft langsamer, übernehmen.
                if (windowMin > offset) offset = windowMin
                windowStart = nowUs
                windowMin = transit
            }
        }
        return pts + offset + delayUs
    }

    private fun unwrap(raw: Long): Long {
        if (started && raw < lastRawPts - HALF_RANGE) wrapBase += FULL_RANGE
        lastRawPts = raw
        return wrapBase + raw
    }

    private companion object {
        const val FULL_RANGE = 1L shl 32
        const val HALF_RANGE = 1L shl 31
    }
}

/**
 * Die für den Decoder nötigen Felder des ADTS-Kopfs vor jedem AAC-Frame. Der Decoder bekommt die
 * Frames ohne diesen Kopf und stattdessen [audioSpecificConfig] als csd-0: Das Erkennen von ADTS
 * (KEY_IS_ADTS) beherrschen nicht alle Decoder, im Emulator kam damit kein Ton heraus.
 */
internal data class AdtsHeader(
    val sampleRate: Int,
    val channels: Int,
    /** MPEG-4 Audio Object Type, 2 = AAC-LC. */
    val objectType: Int,
    private val sampleRateIndex: Int,
    /** 7 Byte, mit CRC 9. */
    val headerSize: Int
) {
    /** AudioSpecificConfig (ISO 14496-3): Object Type, Abtastraten-Index, Kanalanzahl. */
    fun audioSpecificConfig(): ByteArray = byteArrayOf(
        ((objectType shl 3) or (sampleRateIndex shr 1)).toByte(),
        (((sampleRateIndex and 0x01) shl 7) or (channels shl 3)).toByte()
    )

    companion object {
        private val SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
        )

        fun parse(frame: ByteArray): AdtsHeader? {
            if (frame.size < 7) return null
            val b0 = frame[0].toInt() and 0xFF
            val b1 = frame[1].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) return null
            val b2 = frame[2].toInt() and 0xFF
            val b3 = frame[3].toInt() and 0xFF
            val rateIndex = (b2 shr 2) and 0x0F
            if (rateIndex >= SAMPLE_RATES.size) return null
            val channels = ((b2 and 0x01) shl 2) or (b3 shr 6)
            if (channels == 0) return null
            // protection_absent = 0: zwei Byte CRC folgen dem Kopf.
            val headerSize = if (b1 and 0x01 == 0) 9 else 7
            if (frame.size < headerSize) return null
            return AdtsHeader(SAMPLE_RATES[rateIndex], channels, (b2 shr 6) + 1, rateIndex, headerSize)
        }
    }
}
