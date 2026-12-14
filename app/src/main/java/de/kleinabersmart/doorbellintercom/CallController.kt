package de.kleinabersmart.doorbellintercom

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import de.kleinabersmart.doorbellintercom.baichuan.BcConnectionPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/**
 * Woher ein Klingeln bzw. eine Aktion kam; [label] ist der Name im Klingel-Protokoll (in der
 * Sprache des Geräts).
 */
enum class RingSource(@param:StringRes val label: Int) {
    MQTT(R.string.ring_source_mqtt),
    PUSH(R.string.ring_source_push),
    CALL_SCREEN(R.string.ring_source_call_screen),
    NOTIFICATION(R.string.ring_source_notification),
    SYSTEM(R.string.ring_source_system),
}

/** Zustand des Klingelns auf diesem Gerät, siehe [CallController]. */
sealed interface CallState {

    /** Laufende Nummer des Klingelns, zu dem der Zustand gehört; null bei [Idle]. */
    val seq: Int?

    data object Idle : CallState {
        override val seq: Int? get() = null
    }

    /**
     * [seq] unterscheidet aufeinanderfolgende Klingeln, auch wenn Home Assistant keine [id]
     * mitschickt (ältere Konfiguration). [endsAt] ist SystemClock.elapsedRealtime(),
     * [rangAt] die Uhrzeit für die Meldung „Verpasst“. [systemCall]: als Anruf beim System
     * angemeldet (TelecomBridge).
     */
    data class Ringing(
        override val seq: Int,
        val id: String?,
        val source: RingSource,
        val rangAt: Long,
        val endsAt: Long,
        val systemCall: Boolean = false
    ) : CallState

    /**
     * [rangAgain]: Während des Gesprächs hat es erneut geklingelt; das wird nur angezeigt, nicht geläutet.
     * [systemCall]: als Anruf beim System angemeldet, der Ton läuft dann über den Anruf-Audiopfad.
     * [held]: vom System gehalten, z. B. weil ein Telefonat angenommen wurde – Ton und Mikrofon aus.
     */
    data class Active(
        override val seq: Int,
        val id: String?,
        val rangAgain: Boolean = false,
        val systemCall: Boolean = false,
        val held: Boolean = false
    ) : CallState
}

/**
 * Einzige Quelle der Wahrheit dafür, ob gerade geklingelt oder gesprochen wird. Beide Wege
 * (MQTT im DoorbellForegroundService, Push im DoorbellPushService) melden hier, ebenso
 * Klingelbildschirm und Benachrichtigung. Klingelton, Benachrichtigung und Timeout steuert
 * der Controller selbst; IncomingCallActivity beobachtet [state] und schließt sich bei [CallState.Idle].
 *
 * Home Assistant schickt ein Klingeln über beide Wege. Mit Ring-ID (last_changed der
 * Trigger-Entität, siehe README 4.1) wird exakt per ID dedupliziert; ohne ID gilt wie früher
 * ein Zeitfenster von DEDUP_WINDOW_MS.
 *
 * Die öffentlichen Methoden kommen von verschiedenen Threads (HiveMQ-Callbacks, Main-Thread)
 * und sind deshalb synchronisiert.
 *
 * Das Klingel-Protokoll entsteht in der Sprache, die beim jeweiligen Ereignis eingestellt ist
 * (String-Ressourcen, siehe [log]); ältere Einträge bleiben, wie sie geschrieben wurden.
 */
class CallController(private val context: Context, private val scope: CoroutineScope) {

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    init {
        // Nach einem Prozess-Neustart gibt es weder Klingeln noch Gespräch; übrig gebliebene Meldungen
        // dazu (Prozess beim Klingeln beendet) führten ins Leere – Annehmen und Ablehnen täten nichts.
        IncomingCallNotifier.cancelRinging(context)
        IncomingCallNotifier.cancelOngoing(context)
    }

    /**
     * Wie viele Klingelbildschirme gerade zu sehen sind (onStart/onStop der IncomingCallActivity;
     * gezählt, weil das onStop einer schließenden Instanz nach dem onStart der neuen kommen kann).
     * Nur bei sichtbarem Bildschirm wird ein neues Klingeln während eines Gesprächs unterdrückt –
     * ein liegen gelassenes Gespräch im Hintergrund soll kein späteres Klingeln verschlucken.
     */
    private var visibleCallScreens = 0

