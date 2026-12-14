package de.kleinabersmart.doorbellintercom

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import de.kleinabersmart.doorbellintercom.ui.components.SlideConfirmRequest
import de.kleinabersmart.doorbellintercom.ui.incomingcall.DoorAction
import de.kleinabersmart.doorbellintercom.ui.incomingcall.IncomingCallPhase
import de.kleinabersmart.doorbellintercom.ui.incomingcall.IncomingCallScreen
import de.kleinabersmart.doorbellintercom.ui.incomingcall.IncomingCallTestTags
import de.kleinabersmart.doorbellintercom.ui.incomingcall.IncomingCallUiState
import de.kleinabersmart.doorbellintercom.ui.main.MainScreen
import de.kleinabersmart.doorbellintercom.ui.main.MainTestTags
import de.kleinabersmart.doorbellintercom.ui.main.MainUiState
import de.kleinabersmart.doorbellintercom.ui.settings.CameraSettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.CameraSettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsEntry
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsScreen
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsTestTags
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsUiState
import de.kleinabersmart.doorbellintercom.ui.settings.SetupWizardFrame
import de.kleinabersmart.doorbellintercom.ui.settings.SystemCheckIssueUi
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Large screens, where Android 16 ignores the portrait lock (smallest width 600 dp and more):
 * tablet in landscape and an unfolded foldable. The settings content stays a readable column in
 * the middle, the door slider does not stretch over the whole width, and the buttons of the call
 * and main screens stay inside the window.
 *
 * Screenshots go to app/build/outputs/screenshots/LargeScreenScreenshotTest/ for a visual check.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = LargeScreenScreenshotTest.TABLET)
class LargeScreenScreenshotTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        composeTestRule.setContent { DoorbellTheme { content() } }
        composeTestRule.waitForIdle()
    }

    private fun widthOf(tag: String): Dp = composeTestRule.onNodeWithTag(tag).getUnclippedBoundsInRoot().width

    private fun rootWidth(): Dp = composeTestRule.onRoot().getUnclippedBoundsInRoot().width

    /** Centered: the same distance to the left and right edge of the window (1 dp tolerance). */
    private fun assertCentered(tag: String) {
        val bounds = composeTestRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val left = bounds.left
        val right = rootWidth() - bounds.right
        assertTrue("$tag not centered: left $left, right $right", abs((left - right).value) <= 1f)
    }

    private fun assertInsideWindow(tag: String) {
        val bounds = composeTestRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val root = composeTestRule.onRoot().getUnclippedBoundsInRoot()
        assertTrue("$tag outside the window: $bounds in $root", bounds.left >= root.left && bounds.right <= root.right &&
            bounds.top >= root.top && bounds.bottom <= root.bottom)
    }

    private fun capture(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File("build/outputs/screenshots/${LargeScreenScreenshotTest::class.java.simpleName}").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // ---- Main screen ---------------------------------------------------------------------------

    private fun showMain() = show {
        MainScreen(
            state = MainUiState(
                statusText = "Verbunden",
                talkStatusText = "Mikrofon an",
                talking = true,
                doorConfirm = SlideConfirmRequest(label = "Zum Öffnen schieben", actionLabel = "Tür öffnen", token = 1),
            ),
            onToggleTalk = {},
            onDoorOpenClick = {},
            onDoorConfirmed = {},
            onDoorDismiss = {},
            onOpenSettings = {},
        )
    }

    @Test
    fun main_tablet() {
        showMain()
        capture("main_tablet")
        assertSliderLimited(MainTestTags.DOOR_SLIDER)
        assertInsideWindow(MainTestTags.BTN_TALK)
        assertInsideWindow(MainTestTags.BTN_DOOR_OPEN)
    }

    @Test
    @Config(qualifiers = FOLDABLE)
    fun main_foldable() {
        showMain()
        capture("main_foldable")
        assertSliderLimited(MainTestTags.DOOR_SLIDER)
    }

    // ---- Call screen ---------------------------------------------------------------------------

    @Test
    fun incomingCall_tablet() {
        show {
            IncomingCallScreen(
                state = IncomingCallUiState(
                    phase = IncomingCallPhase.Ringing,
                    statusText = "Es klingelt an der Tür",
                    doorConfirm = SlideConfirmRequest(label = "Zum Öffnen schieben", actionLabel = "Tür öffnen", token = 1),
                    doorAction = DoorAction.DoorOpenAndHangUp,
                ),
                onAccept = {},
                onDecline = {},
                onDoorOpenAndHangUpClick = {},
                onTalk = {},
                onDoorOpenClick = {},
                onHangUp = {},
                onDoorConfirmed = {},
                onDoorDismiss = {},
            )
        }
        capture("incoming_call_tablet")
        assertSliderLimited(IncomingCallTestTags.DOOR_SLIDER)
        assertInsideWindow(IncomingCallTestTags.STATUS_TEXT)
    }

    private fun assertSliderLimited(tag: String) {
        assertTrue("slider ${widthOf(tag)} wide", widthOf(tag) <= MAX_SLIDER_WIDTH)
        assertCentered(tag)
    }

    // ---- Settings ------------------------------------------------------------------------------

    private fun showSettings() = show {
        SettingsScreen(
            state = SettingsUiState(
                issues = listOf(SystemCheckIssueUi(R.string.check_battery_optimized, R.string.check_battery_optimized_summary)),
            ),
            onNavigateUp = {},
            onEntryClick = {},
            onIssueClick = {},
            onExportClick = {},
            onImportClick = {},
            onShowQrClick = {},
            onScanQrClick = {},
            onQrDialogDismiss = {},
            onQrImportConfirm = {},
            onQrImportDismiss = {},
        )
    }

    @Test
    fun settings_tablet_readableColumn() {
        showSettings()
        capture("settings_tablet")
        assertEquals(MAX_CONTENT_WIDTH, widthOf(SettingsEntry.Camera.testTag) + CARD_HORIZONTAL_MARGINS)
        assertCentered(SettingsEntry.Camera.testTag)
        // The toolbar still spans the whole window.
        assertEquals(rootWidth(), widthOf(SettingsTestTags.TOOLBAR))
    }

    @Test
    @Config(qualifiers = FOLDABLE)
    fun settings_foldable_barelyLimited() {
        showSettings()
        capture("settings_foldable")
        // 673 dp: just above the limit, so only a few dp of extra margin on each side.
        assertEquals(minOf(rootWidth(), MAX_CONTENT_WIDTH), widthOf(SettingsEntry.Camera.testTag) + CARD_HORIZONTAL_MARGINS)
        assertCentered(SettingsEntry.Camera.testTag)
    }

    @Test
    @Config(qualifiers = PHONE)
    fun settings_phone_unchanged() {
        showSettings()
        // Below the limit: full width minus the page padding, as before.
        assertEquals(rootWidth(), widthOf(SettingsEntry.Camera.testTag) + CARD_HORIZONTAL_MARGINS)
    }

    @Test
    fun cameraSettingsInWizard_tablet() {
        show {
            SetupWizardFrame(step = 1, stepCount = 6, onBack = {}, onNext = {}) {
                CameraSettingsScreen(
                    state = CameraSettingsUiState(host = "192.168.178.40", bcPort = "9000", user = "admin", rtspPath = "h264Preview_01_main"),
                    onStateChange = {},
                    onTestConnection = {},
                    onNavigateUp = {},
                )
            }
        }
        capture("camera_wizard_tablet")
        assertTrue(widthOf(SettingsTestTags.FIELD_CAMERA_HOST) < MAX_CONTENT_WIDTH)
        assertCentered(SettingsTestTags.FIELD_CAMERA_HOST)
        assertInsideWindow(SettingsTestTags.WIZARD_NEXT)
        assertInsideWindow(SettingsTestTags.WIZARD_BACK)
    }

    companion object {
        const val TABLET = "w1280dp-h800dp-land-mdpi"
        const val FOLDABLE = "w673dp-h841dp-port-mdpi"
        const val PHONE = "w411dp-h923dp-port-mdpi"

        val MAX_SLIDER_WIDTH = 480.dp
        val MAX_CONTENT_WIDTH = 640.dp

        /** 16 dp page padding on both sides (SettingsScaffold). */
        val CARD_HORIZONTAL_MARGINS = 32.dp
    }
}
