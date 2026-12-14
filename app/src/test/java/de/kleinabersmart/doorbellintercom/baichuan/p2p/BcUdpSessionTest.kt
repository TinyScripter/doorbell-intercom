package de.kleinabersmart.doorbellintercom.baichuan.p2p

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Zuverlässigkeitsschicht gegen eine simulierte Kamera auf Loopback, mit Verlust, Vertauschung und Duplikaten. */
class BcUdpSessionTest {

    private val loopback = InetAddress.getLoopbackAddress()
    private lateinit var camera: DatagramSocket
    private lateinit var session: BcUdpSession

    @Before
    fun setUp() {
        camera = DatagramSocket(0, loopback).apply { soTimeout = 3000 }
        val client = DatagramSocket(0, loopback)
        session = BcUdpSession(
            client, InetSocketAddress(loopback, camera.localPort), CLIENT_ID, CAMERA_ID,
            inactivityTimeoutMs = 5000, clock = System::currentTimeMillis
        )
        session.start()
        // Erstes Ack verrät die Adresse des Clients.
        clientAddress = receiveFromClient { it is BcUdp.Ack }.second
    }

    @After
    fun tearDown() {
        session.close()
        camera.close()
    }

    private lateinit var clientAddress: InetSocketAddress

    private fun sendToClient(packet: BcUdp) {
        val bytes = packet.encode()
        camera.send(DatagramPacket(bytes, bytes.size, clientAddress))
    }

