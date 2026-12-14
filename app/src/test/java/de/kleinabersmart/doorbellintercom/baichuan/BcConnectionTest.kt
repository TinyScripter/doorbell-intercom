package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** BcConnection gegen eine simulierte Kamera über Pipes, Verschlüsselung wie bei voller AES. */
class BcConnectionTest {

    private val toCamera = PipedInputStream(1 shl 16)
    private val fromCamera = PipedInputStream(1 shl 16)
    private val cameraOut = PipedOutputStream(fromCamera)
    private val cameraIn = toCamera
    private val transport = object : BcTransport {
        override fun connect(timeoutMs: Int) {}
        override val input: InputStream = fromCamera
        override val output: OutputStream = PipedOutputStream(toCamera)
        override fun setReadTimeout(timeoutMs: Int) {}
        override val description = "Pipe"
        override fun close() {
            output.close()
            fromCamera.close()
        }
    }
    private val aesKey = BaichuanCrypto.deriveAesKey(NONCE, PASSWORD)

    @After
    fun tearDown() {
        cameraOut.close()
    }

    @Test
    fun loginThenRequestReturnsDecryptedXml() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val camera = thread {
            cameraLogin(accept = true)
            val request = readFromClient()
            assertEquals(10, request.header.cmdId)
            assertTrue(String(BaichuanCrypto.aesDecrypt(aesKey, request.ext)).contains("<channelId>0</channelId>"))
            reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><sampleRate>16000</sampleRate></body>")
        }
        connection.open()
        assertEquals(BcConnection.Encryption.FULL_AES, connection.encryption)

