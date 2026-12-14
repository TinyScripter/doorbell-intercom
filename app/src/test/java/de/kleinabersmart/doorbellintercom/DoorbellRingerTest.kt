package de.kleinabersmart.doorbellintercom

import android.content.Context
import android.os.Looper
import android.os.Vibrator
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Start und Stopp des Klingelns kommen in schneller Folge (Klingeln, gleich danach "anderswo angenommen"). */
@RunWith(RobolectricTestRunner::class)
class DoorbellRingerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val vibrator get() = shadowOf(context.getSystemService(Vibrator::class.java))

    @After
    fun tearDown() {
        DoorbellRinger.stop()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun stopRightAfterStart_endsRinging() {
        DoorbellRinger.start(context)
        DoorbellRinger.stop()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Stopp ging verloren, es klingelt weiter", vibrator.isVibrating)
    }

    @Test
    fun startRightAfterStop_rings() {
        DoorbellRinger.stop()
        DoorbellRinger.start(context)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Neues Klingeln wurde vom vorigen Stopp verschluckt", vibrator.isVibrating)
    }
}
