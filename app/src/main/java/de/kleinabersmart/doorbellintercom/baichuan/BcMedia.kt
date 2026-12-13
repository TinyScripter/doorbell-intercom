package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Inhalt des Live-Streams (BcMedia): Stream-Infos, Video-Frames und Audio. Format portiert aus
 * Neolink (crates/core/src/bcmedia/model.rs und de.rs, AGPL-3.0-or-later), siehe
 * THIRD_PARTY_NOTICES.md. Alle Zahlen sind Little-Endian, jedes Paket ist auf 8 Byte aufgefüllt.
 */
sealed class BcMedia {

    /** Steht am Anfang des Streams. */
    data class Info(val width: Int, val height: Int, val fps: Int) : BcMedia()

    enum class VideoCodec(val mimeType: String) {
        H264("video/avc"),
        H265("video/hevc")
    }

    /** Ein Video-Frame als Annex-B-NAL-Units (mit Startcodes). */
    class Video(
        val codec: VideoCodec,
        val keyFrame: Boolean,
        /** Zeitstempel der Kamera in Mikrosekunden; läuft nach gut 71 Minuten über (32 Bit). */
        val microseconds: Long,
        val data: ByteArray
    ) : BcMedia()

    /** AAC mit ADTS-Kopf. */
    class Aac(val data: ByteArray) : BcMedia()

    /** IMA-ADPCM im DVI-4-Layout: 4 Byte Prädiktor-Zustand, danach ein Block Samples. */
    class Adpcm(val data: ByteArray) : BcMedia()
}

/**
 * Setzt BcMedia-Pakete aus den Binärdaten der Baichuan-Nachrichten zusammen; ein Paket (z. B.
 * ein I-Frame) kann sich über mehrere Nachrichten verteilen, eine Nachricht mehrere Pakete
 * enthalten. Nicht threadsicher: nur vom Lese-Thread der Verbindung aus füttern.
 */
class BcMediaParser(private val onMedia: (BcMedia) -> Unit) {

    private var buffer = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    /** Übersprungene Bytes, seit der Strom zuletzt nicht zu einem bekannten Paket passte. */
    var skippedBytes = 0L
        private set

    fun feed(data: ByteArray) {
        append(data)
        while (true) {
            val available = end - start
            if (available < 4) break
            val magic = intAt(start)
            if (!isKnownMagic(magic)) {
                resync()
                continue
            }
            val consumed = try {
                parsePacket(magic, available) ?: break // unvollständig: auf weitere Daten warten
            } catch (e: MalformedPacket) {
                Log.w(TAG, "Ungültiges BcMedia-Paket (${e.message}), suche nächsten Anfang")
                start += 1
                resync()
                continue
            }
            start += consumed
        }
        compact()
    }

    /**
     * Zerlegt das Paket ab [start]. Gibt die verbrauchten Bytes zurück oder null, wenn noch Daten
     * fehlen.
     */
    private fun parsePacket(magic: Int, available: Int): Int? = when {
        magic == MAGIC_INFO_V1 || magic == MAGIC_INFO_V2 -> {
            if (available < INFO_SIZE) null else {
                val headerSize = intAt(start + 4)
                if (headerSize != INFO_SIZE) throw MalformedPacket("Info-Größe $headerSize")
                val width = intAt(start + 8)
                val height = intAt(start + 12)
                val fps = buffer[start + 17].toInt() and 0xFF
                onMedia(BcMedia.Info(width, height, fps))
                INFO_SIZE
            }
        }
        magic in MAGIC_IFRAME_FIRST..MAGIC_IFRAME_LAST -> parseVideo(available, keyFrame = true)
        magic in MAGIC_PFRAME_FIRST..MAGIC_PFRAME_LAST -> parseVideo(available, keyFrame = false)
        magic == MAGIC_AAC -> {
            if (available < 8) null else {
                val payloadSize = shortAt(start + 4)
                val total = 8 + payloadSize + padding(payloadSize)
                if (available < total) null else {
                    onMedia(BcMedia.Aac(buffer.copyOfRange(start + 8, start + 8 + payloadSize)))
                    total
                }
            }
        }
        magic == MAGIC_ADPCM -> {
            if (available < 12) null else {
                val payloadSize = shortAt(start + 4)
                if (shortAt(start + 8) != ADPCM_DATA_MAGIC) throw MalformedPacket("ADPCM-Kennung")
                if (payloadSize < ADPCM_SUB_HEADER) throw MalformedPacket("ADPCM-Größe $payloadSize")
                val total = 8 + payloadSize + padding(payloadSize)
                if (available < total) null else {
                    val dataStart = start + 8 + ADPCM_SUB_HEADER
                    onMedia(BcMedia.Adpcm(buffer.copyOfRange(dataStart, dataStart + payloadSize - ADPCM_SUB_HEADER)))
                    total
                }
            }
        }
        else -> throw MalformedPacket("Magic %08x".format(magic))
    }

