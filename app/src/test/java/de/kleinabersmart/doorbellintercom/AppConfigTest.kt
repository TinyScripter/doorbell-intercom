package de.kleinabersmart.doorbellintercom

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AppConfigTest {

    private lateinit var context: Context
    private lateinit var config: AppConfig

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        config = AppConfig(context)
    }

    private fun settingsPrefs() = context.getSharedPreferences("doorbell_config", Context.MODE_PRIVATE)
    private fun devicePrefs() = context.getSharedPreferences("doorbell_device", Context.MODE_PRIVATE)

    @Test
    fun export_containsSettingsWithTypesButNoDeviceData() {
        config.cameraHost = "192.168.1.10"
        config.ringDurationSeconds = 45
        config.ringInSilentMode = true
        config.deviceName = "Pixel"
        config.pushEndpoint = "https://ntfy.example/up123"
        config.appendRingLogEntry("12:00  MQTT  Anruf angezeigt")

        val root = JSONObject(config.exportToJson())
        val settings = root.getJSONObject("settings")
        val types = root.getJSONObject("types")

        assertEquals("doorbell-intercom-settings", root.getString("format"))
        assertEquals("192.168.1.10", settings.getString("camera_host"))
        assertEquals("string", types.getString("camera_host"))
        assertEquals(45, settings.getInt("ring_duration_seconds"))
        assertEquals("int", types.getString("ring_duration_seconds"))
        assertEquals("boolean", types.getString("ring_in_silent_mode"))
        for (deviceKey in listOf("device_name", "push_endpoint", "ring_log", "ringtone_uri")) {
            assertFalse(deviceKey, settings.has(deviceKey))
        }
    }

    @Test
    fun setupWizardShown_onlyOnFreshInstall_notExported_notAChange() {
        assertFalse("Frisch installiert", config.setupWizardShown)
        val before = config.snapshot()

        config.setupWizardShown = true

        assertTrue(config.setupWizardShown)
        assertEquals("Kein Änderungs-Toast der Einstellungsseiten", before, config.snapshot())
        assertFalse(JSONObject(config.exportToJson()).getJSONObject("settings").has("setup_wizard_shown"))
    }

    @Test
    fun setupWizardShown_existingInstallWithCamera() {
        config.cameraHost = "192.168.1.10"

        assertTrue("Vor dem Assistenten eingerichtet", config.setupWizardShown)
    }

    @Test
    fun setupWizardShown_existingP2pOnlyOrPushInstall() {
        config.cameraUid = "95270000ABCDEFGH"
        assertTrue("Nur P2P, ohne Adresse", config.setupWizardShown)

        config.cameraUid = ""
        config.registrationUrl = "http://ha/api/appdaemon/doorbell_push"
        assertTrue("Nur Push eingerichtet", config.setupWizardShown)
    }

    @Test
    fun setupWizard_firstRunUsesGivenLauncher() {
        val launched = mutableListOf<android.content.Intent>()

        assertTrue(SetupWizard.startOnFirstRun(context) { launched += it })

        assertEquals(SetupWizardActivity::class.java.name, launched.single().component?.className)
        assertEquals(0, launched.single().getIntExtra(SetupWizard.EXTRA_STEP, -1))
    }

    /** Bis 1.0.4 gab es keine Bestätigung; wer schon gemeldet war, soll keine Warnung bekommen. */
    @Test
    fun pushRegistration_existingInstallCountsAsConfirmedOnce() {
        devicePrefs().edit { clear() }
        devicePrefs().edit { putString("push_endpoint", "https://ntfy.example/up") }
        settingsPrefs().edit { putString("fcm_token_url", "http://ha/register") }

        val updated = AppConfig(context)

        assertTrue(updated.isPushRegistrationConfirmed)
        // Danach zählt nur noch die echte Bestätigung.
        updated.confirmedPushRegistration = ""
        assertFalse(AppConfig(context).isPushRegistrationConfirmed)
    }

    @Test
    fun pushRegistration_freshInstallNotConfirmedWithoutAnswer() {
        config.registrationUrl = "http://ha/register"
        config.pushEndpoint = "https://ntfy.example/up"

        assertFalse(AppConfig(context).isPushRegistrationConfirmed)
    }

    @Test
    fun ipv6Host_storedWithoutBrackets_bracketedInUrls() {
        settingsPrefs().edit { putString("camera_host", "[fe80::1]") }
        config.cameraUsername = "admin"
        config.cameraPassword = "pw"

        assertEquals("fe80::1", config.cameraHost)
        assertEquals("rtsp://admin:pw@[fe80::1]:554/h264Preview_01_main", config.rtspUrl())
        assertEquals("[fe80::1]", AppConfig.urlHost("fe80::1"))
        assertEquals("[fe80::1]", AppConfig.urlHost("[fe80::1]"))
        assertEquals("192.168.1.10", AppConfig.urlHost("192.168.1.10"))
    }

    @Test
    fun setupWizard_startsOnlyOnFirstRun() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        assertTrue(SetupWizard.startOnFirstRun(activity))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(SetupWizardActivity::class.java.name, started.component?.className)
        assertEquals(0, started.getIntExtra(SetupWizard.EXTRA_STEP, -1))

        assertFalse(SetupWizard.startOnFirstRun(activity))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun cameraAccess_p2pOffByDefault_relayAllowedOnceEnabled() {
        config.cameraHost = "192.168.1.10"
        with(config.cameraAccess()) {
            assertTrue(isConfigured)
            assertFalse("P2P ist Opt-in", canUseP2p)
            assertTrue(p2pAllowRelay)
            assertEquals(9000, port)
        }

        config.p2pEnabled = true
        assertFalse("ohne UID kein P2P", config.cameraAccess().canUseP2p)
        config.cameraUid = "95270000ABCDEFGH"
        assertTrue(config.cameraAccess().canUseP2p)

        // Nur UID, keine Adresse: unterwegs eingerichtet, trotzdem nutzbar.
        config.cameraHost = ""
        assertTrue(config.cameraAccess().isConfigured)
        config.p2pEnabled = false
        assertFalse(config.cameraAccess().isConfigured)
    }

    @Test
    fun export_roundTripsP2pSettings() {
        config.p2pEnabled = true
        config.cameraUid = "95270000ABCDEFGH"
        config.p2pAllowRelay = false
        config.baichuanVideo = true
        val json = config.exportToJson()
        settingsPrefs().edit { clear() }

        config.importFromJson(json)

        assertTrue(config.p2pEnabled)
        assertEquals("95270000ABCDEFGH", config.cameraUid)
        assertFalse(config.p2pAllowRelay)
        assertTrue(config.baichuanVideo)
    }

    /** JSON kennt nur „Zahl“; die Typangabe stellt Long und Float wieder exakt her. */
    @Test
    fun exportThenImport_restoresAllTypes() {
        settingsPrefs().edit {
            putString("s", "text")
            putInt("i", 7)
            putLong("l", 1L shl 40)
            putFloat("f", 1.5f)
            putBoolean("b", true)
            putStringSet("set", setOf("a", "b"))
        }
        val json = config.exportToJson()
        settingsPrefs().edit { clear() }

        config.importFromJson(json)

        val prefs = settingsPrefs()
        assertEquals("text", prefs.getString("s", null))
        assertEquals(7, prefs.getInt("i", 0))
        assertEquals(1L shl 40, prefs.getLong("l", 0))
        assertEquals(1.5f, prefs.getFloat("f", 0f))
        assertTrue(prefs.getBoolean("b", false))
        assertEquals(setOf("a", "b"), prefs.getStringSet("set", null))
    }

    @Test
    fun import_resetsSettingsMissingInFileToDefault() {
        config.doorOpenUrl = "http://ha/webhook"
        val json = config.exportToJson()
        config.cameraHost = "10.0.0.5"

        config.importFromJson(json)

        assertEquals("", config.cameraHost)
        assertEquals("http://ha/webhook", config.doorOpenUrl)
    }

    @Test
    fun import_keepsDeviceDataEvenIfFileContainsIt() {
        config.deviceName = "Dieses Handy"
        val json = JSONObject(config.exportToJson()).apply {
            getJSONObject("settings").put("device_name", "Altes Handy")
            getJSONObject("types").put("device_name", "string")
        }.toString()

        config.importFromJson(json)

        assertEquals("Dieses Handy", config.deviceName)
        assertFalse(settingsPrefs().contains("device_name"))
    }

    @Test
    fun import_rejectsForeignFileWithoutChangingAnything() {
        config.cameraHost = "192.168.1.10"
        assertThrows(IllegalArgumentException::class.java) {
            config.importFromJson("""{"format":"other","settings":{},"types":{}}""")
        }
        assertEquals("192.168.1.10", config.cameraHost)
    }

    /** Sonst läse getInt später einen String und die App stürzte bei jedem Start. */
    @Test
    fun import_rejectsWrongTypeForKnownSetting_withoutChangingAnything() {
        config.mqttPort = 1883
        val json = """{"format":"doorbell-intercom-settings","version":1,
            "settings":{"mqtt_port":"1883"},"types":{"mqtt_port":"string"}}"""

        assertThrows(IllegalArgumentException::class.java) { config.importFromJson(json) }

        assertEquals(1883, config.mqttPort)
    }

    @Test
    fun emptyFields_fallBackToDefaults() {
        config.mqttTopic = ""
        config.cameraUsername = " "
        config.cameraRtspPath = ""

        assertEquals("doorbell/ring", config.mqttTopic)
        assertEquals("admin", config.cameraUsername)
        assertEquals("h264Preview_01_main", config.cameraRtspPath)
    }

    /** Die Einstellungsseite speichert ein geleertes Feld mehrfach; es darf nur einen Standardnamen geben. */
    @Test
    fun emptyDeviceName_createsOneStableDefaultName() {
        config.deviceName = "Küche"

        config.deviceName = ""
        val first = config.deviceName
        config.deviceName = ""
        config.deviceName = "  "

        assertNotEquals("Küche", first)
        assertEquals(first, config.deviceName)
        assertEquals(first, AppConfig(context).deviceName)
    }

    @Test
    fun micGain_isClampedToSliderRange() {
        config.micGainPercent = 99_999
        assertEquals(AppConfig.MIC_GAIN_MAX_PERCENT, config.micGainPercent)
    }

    @Test
    fun import_rejectsUnknownType() {
        val json = """{"format":"doorbell-intercom-settings","version":1,
            "settings":{"x":1},"types":{"x":"double"}}"""
        assertThrows(IllegalArgumentException::class.java) { config.importFromJson(json) }
    }

    @Test
    fun qrPayload_roundTrip() {
        config.cameraHost = "192.168.1.10"
        config.micGainPercent = 250
        val payload = config.exportToQrPayload()
        settingsPrefs().edit { clear() }

        config.importFromQrPayload(payload)

        assertTrue(payload.startsWith("dbi1:"))
        assertEquals("192.168.1.10", config.cameraHost)
        assertEquals(250, config.micGainPercent)
    }

    @Test
    fun qrPayload_rejectsForeignCode() {
        assertThrows(IllegalArgumentException::class.java) { config.importFromQrPayload("https://example.com") }
    }

    /** Install times as the package manager reports them (Robolectric: both 0, like a fresh install). */
    private fun setInstallTimes(firstInstall: Long, lastUpdate: Long) {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            firstInstallTime = firstInstall
            lastUpdateTime = lastUpdate
        }
    }

    /** Bis 1.0.1 lagen die Gerätedaten in der Einstellungs-Datei. */
    @Test
    fun migration_movesDeviceKeysOutOfSettings() {
        setInstallTimes(firstInstall = 1_000, lastUpdate = 2_000)
        settingsPrefs().edit {
            putString("device_name", "Altgerät")
            putString("push_endpoint", "https://ntfy.example/old")
            putString("camera_host", "192.168.1.10")
        }
        devicePrefs().edit { putString("push_endpoint", "https://ntfy.example/new") }

        val migrated = AppConfig(context)

        assertEquals("Altgerät", migrated.deviceName)
        // Ein schon vorhandener Wert in der neuen Datei gewinnt.
        assertEquals("https://ntfy.example/new", migrated.pushEndpoint)
        assertFalse(settingsPrefs().contains("device_name"))
        assertFalse(settingsPrefs().contains("push_endpoint"))
        assertEquals("192.168.1.10", migrated.cameraHost)
    }

    /** A backup of a phone with 1.0.1 restored onto a new phone: its device name must not come along. */
    @Test
    fun migration_restoredBackupOnFreshInstall_dropsOldPhonesDeviceData() {
        setInstallTimes(firstInstall = 1_000, lastUpdate = 1_000)
        settingsPrefs().edit {
            putString("device_name", "Altes Handy")
            putString("push_endpoint", "https://ntfy.example/old")
            putString("camera_host", "192.168.1.10")
        }
        devicePrefs().edit { clear() }

        val restored = AppConfig(context)

        assertNotEquals("Altes Handy", restored.deviceName)
        assertEquals("", restored.pushEndpoint)
        assertFalse(settingsPrefs().contains("device_name"))
        assertFalse(settingsPrefs().contains("push_endpoint"))
        assertEquals("Einstellungen bleiben", "192.168.1.10", restored.cameraHost)
    }

    /** Sonst meldete PushRegistrar.start das Gerät beim nächsten App-Start gleich wieder an. */
    @Test
    fun pushUnregisteredByUser_untilUrlOrNameChangesOrRegisteredAgain() {
        config.registrationUrl = "http://ha/register"
        config.deviceName = "Pixel"
        assertFalse(config.isPushUnregisteredByUser)
        val before = config.snapshot()

        config.markPushUnregisteredByUser("http://ha/register", "Pixel")

        assertTrue(AppConfig(context).isPushUnregisteredByUser)
        assertEquals("Kein Änderungs-Toast", before, config.snapshot())
        config.deviceName = "Pixel Küche"
        assertFalse("Anderer Name: neue Meldung", config.isPushUnregisteredByUser)
        config.deviceName = "Pixel"
        config.registrationUrl = "http://ha2/register"
        assertFalse("Andere URL: neue Meldung", config.isPushUnregisteredByUser)
        config.registrationUrl = "http://ha/register"
        assertTrue(config.isPushUnregisteredByUser)
        config.clearPushUnregisteredByUser()
        assertFalse(config.isPushUnregisteredByUser)
    }

    @Test
    fun snapshot_seesRingtoneChangeButNotRingLog() {
        val before = config.snapshot()
        config.appendRingLogEntry("12:00  Push  Anruf angezeigt")
        config.pushEndpoint = "https://ntfy.example/up"
        assertEquals(before, config.snapshot())

        config.ringtoneUri = Uri.parse("content://media/internal/audio/media/42")
        assertNotEquals(before, config.snapshot())
    }

    @Test
    fun ringLog_keepsNewestFirstAndAtMost20Entries() {
        repeat(25) { config.appendRingLogEntry("Eintrag $it") }
        assertEquals(20, config.ringLog.size)
        assertEquals("Eintrag 24", config.ringLog.first())
    }

    @Test
    fun ringLog_readsFormatBefore103_asEntriesWithoutPicture() {
        devicePrefs().edit { putString("ring_log", "12:01  Push  angenommen\n12:00  Push  Anruf angezeigt") }

        assertEquals(
            listOf(RingLogEntry("12:01  Push  angenommen"), RingLogEntry("12:00  Push  Anruf angezeigt")),
            config.ringLogEntries,
        )
        // The next entry converts the stored log to the new format and keeps the old entries.
        config.appendRingLogEntry("12:05  MQTT  Anruf angezeigt", image = "ring_5.jpg")
        assertEquals(RingLogEntry("12:05  MQTT  Anruf angezeigt", "ring_5.jpg"), config.ringLogEntries.first())
        assertEquals(listOf("12:05  MQTT  Anruf angezeigt", "12:01  Push  angenommen", "12:00  Push  Anruf angezeigt"), config.ringLog)
    }

    @Test
    fun ringLog_deletesPictureWhenItsEntryRotatesOut() {
        savePicture("ring_0.jpg")
        config.appendRingLogEntry("Eintrag 0", image = "ring_0.jpg")
        repeat(19) { config.appendRingLogEntry("Eintrag ${it + 1}") }
        assertNotNull(RingSnapshotStore.existingFile(context, "ring_0.jpg"))

        config.appendRingLogEntry("Eintrag 20")

        assertEquals("Eintrag 1", config.ringLog.last())
        assertNull(RingSnapshotStore.existingFile(context, "ring_0.jpg"))
    }

    @Test
    fun clearRingLog_removesEntriesAndPictures() {
        savePicture("ring_1.jpg")
        config.appendRingLogEntry("12:00  Push  Anruf angezeigt", image = "ring_1.jpg")

        config.clearRingLog()

        assertTrue(config.ringLogEntries.isEmpty())
        assertNull(RingSnapshotStore.existingFile(context, "ring_1.jpg"))
    }

    @Test
    fun deleteUnreferencedRingSnapshots_keepsOnlyPicturesOfEntries() {
        savePicture("ring_1.jpg")
        savePicture("ring_orphan.jpg")
        config.appendRingLogEntry("12:00  Push  Anruf angezeigt", image = "ring_1.jpg")

        config.deleteUnreferencedRingSnapshots()

        assertNotNull(RingSnapshotStore.existingFile(context, "ring_1.jpg"))
        assertNull(RingSnapshotStore.existingFile(context, "ring_orphan.jpg"))
    }

    /** RingSnapshotStore.save may be writing it right now; only an old one is a leftover. */
    @Test
    fun deleteUnreferencedRingSnapshots_keepsTempFileInProgress() {
        val dir = java.io.File(context.noBackupFilesDir, "ring_snapshots").apply { mkdirs() }
        val writing = java.io.File(dir, "ring_2.jpg.tmp").apply { writeText("x") }
        val leftover = java.io.File(dir, "ring_1.jpg.tmp").apply {
            writeText("x")
            setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)
        }

        config.deleteUnreferencedRingSnapshots()

        assertTrue(writing.exists())
        assertFalse(leftover.exists())
    }

    @Test
    fun ringSnapshotStore_rejectsNamesOutsideItsFolder() {
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        assertFalse(RingSnapshotStore.save(context, "../escape.jpg", bitmap))
        assertFalse(RingSnapshotStore.save(context, "", bitmap))
        assertNull(RingSnapshotStore.existingFile(context, "../shared_prefs/doorbell_device.xml"))
    }

    @Test
    fun saveRingSnapshots_isOnByDefault_andExported() {
        assertTrue(config.saveRingSnapshots)
        config.saveRingSnapshots = false
        assertFalse(JSONObject(config.exportToJson()).getJSONObject("settings").getBoolean("save_ring_snapshots"))
    }

    private fun savePicture(name: String) {
        assertTrue(RingSnapshotStore.save(context, name, Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)))
    }

    @Test
    fun ringDuration_isClampedToAllowedRange() {
        config.ringDurationSeconds = 5
        assertEquals(AppConfig.RING_DURATION_MIN_SECONDS, config.ringDurationSeconds)
        config.ringDurationSeconds = 500
        assertEquals(AppConfig.RING_DURATION_MAX_SECONDS, config.ringDurationSeconds)
    }

    /** A hand-edited file must not leave a port the MQTT client or the camera connection cannot use. */
    @Test
    fun import_portOutOfRange_keepsCurrentValueAndIsReported() {
        config.mqttPort = 1884
        val json = JSONObject(config.exportToJson()).apply {
            getJSONObject("settings").put("mqtt_port", 99999).put("camera_bc_port", 0)
            getJSONObject("types").put("mqtt_port", "int").put("camera_bc_port", "int")
        }.toString()

        val rejected = config.importFromJson(json)

        assertEquals(setOf("mqtt_port", "camera_bc_port"), rejected)
        assertEquals("current value kept", 1884, config.mqttPort)
        assertEquals("never set: default", AppConfig.DEFAULT_CAMERA_BC_PORT, config.cameraBcPort)
    }

    @Test
    fun import_portTooLargeForInt_isRejectedNotTruncated() {
        val json = JSONObject(config.exportToJson()).apply {
            getJSONObject("settings").put("mqtt_port", (1L shl 32) + 1883)
            getJSONObject("types").put("mqtt_port", "int")
        }.toString()

        assertEquals(setOf("mqtt_port"), config.importFromJson(json))
        assertEquals(AppConfig.DEFAULT_MQTT_PORT, config.mqttPort)
    }

    @Test
    fun import_validPorts_takenOverWithoutReport() {
        config.mqttPort = 8883
        config.cameraBcPort = 9001
        val json = config.exportToJson()
        settingsPrefs().edit { clear() }

        assertEquals(emptySet<String>(), config.importFromJson(json))
        assertEquals(8883, config.mqttPort)
        assertEquals(9001, config.cameraBcPort)
    }

    /** The connection test uses the same defaults for empty fields as the stored settings. */
    @Test
    fun effectiveCameraValues_matchGetterDefaults() {
        config.cameraUsername = "  "
        config.cameraRtspPath = ""
        assertEquals(config.cameraUsername, AppConfig.effectiveCameraUsername(" "))
        assertEquals("admin", config.cameraUsername)
        assertEquals(config.cameraRtspPath, AppConfig.effectiveCameraRtspPath(""))
        assertEquals("h264Preview_01_main", config.cameraRtspPath)
        assertEquals("viewer", AppConfig.effectiveCameraUsername(" viewer "))
        assertEquals("h264Preview_01_sub", AppConfig.effectiveCameraRtspPath(" //h264Preview_01_sub "))
        assertEquals("h264Preview_01_main", AppConfig.effectiveCameraRtspPath("//"))
    }

    @Test
    fun confirmedPushTarget_isUrlAndNameOfLastConfirmedRegistration() {
        assertNull(config.confirmedPushTarget)
        config.confirmedPushRegistration = config.currentPushRegistration("https://ha/reg", "Old name", "https://e/1")
        config.deviceName = "New name"

        assertEquals("https://ha/reg" to "Old name", config.confirmedPushTarget)

        config.confirmedPushRegistration = ""
        assertNull(config.confirmedPushTarget)
    }

    @Test
    fun rtspUrl_encodesCredentials() {
        config.cameraHost = "192.168.1.10"
        config.cameraUsername = "admin"
        config.cameraPassword = "p@ss:wort"
        assertEquals("rtsp://admin:p%40ss%3Awort@192.168.1.10:554/h264Preview_01_main", config.rtspUrl())
    }
}
