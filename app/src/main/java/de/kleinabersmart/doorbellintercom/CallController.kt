package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.graphics.Bitmap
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
    private var timeoutJob: Job? = null
    private var preview: Bitmap? = null

    @Synchronized
    fun onRing(rawId: String?, source: RingSource) {
        val id = rawId?.let(::normalizeRingId)
        val now = SystemClock.elapsedRealtime()
        val timestamp = currentTimestamp()
        val config = AppConfig(context)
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

    private fun remember(id: String) {
        if (id in seenIds) return
        seenIds.addLast(id)
        if (seenIds.size > MAX_SEEN_IDS) seenIds.removeFirst()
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

        // Erst ohne Vorschaubild, damit das Klingeln nicht auf die Kamera wartet.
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
        if (_state.value != ringing) return
        preview = picture
        IncomingCallNotifier.showRinging(context, ringing, picture)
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
     * [seq] nicht mehr klingelt. Den Bildschirm öffnet der Full-Screen-Intent; auf dem
     * Sperrbildschirm läuft der Ton erst nach dem Entsperren (siehe IncomingCallActivity).
     */
    @Synchronized
    fun acceptFromSystem(seq: Int): Boolean {
        val ringing = _state.value as? CallState.Ringing ?: return false
        if (ringing.seq != seq) return false
        return acceptRinging(ringing, RingSource.SYSTEM)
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

    /** Ein anderes Handy hat angenommen: Klingeln beenden, sofern es um dasselbe Klingeln geht. */
    @Synchronized
    fun answeredElsewhere(rawId: String?, answeredBy: String?) {
        val id = rawId?.let(::normalizeRingId)
        val config = AppConfig(context)
        val timestamp = currentTimestamp()
        val device = answeredBy ?: context.getString(R.string.ring_log_unknown_device)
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
        _state.value = CallState.Idle
    }

    private fun stopRingingEffects() {
        DoorbellRinger.stop()
        IncomingCallNotifier.cancelRinging(context)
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
