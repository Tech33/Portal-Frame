package com.portalhacks.frame

import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SettingsActivityRedesignTest {

    @Before
    fun setUp() {
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @After
    fun tearDown() {
        IdleReclaimCoordinator.resetReclaimState()
        ScreenControl.markAwake()
    }

    @Test
    fun `idleReclaim_doesNotAutoReclaim_whileSettingsIsOpenAndHolding`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)
        IdleReclaimCoordinator.onSettingsResumed()

        // Even well past the 45s idle threshold, watchdog & coordinator must hold off.
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 600_000L,
                launcherIdleMs = 599_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = ctx.packageName,
            )
        )
        assertFalse(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 600_000L))
        assertFalse(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 600_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = ctx.packageName,
            )
        )
        assertNull(Shadows.shadowOf(ctx).nextStartedActivity)
    }

    @Test
    fun `idleReclaim_resumesReclaiming_afterSettingsPaused`() {
        val ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)
        IdleReclaimCoordinator.onSettingsResumed()
        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 130_000L,
                launcherIdleMs = 125_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.alohaapps.launcher",
            )
        )

        // Closing Settings releases the hold.
        IdleReclaimCoordinator.onSettingsPaused()
        assertTrue(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 130_000L,
                launcherIdleMs = 125_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = "com.facebook.alohaapps.launcher",
            )
        )
        assertTrue(
            ScreensaverGuardService.tickIdleReclaimWatchdog(
                ctx = ctx,
                nowMs = 130_000L,
                audioModeOverride = AudioManager.MODE_NORMAL,
                foregroundPackageOverride = "com.facebook.alohaapps.launcher",
            )
        )
        assertEquals(
            SlideshowComposeActivity::class.java.name,
            Shadows.shadowOf(ctx).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun `resetReclaimState_clearsSettingsHold`() {
        IdleReclaimCoordinator.onSettingsResumed()
        assertTrue(IdleReclaimCoordinator.isSettingsResumed)
        IdleReclaimCoordinator.resetReclaimState()
        assertFalse(IdleReclaimCoordinator.isSettingsResumed)
    }

    @Test
    fun `filterSettings_handlesBlankCaseInsensitiveMultiTokenAndMissingQueries`() {
        assertTrue(SettingsActivity.filterSettings("").isEmpty())
        assertTrue(SettingsActivity.filterSettings("   ").isEmpty())
        assertTrue(SettingsActivity.filterSettings("zzzz-no-match-xyz").isEmpty())

        val sendspin = SettingsActivity.filterSettings("sendspin")
        assertTrue(sendspin.any { it.id == "sendspin" })

        val nightSchedule = SettingsActivity.filterSettings("NIGHT schedule")
        assertTrue(nightSchedule.any { it.id == "night_clock" })

        val blur = SettingsActivity.filterSettings("blur radius")
        assertTrue(blur.any { it.id == "background_blur" && it.targetSubSection == SettingsActivity.SettingsSection.SUB_BACKGROUND_BLUR })
    }

    @Test
    fun `resolveSectionExtra_mapsNewSixSectionsAndLegacyNames`() {
        assertEquals(SettingsActivity.SettingsSection.OVERVIEW, SettingsActivity.resolveSectionExtra("ROOT"))
        assertEquals(SettingsActivity.SettingsSection.OVERVIEW, SettingsActivity.resolveSectionExtra("overview"))
        assertEquals(SettingsActivity.SettingsSection.PHOTOS, SettingsActivity.resolveSectionExtra("PHOTO_ALBUMS"))
        assertEquals(SettingsActivity.SettingsSection.PHOTOS, SettingsActivity.resolveSectionExtra("PLAYBACK"))
        assertEquals(SettingsActivity.SettingsSection.DISPLAY_CLOCK, SettingsActivity.resolveSectionExtra("DISPLAY_NIGHT"))
        assertEquals(SettingsActivity.SettingsSection.DISPLAY_CLOCK, SettingsActivity.resolveSectionExtra("CLOCK_CHIME"))
        assertEquals(SettingsActivity.SettingsSection.AUDIO_MEDIA, SettingsActivity.resolveSectionExtra("MEDIA_STREAMING"))
        assertEquals(SettingsActivity.SettingsSection.REMOTE_HA, SettingsActivity.resolveSectionExtra("HOME_ASSISTANT"))
        assertEquals(SettingsActivity.SettingsSection.REMOTE_HA, SettingsActivity.resolveSectionExtra("REMOTE_OVERVIEW"))
        assertEquals(SettingsActivity.SettingsSection.SYSTEM, SettingsActivity.resolveSectionExtra("SYSTEM_UPDATE"))
        assertEquals(SettingsActivity.SettingsSection.UNINSTALL, SettingsActivity.resolveSectionExtra("UNINSTALL"))
        assertNull(SettingsActivity.resolveSectionExtra("UNKNOWN_SECTION"))
    }
}
