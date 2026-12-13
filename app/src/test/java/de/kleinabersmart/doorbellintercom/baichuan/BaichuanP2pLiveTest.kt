package de.kleinabersmart.doorbellintercom.baichuan

import de.kleinabersmart.doorbellintercom.baichuan.p2p.UdpBcTransport
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * Tests gegen die echte Kamera und Reolinks P2P-Server, nur bei Bedarf (wie BaichuanLiveTest):
 * laufen nur, wenn `~/.config/doorbell-intercom/camera-test.properties` existiert. Die UID wird im
 * Heimnetz über Baichuan gelesen. Ergebnisse in `app/build/baichuan-live/p2p-summary.txt`.
 *
 * Gegensprechen sendet nur Stille (Nullen); an der Klingel ist nichts zu hören.
 */
class BaichuanP2pLiveTest {

    private val credentials = File(System.getProperty("user.home"), ".config/doorbell-intercom/camera-test.properties")
    private val outDir = File("build/baichuan-live").apply { mkdirs() }
    private val summary = StringBuilder()

    private fun props(): Properties {
        assumeTrue("Keine Zugangsdaten in $credentials", credentials.exists())
        return Properties().apply { credentials.inputStream().use(::load) }
    }

    private fun lan(props: Properties) = BcConnection(
        TcpBcTransport(props.getProperty("host"), props.getProperty("port", "9000").toInt()),
        props.getProperty("username", "admin"),
        props.getProperty("password", "")
    )

    @Test
    fun p2pRelayStreamSnapshotAndIdle() {
        val props = props()
        val uid = lan(props).use { it.open(); it.requestUid() }
        assertTrue("UID nicht lesbar", !uid.isNullOrBlank())
        log("UID über Baichuan gelesen: ${uid!!.take(4)}…${uid.takeLast(2)} (${uid.length} Zeichen)")

        val transport = UdpBcTransport(uid, allowRelay = true)
        val connection = BcConnection(transport, props.getProperty("username", "admin"), props.getProperty("password", ""))
        try {
            val started = System.nanoTime()
            connection.open(30_000)
            log("P2P verbunden und angemeldet nach ${ms(started)} ms: ${transport.mode}, ${connection.description}, ${connection.encryption}")

            stream(connection, BaichuanVideoStream.Stream.SUB, seconds = 10)

            val snapStart = System.nanoTime()
            val jpeg = BaichuanSnapshot.fetch(connection, timeoutMs = 10_000)
            File(outDir, "p2p-snapshot.jpg").writeBytes(jpeg)
            log("Standbild über P2P: ${jpeg.size} Bytes in ${ms(snapStart)} ms")

            // Leerlauf: Acks, Heartbeats und Keepalive müssen die Verbindung halten.
            Thread.sleep(15_000)
            assertTrue("Verbindung nach 15 s Leerlauf beendet", connection.isOpen)
            val ability = BaichuanTalkClient(connection).getTalkAbility(0)
            log("Nach 15 s Leerlauf noch offen, TalkAbility: ${ability.sampleRate} Hz")
        } finally {
            connection.close()
            File(outDir, "p2p-summary.txt").writeText(summary.toString())
            println(summary)
        }
    }

    @Test
    fun talkSilenceWhileStreamingOnSharedConnection() {
        val props = props()
        lan(props).use { connection ->
            connection.open()
            var frames = 0
            val video = BaichuanVideoStream(connection, BaichuanVideoStream.Stream.SUB, onMedia = { if (it is BcMedia.Video) frames++ })
            video.start()
            val talk = BaichuanTalkClient(connection)
            val ability = talk.getTalkAbility(0)
            talk.startTalk(0, ability)
            val encoder = BaichuanAdpcm.Encoder()
            val silence = ShortArray(ability.lengthPerEncoder)
            val blockMs = ability.lengthPerEncoder * 1000L / ability.sampleRate
            val framesBefore = frames
            repeat((1000 / blockMs).toInt()) {
                talk.sendTalkAudio(0, encoder.encode(silence, ability.lengthPerEncoder))
                Thread.sleep(blockMs)
            }
            talk.stopTalk(0)
            val framesDuringTalk = frames - framesBefore
            Thread.sleep(1000)
            video.stop()
            log("Talk (Stille, 1 s) neben dem Live-Bild: $framesDuringTalk Frames währenddessen, Verbindung offen: ${connection.isOpen}")
            File(outDir, "talk-summary.txt").writeText(summary.toString())
            println(summary)
            assertTrue("Video stockte während Talk", framesDuringTalk >= 5)
            assertTrue(connection.isOpen)
        }
    }

    private fun stream(connection: BcConnection, stream: BaichuanVideoStream.Stream, seconds: Int) {
        var frames = 0
        var audio = 0
        var bytes = 0L
        var maxGapMs = 0L
        var lastArrival = 0L
        var firstFrameMs = -1L
        val started = System.nanoTime()
        val video = BaichuanVideoStream(connection, stream, onMedia = { media ->
            when (media) {
                is BcMedia.Video -> {
                    val now = System.nanoTime()
                    if (firstFrameMs < 0) firstFrameMs = (now - started) / 1_000_000
                    if (lastArrival > 0) maxGapMs = maxOf(maxGapMs, (now - lastArrival) / 1_000_000)
                    lastArrival = now
                    frames++
                    bytes += media.data.size
                }
                is BcMedia.Aac, is BcMedia.Adpcm -> audio++
                else -> Unit
            }
        })
        video.start()
        Thread.sleep(seconds * 1000L)
        video.stop()
        log("${stream.name} über P2P: erstes Bild nach $firstFrameMs ms, $frames Frames in $seconds s, " +
            "${bytes / 1024 / seconds} KB/s, größte Lücke $maxGapMs ms, $audio Audio-Pakete, übersprungen ${video.skippedBytes}")
        assertTrue("zu wenige Frames über P2P", frames >= seconds * 5)
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    private fun log(line: String) {
        summary.appendLine(line)
    }
}
