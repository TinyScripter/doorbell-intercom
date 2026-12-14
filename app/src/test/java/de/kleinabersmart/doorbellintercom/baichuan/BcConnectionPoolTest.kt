package de.kleinabersmart.doorbellintercom.baichuan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BcConnectionPoolTest {

    private val lan = CameraAccess("192.168.1.20", 9000, "admin", "geheim")

    @Test
    fun learnedUidStillMatchesTheConnectionOpenedWithoutIt() {
        val opened = BcConnectionPool.Key.of(lan)
        val later = BcConnectionPool.Key.of(lan.copy(uid = "95270000ABCDEFGH", p2pEnabled = true))
        assertTrue(opened.matches(later))
        assertTrue(later.matches(opened))
    }

    @Test
    fun differentUidOrCredentialsDoNotMatch() {
        val a = BcConnectionPool.Key.of(lan.copy(uid = "UID-A"))
        assertFalse(a.matches(BcConnectionPool.Key.of(lan.copy(uid = "UID-B"))))
        assertFalse(a.matches(BcConnectionPool.Key.of(lan.copy(uid = "UID-A", password = "anders"))))
        assertFalse(a.matches(BcConnectionPool.Key.of(lan.copy(uid = "UID-A", host = "192.168.1.21"))))
    }
}