    @Synchronized
    fun onCallScreenStarted() {
        visibleCallScreens++
    }

    @Synchronized
    fun onCallScreenStopped() {
        visibleCallScreens = (visibleCallScreens - 1).coerceAtLeast(0)
    }

    private var seq = 0
    private var lastRingAt = 0L
    private var lastRingId: String? = null
    private val seenIds = ArrayDeque<String>()
    /**
     * IDs, die laut „doorbell_answered“ schon anderswo angenommen sind. Pushes können sich
     * überholen: Kommt das Klingeln erst danach an, soll es nicht mehr läuten.
     */
    private val answeredIds = ArrayDeque<String>()
    private var timeoutJob: Job? = null
    private var preview: Bitmap? = null

    /**
     * Hält die CPU wach, solange es klingelt: delay() im Timeout und die Zeitgeber von DoorbellRinger
     * stehen im Tiefschlaf still. Sonst käme das System-Timeout der Benachrichtigung zuerst und
     * die Meldung „Verpasst“ fehlte.
     */
    private val ringWakeLock by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DoorbellIntercom:ring")
            .apply { setReferenceCounted(false) }
    }

    /**
     * [rejectStale]: nur für verschlüsselte Pushes – deren ID (Zeitstempel) ist nicht fälschbar,
     * ein mitgeschnittener alter Push soll aber nicht später erneut klingeln (siehe [MAX_RING_AGE_MS]).
     */
    @Synchronized
    fun onRing(rawId: String?, source: RingSource, rejectStale: Boolean = false) {
        val id = rawId?.let(::normalizeRingId)
        val now = SystemClock.elapsedRealtime()
        val timestamp = currentTimestamp()
        val config = AppConfig(context)
        val ageMs = if (rejectStale && id != null) ringAgeMs(id) else null
        if (id != null && ageMs != null && ageMs > MAX_RING_AGE_MS) {
            Log.w(TAG, "Klingeln über $source ignoriert: ID $id ist ${ageMs / 1000} s alt")
            log(timestamp, source, R.string.ring_log_stale, ageMs / 1000, id)
            return
        }
        val duplicate = duplicateReason(id, now)
        if (id != null) remember(id)
        if (duplicate != null) {
            Log.i(TAG, "Klingeln über $source ignoriert ($duplicate)")
            when (duplicate) {
                is Duplicate.SameId -> log(timestamp, source, R.string.ring_log_duplicate_id, duplicate.id)
                is Duplicate.WithinWindow -> log(timestamp, source, R.string.ring_log_duplicate_window, duplicate.ageMs)
            }
            return
        }
        lastRingAt = now
        lastRingId = id
        if (id != null && id in answeredIds) {
            Log.i(TAG, "Klingeln über $source ignoriert: ID $id wurde schon anderswo angenommen")
            log(timestamp, source, R.string.ring_log_answered_before_ring, id)
            return
        }
        Log.i(TAG, "Klingeln über $source um $timestamp (ID ${id ?: "–"})")

        val current = _state.value
        if (current is CallState.Active && visibleCallScreens > 0) {
            log(timestamp, source, R.string.ring_log_shown_during_call)
            _state.value = current.copy(rangAgain = true)
            return
        }

        // Ohne Auto-VPN und ohne Reolink-P2P ist die Kamera nur im Heimnetz erreichbar: sonst nur
        // leise melden. Der TCP-Test blockiert kurz und darf nicht auf dem Haupt-Thread laufen (Push-Empfänger).
        if (config.silentWhenUnreachable && config.cameraHost.isNotBlank() &&
            !WireGuardTunnel.isAutoVpnConfigured(config) && !config.cameraAccess().canUseP2p
        ) {
            scope.launch {
                if (WireGuardTunnel.isReachable(config.cameraHost)) {
                    startRinging(id, source, timestamp)
                } else {
                    log(timestamp, source, R.string.ring_log_silent_unreachable)
                    IncomingCallNotifier.showNotReachableNotice(context)
                }
            }
            return
        }
        startRinging(id, source, timestamp)
    }

    /**
     * Eine unverschlüsselte Push-Nachricht kam an, obwohl Home Assistant verschlüsselt (siehe
     * DoorbellPushService): nicht klingeln, nur für die Fehlersuche festhalten.
     */
    fun onRejectedPush() {
        log(currentTimestamp(), RingSource.PUSH, R.string.ring_log_push_unencrypted)
    }

    /** Warum ein Klingeln als Duplikat gilt (fürs Protokoll). */
    private sealed interface Duplicate {
        data class SameId(val id: String) : Duplicate
        data class WithinWindow(val ageMs: Long) : Duplicate
    }

    /** Grund, warum [id] als Duplikat gilt, oder null für ein neues Klingeln. */
    private fun duplicateReason(id: String?, now: Long): Duplicate? {
        if (id != null && id in seenIds) return Duplicate.SameId(id)
        // Beide mit ID: verschiedene IDs sind zwei echte Klingeln, auch kurz nacheinander.
        if (id != null && lastRingId != null) return null
        val ageMs = now - lastRingAt
        if (lastRingAt != 0L && ageMs < DEDUP_WINDOW_MS) {
            // Kam der erste Weg ohne ID, gilt die ID ab jetzt für dieses Klingeln.
            if (lastRingId == null) lastRingId = id
            return Duplicate.WithinWindow(ageMs)
        }
        return null
    }

    private fun remember(id: String, ids: ArrayDeque<String> = seenIds) {
        if (id in ids) return
        ids.addLast(id)
        if (ids.size > MAX_SEEN_IDS) ids.removeFirst()
    }

    @Synchronized
    private fun startRinging(id: String?, source: RingSource, timestamp: String) {
        val config = AppConfig(context)
        val rangAt = System.currentTimeMillis()
        // Der Dateiname steht vorab fest; das Bild selbst kommt erst mit loadPreview.
        val image = if (config.saveRingSnapshots) RingSnapshotStore.fileNameFor(rangAt) else null
        log(timestamp, source, R.string.ring_log_call_shown, image = image)

        val now = SystemClock.elapsedRealtime()
        val ringing = CallState.Ringing(
            seq = ++seq,
            id = id,
            source = source,
            rangAt = rangAt,
            endsAt = now + config.ringDurationSeconds * 1000L
        )
        preview = null
        _state.value = ringing
        ringWakeLock.acquire(ringing.endsAt - now + WAKE_LOCK_GRACE_MS)
        // Ein liegen gelassenes Gespräch ist mit dem neuen Klingeln vorbei.
        IncomingCallNotifier.cancelOngoing(context)

        // Erst ohne Vorschaubild, damit das Klingeln nicht auf die Kamera wartet. Eine noch
        // sichtbare Meldung des vorigen Klingelns vorher entfernen: als bloße Aktualisierung
        // bliebe das neue Klingeln wegen setOnlyAlertOnce stumm und ohne Full-Screen-Intent.
        IncomingCallNotifier.cancelRinging(context)
        IncomingCallNotifier.showRinging(context, ringing, picture = null)
        // Ton und Vibration kommen von der App selbst, siehe DoorbellRinger.
        DoorbellRinger.start(context)
        // Falls die App gerade im Vordergrund ist, zusätzlich direkt öffnen. Aus dem
        // Hintergrund blockiert Android das – dann greift der Full-Screen-Intent der Benachrichtigung.
        context.startActivity(IncomingCallNotifier.callScreenIntent(context, accept = false))

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay((ringing.endsAt - now).milliseconds)
            onTimeout(ringing.seq)
        }
        // Über Baichuan (vor allem per P2P) die Verbindung schon während des Klingelns aufbauen,
        // damit Bild und Ton beim Annehmen sofort da sind; das Standbild nutzt sie gleich mit.
        val access = config.cameraAccess()
        if (config.baichuanVideo || access.canUseP2p) {
            val appContext = context.applicationContext
            BcConnectionPool.prewarm(access, ringing.endsAt - now) { uid -> AppConfig(appContext).cameraUid = uid }
        }
        scope.launch { loadPreview(ringing, image) }
    }

    /**
     * Holt das Standbild der Kamera, speichert es unter [image] fürs Klingel-Protokoll und ergänzt
     * es in der noch klingelnden Benachrichtigung.
     */
    private fun loadPreview(ringing: CallState.Ringing, image: String?) {
        val picture = CameraSnapshot.fetch(AppConfig(context)) ?: return
        // Auch wenn inzwischen angenommen oder abgelehnt wurde: das Bild gehört ins Protokoll.
        if (image != null) RingSnapshotStore.save(context, image, picture)
        showPreview(ringing, picture)
    }

    @Synchronized
    private fun showPreview(ringing: CallState.Ringing, picture: Bitmap) {
        // Inzwischen angenommen, abgelehnt, abgelaufen oder neu geklingelt: nichts mehr ändern.
        // Über die Klingelnummer vergleichen – der Zustand selbst ändert sich (systemCall).
        val current = _state.value as? CallState.Ringing ?: return
        if (current.seq != ringing.seq) return
        preview = picture
        IncomingCallNotifier.showRinging(context, current, picture)
    }

    @Synchronized
    private fun onTimeout(seq: Int) {
        val ringing = _state.value as? CallState.Ringing ?: return
        if (ringing.seq != seq) return
        log(currentTimestamp(), ringing.source, R.string.ring_log_missed)
        val picture = preview
        end()
        IncomingCallNotifier.showMissed(context, ringing.rangAt, picture)
    }

    /** Annehmen im Klingelbildschirm. Gibt false zurück, wenn gerade nicht geklingelt wird. */
    @Synchronized
    fun accept(): Boolean {
        val ringing = _state.value as? CallState.Ringing ?: return false
        return acceptRinging(ringing, RingSource.CALL_SCREEN)
    }

    private fun acceptRinging(ringing: CallState.Ringing, source: RingSource): Boolean {
        log(currentTimestamp(), source, R.string.ring_log_accepted)
        stopRingingEffects()
        _state.value = CallState.Active(ringing.seq, ringing.id, systemCall = ringing.systemCall)
        // Weg zurück zum Gespräch und zum Auflegen, auch wenn kein Klingelbildschirm zu sehen ist.
        IncomingCallNotifier.showOngoing(context)
        PushRegistrar.reportAnswered(context, ringing.id)
        return true
    }

    // --- Anruf im System (TelecomBridge) ------------------------------------

    /** Das System hat das Klingeln [seq] als Anruf angenommen (angemeldet, noch nicht angenommen). */
    @Synchronized
    fun onSystemCallAdded(seq: Int) {
        when (val current = _state.value) {
            is CallState.Ringing -> if (current.seq == seq) _state.value = current.copy(systemCall = true)
            is CallState.Active -> if (current.seq == seq) _state.value = current.copy(systemCall = true)
            CallState.Idle -> Unit
        }
    }

    /**
     * Annehmen über das System (Uhr, Headset-Taste, Android Auto). Gibt false zurück, wenn
     * [seq] nicht mehr klingelt. Bei entsperrtem Handy war der Full-Screen-Intent nur ein
     * Heads-up, es gibt also evtl. keinen Klingelbildschirm: ihn öffnen. Blockiert Android das
     * aus dem Hintergrund, führt die Gesprächs-Meldung (showOngoing) hin. Auf dem
     * Sperrbildschirm läuft der Ton erst nach dem Entsperren (siehe IncomingCallActivity).
     */
    @Synchronized
    fun acceptFromSystem(seq: Int): Boolean {
        val ringing = _state.value as? CallState.Ringing ?: return false
        if (ringing.seq != seq) return false
        acceptRinging(ringing, RingSource.SYSTEM)
        // Gesperrt hat der Full-Screen-Intent ihn schon geöffnet; ein neuer würde nur das Display einschalten.
        if (!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            runCatching { context.startActivity(IncomingCallNotifier.callScreenIntent(context, accept = false)) }
                .onFailure { Log.w(TAG, "Klingelbildschirm nach Annehmen über das System nicht geöffnet", it) }
        }
        return true
    }

    /** Das System hat den Anruf [seq] beendet (z. B. Auflegen am Headset). */
    @Synchronized
    fun endFromSystem(seq: Int) {
        if (_state.value.seq != seq) return
        when (_state.value) {
            is CallState.Ringing -> decline(RingSource.SYSTEM)
            is CallState.Active -> hangUp()
            CallState.Idle -> Unit
        }
    }

    private val _resumeRequests = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    /**
     * Bitten, den gehaltenen Anruf (seq) fortzusetzen. Telecom setzt ihn nach dem Telefonat
     * nicht von selbst fort; das macht TelecomBridge auf diese Bitte hin.
     */
    val resumeRequests: SharedFlow<Int> = _resumeRequests.asSharedFlow()

    /** Fortsetzen nach dem Halten (Tippen aufs Mikrofon im Klingelbildschirm). */
    fun requestResume() {
        val active = _state.value as? CallState.Active ?: return
        if (active.held) _resumeRequests.tryEmit(active.seq)
    }

    /** Das System hält den Anruf [seq] (z. B. Telefonat angenommen) bzw. setzt ihn fort. */
    @Synchronized
    fun setHeld(seq: Int, held: Boolean) {
        val active = _state.value as? CallState.Active ?: return
        if (active.seq != seq || active.held == held) return
        log(currentTimestamp(), RingSource.SYSTEM, if (held) R.string.ring_log_held else R.string.ring_log_resumed)
        _state.value = active.copy(held = held)
    }

    /**
     * Die Klingel-Benachrichtigung wurde entfernt (Delete-Intent): Wegwischen gilt als Ablehnen,
     * das System-Timeout nach Ablauf der Klingeldauer dagegen als verpasst – es kommt dem
     * eigenen Timeout zuvor, wenn dieses verspätet läuft.
     */
    @Synchronized
    fun onRingNotificationDismissed() {
        val ringing = _state.value as? CallState.Ringing ?: return
        if (SystemClock.elapsedRealtime() >= ringing.endsAt) {
            onTimeout(ringing.seq)
        } else {
            decline(RingSource.NOTIFICATION)
        }
    }

    /** Ablehnen im Klingelbildschirm oder in der Benachrichtigung; betrifft nur dieses Gerät. */
    @Synchronized
    fun decline(source: RingSource) {
        if (_state.value !is CallState.Ringing) return
        log(currentTimestamp(), source, R.string.ring_log_declined)
        end()
    }

    @Synchronized
    fun hangUp() {
        if (_state.value !is CallState.Active) return
        end()
    }

    /**
     * Der Klingelbildschirm wird geschlossen (z. B. Zurück): wie Ablehnen bzw. Auflegen.
     * Nur für das Klingeln [seq], das er gezeigt hat – eine noch schließende alte Instanz
     * darf ein inzwischen neues Klingeln nicht beenden.
     */
    @Synchronized
    fun leave(seq: Int?) {
        if (seq == null || _state.value.seq != seq) return
        when (_state.value) {
            is CallState.Ringing -> decline(RingSource.CALL_SCREEN)
            is CallState.Active -> hangUp()
            CallState.Idle -> Unit
        }
    }

    /**
     * „Tür öffnen“ (Benachrichtigung oder Kombi-Button): beendet das Klingeln und gilt als
     * angenommen, damit die anderen Handys aufhören zu klingeln. Den Webhook schickt der Aufrufer.
     */
    @Synchronized
    fun doorOpened(source: RingSource) {
        val current = _state.value
        log(currentTimestamp(), source, R.string.ring_log_door_opened)
        when (current) {
            is CallState.Ringing -> {
                end()
                PushRegistrar.reportAnswered(context, current.id)
            }
            is CallState.Active -> end()
            CallState.Idle -> Unit
        }
    }

    /**
     * Ein anderes Handy hat angenommen: Klingeln beenden, sofern es um dasselbe Klingeln geht.
     * Die ID bleibt gemerkt – kommt das Klingeln selbst erst danach an (überholter Push), läutet es nicht.
     */
    @Synchronized
    fun answeredElsewhere(rawId: String?, answeredBy: String?) {
        val id = rawId?.let(::normalizeRingId)
        val config = AppConfig(context)
        val timestamp = currentTimestamp()
        val device = answeredBy ?: context.getString(R.string.ring_log_unknown_device)
        if (id != null) remember(id, answeredIds)
        if (id != null && lastRingId != null && id != lastRingId) {
            // Verspätete Meldung zu einem früheren Klingeln: das aktuelle nicht beenden.
            log(timestamp, RingSource.PUSH, R.string.ring_log_answered_elsewhere_ignored, device)
            return
        }
        Log.i(TAG, "Anruf wurde auf einem anderen Gerät angenommen: $answeredBy")
        log(timestamp, RingSource.PUSH, R.string.ring_log_answered_elsewhere, device)
        if (_state.value is CallState.Ringing) end()
        if (config.notifyAnsweredElsewhere) IncomingCallNotifier.showAnsweredNotice(context, answeredBy)
    }

    private fun end() {
        timeoutJob?.cancel()
        timeoutJob = null
        preview = null
        stopRingingEffects()
        IncomingCallNotifier.cancelOngoing(context)
        _state.value = CallState.Idle
    }

    private fun stopRingingEffects() {
        DoorbellRinger.stop()
        IncomingCallNotifier.cancelRinging(context)
        if (ringWakeLock.isHeld) ringWakeLock.release()
    }

    /**
     * Ein Eintrag im Klingel-Protokoll: "<Zeit>  <Quelle>  <Ereignis>", Quelle und Ereignis in
     * der aktuellen Sprache. [image]: Standbild zu diesem Eintrag (siehe RingSnapshotStore).
     */
    private fun log(
        timestamp: String,
        source: RingSource,
        @StringRes event: Int,
        vararg args: Any,
        image: String? = null,
    ) {
        val text = "$timestamp  ${context.getString(source.label)}  ${context.getString(event, *args)}"
        AppConfig(context).appendRingLogEntry(text, image)
    }

    /**
     * Uhrzeit im Klartext (statt nur SystemClock.elapsedRealtime) - so lassen sich
     * Einträge direkt mit Zeitstempeln aus Home-Assistant-/AppDaemon-Logs vergleichen.
     * Mit Datum, da das Klingel-Protokoll (RingLogActivity) über mehrere Tage reicht;
     * Format und Monatsnamen in der aktuellen Sprache, die Uhrzeit immer mit 24 Stunden.
     */
    private fun currentTimestamp(): String {
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        return SimpleDateFormat(context.getString(R.string.ring_log_time_format), locale).format(Date())
    }

    companion object {
        private const val TAG = "CallController"
        private const val DEDUP_WINDOW_MS = 15_000L
        private const val MAX_SEEN_IDS = 20

        /**
         * Höchstalter einer Ring-ID bei verschlüsselten Pushes: Home Assistant sendet mit TTL 60 s,
         * der Rest ist großzügiger Spielraum für abweichende Uhren von Handy und Home Assistant –
         * eine falsch gehende Uhr soll nicht jedes Klingeln still verwerfen. Gegen das erneute
         * Abspielen eines mitgeschnittenen Pushes genügt das, zusammen mit der ID-Doppelprüfung.
         */
        internal const val MAX_RING_AGE_MS = 60 * 60_000L

        /** Etwas länger als die Klingeldauer: das Ende kommt sonst von CallController selbst. */
        private const val WAKE_LOCK_GRACE_MS = 10_000L

        /** Alter einer Ring-ID aus [normalizeRingId] in ms; null, wenn sie kein Zeitstempel ist. */
        internal fun ringAgeMs(normalizedId: String, nowMs: Long = System.currentTimeMillis()): Long? =
            runCatching { nowMs - Instant.parse(normalizedId).toEpochMilli() }.getOrNull()

        /**
         * Ring-ID aus einer MQTT-Nachricht: JSON mit "id" (siehe README 4.1). Andere Payloads
         * (z. B. das frühere "ring") klingeln weiterhin, nur ohne ID.
         */
        fun ringIdFromPayload(payload: String): String? =
            runCatching { JSONObject(payload).optStringOrNull("id") }.getOrNull()

        /**
         * Die ID ist meist ein Zeitstempel (last_changed). Je nach Weg kann er in einer anderen
         * Zeitzone ("…+00:00" bzw. "…+01:00") oder mit Leerzeichen statt "T" geschrieben sein;
         * als Instant vergleichen.
         */
        fun normalizeRingId(id: String): String =
            runCatching { OffsetDateTime.parse(id.trim().replace(' ', 'T')).toInstant().toString() }.getOrDefault(id)
    }
}

/** Wie optString, aber null statt "" bzw. "null" für fehlende, leere oder JSON-null-Werte. */
fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).ifBlank { null }
