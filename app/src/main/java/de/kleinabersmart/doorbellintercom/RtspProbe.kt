package de.kleinabersmart.doorbellintercom

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlin.random.Random

/**
 * Prüft per RTSP DESCRIBE, ob die Kamera unter einem Pfad einen Stream anbietet und die
 * Zugangsdaten annimmt – ohne einen Player zu starten (Verbindungstest der Kamera-Einstellungen).
 * Anmeldung wie beim Live-Bild: erst ohne, nach "401" mit Digest (bevorzugt) oder Basic.
 *
 * Blockiert bis zu einigen Sekunden; nur aus einem Hintergrund-Thread aufrufen.
 */
object RtspProbe {

    const val DEFAULT_PORT = 554
    private const val TIMEOUT_MS = 3000
    private const val MAX_LINE = 8192

    enum class Outcome { OK, NOT_FOUND, UNAUTHORIZED, UNREACHABLE, FAILED }

    /** [detail]: Grund bei UNREACHABLE/FAILED (Fehlermeldung oder Statuszeile). */
    data class Result(val outcome: Outcome, val detail: String = "")

    private class Response(val status: Int, val statusLine: String, val headers: List<Pair<String, String>>) {
        fun headers(name: String) = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
    }

    fun describe(
        host: String,
        path: String,
        username: String,
        password: String,
        port: Int = DEFAULT_PORT,
        timeoutMs: Int = TIMEOUT_MS,
    ): Result {
        val authority = if (':' in host) "[$host]" else host
        val uri = "rtsp://$authority:$port/${path.trim().trimStart('/')}"
        Socket().use { socket ->
            try {
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: IOException) {
                return Result(Outcome.UNREACHABLE, e.message ?: e.javaClass.simpleName)
            }
            return try {
                socket.soTimeout = timeoutMs
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                var response = request(output, input, uri, cseq = 1, authorization = null)
                if (response.status == 401) {
                    val authorization = authorization(response.headers("WWW-Authenticate"), username, password, uri)
                        ?: return Result(Outcome.UNAUTHORIZED)
                    response = request(output, input, uri, cseq = 2, authorization = authorization)
                }
                when (response.status) {
                    in 200..299 -> Result(Outcome.OK)
                    401, 403 -> Result(Outcome.UNAUTHORIZED)
                    404 -> Result(Outcome.NOT_FOUND)
                    else -> Result(Outcome.FAILED, response.statusLine)
                }
            } catch (e: IOException) {
                Result(Outcome.FAILED, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun request(output: OutputStream, input: InputStream, uri: String, cseq: Int, authorization: String?): Response {
        val request = buildString {
            append("DESCRIBE $uri RTSP/1.0\r\n")
            append("CSeq: $cseq\r\n")
            append("Accept: application/sdp\r\n")
            append("User-Agent: DoorbellIntercom\r\n")
            if (authorization != null) append("Authorization: $authorization\r\n")
            append("\r\n")
        }
        output.write(request.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        return readResponse(input)
    }

    private fun readResponse(input: InputStream): Response {
        val statusLine = readLine(input)
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("RTSP/")) throw IOException("Keine RTSP-Antwort: ${statusLine.take(80)}")
        val status = parts[1].toIntOrNull() ?: throw IOException("Ungültige RTSP-Statuszeile: ${statusLine.take(80)}")
        val headers = mutableListOf<Pair<String, String>>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }
        // Inhalt (SDP oder Fehlerseite) überspringen, damit die nächste Antwort sauber beginnt.
        val length = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }?.second?.toIntOrNull() ?: 0
        var remaining = length
        while (remaining > 0) {
            val skipped = input.skip(remaining.toLong()).toInt()
            if (skipped <= 0) {
                if (input.read() < 0) break
                remaining--
            } else {
                remaining -= skipped
            }
        }
        return Response(status, statusLine, headers)
    }

    private fun readLine(input: InputStream): String {
        val bytes = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (bytes.isEmpty()) throw IOException("Verbindung von der Kamera geschlossen")
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) bytes.append(b.toChar())
            if (bytes.length > MAX_LINE) throw IOException("RTSP-Zeile zu lang")
        }
        return bytes.toString()
    }

    /** Authorization-Kopf für die Herausforderungen der Kamera; Digest vor Basic. */
    internal fun authorization(
        challenges: List<String>,
        username: String,
        password: String,
        uri: String,
        cnonce: String = randomCnonce(),
    ): String? {
        challenges.firstOrNull { it.startsWith("Digest", ignoreCase = true) }?.let { challenge ->
            val params = parseParams(challenge.substringAfter(' '))
            val realm = params["realm"] ?: return null
            val nonce = params["nonce"] ?: return null
            val qop = params["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
            val ha1 = md5("$username:$realm:$password")
            val ha2 = md5("DESCRIBE:$uri")
            return buildString {
                append("Digest username=\"$username\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\"")
                if (qop != null) {
                    val nc = "00000001"
                    append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
                    append(", response=\"${md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")}\"")
                } else {
                    append(", response=\"${md5("$ha1:$nonce:$ha2")}\"")
                }
                params["opaque"]?.let { append(", opaque=\"$it\"") }
            }
        }
        if (challenges.any { it.startsWith("Basic", ignoreCase = true) }) {
            return "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
        }
        return null
    }

    /** key="value" und key=value, durch Kommas getrennt. */
    private fun parseParams(text: String): Map<String, String> =
        Regex("""(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]*))""").findAll(text).associate { match ->
            match.groupValues[1].lowercase(Locale.ROOT) to (match.groups[2]?.value ?: match.groupValues[3])
        }

    internal fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun randomCnonce(): String = Random.nextBytes(8).joinToString("") { "%02x".format(it) }
}
