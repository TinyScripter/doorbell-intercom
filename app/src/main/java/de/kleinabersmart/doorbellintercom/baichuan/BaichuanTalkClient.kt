package de.kleinabersmart.doorbellintercom.baichuan

import android.util.Log

/**
 * Zwei-Wege-Audio-Rückkanal (Gegensprechen) über eine angemeldete [BcConnection].
 *
 * Portiert aus reolink_aio (github.com/starkillerOG/reolink_aio), insbesondere
 * PR #165 (fredrsat/reolink_aio, Branch add-two-way-audio) für den Talk-Teil.
 * Command-IDs und XML-Templates sind 1:1 an dieser Referenzimplementierung ausgerichtet,
 * auch der Kopf-Kanal `channel + 1`.
 * Quelle/Lizenz: reolink_aio (MIT), siehe THIRD_PARTY_NOTICES.md.
 *
 * Blockierendes I/O – muss auf einem Hintergrund-Thread aufgerufen werden.
 */
class BaichuanTalkClient(private val connection: BcConnection) {

    data class TalkAbility(
        val duplex: String,
        val audioStreamMode: String,
        val audioType: String,
        val sampleRate: Int,
        val samplePrecision: Int,
        val lengthPerEncoder: Int,
        val soundTrack: String
    )

    fun getTalkAbility(channel: Int): TalkAbility {
        val xml = request(CMD_TALK_ABILITY, channel)
        val ability = TalkAbility(
            duplex = BcXml.value(xml, "duplex") ?: "FDX",
            audioStreamMode = BcXml.value(xml, "audioStreamMode") ?: "followVideoStream",
            audioType = BcXml.value(xml, "audioType") ?: "adpcm",
            sampleRate = BcXml.value(xml, "sampleRate")?.toIntOrNull() ?: 8000,
            samplePrecision = BcXml.value(xml, "samplePrecision")?.toIntOrNull() ?: 16,
            lengthPerEncoder = BcXml.value(xml, "lengthPerEncoder")?.toIntOrNull() ?: 320,
            soundTrack = BcXml.value(xml, "soundTrack") ?: "mono"
        )
        Log.d(TAG, "TalkAbility Kanal $channel: $ability (Rohantwort: ${xml.take(400)})")
        return ability
    }

    /** Startet die Talk-Session (TalkConfig). Bei "Session belegt" (422) einmal zurücksetzen und erneut versuchen. */
    fun startTalk(channel: Int, ability: TalkAbility) {
        val xml = BcXml.talkConfig(channel, ability)
        try {
            request(CMD_TALK_CONFIG, channel, xml)
            Log.d(TAG, "TalkConfig (cmd 201) für Kanal $channel erfolgreich gestartet")
        } catch (e: BaichuanApiError) {
            if (e.statusCode == 422 || e.statusCode == 400 || e.statusCode == 421) {
                Log.w(TAG, "TalkConfig meldet Status ${e.statusCode} (Session belegt) – setze zurück und versuche erneut")
                try {
                    request(CMD_TALK_RESET, channel)
                } catch (_: Exception) {
                    // Reset-Fehler ist hier egal, wir versuchen ohnehin gleich neu.
                }
                Thread.sleep(500)
                request(CMD_TALK_CONFIG, channel, xml)
                Log.d(TAG, "TalkConfig (cmd 201) für Kanal $channel nach Reset erfolgreich gestartet")
            } else {
                throw e
            }
        }
    }

    /** Beendet die Talk-Session (TalkReset). Fehler hier werden verschluckt, da wir eh aufhören. */
    fun stopTalk(channel: Int) {
        try {
            request(CMD_TALK_RESET, channel)
            Log.d(TAG, "TalkReset (cmd 11) für Kanal $channel gesendet")
        } catch (e: Exception) {
            Log.w(TAG, "TalkReset (cmd 11) fehlgeschlagen: ${e.message}")
        }
    }

    private var framesSent = 0

    /** Sendet bereits ADPCM-kodierte, BcMedia-verpackte Audio-Blöcke (cmd 202, ohne Antwort). */
    fun sendTalkAudio(channel: Int, blocks: List<ByteArray>) {
        if (blocks.isEmpty()) return
        val payload = BaichuanAdpcm.buildBcMediaFrames(blocks)
        connection.send(
            cmdId = CMD_TALK,
            channelId = channel + 1,
            msgNum = connection.newMsgNum(),
            extension = BcXml.binaryExtension(channel),
            payload = payload,
            payloadIsBinary = true
        )
        framesSent += blocks.size
        if (framesSent <= 5 || framesSent % 50 == 0) {
            Log.d(TAG, "Audio-Frame(s) gesendet: ${blocks.size} Block(e), ${payload.size} Bytes, insgesamt $framesSent Blöcke")
        }
    }

    private fun request(cmdId: Int, channel: Int, xml: String = ""): String =
        connection.request(cmdId, channel + 1, xml, extension = BcXml.channelExtension(channel)).xml

    companion object {
        private const val TAG = "BaichuanTalkClient"

        private const val CMD_TALK_ABILITY = 10
        private const val CMD_TALK_RESET = 11
        private const val CMD_TALK_CONFIG = 201
        private const val CMD_TALK = 202
    }
}
