package de.kleinabersmart.doorbellintercom

import org.junit.Assert.assertEquals
import org.junit.Test

/** The connection test checks what the app will use: empty fields mean the app's defaults. */
class CameraConnectionInputTest {

    @Test
    fun emptyFields_useAppDefaults() {
        val input = CameraConnectionTest.Input.fromFields(
            host = " 192.168.178.40 ",
            port = "",
            username = "  ",
            password = "",
            rtspPath = "",
            baichuanVideo = false,
        )

        assertEquals(
            CameraConnectionTest.Input("192.168.178.40", 9000, "admin", "", "h264Preview_01_main", false),
            input,
        )
    }

    @Test
    fun filledFields_normalizedLikeSaving() {
        val input = CameraConnectionTest.Input.fromFields(
            host = "[fe80::1]",
            port = "9001",
            username = " viewer ",
            password = " pass word ",
            rtspPath = " //h264Preview_01_sub ",
            baichuanVideo = true,
        )

        assertEquals(
            CameraConnectionTest.Input("fe80::1", 9001, "viewer", " pass word ", "h264Preview_01_sub", true),
            input,
        )
    }
}
