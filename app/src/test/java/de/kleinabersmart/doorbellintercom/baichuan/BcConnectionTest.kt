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
