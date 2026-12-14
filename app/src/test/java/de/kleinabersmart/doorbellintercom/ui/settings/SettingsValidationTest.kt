package de.kleinabersmart.doorbellintercom.ui.settings

import de.kleinabersmart.doorbellintercom.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Field checks of the settings pages: empty is always fine, otherwise ports, hosts and URLs. */
class SettingsValidationTest {

    @Test
    fun port_emptyOrInRange_ok_otherwiseError() {
        for (ok in listOf("", " ", "1", "554", "9000", "65535")) assertNull(ok, SettingsValidation.portError(ok))
        for (bad in listOf("0", "65536", "99999999999")) assertEquals(bad, R.string.error_port_range, SettingsValidation.portError(bad))
    }

    @Test
    fun parsePort_emptyDefault_invalidKeepsCurrent() {
        assertEquals(9000, SettingsValidation.parsePort("", default = 9000, current = 9100))
        assertEquals(9100, SettingsValidation.parsePort("70000", default = 9000, current = 9100))
        assertEquals(9100, SettingsValidation.parsePort("0", default = 9000, current = 9100))
        assertEquals(8000, SettingsValidation.parsePort(" 8000 ", default = 9000, current = 9100))
    }

    @Test
    fun host_ipOrNameOnly() {
        for (ok in listOf("", "192.168.178.40", " 192.168.178.40 ", "doorbell.fritz.box", "fe80::1", "2001:db8::42")) {
            assertNull(ok, SettingsValidation.hostError(ok))
        }
        for (bad in listOf("http://192.168.178.40", "192.168.178.40:9000", "192.168.178.40/", "door bell", "admin@camera")) {
            assertEquals(bad, R.string.error_host_invalid, SettingsValidation.hostError(bad))
        }
    }

    @Test
    fun url_needsHttpSchemeAndHost() {
        for (ok in listOf("", "http://192.168.178.2:5050/api/appdaemon/doorbell_push", "https://ha.example.org/api/webhook/abc?key=1")) {
            assertNull(ok, SettingsValidation.urlError(ok))
        }
        for (bad in listOf("192.168.178.2:5050/api", "ha.example.org", "ftp://ha.example.org", "http://", "https:// spaced.org")) {
            assertEquals(bad, R.string.error_url_invalid, SettingsValidation.urlError(bad))
        }
    }
}
