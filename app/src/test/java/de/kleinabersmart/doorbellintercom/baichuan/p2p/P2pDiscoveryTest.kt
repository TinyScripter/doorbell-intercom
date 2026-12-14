package de.kleinabersmart.doorbellintercom.baichuan.p2p

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * P2P-Aufbau gegen nachgebaute Reolink-Server auf Loopback: Lookup (M2C_Q_R), Register (R2C_C_R)
 * und ein Relay, das sich wie die Kamera verhält (D2C_CFM, danach Data/Ack).
 */
class P2pDiscoveryTest {

    private val loopback = InetAddress.getLoopbackAddress()
    private val servers = CopyOnWriteArrayList<FakeServer>()

    @After
    fun tearDown() = servers.forEach(FakeServer::close)

    /** Ein UDP-Server, der auf jedes Paket mit [respond] antwortet (null = keine Antwort). */
    private inner class FakeServer(val respond: (BcUdp, InetSocketAddress) -> List<BcUdp>) {
        val socket = DatagramSocket(0, loopback)
        val address = InetSocketAddress(loopback, socket.localPort)
        val received = CopyOnWriteArrayList<BcUdp>()
        init {
            receiveLoop()
        }

        private fun receiveLoop() = Thread {
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val decoded = BcUdp.decode(buffer, packet.length)
                    received += decoded
                    for (reply in respond(decoded, packet.socketAddress as InetSocketAddress)) {
                        val bytes = reply.encode()
                        socket.send(DatagramPacket(bytes, bytes.size, packet.socketAddress))
                    }
                }
            } catch (_: SocketException) {
            }
        }.apply { isDaemon = true; start() }

        fun close() = socket.close()
    }

    private fun server(respond: (BcUdp, InetSocketAddress) -> List<BcUdp>) = FakeServer(respond).also { servers += it }

    private fun ipPort(tag: String, address: InetSocketAddress) =
        "<$tag><ip>${address.address.hostAddress}</ip><port>${address.port}</port></$tag>"

    /**
     * Relay, das die Kamera spielt: bestätigt C2D_T und schickt "hallo", bis der Client es
     * bestätigt (eine echte Kamera sendet unbestätigte Pakete ebenfalls neu).
     */
    private fun relay(cameraId: Int): FakeServer {
        var clientId = 0
        return server { packet, _ ->
            when {
                packet is BcUdp.Discovery && P2pXml.type(packet.xml) == "C2D_T" -> {
                    clientId = P2pXml.int(packet.xml, "cid")!!
                    val sid = P2pXml.int(packet.xml, "sid")!!
                    listOf(BcUdp.Discovery(packet.tid, "<P2P><D2C_CFM><sid>${sid.toUInt()}</sid><conn>relay</conn>" +
                        "<rsp>0</rsp><cid>$clientId</cid><did>$cameraId</did><time_r>0</time_r></D2C_CFM></P2P>"))
                }
                packet is BcUdp.Ack && packet.packetId == -1 -> listOf(BcUdp.Data(clientId, 0, "hallo".toByteArray()))
                else -> emptyList()
            }
        }
    }

    private fun register(relay: InetSocketAddress, rsp: Int = 0) = server { packet, _ ->
        if (packet is BcUdp.Discovery && P2pXml.type(packet.xml) == "C2R_C") {
            listOf(BcUdp.Discovery(packet.tid, "<P2P><R2C_C_R>${ipPort("relay", relay)}<nat>NULL</nat>" +
                "<sid>3000000000</sid><rsp>$rsp</rsp><ac>1</ac></R2C_C_R></P2P>"))
        } else emptyList()
    }

    private fun lookup(register: InetSocketAddress, relay: InetSocketAddress) = server { packet, _ ->
        if (packet is BcUdp.Discovery && P2pXml.type(packet.xml) == "C2M_Q") {
            listOf(BcUdp.Discovery(packet.tid, "<P2P><M2C_Q_R>${ipPort("reg", register)}${ipPort("relay", relay)}" +
                "<mtu>1350</mtu><rsp>0</rsp></M2C_Q_R></P2P>"))
        } else emptyList()
    }

    @Test
    fun `connects over the relay and carries data both ways`() {
        val relay = relay(cameraId = 735)
        val register = register(relay.address)
        val lookup = lookup(register.address, relay.address)
        val silent = server { _, _ -> emptyList() } // Ein Server, der nie antwortet, stört nicht.

        val transport = UdpBcTransport("95270000YGAKNWKJ", allowRelay = true, servers = listOf(silent.address, lookup.address))
        val started = System.currentTimeMillis()
        transport.connect(10_000)
        assertEquals(P2pMode.RELAY, transport.mode)
        assertTrue("Aufbau dauerte zu lange", System.currentTimeMillis() - started < 3000)

        transport.setReadTimeout(3000)
        val hello = ByteArray(5)
        var read = 0
        while (read < 5) read += transport.input.read(hello, read, 5 - read)
        assertArrayEquals("hallo".toByteArray(), hello)

        transport.output.write("login".toByteArray())
        transport.output.flush()
        val deadline = System.currentTimeMillis() + 3000
        while (relay.received.none { it is BcUdp.Data } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val data = relay.received.first { it is BcUdp.Data } as BcUdp.Data
        assertEquals(735, data.connectionId)
        assertArrayEquals("login".toByteArray(), data.payload)

        // Registrierung enthält UID und Relay; die Bestätigung kommt im Hintergrund nach.
        val c2rC = register.received.filterIsInstance<BcUdp.Discovery>().first { P2pXml.type(it.xml) == "C2R_C" }
        assertEquals("95270000YGAKNWKJ", P2pXml.value(c2rC.xml, "uid"))
        assertEquals(relay.address.port, P2pXml.address(c2rC.xml, "relay")!!.port)
        while (register.received.none { it is BcUdp.Discovery && P2pXml.type(it.xml) == "C2R_CFM" } &&
            System.currentTimeMillis() < deadline) Thread.sleep(20)
        val cfm = register.received.filterIsInstance<BcUdp.Discovery>().first { P2pXml.type(it.xml) == "C2R_CFM" }
        assertEquals("relay", P2pXml.value(cfm.xml, "conn"))
        assertEquals(735, P2pXml.int(cfm.xml, "did"))

        transport.close()
        Thread.sleep(100)
        assertTrue("Kamera erfährt vom Ende", relay.received.any { it is BcUdp.Discovery && P2pXml.type(it.xml) == "C2D_DISC" })
    }

    @Test
    fun `unknown camera is reported as not registered`() {
        val relay = relay(cameraId = 1)
        val register = register(relay.address, rsp = -3)
        val lookup = lookup(register.address, relay.address)
        try {
            P2pDiscovery("UNKNOWN", allowRelay = true, servers = listOf(lookup.address)).connect(2500)
            fail("erwartet: P2pException")
        } catch (e: P2pException) {
            assertEquals(P2pException.Reason.CAMERA_NOT_REGISTERED, e.reason)
        }
    }

    @Test
    fun `rejection without addresses is recognised as not registered`() {
        val relay = relay(cameraId = 1)
        val register = server { packet, _ ->
            if (packet is BcUdp.Discovery && P2pXml.type(packet.xml) == "C2R_C") {
                listOf(BcUdp.Discovery(packet.tid, "<P2P><R2C_C_R><sid>0</sid><rsp>-1</rsp></R2C_C_R></P2P>"))
            } else emptyList()
        }
        val lookup = lookup(register.address, relay.address)
        try {
            P2pDiscovery("OFFLINE", allowRelay = true, servers = listOf(lookup.address)).connect(2500)
            fail("erwartet: P2pException")
        } catch (e: P2pException) {
            assertEquals(P2pException.Reason.CAMERA_NOT_REGISTERED, e.reason)
            assertTrue(e.message!!, e.message!!.contains("rsp -1"))
        }
    }

    @Test
    fun `without relay permission and no direct path the connect fails`() {
        val relay = relay(cameraId = 1)
        val register = register(relay.address)
        val lookup = lookup(register.address, relay.address)
        try {
            P2pDiscovery("UID", allowRelay = false, servers = listOf(lookup.address)).connect(2000)
            fail("erwartet: P2pException")
        } catch (e: P2pException) {
            assertEquals(P2pException.Reason.CONNECT_FAILED, e.reason)
        }
        assertTrue("Relay darf nicht benutzt werden", relay.received.isEmpty())
    }

    @Test
    fun `no answering server is reported as unreachable`() {
        val silent = server { _, _ -> emptyList() }
        try {
            P2pDiscovery("UID", allowRelay = true, servers = listOf(silent.address)).connect(1500)
            fail("erwartet: P2pException")
        } catch (e: P2pException) {
            assertEquals(P2pException.Reason.SERVERS_UNREACHABLE, e.reason)
        }
    }
}
