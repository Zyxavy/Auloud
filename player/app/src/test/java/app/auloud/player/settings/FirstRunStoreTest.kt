package app.auloud.player.settings

import app.auloud.player.FirstRunPage
import app.auloud.player.firstRunPages
import app.auloud.player.storage.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RD10a: first-run flag round trip and page list, on plain JVM. */
class FirstRunStoreTest {

    @Test
    fun markDone_roundTripsAcrossStoreInstances() {
        val prefs = FakeSharedPreferences()
        assertFalse(PrefsFirstRunStore(prefs).isDone())
        PrefsFirstRunStore(prefs).markDone()
        assertTrue(PrefsFirstRunStore(prefs).isDone())
    }

    @Test
    fun shouldShowFirstRun_freshInstallOnly() {
        assertTrue(shouldShowFirstRun(done = false, firstInstallTime = 5L, lastUpdateTime = 5L))
        assertFalse(shouldShowFirstRun(done = false, firstInstallTime = 5L, lastUpdateTime = 9L))
        assertFalse(shouldShowFirstRun(done = true, firstInstallTime = 5L, lastUpdateTime = 5L))
    }

    @Test
    fun pages_includeBatteryOnlyWhenNotExempt() {
        assertEquals(
            listOf(FirstRunPage.Welcome, FirstRunPage.Books, FirstRunPage.Battery),
            firstRunPages(exemptionGranted = false)
        )
        assertEquals(
            listOf(FirstRunPage.Welcome, FirstRunPage.Books),
            firstRunPages(exemptionGranted = true)
        )
    }
}
