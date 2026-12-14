package de.kleinabersmart.doorbellintercom

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wann die eigene Ton-Verbindung dauerhaft aufgegeben wird (siehe DirectRtspClient.isFormatError). */
class DirectRtspAudioFallbackTest {

    @Test
    fun networkErrors_areNotPermanent() {
        assertFalse(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertFalse(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertFalse(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertFalse(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_UNSPECIFIED))
    }

    @Test
    fun formatErrors_arePermanent() {
        assertTrue(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertTrue(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertTrue(DirectRtspClient.isFormatError(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
    }
}
