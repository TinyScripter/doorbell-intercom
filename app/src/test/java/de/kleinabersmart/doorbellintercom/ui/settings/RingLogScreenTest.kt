package de.kleinabersmart.doorbellintercom.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import de.kleinabersmart.doorbellintercom.R
import de.kleinabersmart.doorbellintercom.ui.settings.SettingsTestTags as Tags
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Interaction tests of the stateless [RingLogScreen] (replaces settings_ring_log.xml): one text
 * per entry (duplicates kept), a thumbnail under entries with a camera picture that opens full
 * screen, the empty hint, and "Clear" (with confirmation) and "Copy" only with entries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = SETTINGS_TEST_QUALIFIERS)
class RingLogScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private var state by mutableStateOf(RingLogUiState())
    private val events = mutableListOf<String>()

    @Before
    fun setUp() {
        composeTestRule.setContent {
            DoorbellTheme {
                RingLogScreen(
                    state = state,
                    onCopyClick = { events += "copy" },
                    onClearClick = { events += "clear" },
                    onNavigateUp = { events += "up" },
                )
            }
        }
    }

    private fun node(tag: String) = composeTestRule.onNodeWithTag(tag)

    private fun showEntries(entries: List<RingLogItem> = ENTRIES) {
        state = RingLogUiState(entries)
        composeTestRule.waitForIdle()
    }

    @Test
    fun empty_showsHintAndButtonsAreDisabled() {
        node(Tags.RING_LOG_TEXT).assertTextEquals(str(R.string.ring_log_empty))
        node(Tags.BTN_COPY_RING_LOG).assertIsNotEnabled().performClick()
        node(Tags.BTN_CLEAR_RING_LOG).assertIsNotEnabled().performClick()

        node(Tags.CLEAR_RING_LOG_DIALOG).assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun entries_shownOnePerEntry_copyEnabled() {
        showEntries()

        node(Tags.RING_LOG_TEXT).assertDoesNotExist()
        ENTRIES.forEachIndexed { index, item -> node(Tags.ringLogEntry(index)).assertTextEquals(item.text) }
        node(Tags.BTN_COPY_RING_LOG).assertIsEnabled().performClick()
        assertEquals(listOf("copy"), events)

        // Cleared again (e.g. after a refresh in onResume): back to the hint, buttons disabled.
        showEntries(emptyList())
        node(Tags.RING_LOG_TEXT).assertTextEquals(str(R.string.ring_log_empty))
        node(Tags.BTN_COPY_RING_LOG).assertIsNotEnabled()
        node(Tags.BTN_CLEAR_RING_LOG).assertIsNotEnabled()
    }

    @Test
    fun thumbnail_onlyForEntriesWithPicture_opensAndClosesFullScreen() {
        showEntries()

        node(Tags.ringLogImage(0)).assertDoesNotExist()
        node(Tags.ringLogImage(2)).assertDoesNotExist()
        node(Tags.ringLogImage(1)).performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()

        node(Tags.RING_LOG_IMAGE_DIALOG).assertIsDisplayed()
        node(Tags.BTN_RING_LOG_IMAGE_CLOSE).performClick()
        node(Tags.RING_LOG_IMAGE_DIALOG).assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun fullScreenPicture_closesWhenItsEntryDisappears() {
        showEntries()
        node(Tags.ringLogImage(1)).performScrollTo().performClick()
        node(Tags.RING_LOG_IMAGE_DIALOG).assertIsDisplayed()

        showEntries(emptyList())

        node(Tags.RING_LOG_IMAGE_DIALOG).assertDoesNotExist()
    }

    @Test
    fun clear_asksFirst_cancelKeepsEntries() {
        showEntries()

        node(Tags.BTN_CLEAR_RING_LOG).assertIsEnabled().performClick()
        node(Tags.CLEAR_RING_LOG_DIALOG).assertIsDisplayed()
        node(Tags.BTN_CLEAR_RING_LOG_CANCEL).performClick()

        node(Tags.CLEAR_RING_LOG_DIALOG).assertDoesNotExist()
        assertTrue(events.isEmpty())
    }

    @Test
    fun clear_confirmed_callsActivity() {
        showEntries()

        node(Tags.BTN_CLEAR_RING_LOG).performClick()
        node(Tags.BTN_CLEAR_RING_LOG_CONFIRM).performClick()

        node(Tags.CLEAR_RING_LOG_DIALOG).assertDoesNotExist()
        assertEquals(listOf("clear"), events)
    }

    @Test
    fun upButton_navigatesUp() {
        node(Tags.UP).performClick()

        assertEquals(listOf("up"), events)
    }

    private companion object {
        /** The picture file need not exist: the thumbnail area is shown either way. */
        val ENTRIES = listOf(
            RingLogItem("16.11. 18:42:15.104  Klingelbildschirm  angenommen"),
            RingLogItem("16.11. 18:42:07.512  Push  Anruf angezeigt", image = File("ring_1.jpg")),
            RingLogItem("16.11. 18:42:07.512  Push  Anruf angezeigt"),
        )
    }
}