    /**
     * Kopf: Magic, Codec ("H264"/"H265"), Nutzdaten-Größe, Größe des Zusatzkopfs, Mikrosekunden,
     * unbekannt (je 4 Byte), dann Zusatzkopf, Nutzdaten und Auffüllung.
     */
    private fun parseVideo(available: Int, keyFrame: Boolean): Int? {
        if (available < VIDEO_HEADER_SIZE) return null
        val codec = when (String(buffer, start + 4, 4, Charsets.US_ASCII)) {
            "H264" -> BcMedia.VideoCodec.H264
            "H265" -> BcMedia.VideoCodec.H265
            else -> throw MalformedPacket("Video-Codec")
        }
        val payloadSize = intAt(start + 8)
        val extraHeader = intAt(start + 12)
        if (payloadSize !in 0..MAX_PAYLOAD || extraHeader !in 0..MAX_EXTRA_HEADER) {
            throw MalformedPacket("Video-Größe $payloadSize/$extraHeader")
        }
        val microseconds = intAt(start + 16).toLong() and 0xFFFFFFFFL
        val dataStart = VIDEO_HEADER_SIZE + extraHeader
        val total = dataStart + payloadSize + padding(payloadSize)
        if (available < total) return null
        val data = buffer.copyOfRange(start + dataStart, start + dataStart + payloadSize)
        onMedia(BcMedia.Video(codec, keyFrame, microseconds, data))
        return total
    }

    /** Springt zum nächsten bekannten Paketanfang oder verwirft alles bis auf die letzten 3 Bytes. */
    private fun resync() {
        var pos = start
        while (pos + 4 <= end && !isKnownMagic(intAt(pos))) pos++
        if (pos + 4 > end) pos = maxOf(start, end - 3)
        skippedBytes += pos - start
        start = pos
    }

    private fun append(data: ByteArray) {
        if (end + data.size > buffer.size) {
            compact()
            if (end + data.size > buffer.size) {
                buffer = buffer.copyOf(maxOf(buffer.size * 2, end + data.size))
            }
        }
        System.arraycopy(data, 0, buffer, end, data.size)
        end += data.size
    }

    private fun compact() {
        if (start == 0) return
        System.arraycopy(buffer, start, buffer, 0, end - start)
        end -= start
        start = 0
    }

    private fun intAt(pos: Int) = ByteBuffer.wrap(buffer, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun shortAt(pos: Int) = ByteBuffer.wrap(buffer, pos, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    private class MalformedPacket(message: String) : Exception(message)

    companion object {
        private const val TAG = "BcMediaParser"

        // Magics als Little-Endian-Int (Neolink bcmedia/model.rs). I- und P-Frames enthalten die
        // Kanalnummer als letzte Ziffer: "00dc".."09dc" bzw. "10dc".."19dc".
        const val MAGIC_INFO_V1 = 0x31303031
        const val MAGIC_INFO_V2 = 0x32303031
        const val MAGIC_IFRAME_FIRST = 0x63643030
        const val MAGIC_IFRAME_LAST = 0x63643039
        const val MAGIC_PFRAME_FIRST = 0x63643130
        const val MAGIC_PFRAME_LAST = 0x63643139
        const val MAGIC_AAC = 0x62773530
        const val MAGIC_ADPCM = 0x62773130
        private const val ADPCM_DATA_MAGIC = 0x0100
        private const val ADPCM_SUB_HEADER = 4

        /** Info-Paket samt Magic; steht auch als "Kopfgröße" im Paket. */
        private const val INFO_SIZE = 32
        private const val VIDEO_HEADER_SIZE = 24
        private const val MAX_PAYLOAD = 8 shl 20
        private const val MAX_EXTRA_HEADER = 1024

        private fun isKnownMagic(magic: Int) =
            magic == MAGIC_INFO_V1 || magic == MAGIC_INFO_V2 ||
                magic in MAGIC_IFRAME_FIRST..MAGIC_IFRAME_LAST ||
                magic in MAGIC_PFRAME_FIRST..MAGIC_PFRAME_LAST ||
                magic == MAGIC_AAC || magic == MAGIC_ADPCM

        private fun padding(size: Int) = (8 - size % 8) % 8
    }
}