        val reply = connection.request(10, 1, "", extension = BcXml.channelExtension(0))
        assertEquals("16000", BcXml.value(reply.xml, "sampleRate"))
        camera.join(2000)
        connection.close()
    }

    /**
     * Die Kamera nimmt nichts mehr an (Puffer voll, wie bei einer still abgerissenen TCP-Verbindung):
     * Der Watchdog schließt die Verbindung, statt write() minutenlang hängen zu lassen.
     */
    @Test
    fun stuckWriteClosesTheConnection() {
        val connection = BcConnection(transport, USER, PASSWORD, writeTimeoutMs = 300)
        // Die Kamera bleibt am Leben, liest aber nach dem Login nichts mehr (sonst meldet die Pipe "Read end dead").
        val cameraDone = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            cameraDone.await(10, TimeUnit.SECONDS)
        }
        try {
            connection.open()
            val closedWith = LinkedBlockingQueue<Any>()
            connection.onClosed = { closedWith.put(it ?: "ohne Fehler") }
            val startedAt = System.nanoTime()
            assertThrows(IOException::class.java) {
                repeat(100) { connection.send(201, 0, 1, null, ByteArray(4096), payloadIsBinary = true) }
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("nach $elapsedMs ms", elapsedMs < 3000)
            assertTrue(closedWith.poll(3, TimeUnit.SECONDS) is java.net.SocketTimeoutException)
            assertTrue(!connection.isOpen)
        } finally {
            cameraDone.countDown()
        }
    }

    @Test
    fun rejectedLoginThrowsAuthError() {
        val connection = BcConnection(transport, USER, PASSWORD)
        thread { cameraLogin(accept = false) }
        assertThrows(BaichuanAuthError::class.java) { connection.open() }
    }

    @Test
    fun errorCodeThrowsApiError() {
        val connection = BcConnection(transport, USER, PASSWORD)
        thread {
            cameraLogin(accept = true)
            reply(readFromClient().header, code = 422, xml = null)
        }
        connection.open()
        val error = assertThrows(BaichuanApiError::class.java) { connection.request(201, 1, "<x/>") }
        assertEquals(422, error.statusCode)
        connection.close()
    }

    @Test
    fun binaryDataIsDecryptedAndRoutedByMessageNumberThenCommand() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val first = ByteArray(32) { it.toByte() }
        val second = ByteArray(16) { (100 + it).toByte() }
        val stray = ByteArray(8) { 5 }
        val subscribed = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            subscribed.await(2, TimeUnit.SECONDS)
            // Erstes Paket mit Extension (binaryData, encryptLen) und AES, das zweite ohne Extension
            // und unverschlüsselt (Folgepaket), das dritte mit fremder Nummer für das Kommando-Abo.
            send(3, msgNum = 42, code = 200, ext = binaryExt(first.size), payload = BaichuanCrypto.aesEncrypt(aesKey, first))
            send(3, msgNum = 42, code = 200, ext = null, payload = second)
            send(109, msgNum = 77, code = 200, ext = binaryExt(null), payload = stray)
        }
        connection.open()

        val byNumber = LinkedBlockingQueue<BcConnection.Message>()
        val byCommand = LinkedBlockingQueue<BcConnection.Message>()
        connection.subscribe(42, setOf(3), subscriber(byNumber))
        connection.subscribeCommand(109, subscriber(byCommand))
        subscribed.countDown()

        val m1 = byNumber.poll(2, TimeUnit.SECONDS)!!
        val m2 = byNumber.poll(2, TimeUnit.SECONDS)!!
        val m3 = byCommand.poll(2, TimeUnit.SECONDS)!!
        assertTrue(m1.isBinary && m2.isBinary && m3.isBinary)
        assertArrayEquals(first, m1.payload)
        assertArrayEquals(second, m2.payload)
        assertArrayEquals(stray, m3.payload)
        connection.close()
    }

    @Test
    fun fullAesBinaryDecryptsOnlyEncryptLenAndKeepsPlainRemainder() {
        val encrypted = ByteArray(16) { it.toByte() }
        val plain = ByteArray(40) { (200 + it).toByte() }
        val raw = BaichuanCrypto.aesEncrypt(aesKey, encrypted) + plain
        val decoded = BcConnection.decodeBinary(raw, binaryExt(encrypted.size), BcConnection.Encryption.FULL_AES, aesKey)
        assertArrayEquals(encrypted + plain, decoded)
    }

    @Test
    fun binaryWithoutFullAesOrEncryptLenStaysRaw() {
        val raw = ByteArray(24) { it.toByte() }
        assertArrayEquals(raw, BcConnection.decodeBinary(raw, binaryExt(8), BcConnection.Encryption.AES, aesKey))
        assertArrayEquals(raw, BcConnection.decodeBinary(raw, binaryExt(null), BcConnection.Encryption.FULL_AES, aesKey))
    }

    @Test
    fun partiallyEncryptedBinaryArrivesComplete() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val encrypted = ByteArray(16) { it.toByte() }
        val plain = ByteArray(48) { (50 + it).toByte() }
        val subscribed = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            subscribed.await(2, TimeUnit.SECONDS)
            send(3, msgNum = 42, code = 200, ext = binaryExt(encrypted.size), payload = BaichuanCrypto.aesEncrypt(aesKey, encrypted) + plain)
        }
        connection.open()
        val byNumber = LinkedBlockingQueue<BcConnection.Message>()
        connection.subscribe(42, setOf(3), subscriber(byNumber))
        subscribed.countDown()

        assertArrayEquals(encrypted + plain, byNumber.poll(2, TimeUnit.SECONDS)!!.payload)
        connection.close()
    }

    @Test
    fun undecodableMessageIsSkippedWithoutClosingTheConnection() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val checked = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            val request = readFromClient()
            // Unerwartete Nachricht ohne XML (weder verschlüsselt noch im Klartext lesbar) vor der Antwort.
            send(77, msgNum = 9999, code = 200, ext = null, payload = ByteArray(20) { 0x13 })
            reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><ok>1</ok></body>")
            // Am Leben bleiben: endet der schreibende Thread, meldet die Pipe "Write end dead".
            checked.await(2, TimeUnit.SECONDS)
        }
        connection.open()
        val reply = connection.request(10, 1, "")
        assertEquals("1", BcXml.value(reply.xml, "ok"))
        assertTrue(connection.isOpen)
        checked.countDown()
        connection.close()
    }

    @Test
    fun concurrentSnapshotsOnOneConnectionDoNotMixTheirData() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val pictures = listOf(ByteArray(10) { 1 }, ByteArray(12) { 2 })
        thread {
            cameraLogin(accept = true)
            // Die Kamera beantwortet Anfragen der Reihe nach; die Bilddaten kommen mit neuer Nummer.
            for (i in pictures.indices) {
                val request = readFromClient()
                assertEquals(109, request.header.cmdId)
                val picture = pictures[i]
                reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><pictureSize>${picture.size}</pictureSize></body>")
                send(109, msgNum = 500 + i, code = 201, ext = binaryExt(null), payload = picture)
            }
        }
        connection.open()
        val results = LinkedBlockingQueue<Any>()
        val fetches = List(2) {
            thread {
                results.put(
                    try {
                        BaichuanSnapshot.fetch(connection, timeoutMs = 2000).size
                    } catch (e: IOException) {
                        e
                    }
                )
            }
        }
        fetches.forEach { it.join(5000) }
        val sizes = List(2) { results.poll(1, TimeUnit.SECONDS) }
        assertEquals(pictures.map { it.size }.toSet(), sizes.toSet())
        connection.close()
    }

    /**
     * Kommen Antwort und Bilddaten eines abgebrochenen Abrufs erst während des nächsten an, landen
     * sie nicht in dessen Bild.
     */
    @Test
    fun lateDataOfAnAbortedSnapshotDoesNotLeakIntoTheNext() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val old = ByteArray(5) { 1 }
        val fresh = ByteArray(12) { 2 }
        val firstFailed = CountDownLatch(1)
        val checked = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            val first = readFromClient()
            // Keine Antwort, aber ein Lebenszeichen: Die Verbindung gilt nicht als tot.
            send(234, msgNum = 9000, code = 0, ext = null, payload = ByteArray(0))
            firstFailed.await(5, TimeUnit.SECONDS)
            var second = readFromClient()
            while (second.header.cmdId != 109) second = readFromClient() // Keepalive-Antwort überspringen
            // Erst jetzt die Reste des ersten Abrufs, dann die echte Antwort.
            reply(first.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><pictureSize>${old.size}</pictureSize></body>")
            send(109, msgNum = 500, code = 201, ext = binaryExt(null), payload = old)
            reply(second.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><pictureSize>${fresh.size}</pictureSize></body>")
            send(109, msgNum = 501, code = 200, ext = binaryExt(null), payload = fresh.copyOfRange(0, 6))
            // Ein verspätetes Paket des alten Abrufs mitten in den neuen Daten.
            send(109, msgNum = 500, code = 201, ext = binaryExt(null), payload = old)
            send(109, msgNum = 501, code = 201, ext = binaryExt(null), payload = fresh.copyOfRange(6, 12))
            checked.await(5, TimeUnit.SECONDS)
        }
        connection.open()
        assertThrows(java.net.SocketTimeoutException::class.java) { BaichuanSnapshot.fetch(connection, timeoutMs = 300) }
        assertTrue(connection.isOpen)
        firstFailed.countDown()
        assertArrayEquals(fresh, BaichuanSnapshot.fetch(connection, timeoutMs = 2000))
        checked.countDown()
        connection.close()
    }

    /** Binärdaten der Kamera unter derselben Nummer, aber für ein anderes Kommando, machen die Antwort nicht binär. */
    @Test
    fun binaryDataOfAnotherCommandWithSameNumberDoesNotHideXmlReply() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val checked = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            val request = readFromClient()
            send(109, msgNum = request.header.msgNum, code = 200, ext = binaryExt(null), payload = ByteArray(8) { 7 })
            reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><ok>1</ok></body>")
            checked.await(2, TimeUnit.SECONDS)
        }
        connection.open()
        val reply = connection.request(10, 1, "")
        assertTrue(!reply.isBinary)
        assertEquals("1", BcXml.value(reply.xml, "ok"))
        checked.countDown()
        connection.close()
    }

    @Test
    fun snapshotWithNegativeSizeFailsCleanly() = assertSnapshotSizeRejected(-1)

    /** Eine riesige Größenangabe darf keinen ebenso großen Puffer anlegen (OutOfMemoryError). */
    @Test
    fun snapshotWithHugeSizeFailsCleanly() = assertSnapshotSizeRejected(Int.MAX_VALUE)

    private fun assertSnapshotSizeRejected(size: Int) {
        val connection = BcConnection(transport, USER, PASSWORD)
        val checked = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            val request = readFromClient()
            reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><pictureSize>$size</pictureSize></body>")
            checked.await(2, TimeUnit.SECONDS)
        }
        connection.open()
        val error = assertThrows(IOException::class.java) { BaichuanSnapshot.fetch(connection, timeoutMs = 2000) }
        assertTrue(error.message!!, error.message!!.contains("$size"))
        checked.countDown()
        connection.close()
    }

    /** Auch ohne Größenangabe-Fehler: Mehr Daten als die Obergrenze brechen den Abruf ab. */
    @Test
    fun snapshotDataBeyondLimitFailsCleanly() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val checked = CountDownLatch(1)
        thread {
            cameraLogin(accept = true)
            val request = readFromClient()
            reply(request.header, code = 200, xml = "<?xml version=\"1.0\" ?><body><pictureSize>10</pictureSize></body>")
            val chunk = ByteArray(60_000)
            // Kopf-Länge ist begrenzt; mehrere Pakete bis über die Obergrenze.
            repeat(BaichuanSnapshot.MAX_PICTURE_BYTES / chunk.size + 1) {
                send(109, msgNum = 600, code = 200, ext = binaryExt(null), payload = chunk)
            }
            checked.await(5, TimeUnit.SECONDS)
        }
        connection.open()
        assertThrows(IOException::class.java) { BaichuanSnapshot.fetch(connection, timeoutMs = 2000) }
        checked.countDown()
        connection.close()
    }

    @Test
    fun newMsgNumSkipsNumbersStillSubscribed() {
        val connection = BcConnection(transport, USER, PASSWORD)
        val first = connection.newMsgNum()
        connection.subscribe(first + 1, setOf(3), subscriber(LinkedBlockingQueue()))
        assertEquals(first + 2, connection.newMsgNum())
    }

    @Test
    fun endOfStreamFailsPendingRequestAndNotifiesSubscribers() {
        val connection = BcConnection(transport, USER, PASSWORD)
        thread {
            cameraLogin(accept = true)
            readFromClient()
            cameraOut.close() // Kamera legt auf, ohne zu antworten
        }
        connection.open()
        val closed = LinkedBlockingQueue<Any>()
        connection.onClosed = { closed.put(it ?: "null") }

        assertThrows(IOException::class.java) { connection.request(10, 1, "") }
        assertTrue(closed.poll(2, TimeUnit.SECONDS) is IOException)
    }

    // ---- Simulierte Kamera ----

    private class ClientMessage(val header: BcHeader, val ext: ByteArray, val payload: ByteArray)

    private fun readFromClient(): ClientMessage {
        val header = BcWire.readHeader(cameraIn)
        val body = BcWire.readExactly(header.bodyLen, cameraIn)
        return ClientMessage(header, body.copyOfRange(0, header.payloadOffset), body.copyOfRange(header.payloadOffset, body.size))
    }

    private fun cameraLogin(accept: Boolean) {
        val nonceRequest = readFromClient()
        assertEquals(0xdc12, nonceRequest.header.responseCode)
        val nonceXml = "<?xml version=\"1.0\" ?><body><Encryption version=\"1.1\"><type>md5</type><nonce>$NONCE</nonce></Encryption></body>"
        val body = BaichuanCrypto.encryptBaichuan(nonceXml.toByteArray(), 250)
        writeToClient(BcHeader(1, 250, 0, nonceRequest.header.msgNum, 0xdd12, BcWire.CLASS_LEGACY_REPLY, body.size), body)

        val login = readFromClient()
        val loginXml = String(BaichuanCrypto.encryptBaichuan(login.payload, 250))
        assertTrue(loginXml.contains(BaichuanCrypto.md5StrModern("$USER$NONCE")))
        val code = if (accept) 200 else 401
        writeToClient(BcHeader(1, 250, 0, login.header.msgNum, code, BcWire.CLASS_MODERN_REPLY, 0, 0), ByteArray(0))
    }

    private fun reply(request: BcHeader, code: Int, xml: String?) {
        val payload = xml?.let { BaichuanCrypto.aesEncrypt(aesKey, it.toByteArray()) } ?: ByteArray(0)
        send(request.cmdId, request.msgNum, code, ext = null, payload = payload, channel = request.channelId)
    }

    private fun send(cmdId: Int, msgNum: Int, code: Int, ext: String?, payload: ByteArray, channel: Int = 0) {
        val extBytes = ext?.let { BaichuanCrypto.aesEncrypt(aesKey, it.toByteArray()) } ?: ByteArray(0)
        val header = BcHeader(cmdId, channel, 0, msgNum, code, BcWire.CLASS_MODERN_REPLY, extBytes.size + payload.size, extBytes.size)
        writeToClient(header, extBytes + payload)
    }

    private fun writeToClient(header: BcHeader, body: ByteArray) {
        cameraOut.write(BcWire.write(header))
        cameraOut.write(body)
        cameraOut.flush()
    }

    private fun binaryExt(encryptLen: Int?) = "<?xml version=\"1.0\" ?><Extension version=\"1.1\"><binaryData>1</binaryData>" +
        (encryptLen?.let { "<encryptLen>$it</encryptLen>" } ?: "") + "</Extension>"

    private fun subscriber(queue: LinkedBlockingQueue<BcConnection.Message>) = object : BcConnection.Subscriber {
        override fun onMessage(message: BcConnection.Message) = queue.put(message)
    }

    companion object {
        private const val USER = "admin"
        private const val PASSWORD = "geheim"
        private const val NONCE = "0123456789ABCDEF"
    }
}
