package de.kleinabersmart.doorbellintercom

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Ring log assertions use the German texts (device language "de"); the English ring log is
 * checked in [ringLog_english_entriesAndTimestamp].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "de")
class CallControllerTest {

    private lateinit var context: Context
    private lateinit var config: AppConfig
    private lateinit var scope: TestScope
    private lateinit var calls: CallController

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        config = AppConfig(context)
        config.ringDurationSeconds = 30
        // Virtuelle Zeit: Timeout und Vorschaubild laufen erst mit advanceTimeBy/runCurrent.
        scope = TestScope()
        calls = CallController(context, scope)
    }

    private val state get() = calls.state.value
    private val ringing get() = state as CallState.Ringing

    private fun notificationIds() =
        context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.id }

    @Test
    fun ringLog_german_timestampAsBefore() {
        calls.onRing("A", source = RingSource.MQTT)
        calls.decline(RingSource.CALL_SCREEN)

        val (declined, shown) = config.ringLog
        assertTrue(shown, Regex("""\d{2}\.\d{2}\. \d{2}:\d{2}:\d{2}\.\d{3}  MQTT  Anruf angezeigt""").matches(shown))
        assertTrue(declined, declined.endsWith("  Klingelbildschirm  abgelehnt"))
    }

    @Test
    @Config(qualifiers = "en")
    fun ringLog_english_entriesAndTimestamp() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.onRing("A", source = RingSource.MQTT)
        calls.decline(RingSource.NOTIFICATION)
        calls.answeredElsewhere("A", answeredBy = null)

        val (answered, declined, duplicate, shown) = config.ringLog
        // Day, English month abbreviation, 24-hour time: "14 Dec 17:40:01.123".
        assertTrue(shown, Regex("""\d{2} [A-Z][a-z]{2} \d{2}:\d{2}:\d{2}\.\d{3}  Push  call shown""").matches(shown))
        assertTrue(duplicate, duplicate.endsWith("  MQTT  ignored (duplicate, ID A)"))
        assertTrue(declined, declined.endsWith("  Notification  declined"))
        assertTrue(answered, answered.endsWith("  Push  answered by: unknown"))
    }

    @Test
    fun ring_showsCallAndNotification() {
        calls.onRing("A", source = RingSource.MQTT)

        assertEquals("A", ringing.id)
        assertEquals(RingSource.MQTT, ringing.source)
        assertTrue(CALL_NOTIFICATION in notificationIds())
        assertTrue(config.ringLog.first().endsWith("MQTT  Anruf angezeigt"))
    }

    @Test
    fun ring_announcesPictureInLog_unlessSwitchedOff() {
        calls.onRing("A", source = RingSource.MQTT)
        // Without a camera no picture arrives; the entry still names the file for a later save.
        assertEquals(RingSnapshotStore.fileNameFor(ringing.rangAt), config.ringLogEntries.first().image)
        calls.decline(RingSource.CALL_SCREEN)

        config.saveRingSnapshots = false
        calls.onRing("B", source = RingSource.MQTT)
        assertNull(config.ringLogEntries.first().image)
    }

    @Test
    fun sameIdOverSecondPath_isIgnored_evenInOtherTimeZoneNotation() {
        calls.onRing("2026-11-04T17:24:06.519261+00:00", source = RingSource.PUSH)
        val first = ringing.seq

        calls.onRing("2026-11-04T18:24:06.519261+01:00", source = RingSource.MQTT)

        assertEquals(first, ringing.seq)
        assertTrue(config.ringLog.first().contains("ignoriert (Duplikat, ID"))
    }

    @Test
    fun differentIds_ringTwice_evenWithinTheTimeWindow() {
        calls.onRing("A", source = RingSource.PUSH)
        val first = ringing.seq

        calls.onRing("B", source = RingSource.PUSH)

        assertNotEquals(first, ringing.seq)
        assertEquals("B", ringing.id)
    }

    @Test
    fun withoutId_secondArrivalWithin15sIsIgnored_laterRingsAgain() {
        calls.onRing(null, source = RingSource.MQTT)
        val first = ringing.seq

        calls.onRing(null, source = RingSource.PUSH)
        assertEquals(first, ringing.seq)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        calls.onRing(null, source = RingSource.PUSH)
        assertNotEquals(first, ringing.seq)
    }

    /** Erst MQTT ohne ID (alte Automation), dann Push mit ID: dasselbe Klingeln. */
    @Test
    fun mixedIdAndNoId_withinWindow_isOneRing() {
        calls.onRing(null, source = RingSource.MQTT)
        val first = ringing.seq

        calls.onRing("A", source = RingSource.PUSH)
        assertEquals(first, ringing.seq)

        // Kommt dieselbe ID später nochmal, ist sie bekannt.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        calls.onRing("A", source = RingSource.PUSH)
        assertEquals(first, ringing.seq)
    }

    @Test
    fun accept_endsRingingAndStartsCall() {
        calls.onRing("A", source = RingSource.PUSH)

        assertTrue(calls.accept())

        val active = state as CallState.Active
        assertEquals("A", active.id)
        assertFalse(active.rangAgain)
        assertFalse(CALL_NOTIFICATION in notificationIds())
    }

    @Test
    fun accept_withoutRinging_doesNothing() {
        assertFalse(calls.accept())
        assertEquals(CallState.Idle, state)
    }

    @Test
    fun decline_endsRinging() {
        calls.onRing("A", source = RingSource.PUSH)

        calls.decline(RingSource.NOTIFICATION)

        assertEquals(CallState.Idle, state)
        assertFalse(CALL_NOTIFICATION in notificationIds())
        assertTrue(config.ringLog.first().endsWith("Benachrichtigung  abgelehnt"))
    }

    @Test
    fun timeout_endsRingingAndShowsMissed() {
        calls.onRing("A", source = RingSource.PUSH)

        scope.advanceTimeBy(29_000)
        scope.runCurrent()
        assertTrue(state is CallState.Ringing)

        scope.advanceTimeBy(1_001)
        scope.runCurrent()
        assertEquals(CallState.Idle, state)
        assertTrue(MISSED_NOTIFICATION in notificationIds())
        assertTrue(config.ringLog.first().endsWith("Push  verpasst"))
    }

    @Test
    fun acceptedCall_doesNotTimeOut() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.accept()

        scope.advanceTimeBy(60_000)
        scope.runCurrent()

        assertTrue(state is CallState.Active)
        assertFalse(MISSED_NOTIFICATION in notificationIds())
    }

    @Test
    fun ringDuringVisibleCall_onlyMarksRangAgain() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.accept()
        calls.onCallScreenStarted()

        calls.onRing("B", source = RingSource.PUSH)

        val active = state as CallState.Active
        assertEquals("A", active.id)
        assertTrue(active.rangAgain)
        assertFalse(CALL_NOTIFICATION in notificationIds())
    }

    @Test
    fun ringDuringCallLeftInBackground_ringsAgain() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.accept()
        calls.onCallScreenStarted()
        calls.onCallScreenStopped()

        calls.onRing("B", source = RingSource.PUSH)

        assertEquals("B", ringing.id)
    }

    @Test
    fun answeredElsewhere_endsMatchingRing() {
        calls.onRing("2026-11-04T17:24:06.519261+00:00", source = RingSource.PUSH)

        calls.answeredElsewhere("2026-11-04T18:24:06.519261+01:00", answeredBy = "Pixel")

        assertEquals(CallState.Idle, state)
    }

    @Test
    fun answeredElsewhere_forEarlierRing_isIgnored() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.onRing("B", source = RingSource.PUSH)

        calls.answeredElsewhere("A", answeredBy = "Pixel")

        assertEquals("B", ringing.id)
    }

    @Test
    fun answeredElsewhere_withoutId_endsRing() {
        calls.onRing("A", source = RingSource.PUSH)

        calls.answeredElsewhere(null, answeredBy = null)

        assertEquals(CallState.Idle, state)
    }

    @Test
    fun doorOpened_endsRinging() {
        calls.onRing("A", source = RingSource.PUSH)

        calls.doorOpened(RingSource.NOTIFICATION)

        assertEquals(CallState.Idle, state)
        assertTrue(config.ringLog.first().endsWith("Tür geöffnet"))
    }

    @Test
    fun leave_onlyEndsTheRingTheScreenShowed() {
        calls.onRing("A", source = RingSource.PUSH)
        val oldSeq = ringing.seq
        calls.onRing("B", source = RingSource.PUSH)

        calls.leave(oldSeq)
        assertEquals("B", ringing.id)

        calls.leave(ringing.seq)
        assertEquals(CallState.Idle, state)
    }

    // --- Anruf im System (TelecomBridge) ------------------------------------

    @Test
    fun systemCall_isKeptWhenAccepted() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.onSystemCallAdded(ringing.seq)
        assertTrue(ringing.systemCall)

        calls.accept()

        assertTrue((state as CallState.Active).systemCall)
    }

    @Test
    fun acceptFromSystem_onlyForTheRingingSeq() {
        calls.onRing("A", source = RingSource.PUSH)
        val seq = ringing.seq

        assertFalse(calls.acceptFromSystem(seq + 1))
        assertTrue(calls.acceptFromSystem(seq))
        assertTrue(state is CallState.Active)
        assertTrue(config.ringLog.first().endsWith("System  angenommen"))
        // Schon angenommen: ein zweites Annehmen schlägt fehl (TelecomBridge lehnt dann ab).
        assertFalse(calls.acceptFromSystem(seq))
    }

    @Test
    fun endFromSystem_declinesRingingAndHangsUpCall_butNotANewerRing() {
        calls.onRing("A", source = RingSource.PUSH)
        val first = ringing.seq
        calls.endFromSystem(first)
        assertEquals(CallState.Idle, state)

        calls.onRing("B", source = RingSource.PUSH)
        calls.accept()
        calls.endFromSystem(first)
        assertTrue(state is CallState.Active)
        calls.endFromSystem(state.seq!!)
        assertEquals(CallState.Idle, state)
    }

    @Test
    fun setHeld_marksActiveCallAndLogsIt() {
        calls.onRing("A", source = RingSource.PUSH)
        calls.accept()
        val seq = state.seq!!

        calls.setHeld(seq, held = true)
        assertTrue((state as CallState.Active).held)
        assertTrue(config.ringLog.first().endsWith("System  gehalten"))

        calls.setHeld(seq, held = false)
        assertFalse((state as CallState.Active).held)
        assertTrue(config.ringLog.first().endsWith("System  fortgesetzt"))
    }

    @Test
    fun requestResume_onlyWhileHeld() = scope.runTest {
        val requests = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { calls.resumeRequests.toList(requests) }
        calls.onRing("A", source = RingSource.PUSH)
        calls.accept()
        val seq = state.seq!!

        calls.requestResume()
        calls.setHeld(seq, held = true)
        calls.requestResume()

        assertEquals(listOf(seq), requests)
    }

    @Test
    fun ringIdFromPayload() {
        assertEquals("x1", CallController.ringIdFromPayload("""{"type":"doorbell_ring","id":"x1"}"""))
        assertNull(CallController.ringIdFromPayload("ring"))
        assertNull(CallController.ringIdFromPayload("""{"type":"doorbell_ring"}"""))
        assertNull(CallController.ringIdFromPayload("""{"id":null}"""))
        assertNull(CallController.ringIdFromPayload("""{"id":"  "}"""))
    }

    @Test
    fun normalizeRingId() {
        val utc = CallController.normalizeRingId("2026-11-04T17:24:06.519261+00:00")
        assertEquals(utc, CallController.normalizeRingId("2026-11-04T18:24:06.519261+01:00"))
        assertEquals(utc, CallController.normalizeRingId("2026-11-04 17:24:06.519261+00:00"))
        assertEquals("ring-42", CallController.normalizeRingId("ring-42"))
    }

    private companion object {
        const val CALL_NOTIFICATION = 2
        const val MISSED_NOTIFICATION = 5
    }
}
