package de.kleinabersmart.doorbellintercom

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * RTSP DESCRIBE against a minimal fake camera: Digest (with and without qop) and Basic login after
 * a 401, wrong path (404), wrong credentials, unreachable port and a non-RTSP answer.
 */
class RtspProbeTest {

    private val server = ServerSocket(0)
    private val port get() = server.localPort
    private val requests = CopyOnWriteArrayList<List<String>>()

    @After
    fun tearDown() {
        server.close()
    }

    /** Answers each request on one connection with [respond] (request lines -> raw response). */
    private fun serve(respond: (List<String>) -> String) {
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket -> handle(socket, respond) }
            }
        }
    }

    /** Like a camera that closes the connection after each answer: one request per connection. */
    private fun serveOnePerConnection(respond: (List<String>) -> String) {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                        val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        requests += lines
                        socket.getOutputStream().write(respond(lines).toByteArray(Charsets.ISO_8859_1))
                    }
                }
            }
        }
    }

    private fun handle(socket: Socket, respond: (List<String>) -> String) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
        val output = socket.getOutputStream()
        while (true) {
            val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return
            requests += lines
            output.write(respond(lines).toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
    }

    private fun header(lines: List<String>, name: String) =
        lines.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

    private fun response(status: String, cseq: String?, vararg headers: String, body: String = ""): String = buildString {
        append("RTSP/1.0 $status\r\n")
        append("CSeq: $cseq\r\n")
        headers.forEach { append(it).append("\r\n") }
        append("Content-Length: ${body.length}\r\n\r\n")
        append(body)
    }

    private fun md5(text: String) =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Fake camera with Digest login: 200 for the right response on [path], else 401/404. */
    private fun digestCamera(path: String, user: String, password: String) = { lines: List<String> ->
        val cseq = header(lines, "CSeq")
        val uri = lines.first().split(' ')[1]
        val auth = header(lines, "Authorization")
        val expected = md5("${md5("$user:Camera:$password")}:abc123:${md5("DESCRIBE:$uri")}")
        when {
            auth == null -> response("401 Unauthorized", cseq, "WWW-Authenticate: Digest realm=\"Camera\", nonce=\"abc123\"", body = "denied")
            "response=\"$expected\"" !in auth -> response("401 Unauthorized", cseq)
            !uri.endsWith("/$path") -> response("404 Stream Not Found", cseq)
            else -> response("200 OK", cseq, "Content-Type: application/sdp", body = "v=0\r\n")
        }
    }

    @Test
    fun digest_rightCredentialsAndPath_ok() {
        serve(digestCamera("h264Preview_01_main", "admin", "secret"))

        val result = RtspProbe.describe("127.0.0.1", "/h264Preview_01_main", "admin", "secret", port = port)

        assertEquals(RtspProbe.Outcome.OK, result.outcome)
        assertEquals(2, requests.size)
        assertEquals("DESCRIBE rtsp://127.0.0.1:$port/h264Preview_01_main RTSP/1.0", requests[0].first())
        assertEquals("2", header(requests[1], "CSeq"))
    }

    @Test
    fun digest_wrongPassword_unauthorized() {
        serve(digestCamera("h264Preview_01_main", "admin", "secret"))

        val result = RtspProbe.describe("127.0.0.1", "h264Preview_01_main", "admin", "wrong", port = port)

        assertEquals(RtspProbe.Outcome.UNAUTHORIZED, result.outcome)
    }

    @Test
    fun digest_wrongPath_notFound() {
        serve(digestCamera("h264Preview_01_main", "admin", "secret"))

        val result = RtspProbe.describe("127.0.0.1", "h264Preview_01_sub", "admin", "secret", port = port)

        assertEquals(RtspProbe.Outcome.NOT_FOUND, result.outcome)
    }

    @Test
    fun basicOnly_sendsBasicCredentials() {
        serve { lines ->
            val cseq = header(lines, "CSeq")
            val expected = "Basic " + Base64.getEncoder().encodeToString("admin:secret".toByteArray())
            if (header(lines, "Authorization") == expected) {
                response("200 OK", cseq)
            } else {
                response("401 Unauthorized", cseq, "WWW-Authenticate: Basic realm=\"Camera\"")
            }
        }

        assertEquals(RtspProbe.Outcome.OK, RtspProbe.describe("127.0.0.1", "main", "admin", "secret", port = port).outcome)
    }

    @Test
    fun digestWithQop_usesClientNonceAndCounter() {
        val header = RtspProbe.authorization(
            listOf("Basic realm=\"x\"", "Digest realm=\"Camera\", nonce=\"n1\", qop=\"auth,auth-int\", opaque=\"op\""),
            username = "admin",
            password = "secret",
            uri = "rtsp://cam:554/main",
            cnonce = "c0ffee",
        )!!
        val ha1 = md5("admin:Camera:secret")
        val ha2 = md5("DESCRIBE:rtsp://cam:554/main")
        assertTrue(header, header.startsWith("Digest username=\"admin\", realm=\"Camera\", nonce=\"n1\""))
        assertTrue(header, "qop=auth, nc=00000001, cnonce=\"c0ffee\"" in header)
        assertTrue(header, "response=\"${md5("$ha1:n1:00000001:c0ffee:auth:$ha2")}\"" in header)
        assertTrue(header, header.endsWith("opaque=\"op\""))
    }

    @Test
    fun cameraClosesAfter401_reconnectsWithCredentials() {
        serveOnePerConnection(digestCamera("main", "admin", "secret"))

        val result = RtspProbe.describe("127.0.0.1", "main", "admin", "secret", port = port)

        assertEquals(RtspProbe.Outcome.OK, result.outcome)
        assertEquals(2, requests.size)
    }

    @Test
    fun ipv6_bracketedInUriOnlyOnce() {
        serve(digestCamera("main", "admin", "secret"))

        val result = RtspProbe.describe("[::1]", "main", "admin", "secret", port = port)

        // Kein IPv6 im Testsystem: dann ist nur die URI prüfbar, wenn es eine Anfrage gab.
        if (result.outcome != RtspProbe.Outcome.UNREACHABLE) {
            assertEquals("DESCRIBE rtsp://[::1]:$port/main RTSP/1.0", requests[0].first())
        }
    }

    @Test
    fun incompleteDigest_fallsBackToBasic() {
        val header = RtspProbe.authorization(
            listOf("Digest realm=\"Camera\"", "Basic realm=\"Camera\""),
            username = "admin",
            password = "secret",
            uri = "rtsp://cam:554/main",
        )
        assertEquals("Basic " + Base64.getEncoder().encodeToString("admin:secret".toByteArray()), header)
    }

    @Test
    fun digestMd5Sess_hashesNonceAndClientNonceIntoHa1() {
        val header = RtspProbe.authorization(
            listOf("Digest realm=\"Camera\", nonce=\"n1\", algorithm=MD5-sess, qop=\"auth\""),
            username = "admin",
            password = "secret",
            uri = "rtsp://cam:554/main",
            cnonce = "c0ffee",
        )!!
        val ha1 = md5("${md5("admin:Camera:secret")}:n1:c0ffee")
        val ha2 = md5("DESCRIBE:rtsp://cam:554/main")
        assertTrue(header, "algorithm=MD5-sess" in header)
        assertTrue(header, "response=\"${md5("$ha1:n1:00000001:c0ffee:auth:$ha2")}\"" in header)
    }

    @Test
    fun digestAuthIntOnly_withoutBasic_noHeader() {
        val header = RtspProbe.authorization(
            listOf("Digest realm=\"Camera\", nonce=\"n1\", qop=\"auth-int\""),
            username = "admin",
            password = "secret",
            uri = "rtsp://cam:554/main",
        )
        assertNull(header)
    }

    @Test
    fun closedPort_unreachable() {
        val closedPort = ServerSocket(0).use { it.localPort }

        assertEquals(RtspProbe.Outcome.UNREACHABLE, RtspProbe.describe("127.0.0.1", "main", "a", "b", port = closedPort).outcome)
    }

    @Test
    fun notRtsp_failedWithReason() {
        serve { "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n" }

        val result = RtspProbe.describe("127.0.0.1", "main", "a", "b", port = port)

        assertEquals(RtspProbe.Outcome.FAILED, result.outcome)
        assertTrue(result.detail, "HTTP/1.1 400" in result.detail)
    }
}