    private fun receiveFromClient(accept: (BcUdp) -> Boolean): Pair<BcUdp, InetSocketAddress> {
        val buffer = ByteArray(4096)
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            val packet = DatagramPacket(buffer, buffer.size)
            camera.receive(packet)
            val decoded = BcUdp.decode(buffer, packet.length)
            if (accept(decoded)) return decoded to packet.socketAddress as InetSocketAddress
        }
        throw AssertionError("erwartetes Paket kam nicht")
    }

    private fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var read = 0
        session.setReadTimeout(3000)
        while (read < n) {
            val r = session.input.read(out, read, n - read)
            if (r < 0) fail("Strom endete")
            read += r
        }
        return out
    }

    @Test
    fun `reorders lost and duplicated packets into one stream`() {
        val parts = (0 until 5).map { i -> ByteArray(100) { (i * 10 + it % 10).toByte() } }
        // 0, 2, 2 (Duplikat), 4, dann 1 und 3 nachgereicht.
        for (i in listOf(0, 2, 2, 4)) sendToClient(BcUdp.Data(CLIENT_ID, i, parts[i]))
        assertArrayEquals(parts[0], readExactly(100))

        // Das Ack meldet die Lücke: lückenlos bis 0, danach fehlt 1, 2 da, 3 fehlt, 4 da.
        val ack = receiveFromClient { it is BcUdp.Ack && it.packetId == 0 && it.received.size == 4 }.first as BcUdp.Ack
        assertEquals(CAMERA_ID, ack.connectionId)
        assertArrayEquals(byteArrayOf(0, 1, 0, 1), ack.received)

        sendToClient(BcUdp.Data(CLIENT_ID, 3, parts[3]))
        sendToClient(BcUdp.Data(CLIENT_ID, 1, parts[1]))
        assertArrayEquals(parts.drop(1).reduce(ByteArray::plus), readExactly(400))
        receiveFromClient { it is BcUdp.Ack && it.packetId == 4 && it.received.isEmpty() }
    }

    @Test
    fun `packets for another connection are ignored`() {
        sendToClient(BcUdp.Data(CLIENT_ID + 1, 0, byteArrayOf(9)))
        sendToClient(BcUdp.Data(CLIENT_ID, 0, byteArrayOf(1)))
        assertArrayEquals(byteArrayOf(1), readExactly(1))
    }

    @Test
    fun `outgoing data is split, resent until acked`() {
        val payload = ByteArray(3000) { it.toByte() }
        session.output.write(payload)
        session.output.flush()

        val received = mutableMapOf<Int, ByteArray>()
        while (received.size < 3) {
            val data = receiveFromClient { it is BcUdp.Data }.first as BcUdp.Data
            assertEquals(CAMERA_ID, data.connectionId)
            received[data.packetId] = data.payload
        }
        assertArrayEquals(payload, (0..2).map { received.getValue(it) }.reduce(ByteArray::plus))

        // Ohne Ack kommt alles nach ~500 ms erneut.
        val resent = receiveFromClient { it is BcUdp.Data }.first as BcUdp.Data
        assertTrue(resent.packetId in 0..2)

        // Ack bis 0, dazu 2 einzeln: nur 1 bleibt offen.
        sendToClient(BcUdp.Ack(CLIENT_ID, 0, 0, 0, byteArrayOf(0, 1)))
        Thread.sleep(50)
        drain()
        val again = receiveFromClient { it is BcUdp.Data }.first as BcUdp.Data
        assertEquals(1, again.packetId)
    }

    @Test
    fun `camera disconnect ends the stream with an error`() {
        sendToClient(BcUdp.Discovery(5, P2pXml.c2dDisc(CLIENT_ID, CAMERA_ID).replace("C2D_DISC", "D2C_DISC")))
        session.setReadTimeout(3000)
        try {
            session.input.read(ByteArray(1), 0, 1)
            fail("erwartet: IOException")
        } catch (_: SocketTimeoutException) {
            fail("Verbindungsende nicht erkannt")
        } catch (_: IOException) {
        }
    }

    /** Ein Disconnect mit fremder cid oder did (z. B. verspätet von einer früheren Verbindung) beendet sie nicht. */
    @Test
    fun `foreign disconnect does not end the session`() {
        val disc = P2pXml.c2dDisc(CLIENT_ID, CAMERA_ID).replace("C2D_DISC", "D2C_DISC")
        assertFalse(session.handle(BcUdp.Discovery(1, disc.replace("<cid>$CLIENT_ID<", "<cid>${CLIENT_ID + 1}<"))))
        assertFalse(session.handle(BcUdp.Discovery(2, disc.replace("<did>$CAMERA_ID<", "<did>${CAMERA_ID + 1}<"))))
        assertFalse(session.handle(BcUdp.Discovery(3, disc.replace("<cid>$CLIENT_ID<", "<cid>${CLIENT_ID + 1}<").replace("D2C_DISC", "R2C_DISC"))))
        sendToClient(BcUdp.Data(CLIENT_ID, 0, byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(4), readExactly(1))
    }

    /** close() von einem anderen Thread mitten in start() (Abbruch des Aufbaus) darf nicht werfen. */
    @Test
    fun `close concurrently with start is safe`() {
        repeat(50) {
            val other = BcUdpSession(
                DatagramSocket(0, loopback), InetSocketAddress(loopback, camera.localPort), CLIENT_ID, CAMERA_ID,
                clock = System::currentTimeMillis
            )
            val go = CountDownLatch(1)
            var error: Throwable? = null
            val closer = Thread {
                go.await()
                try {
                    other.close()
                } catch (t: Throwable) {
                    error = t
                }
            }.apply { start() }
            go.countDown()
            other.start()
            closer.join(2000)
            other.close()
            error?.let { throw AssertionError("close() warf", it) }
        }
        // Nach close() startet nichts mehr.
        val closedFirst = BcUdpSession(
            DatagramSocket(0, loopback), InetSocketAddress(loopback, camera.localPort), CLIENT_ID, CAMERA_ID,
            clock = System::currentTimeMillis
        )
        closedFirst.close()
        closedFirst.start()
    }

    @Test
    fun `only packets of this connection count as sign of life`() {
        assertFalse(session.handle(BcUdp.Data(CLIENT_ID + 1, 0, byteArrayOf(1))))
        assertFalse(session.handle(BcUdp.Discovery(1, P2pXml.c2dHb(CLIENT_ID + 1, CAMERA_ID).replace("C2D_HB", "D2C_HB"))))
        assertTrue(session.handle(BcUdp.Discovery(1, P2pXml.c2dHb(CLIENT_ID, CAMERA_ID).replace("C2D_HB", "D2C_HB"))))
        assertTrue(session.handle(BcUdp.Data(CLIENT_ID, 0, byteArrayOf(1))))
    }

    /** Ein steter Strom fremder Pakete (kürzer als das Socket-Polling) darf den Timeout nicht aufhalten. */
    @Test
    fun `foreign packets do not keep a silent connection alive`() {
        val client = DatagramSocket(0, loopback)
        val short = BcUdpSession(
            client, InetSocketAddress(loopback, camera.localPort), CLIENT_ID, CAMERA_ID,
            inactivityTimeoutMs = 500, clock = System::currentTimeMillis
        )
        val failed = CountDownLatch(1)
        short.onFailed = { failed.countDown() }
        short.start()
        val target = InetSocketAddress(loopback, client.localPort)
        try {
            val foreign = BcUdp.Data(CLIENT_ID + 1, 0, byteArrayOf(1)).encode()
            val deadline = System.currentTimeMillis() + 3000
            while (failed.count > 0 && System.currentTimeMillis() < deadline) {
                camera.send(DatagramPacket(foreign, foreign.size, target))
                Thread.sleep(50)
            }
            assertTrue("Inaktivität nicht erkannt", failed.await(0, TimeUnit.MILLISECONDS))
        } finally {
            short.close()
        }
    }

    @Test
    fun `heartbeats keep the mapping open`() {
        val hb = receiveFromClient { it is BcUdp.Discovery }.first as BcUdp.Discovery
        assertEquals("C2D_HB", P2pXml.type(hb.xml))
        assertEquals(CLIENT_ID, P2pXml.int(hb.xml, "cid"))
        assertEquals(CAMERA_ID, P2pXml.int(hb.xml, "did"))
    }

    /** Wirft alles weg, was schon im Empfangspuffer liegt. */
    private fun drain() {
        camera.soTimeout = 1
        try {
            while (true) camera.receive(DatagramPacket(ByteArray(4096), 4096))
        } catch (_: SocketTimeoutException) {
        } finally {
            camera.soTimeout = 3000
        }
    }

    private companion object {
        const val CLIENT_ID = 82001
        const val CAMERA_ID = 96
    }
}
