package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.Properties

/**
 * Test gegen die echte Kamera, nur bei Bedarf: läuft nur, wenn
 * `~/.config/doorbell-intercom/camera-test.properties` existiert (host, port, username, password),
 * und wird sonst übersprungen. Schreibt Video, Audio, Standbild und eine Zusammenfassung nach
 * `app/build/baichuan-live/`. Erzeugt keinen Ton an der Klingel.
 */
class BaichuanLiveTest {

    private val credentials = File(System.getProperty("user.home"), ".config/doorbell-intercom/camera-test.properties")
    private val outDir = File("build/baichuan-live").apply { mkdirs() }
    private val summary = StringBuilder()

    @Test
    fun streamSnapshotAndTalkAbility() {
        assumeTrue("Keine Zugangsdaten in $credentials", credentials.exists())
        val props = Properties().apply { credentials.inputStream().use(::load) }
        val connection = BcConnection(
            TcpBcTransport(props.getProperty("host"), props.getProperty("port", "9000").toInt()),
            props.getProperty("username", "admin"),
            props.getProperty("password", "")
        )
        try {
            val loginStart = System.nanoTime()
            connection.open()
            log("Login: ${ms(loginStart)} ms, Verschlüsselung ${connection.encryption}")

            for (stream in listOf(BaichuanVideoStream.Stream.SUB, BaichuanVideoStream.Stream.MAIN)) {
                record(connection, stream, seconds = if (stream == BaichuanVideoStream.Stream.SUB) 8 else 4)
            }

            val snapStart = System.nanoTime()
            val jpeg = BaichuanSnapshot.fetch(connection)
            File(outDir, "snapshot.jpg").writeBytes(jpeg)
            log("Standbild: ${jpeg.size} Bytes in ${ms(snapStart)} ms, JPEG-Kennung ${jpeg.take(2).joinToString("") { "%02x".format(it) }}")

            val ability = BaichuanTalkClient(connection).getTalkAbility(0)
            log("TalkAbility über dieselbe Verbindung: $ability")
        } finally {
            connection.close()
            File(outDir, "summary.txt").writeText(summary.toString())
            println(summary)
        }
    }

    private fun record(connection: BcConnection, stream: BaichuanVideoStream.Stream, seconds: Int) {
        val name = stream.name.lowercase()
        var videoOut: FileOutputStream? = null
        val audioOut = FileOutputStream(File(outDir, "$name.audio"))
        var infos = 0
        var frames = 0
        var keyFrames = 0
        var videoBytes = 0L
        var audioPackets = 0
        var audioType = "-"
        var firstKeyAt = -1L
        var firstMicros = -1L
        var lastMicros = -1L
        var maxGapMs = 0L
        var lastArrival = 0L
        var resolution = "-"
        var codec = "-"
        val nalTypes = sortedSetOf<Int>()
        val started = System.nanoTime()

        val video = BaichuanVideoStream(connection, stream, onMedia = { media ->
            val now = System.nanoTime()
            when (media) {
                is BcMedia.Info -> {
                    infos++
                    resolution = "${media.width}x${media.height} @ ${media.fps}"
                }
                is BcMedia.Video -> {
                    val out = videoOut ?: FileOutputStream(File(outDir, "$name.${media.codec.name.lowercase()}")).also {
                        codec = media.codec.name
                        videoOut = it
                    }
                    out.write(media.data)
                    frames++
                    videoBytes += media.data.size
                    if (media.keyFrame) {
                        keyFrames++
                        if (firstKeyAt < 0) firstKeyAt = (now - started) / 1_000_000
                        nalTypes.addAll(nalTypes(media.data, media.codec))
                    }
                    if (firstMicros < 0) firstMicros = media.microseconds
                    lastMicros = media.microseconds
                    if (lastArrival > 0) maxGapMs = maxOf(maxGapMs, (now - lastArrival) / 1_000_000)
                    lastArrival = now
                }
                is BcMedia.Aac -> {
                    audioPackets++
                    audioType = "AAC"
                    audioOut.write(media.data)
                }
                is BcMedia.Adpcm -> {
                    audioPackets++
                    audioType = "ADPCM (${media.data.size} Bytes/Block)"
                    audioOut.write(media.data)
                }
            }
        })
        video.start()
        log("$name: Start bestätigt nach ${ms(started)} ms")
        Thread.sleep(seconds * 1000L)
        video.stop()
        videoOut?.close()
        audioOut.close()
        val camSeconds = if (lastMicros > firstMicros) (lastMicros - firstMicros) / 1e6 else 0.0
        log(
            "$name: Info $infos× ($resolution), $codec, $frames Frames (davon $keyFrames I-Frames), " +
                "%.1f fps laut Kamerazeit, %d KB, erster I-Frame nach %d ms, größte Lücke %d ms, NAL-Typen im I-Frame %s, "
                    .format(if (camSeconds > 0) (frames - 1) / camSeconds else 0.0, videoBytes / 1024, firstKeyAt, maxGapMs, nalTypes) +
                "Audio $audioPackets× $audioType, übersprungene Bytes ${video.skippedBytes}"
        )
    }

    /** NAL-Typen hinter den Annex-B-Startcodes, um SPS/PPS (bzw. VPS) im I-Frame zu erkennen. */
    private fun nalTypes(data: ByteArray, codec: BcMedia.VideoCodec): Set<Int> {
        val types = mutableSetOf<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                val b = data[i + 3].toInt() and 0xFF
                types += if (codec == BcMedia.VideoCodec.H264) b and 0x1F else (b shr 1) and 0x3F
                i += 3
            } else {
                i++
            }
        }
        return types
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    private fun log(line: String) {
        summary.appendLine(line)
    }
}
