package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BaichuanApiError(val statusCode: Int, cmdId: Int) :
    IOException("Baichuan: Fehlercode $statusCode für Kommando $cmdId")

class BaichuanAuthError(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Eine angemeldete Baichuan-Verbindung zur Kamera, die sich Live-Bild, Gegensprechen und
 * Standbild teilen. Nach [open] liest ein eigener Thread alle Nachrichten und verteilt sie:
 * zuerst an den Abonnenten ihrer Nachrichtennummer (Antworten, Videodaten), sonst an den
 * ihres Kommandos (z. B. die Bilddaten eines Standbilds, die mit einer neuen Nummer kommen).
 *
 * Login und Verschlüsselung wie bisher in BaichuanTalkClient (reolink_aio, MIT); Verteilung
 * nach Nachrichtennummer, Binärdaten und die volle AES-Verschlüsselung (`encryptLen`) nach
 * Neolink (bc/codex.rs, bc/de.rs, AGPL-3.0-or-later). Siehe THIRD_PARTY_NOTICES.md.
 *
 * Blockierendes I/O: [open], [request] und [send] nie auf dem Main-Thread aufrufen.
 */
class BcConnection(
    private val transport: BcTransport,
    private val username: String,
    private val password: String,
    /** Siehe [write]; nur Tests kürzen ihn. */
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS
) : Closeable {

    enum class Encryption { NONE, BC, AES, FULL_AES }

    class Message internal constructor(
        internal val header: BcHeader,
        /** Entschlüsseltes Extension-XML, falls vorhanden. */
        val extension: String?,
        /** Entschlüsselter Inhalt; bei [isBinary] Rohdaten (z. B. BcMedia), sonst XML. */
        val payload: ByteArray,
        val isBinary: Boolean
    ) {
        val cmdId: Int get() = header.cmdId
        val msgNum: Int get() = header.msgNum
        val responseCode: Int get() = header.responseCode
        val xml: String get() = if (isBinary) "" else String(payload, Charsets.UTF_8)
    }

    interface Subscriber {
        /** Auf dem Lese-Thread: schnell zurückkehren, sonst stauen sich alle anderen Nachrichten. */
        fun onMessage(message: Message)

        /** Verbindung beendet; [error] ist null nach [close]. */
        fun onClosed(error: IOException?) {}
    }

    /** Sammelt Nachrichten für einen blockierenden Aufrufer (Antwort auf eine Anfrage, Standbild-Daten). */
    class MessageQueue : Subscriber {
        private val queue = LinkedBlockingQueue<Any>()

        override fun onMessage(message: Message) = queue.put(message)
        override fun onClosed(error: IOException?) = queue.put(error ?: IOException("Baichuan: Verbindung geschlossen"))

        /** Nächste Nachricht; wirft bei Zeitüberschreitung oder beendeter Verbindung. */
        fun take(timeoutMs: Long, what: String): Message =
            when (val item = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)) {
                null -> throw SocketTimeoutException("Baichuan: keine Antwort ($what)")
                is IOException -> throw item
                else -> item as Message
            }
    }

    private class Subscription(val cmdIds: Set<Int>, val subscriber: Subscriber)

    @Volatile
    var encryption = Encryption.NONE
        private set
    private var aesKey: ByteArray? = null

    private val writeLock = Any()
    private val lastMsgNum = AtomicInteger(0)
    private val byMsgNum = ConcurrentHashMap<Int, Subscription>()
    private val byCmdId = ConcurrentHashMap<Int, Subscriber>()
    /**
     * Nachrichtennummer und Kommando ([binaryKey]) von Folgen, deren Pakete ohne Extension trotzdem
     * Binärdaten sind (Video). Mit Kommando, damit Bilddaten der Kamera (z. B. Standbild unter einer
     * eigenen Nummer) nicht die Antwort auf eine unserer Anfragen mit derselben Nummer verfälschen.
     */
    private val binaryKeys: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private var reader: Thread? = null
    private val shutDown = AtomicBoolean(false)
    /** [System.nanoTime] der letzten empfangenen Nachricht. */
    @Volatile
    private var lastReceivedAt = System.nanoTime()

    /** Wird einmal aufgerufen, wenn die Verbindung endet (auf dem Lese-Thread oder in [close]). */
    @Volatile
    var onClosed: ((IOException?) -> Unit)? = null

    val description: String get() = transport.description
    val isOpen: Boolean get() = reader != null && !shutDown.get()

    /** Verbinden und anmelden; danach läuft der Lese-Thread. */
    fun open(connectTimeoutMs: Int = CONNECT_TIMEOUT_MS) {
        try {
            transport.connect(connectTimeoutMs)
            transport.setReadTimeout(LOGIN_TIMEOUT_MS)
            login()
            // Ab hier wartet der Lese-Thread beliebig lange; Zeitlimits setzen die Aufrufer.
            transport.setReadTimeout(0)
        } catch (e: Exception) {
            closeQuietly()
            throw e
        }
        // Keepalive der Kamera beantworten (Neolink keepalive.rs); über P2P bricht sie sonst ab.
        subscribeCommand(CMD_KEEPALIVE, object : Subscriber {
            override fun onMessage(message: Message) {
                try {
                    send(CMD_KEEPALIVE, message.header.channelId, message.msgNum, null, ByteArray(0),
                        streamType = message.header.streamType, responseCode = 200)
                } catch (e: IOException) {
                    Log.d(TAG, "Keepalive nicht beantwortet: ${e.message}")
                }
            }
        })
        reader = Thread(::readLoop, "BaichuanReader").apply {
            isDaemon = true
            start()
        }
    }

    /** UID der Kamera für Reolink-P2P (Kommando 114, Neolink uid.rs). */
    fun requestUid(): String? =
        BcXml.value(request(CMD_UID, 0, "").xml, "uid")?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Nächste freie Nachrichtennummer. Nach dem Überlauf (16 Bit, Gegensprechen verbraucht eine je
     * Paket) werden Nummern übersprungen, die noch abonniert sind (z. B. ein laufendes Live-Bild);
     * eine wiederverwendete Nummer verliert ihre alte Binär-Markierung, sonst würde die XML-Antwort
     * auf die neue Anfrage als Binärdaten gelesen.
     */
    fun newMsgNum(): Int {
        while (true) {
            val msgNum = lastMsgNum.incrementAndGet() and 0xFFFF
            if (byMsgNum.containsKey(msgNum)) continue
            forgetBinary(msgNum)
            return msgNum
        }
    }

    /** Millisekunden seit der letzten empfangenen Nachricht (gleich welcher Art). */
    val silentForMs: Long get() = (System.nanoTime() - lastReceivedAt) / 1_000_000

    /** Nachrichten mit [msgNum] und einem der [cmdIds] an [subscriber]; ersetzt ein früheres Abo. */
    fun subscribe(msgNum: Int, cmdIds: Set<Int>, subscriber: Subscriber) {
        byMsgNum[msgNum] = Subscription(cmdIds, subscriber)
    }

    fun unsubscribe(msgNum: Int) {
        byMsgNum.remove(msgNum)
        forgetBinary(msgNum)
    }

    private fun forgetBinary(msgNum: Int) {
        binaryKeys.removeIf { (it and 0xFFFFFFFFL).toInt() == msgNum }
    }

    /** Nachrichten mit [cmdId], die keinem Nummern-Abo gehören, an [subscriber]. */
    fun subscribeCommand(cmdId: Int, subscriber: Subscriber) {
        byCmdId[cmdId] = subscriber
    }

    fun unsubscribeCommand(cmdId: Int) {
        byCmdId.remove(cmdId)
    }

    /**
     * Schickt eine Anfrage und wartet auf ihre Antwort. Wirft [BaichuanApiError], wenn die
     * Kamera mit einem Fehlercode antwortet.
     */
    fun request(
        cmdId: Int,
        channelId: Int,
        xml: String,
        extension: String? = null,
        streamType: Int = 0,
        timeoutMs: Long = REQUEST_TIMEOUT_MS
    ): Message {
        val msgNum = newMsgNum()
        val replies = MessageQueue()
        subscribe(msgNum, setOf(cmdId), replies)
        val sentAt = now()
        try {
            send(cmdId, channelId, msgNum, extension, xml.toByteArray(Charsets.UTF_8), streamType = streamType)
            return replies.take(timeoutMs, "Kommando $cmdId").also { checkResponse(it) }
        } catch (e: SocketTimeoutException) {
            closeIfSilentSince(sentAt)
            throw e
        } finally {
            unsubscribe(msgNum)
        }
    }

    /** Schickt eine Nachricht, ohne auf eine Antwort zu warten. Binärdaten gehen unverschlüsselt. */
    fun send(
        cmdId: Int,
        channelId: Int,
        msgNum: Int,
        extension: String?,
        payload: ByteArray,
        payloadIsBinary: Boolean = false,
        streamType: Int = 0,
        responseCode: Int = 0
    ) {
        val enc = if (cmdId == CMD_LOGIN) loginEncryption() else encryption
        val ext = extension?.let { encrypt(it.toByteArray(Charsets.UTF_8), channelId, enc) } ?: ByteArray(0)
        val body = if (payloadIsBinary) payload else encrypt(payload, channelId, enc)
        val header = BcHeader(
            cmdId = cmdId,
            channelId = channelId,
            streamType = streamType,
            msgNum = msgNum,
            responseCode = responseCode,
            messageClass = BcWire.CLASS_MODERN,
            bodyLen = ext.size + body.size,
            payloadOffset = ext.size
        )
        write(header, ext, body)
    }

    override fun close() {
        closeQuietly()
        shutdown(null)
    }

    /** Zeitpunkt für [closeIfSilentSince], vor dem Senden einer Anfrage nehmen. */
    fun now(): Long = System.nanoTime()

    /**
     * Nach einer ausgebliebenen Antwort: Kam seit [since] ([now]) gar nichts mehr, ist die
     * Verbindung tot (z. B. WLAN gewechselt, TCP merkt das erst nach Minuten) und wird geschlossen,
     * damit der Pool sie nicht weiter verteilt. Kamen andere Nachrichten, hat die Kamera nur dieses
     * Kommando ignoriert.
     */
    fun closeIfSilentSince(since: Long) {
        if (lastReceivedAt - since > 0 || !isOpen) return
        Log.w(TAG, "Keine Nachricht mehr von ${transport.description}, schließe die Verbindung")
        close()
    }

    // ---- Login ----

    private fun login() {
        // Nonce holen: 20-Byte-Kopf, Antwortcode 0xdc12 = "höchstens AES" (Neolink login.rs).
        write(
            BcHeader(CMD_LOGIN, LOGIN_CHANNEL, 0, newMsgNum(), NONCE_REQUEST_CODE, BcWire.CLASS_LEGACY, 0),
            ByteArray(0), ByteArray(0)
        )
        val nonceReply = readMessage()
        val nonce = BcXml.value(nonceReply.xml, "nonce")
            ?: throw IOException("Baichuan: keine Nonce in der Antwort gefunden (Rohantwort: ${nonceReply.xml.take(200)})")
        aesKey = BaichuanCrypto.deriveAesKey(nonce, password)
        encryption = encryptionFromNonceReply(nonceReply.responseCode)
        Log.d(TAG, "Nonce erhalten, Verschlüsselung $encryption (Antwortcode %04x)".format(nonceReply.responseCode))

        val userHash = BaichuanCrypto.md5StrModern("$username$nonce")
        val passwordHash = BaichuanCrypto.md5StrModern("$password$nonce")
        send(CMD_LOGIN, LOGIN_CHANNEL, newMsgNum(), null, BcXml.login(userHash, passwordHash).toByteArray(Charsets.UTF_8))
        val reply = readMessage()
        try {
            checkResponse(reply)
        } catch (e: BaichuanApiError) {
            if (e.statusCode == 401) {
                throw BaichuanAuthError("Baichuan: Zugangsdaten abgelehnt (Benutzername/Passwort prüfen)", e)
            }
            throw e
        }
        Log.d(TAG, "Login an ${transport.description} erfolgreich für Benutzer \"$username\"")
    }

    /** Während des Logins ist höchstens die XOR-Verschlüsselung möglich, die Nonce fehlt noch. */
    private fun loginEncryption() = if (encryption == Encryption.NONE) Encryption.NONE else Encryption.BC

    // ---- Lesen ----

    private fun readLoop() {
        var error: IOException? = null
        try {
            while (!shutDown.get()) {
                val message = readMessage(strict = false)
                lastReceivedAt = System.nanoTime()
                dispatch(message)
            }
        } catch (e: IOException) {
            if (!shutDown.get()) {
                Log.w(TAG, "Verbindung zu ${transport.description} beendet: ${e.message}")
                error = e
            }
        } finally {
            closeQuietly()
            shutdown(error)
        }
    }

    private fun dispatch(message: Message) {
        val subscription = byMsgNum[message.msgNum]
        val subscriber = subscription?.takeIf { message.cmdId in it.cmdIds }?.subscriber
            ?: byCmdId[message.cmdId]
        if (subscriber == null) {
            Log.d(TAG, "Nachricht ohne Abnehmer verworfen: cmd ${message.cmdId}, Nr. ${message.msgNum}, Code ${message.responseCode}")
            return
        }
        try {
            subscriber.onMessage(message)
        } catch (e: Exception) {
            Log.w(TAG, "Abnehmer für cmd ${message.cmdId} warf eine Ausnahme", e)
        }
    }

    /**
     * Liest die nächste Nachricht. Mit [strict] (Login) wirft ein nicht entschlüsselbarer Inhalt;
     * sonst (Lese-Thread) wird er nur protokolliert und als leer weitergegeben – eine einzelne
     * unerwartete Nachricht soll nicht Live-Bild, Gegensprechen und Standbild zugleich beenden.
     * Der Rahmen ist durch die Länge im Kopf ohnehin gesichert.
     */
    private fun readMessage(strict: Boolean = true): Message {
        val input = transport.input
        val header = BcWire.readHeader(input)
        val body = BcWire.readExactly(header.bodyLen, input)
        val extRaw = body.copyOfRange(0, header.payloadOffset)
        val payloadRaw = body.copyOfRange(header.payloadOffset, body.size)

        fun xml(raw: ByteArray, enc: Encryption, what: String): String? = try {
            decodeXml(raw, header.channelId, enc)
        } catch (e: IOException) {
            if (strict) throw e
            Log.w(TAG, "$what von cmd ${header.cmdId}, Nr. ${header.msgNum} nicht lesbar, ignoriert: ${e.message}")
            null
        }

        val extension = if (extRaw.isEmpty()) null else xml(extRaw, encryption, "Extension")
        val key = binaryKey(header.cmdId, header.msgNum)
        when (extension?.let { BcXml.value(it, "binaryData") }) {
            "1" -> binaryKeys.add(key)
            "0" -> binaryKeys.remove(key)
        }
        val binary = key in binaryKeys && header.cmdId != CMD_LOGIN

        val payload = when {
            payloadRaw.isEmpty() -> payloadRaw
            binary -> decodeBinary(payloadRaw, extension)
            else -> xml(payloadRaw, payloadEncryption(header), "Inhalt")?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        }
        return Message(header, extension, payload, binary)
    }

    /** Verschlüsselung des XML-Inhalts einer empfangenen Nachricht (Neolink bc/de.rs). */
    private fun payloadEncryption(header: BcHeader): Encryption = when {
        header.cmdId != CMD_LOGIN -> encryption
        // Antwort auf die Nonce-Anfrage: Code 0xddXX, XX = gewählte Verschlüsselung.
        header.responseCode shr 8 == 0xdd ->
            if (header.responseCode and 0xff == 0) Encryption.NONE else Encryption.BC
        else -> loginEncryption()
    }

    /**
     * Binärdaten sind nur bei voller AES-Verschlüsselung verschlüsselt, und dann nur die ersten
     * `encryptLen` Bytes, die die Extension angibt (Neolink bc/de.rs).
     */
    private fun decodeBinary(raw: ByteArray, extension: String?): ByteArray =
        decodeBinary(raw, extension, encryption, aesKey)

    /**
     * Entschlüsselt XML mit [primary]; ergibt das kein XML, die übrigen Verfahren der Reihe nach –
     * die Kameras halten sich nicht in jeder Antwort an die ausgehandelte Verschlüsselung.
     */
    private fun decodeXml(raw: ByteArray, channelId: Int, primary: Encryption): String {
        val candidates = listOf(primary, Encryption.NONE, Encryption.BC, Encryption.AES).distinct()
        for (enc in candidates) {
            val text = try {
                String(decrypt(raw, channelId, enc), Charsets.UTF_8)
            } catch (_: Exception) {
                continue
            }
            if (text.trimStart().startsWith("<?xml")) return text
        }
        throw IOException("Baichuan: Antwort konnte nicht entschlüsselt werden (${raw.size} Bytes)")
    }

    private fun decrypt(data: ByteArray, channelId: Int, enc: Encryption): ByteArray = when (enc) {
        Encryption.NONE -> data
        Encryption.BC -> BaichuanCrypto.encryptBaichuan(data, channelId) // XOR ist selbstinvers
        Encryption.AES, Encryption.FULL_AES ->
            BaichuanCrypto.aesDecrypt(aesKey ?: throw IOException("Baichuan: kein AES-Schlüssel"), data)
    }

    private fun encrypt(data: ByteArray, channelId: Int, enc: Encryption): ByteArray = when {
        data.isEmpty() -> data
        enc == Encryption.NONE -> data
        enc == Encryption.BC -> BaichuanCrypto.encryptBaichuan(data, channelId)
        else -> BaichuanCrypto.aesEncrypt(aesKey ?: throw IOException("Baichuan: kein AES-Schlüssel"), data)
    }

    // ---- Schreiben und Aufräumen ----

    private fun write(header: BcHeader, ext: ByteArray, body: ByteArray) {
        synchronized(writeLock) {
            // Java-Sockets kennen keinen Schreib-Timeout: Ist die Kamera still weg (WLAN aus) und der
            // Sendepuffer voll, bliebe write() bis zum TCP-Abbruch (~15 min) hängen – samt writeLock,
            // also auch Gegensprechen, Keepalive und Lebenszeichen-Anfragen. Dann die Verbindung
            // schließen: das löst write() mit einer IOException, der Lese-Thread meldet das Ende.
            val guard = WRITE_WATCHDOG.schedule(::onWriteStuck, writeTimeoutMs, TimeUnit.MILLISECONDS)
            try {
                val out = transport.output
                out.write(BcWire.write(header))
                out.write(ext)
                out.write(body)
                out.flush()
            } finally {
                guard.cancel(false)
            }
        }
    }

    /** Auf dem Watchdog-Thread; mit Fehler, damit die Abonnenten nicht ein gewolltes Ende annehmen. */
    private fun onWriteStuck() {
        Log.w(TAG, "Schreiben an ${transport.description} hängt seit $writeTimeoutMs ms, schließe die Verbindung")
        // Erst benachrichtigen, dann schließen: sonst käme der Lese-Thread mit "ohne Fehler" zuvor.
        shutDown.set(true)
        shutdown(SocketTimeoutException("Baichuan: Kamera nimmt keine Daten mehr an"))
        closeQuietly()
    }

    private fun closeQuietly() {
        shutDown.set(true)
        try {
            transport.close()
        } catch (_: IOException) {
            // Wir wollten ohnehin schließen.
        }
    }

    /** Benachrichtigt einmalig alle Abonnenten; danach ist die Verbindung unbrauchbar. */
    private val notified = AtomicBoolean(false)

    private fun shutdown(error: IOException?) {
        if (!notified.compareAndSet(false, true)) return
        val subscribers = byMsgNum.values.map { it.subscriber } + byCmdId.values
        byMsgNum.clear()
        byCmdId.clear()
        binaryKeys.clear()
        subscribers.distinct().forEach { it.onClosed(error) }
        onClosed?.invoke(error)
    }

    companion object {
        private const val TAG = "BcConnection"

        const val CMD_LOGIN = 1
        private const val CMD_UID = 114
        private const val CMD_KEEPALIVE = 234
        /** Kopf-Kanal für Login und kanalunabhängige Kommandos (reolink_aio). */
        const val LOGIN_CHANNEL = 250
        private const val NONCE_REQUEST_CODE = 0xdc12

        const val CONNECT_TIMEOUT_MS = 5000
        private const val LOGIN_TIMEOUT_MS = 8000
        const val REQUEST_TIMEOUT_MS = 8000L
        /** Länger dauert ein Schreibvorgang nur, wenn die Gegenstelle nichts mehr annimmt. */
        internal const val WRITE_TIMEOUT_MS = 10_000L

        /** Ein Thread für alle Verbindungen; die Aufgabe je Schreibvorgang wird danach gleich entfernt. */
        private val WRITE_WATCHDOG = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "BaichuanWriteWatchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private fun binaryKey(cmdId: Int, msgNum: Int): Long = (cmdId.toLong() shl 32) or (msgNum.toLong() and 0xFFFFFFFFL)

        /** 200 = OK, 201 = letztes Paket einer Folge, 300 = OK mit Hinweis. */
        private val SUCCESS_CODES = setOf(200, 201, 300)

        /**
         * Entschlüsselt die ersten `encryptLen` Bytes und hängt den unverschlüsselten Rest
         * unverändert an (Neolink bc/de.rs). Ohne `encryptLen` sind Binärdaten unverschlüsselt.
         */
        internal fun decodeBinary(raw: ByteArray, extension: String?, encryption: Encryption, key: ByteArray?): ByteArray {
            val encryptLen = extension?.let { BcXml.value(it, "encryptLen") }?.toIntOrNull()
            if (encryption != Encryption.FULL_AES || encryptLen == null || key == null) return raw
            val n = encryptLen.coerceIn(0, raw.size)
            if (n == 0) return raw
            val decrypted = BaichuanCrypto.aesDecrypt(key, raw.copyOfRange(0, n))
            return if (n == raw.size) decrypted else decrypted + raw.copyOfRange(n, raw.size)
        }

        internal fun checkResponse(message: Message) {
            if (message.header.headerLen == 24 && message.responseCode !in SUCCESS_CODES) {
                throw BaichuanApiError(message.responseCode, message.cmdId)
            }
        }

        /** Antwortcode der Nonce-Antwort 0xddXX → Verschlüsselung (Neolink bc/codex.rs). */
        internal fun encryptionFromNonceReply(responseCode: Int): Encryption {
            if (responseCode shr 8 != 0xdd) return Encryption.AES
            return when (responseCode and 0xff) {
                0x00 -> Encryption.NONE
                0x01 -> Encryption.BC
                0x02 -> Encryption.AES
                0x12 -> Encryption.FULL_AES
                else -> Encryption.AES
            }
        }
    }
}
