package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

/** Geteilter Kamera-Stream: zwei Bildschirme auf einer Verbindung, simulierte Kamera über Pipes. */
class BaichuanVideoStreamTest {

    private val toCamera = PipedInputStream(1 shl 16)
    private val fromCamera = PipedInputStream(1 shl 16)
    private val cameraOut = PipedOutputStream(fromCamera)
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
    /** Kommandos, die bei der Kamera ankommen. */
    private val received = LinkedBlockingQueue<Int>()
    private val done = CountDownLatch(1)
    private val connection = BcConnection(transport, USER, PASSWORD)

    @After
    fun tearDown() {
        done.countDown()
        connection.close()
        cameraOut.close()
    }

    @Test
    fun secondScreenSharesTheStreamAndOnlyTheLastStopEndsIt() {
        startCamera()
        val a = stream()
        val b = stream()
        a.start()
        b.start()
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))
        assertNull("kein zweiter Preview-Befehl", received.poll(300, TimeUnit.MILLISECONDS))

        a.stop()
        assertNull("Stopp, obwohl b noch zeigt", received.poll(300, TimeUnit.MILLISECONDS))
        b.stop()
        assertEquals(BaichuanVideoStream.CMD_VIDEO_STOP, received.poll(2, TimeUnit.SECONDS))

        // Danach fordert ein neuer Bildschirm den Stream neu an.
        val c = stream()
        c.start()
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))
        c.stop()
    }

    @Test
    fun invalidateEndsTheStreamForTheOthersButNotTheCaller() {
        startCamera()
        val endedA = LinkedBlockingQueue<String>()
        val endedB = LinkedBlockingQueue<String>()
        val a = stream { endedA.put(it?.message ?: "null") }
        val b = stream { endedB.put(it?.message ?: "null") }
        a.start()
        b.start()
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))

        a.invalidate()
        assertEquals(BaichuanVideoStream.CMD_VIDEO_STOP, received.poll(2, TimeUnit.SECONDS))
        assertEquals("null", endedB.poll(2, TimeUnit.SECONDS))
        assertNull(endedA.poll(200, TimeUnit.MILLISECONDS))

        // Beide verbinden neu: genau ein neuer Preview-Befehl, und beim Verlassen kein Stopp für den alten.
        a.stop()
        b.stop()
        val a2 = stream()
        val b2 = stream()
        a2.start()
        b2.start()
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))
        assertNull(received.poll(300, TimeUnit.MILLISECONDS))
        a2.stop()
        b2.stop()
        assertEquals(BaichuanVideoStream.CMD_VIDEO_STOP, received.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun refusedStartDoesNotWaitForAStopConfirmation() {
        startCamera(previewCode = 400)
        val a = stream()
        assertThrows(BaichuanApiError::class.java) { a.start() }
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))

        // Ein zweiter Versuch hängt sich nicht an den abgelehnten Stream, sondern fragt erneut.
        val b = stream()
        assertThrows(BaichuanApiError::class.java) { b.start() }
        assertEquals(BaichuanVideoStream.CMD_VIDEO, received.poll(2, TimeUnit.SECONDS))
        val started = System.nanoTime()
        a.stop()
        b.stop()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
        assertNull(received.poll(200, TimeUnit.MILLISECONDS))
    }

    /**
     * Bleibt die Zusage aus, obwohl die Verbindung lebt, kann die Kamera trotzdem senden: Der
     * Abbruch schickt deshalb einen Stopp, ohne auf dessen Bestätigung zu warten.
     */
    @Test
    fun startTimeoutSendsAStop() {
        startCamera(answerPreview = false)
        val a = stream(startTimeoutMs = 500)
        assertThrows(java.net.SocketTimeoutException::class.java) { a.start() }
        assertTrue("Verbindung lebt noch", connection.isOpen)
        val commands = generateSequence { received.poll(1, TimeUnit.SECONDS) }
            .filter { it != CMD_KEEPALIVE }
            .take(2)
            .toList()
        assertEquals(listOf(BaichuanVideoStream.CMD_VIDEO, BaichuanVideoStream.CMD_VIDEO_STOP), commands)
        a.stop()
    }

    /** Ein Bildschirm, der nach dem Ende der Verbindung beitreten will, scheitert sofort, statt still zu warten. */
    @Test
    fun startOnAClosedConnectionFails() {
        startCamera()
        val a = stream()
        a.start()
        connection.close()
        assertThrows(IOException::class.java) { stream().start() }
        a.stop()
    }

    private fun stream(startTimeoutMs: Long = BcConnection.REQUEST_TIMEOUT_MS, onEnded: (IOException?) -> Unit = {}) =
        BaichuanVideoStream(connection, BaichuanVideoStream.Stream.SUB, onMedia = {}, onEnded = onEnded, startTimeoutMs = startTimeoutMs)

    /**
     * Kamera, die Preview mit [previewCode] und jeden Stopp mit 200 beantwortet. Ohne [answerPreview]
     * bleibt die Zusage aus; stattdessen kommt ein Keepalive, die Verbindung wirkt also lebendig.
     */
    private fun startCamera(previewCode: Int = 200, answerPreview: Boolean = true) {
        thread(isDaemon = true) {
            cameraLogin()
            try {
                while (done.count > 0) {
                    val request = readFromClient()
                    received.put(request.header.cmdId)
                    if (request.header.cmdId == CMD_KEEPALIVE) continue
                    if (request.header.cmdId == BaichuanVideoStream.CMD_VIDEO && !answerPreview) {
                        send(CMD_KEEPALIVE, 9000, 0)
                        continue
                    }
                    val code = if (request.header.cmdId == BaichuanVideoStream.CMD_VIDEO) previewCode else 200
                    send(request.header.cmdId, request.header.msgNum, code)
                }
            } catch (_: IOException) {
                // Verbindung geschlossen
            }
            // Am Leben bleiben: endet der schreibende Thread, meldet die Pipe "Write end dead".
            done.await(5, TimeUnit.SECONDS)
        }
        connection.open()
    }

    // ---- Simulierte Kamera (wie in BcConnectionTest) ----

    private class ClientMessage(val header: BcHeader, val payload: ByteArray)

    private fun readFromClient(): ClientMessage {
        val header = BcWire.readHeader(toCamera)
        val body = BcWire.readExactly(header.bodyLen, toCamera)
        return ClientMessage(header, body.copyOfRange(header.payloadOffset, body.size))
    }

    private fun cameraLogin() {
        val nonceRequest = readFromClient()
        val nonceXml = "<?xml version=\"1.0\" ?><body><Encryption version=\"1.1\"><type>md5</type><nonce>$NONCE</nonce></Encryption></body>"
        val body = BaichuanCrypto.encryptBaichuan(nonceXml.toByteArray(), 250)
        writeToClient(BcHeader(1, 250, 0, nonceRequest.header.msgNum, 0xdd12, BcWire.CLASS_LEGACY_REPLY, body.size), body)
        val login = readFromClient()
        writeToClient(BcHeader(1, 250, 0, login.header.msgNum, 200, BcWire.CLASS_MODERN_REPLY, 0, 0), ByteArray(0))
    }

    private fun send(cmdId: Int, msgNum: Int, code: Int) {
        writeToClient(BcHeader(cmdId, 0, 0, msgNum, code, BcWire.CLASS_MODERN_REPLY, 0, 0), ByteArray(0))
    }

    private fun writeToClient(header: BcHeader, body: ByteArray) {
        synchronized(cameraOut) {
            cameraOut.write(BcWire.write(header))
            cameraOut.write(body)
            cameraOut.flush()
        }
    }

    private companion object {
        const val USER = "admin"
        const val PASSWORD = "geheim"
        const val NONCE = "0123456789ABCDEF"
        const val CMD_KEEPALIVE = 234
    }
}
