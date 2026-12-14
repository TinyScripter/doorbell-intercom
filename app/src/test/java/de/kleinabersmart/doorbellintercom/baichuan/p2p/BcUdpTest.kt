package de.kleinabersmart.doorbellintercom.baichuan.p2p

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Byte-genau gegen die Beispielpakete aus Neolink (crates/core/src/bcudp/samples, AGPL-3.0-or-later). */
class BcUdpTest {

    private fun sample(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("bcudp/$name")!!.use { it.readBytes() }

    @Test
    fun `ack sample decodes and re-encodes byte for byte`() {
        val raw = sample("udp_ack.bin")
        val ack = BcUdp.decode(raw) as BcUdp.Ack
        assertEquals(80, ack.connectionId)
        assertEquals(2439, ack.packetId)
        assertArrayEquals(raw, ack.encode())
    }

    @Test
    fun `data sample decodes and re-encodes byte for byte`() {
        val raw = sample("udp_data.bin")
        val data = BcUdp.decode(raw) as BcUdp.Data
        assertEquals(82000, data.connectionId)
        assertEquals(2439, data.packetId)
        assertEquals(1176, data.payload.size)
        assertArrayEquals(raw, data.encode())
    }

    @Test
    fun `discovery samples decode with checksum and xor`() {
        val disc = BcUdp.decode(sample("udp_negotiate_disc.bin")) as BcUdp.Discovery
        assertEquals(96, disc.tid)
        assertEquals("C2D_DISC", P2pXml.type(disc.xml))
        assertEquals(82000, P2pXml.int(disc.xml, "cid"))
        assertEquals(80, P2pXml.int(disc.xml, "did"))

        val camT = BcUdp.decode(sample("udp_negotiate_camt.bin")) as BcUdp.Discovery
        assertEquals(113, camT.tid)
        assertEquals("D2C_T", P2pXml.type(camT.xml))
        assertEquals(62098713, P2pXml.int(camT.xml, "sid"))
        assertEquals("local", P2pXml.value(camT.xml, "conn"))
        assertEquals(82001, P2pXml.int(camT.xml, "cid"))
        assertEquals(96, P2pXml.int(camT.xml, "did"))

        val clientT = BcUdp.decode(sample("udp_negotiate_clientt.bin")) as BcUdp.Discovery
        assertEquals(1101, clientT.tid)
        assertEquals("C2D_T", P2pXml.type(clientT.xml))
        assertEquals(1350, P2pXml.int(clientT.xml, "mtu"))

        val cfm = BcUdp.decode(sample("udp_negotiate_camcfm.bin")) as BcUdp.Discovery
        assertEquals("D2C_CFM", P2pXml.type(cfm.xml))
        assertEquals(0, P2pXml.int(cfm.xml, "rsp"))
        assertEquals(96, P2pXml.int(cfm.xml, "did"))
    }

    @Test
    fun `discovery round trip keeps tid and xml`() {
        val packet = BcUdp.Discovery(87, P2pXml.c2dHb(-376737975, 49))
        assertEquals(packet, BcUdp.decode(packet.encode()))
    }

    @Test
    fun `xml crypto sample matches plaintext`() {
        assertArrayEquals(sample("xml_crypto_sample1_plaintext.bin"), BcUdp.xor(87, sample("xml_crypto_sample1.bin")))
    }

    @Test
    fun `recorded datagrams all decode`() {
        for (i in 0..9) {
            val raw = sample("udp_multi_$i.bin")
            var offset = 0
            // Eine Datei kann mehrere Pakete hintereinander enthalten.
            while (offset < raw.size) {
                val packet = BcUdp.decode(raw.copyOfRange(offset, raw.size))
                offset += packet.encode().size
            }
            assertEquals(raw.size, offset)
        }
    }

    @Test(expected = IOException::class)
    fun `corrupted discovery checksum is rejected`() {
        val raw = sample("udp_negotiate_camt.bin")
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        BcUdp.decode(raw)
    }

    @Test(expected = IOException::class)
    fun `truncated data packet is rejected`() {
        val raw = sample("udp_data.bin")
        BcUdp.decode(raw, raw.size - 1)
    }

    @Test
    fun `crc matches the bc variant`() {
        // CRC-32 mit Startwert 0 und ohne Schluss-XOR: "123456789" → 0x2DFD2D88.
        assertEquals(0x2DFD2D88, BcUdp.crc("123456789".toByteArray()))
    }

    @Test
    fun `xml address parsing rejects invalid entries`() {
        val xml = "<P2P><M2C_Q_R><reg><ip>18.162.200.47</ip><port>58200</port></reg>" +
            "<relay><ip>18.162.200.0</ip><port>58100</port></relay><log><ip>1.2.3.4</ip><port>0</port></log>" +
            "<t><ip>64:ff9b::1</ip><port>9996</port></t></M2C_Q_R></P2P>"
        assertEquals("M2C_Q_R", P2pXml.type(xml))
        assertEquals(58200, P2pXml.address(xml, "reg")!!.port)
        assertNull("letzte Stelle 0", P2pXml.address(xml, "relay"))
        assertNull("Port 0", P2pXml.address(xml, "log"))
        assertNull("kein IPv4", P2pXml.address(xml, "t"))
    }

    @Test
    fun `sid above int range survives`() {
        val xml = P2pXml.c2dT(-1_000_000_000, "relay", 38000)
        assertTrue(xml.contains("<sid>3294967296</sid>"))
        assertEquals(-1_000_000_000, P2pXml.int(xml, "sid"))
    }

    /** Little-endian Ints, aufgefüllt auf [length] Bytes. */
    private fun packet(length: Int, vararg ints: Int): ByteArray =
        ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).apply { ints.forEach(::putInt) }.array()

    @Test
    fun `negative size field is rejected as IOException for every packet type`() {
        val packets = mapOf(
            // magic, connectionId, 0, packetId, size
            "data" to packet(64, BcUdp.MAGIC_DATA, 80, 0, 1, -1),
            // magic, connectionId, 0, groupId, packetId, latency, size
            "ack" to packet(64, BcUdp.MAGIC_ACK, 80, 0, 0, 1, 0, -1),
            // magic, size, 1, tid, checksum
            "discovery" to packet(64, BcUdp.MAGIC_DISCOVERY, -1, 1, 7, 0),
            // Grenzfall: -HEADER < size < 0 ergab vorher eine Summe im gültigen Bereich.
            "data small negative" to packet(64, BcUdp.MAGIC_DATA, 80, 0, 1, -5),
        )
        for ((name, raw) in packets) {
            try {
                BcUdp.decode(raw)
                fail("$name: no exception")
            } catch (_: IOException) {
            } catch (e: Exception) {
                fail("$name: ${e.javaClass.simpleName} instead of IOException")
            }
        }
    }

    @Test
    fun `nat64 addresses map to their embedded ipv4`() {
        val nat64 = InetAddress.getByName("64:ff9b::239c:4e81")
        assertEquals("35.156.78.129", P2pDiscovery.toIpv4(nat64)!!.hostAddress)
        assertNull(P2pDiscovery.toIpv4(InetAddress.getByName("2001:db8::1")))
        assertTrue(P2pDiscovery.toIpv4(InetAddress.getByName("10.0.0.1")) is Inet4Address)
    }
}
