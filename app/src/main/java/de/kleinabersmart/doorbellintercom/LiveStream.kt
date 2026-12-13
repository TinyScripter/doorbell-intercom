package de.kleinabersmart.doorbellintercom

/**
 * Live-Bild samt Ton der Klingel, wie es LiveViewController braucht: per RTSP (DirectRtspClient)
 * oder per Baichuan (BaichuanLiveClient). Alle Aufrufe vom Main-Thread.
 */
interface LiveStream {
    fun start()
    fun stop()

    /** Ton ein-/ausschalten, ohne die Verbindung neu aufzubauen. */
    fun setMuted(muted: Boolean)

    /** Ton als Sprachanruf statt als Medium ausgeben (siehe TelecomBridge). */
    fun setVoiceCall(enabled: Boolean)

    /** Ton leiser stellen, solange man selbst spricht; endet erst, wenn das Echo durch ist. */
    fun setDucked(enabled: Boolean)
}
