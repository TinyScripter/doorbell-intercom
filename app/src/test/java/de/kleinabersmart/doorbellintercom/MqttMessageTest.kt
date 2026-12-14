package de.kleinabersmart.doorbellintercom

import de.kleinabersmart.doorbellintercom.DoorbellForegroundService.MqttMessage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * MQTT payloads on the ring topic (DoorbellForegroundService.parseMqttMessage): only
 * "doorbell_answered" stops ringing, every other payload still rings as before.
 */
@RunWith(RobolectricTestRunner::class) // org.json is only a stub in plain JVM tests
class MqttMessageTest {

    private fun parse(payload: String) = DoorbellForegroundService.parseMqttMessage(payload)

    @Test
    fun ringPayloads_ring() {
        assertEquals(MqttMessage.Ring(RING_ID), parse("""{"type": "doorbell_ring", "id": "$RING_ID"}"""))
        // Older automations: plain "ring", JSON without type or without id.
        assertEquals(MqttMessage.Ring(null), parse("ring"))
        assertEquals(MqttMessage.Ring(RING_ID), parse("""{"id": "$RING_ID"}"""))
        assertEquals(MqttMessage.Ring(null), parse("""{"type": "doorbell_ring"}"""))
        assertEquals(MqttMessage.Ring(null), parse(""))
    }

    @Test
    fun answeredPayload_isAnswered() {
        assertEquals(
            MqttMessage.Answered(RING_ID, "Pixel 9 (a1b2)"),
            parse("""{"type": "doorbell_answered", "answered_by": "Pixel 9 (a1b2)", "id": "$RING_ID"}"""),
        )
        assertEquals(MqttMessage.Answered(null, null), parse("""{"type": "doorbell_answered"}"""))
    }

    private companion object {
        const val RING_ID = "2026-11-04T17:24:06.519261+00:00"
    }
}
