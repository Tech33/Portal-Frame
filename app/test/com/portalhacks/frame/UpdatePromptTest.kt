package com.portalhacks.frame

import android.content.Context
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class UpdatePromptTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(pm).setIsInteractive(true)
        ScreenControl.markAwake()
    }

    @Test
    fun shouldShowUpdatePopup_enforcesAllGates() {
        assertTrue(
            AutoUpdateWorker.shouldShowUpdatePopup(
                isInteractive = true,
                isNightClockActive = false,
                isSnoozed = false,
                isNewerVersion = true,
            )
        )
        assertFalse(
            AutoUpdateWorker.shouldShowUpdatePopup(
                isInteractive = false,
                isNightClockActive = false,
                isSnoozed = false,
                isNewerVersion = true,
            )
        )
        assertFalse(
            AutoUpdateWorker.shouldShowUpdatePopup(
                isInteractive = true,
                isNightClockActive = true,
                isSnoozed = false,
                isNewerVersion = true,
            )
        )
        assertFalse(
            AutoUpdateWorker.shouldShowUpdatePopup(
                isInteractive = true,
                isNightClockActive = false,
                isSnoozed = true,
                isNewerVersion = true,
            )
        )
        assertFalse(
            AutoUpdateWorker.shouldShowUpdatePopup(
                isInteractive = true,
                isNightClockActive = false,
                isSnoozed = false,
                isNewerVersion = false,
            )
        )
    }

    @Test
    fun snoozeUpdate_suppressesMatchingVersionUntilExpiryAndAllowsNewerVersion() {
        val t0 = 1_000_000L
        AutoUpdateWorker.snoozeUpdate(ctx, "1.9.0", nowMs = t0, durationMs = 60_000L)

        // Same version inside window -> snoozed
        assertTrue(AutoUpdateWorker.isUpdateSnoozed(ctx, "1.9.0", nowMs = t0 + 30_000L))
        // Different (newer) version -> NOT snoozed
        assertFalse(AutoUpdateWorker.isUpdateSnoozed(ctx, "1.9.1", nowMs = t0 + 30_000L))
        // Same version after expiry -> NOT snoozed
        assertFalse(AutoUpdateWorker.isUpdateSnoozed(ctx, "1.9.0", nowMs = t0 + 60_001L))
        // Blank version -> never snoozed
        assertFalse(AutoUpdateWorker.isUpdateSnoozed(ctx, "   ", nowMs = t0 + 1_000L))

        // Explicit clear removes snooze immediately
        AutoUpdateWorker.snoozeUpdate(ctx, "1.9.2", nowMs = t0, durationMs = 60_000L)
        assertTrue(AutoUpdateWorker.isUpdateSnoozed(ctx, "1.9.2", nowMs = t0 + 1_000L))
        AutoUpdateWorker.clearSnooze(ctx)
        assertFalse(AutoUpdateWorker.isUpdateSnoozed(ctx, "1.9.2", nowMs = t0 + 1_000L))
    }

    @Test
    fun slideshow_surfacePendingUpdate_showsPopupWhenEligible() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        AutoUpdateWorker.persistPendingUpdate(
            context = ctx,
            version = "99.0.0",
            url = "https://github.com/Tech33/Portal-Frame/releases/latest/download/Frame.apk",
            notes = "Bug fixes and improvements",
        )

        activity.surfacePendingUpdateIfAny(nowMs = 10_000L)

        val dialog = activity.pendingUpdateDialog
        assertNotNull(dialog)
        assertEquals("99.0.0", dialog!!.versionName)
        assertEquals("Bug fixes and improvements", dialog.releaseNotes)
        // Still persisted until user taps Update Now or upgrades
        assertNotNull(AutoUpdateWorker.loadPendingUpdate(ctx))
    }

    @Test
    fun slideshow_surfacePendingUpdate_suppressedWhenNightClockOrSnoozed() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        AutoUpdateWorker.persistPendingUpdate(
            context = ctx,
            version = "99.0.0",
            url = "https://github.com/Tech33/Portal-Frame/releases/latest/download/Frame.apk",
        )

        // 1. Snoozed -> suppressed
        AutoUpdateWorker.snoozeUpdate(ctx, "99.0.0", nowMs = 10_000L, durationMs = 60_000L)
        activity.surfacePendingUpdateIfAny(nowMs = 20_000L)
        assertNull(activity.pendingUpdateDialog)
        assertNotNull(AutoUpdateWorker.loadPendingUpdate(ctx))

        // 2. Night clock active (even when not snoozed) -> suppressed
        AutoUpdateWorker.clearSnooze(ctx)
        activity.manualClockOnly = true
        activity.surfacePendingUpdateIfAny(nowMs = 20_000L)
        assertNull(activity.pendingUpdateDialog)
        assertNotNull(AutoUpdateWorker.loadPendingUpdate(ctx))
    }

    @Test
    fun slideshow_surfacePendingUpdate_clearsWhenAlreadyOnSameVersion() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val installed = UpdateChecker.currentVersionName(ctx)
        AutoUpdateWorker.persistPendingUpdate(
            context = ctx,
            version = installed,
            url = "https://github.com/Tech33/Portal-Frame/releases/latest/download/Frame.apk",
        )

        activity.surfacePendingUpdateIfAny()

        assertNull(activity.pendingUpdateDialog)
        assertNull(AutoUpdateWorker.loadPendingUpdate(ctx))
    }

    @Test
    fun slideshow_dismissOverlays_clearsDialogWithoutDeletingPendingUpdate() {
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        AutoUpdateWorker.persistPendingUpdate(
            context = ctx,
            version = "99.0.0",
            url = "https://github.com/Tech33/Portal-Frame/releases/latest/download/Frame.apk",
        )
        activity.surfacePendingUpdateIfAny()
        assertNotNull(activity.pendingUpdateDialog)

        activity.dismissOverlays()

        assertNull(activity.pendingUpdateDialog)
        // Pending update remains stored so it can surface again later
        assertNotNull(AutoUpdateWorker.loadPendingUpdate(ctx))
    }

    @Test
    fun slideshow_maybeAutoCheckForUpdates_respectsToggleIntervalAndInFlightGuard() {
        val prefs = ctx.getSharedPreferences(ConfigReceiver.PREFS, Context.MODE_PRIVATE)
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        val now = 1_000_000_000L

        // 1. Disabled via preference -> does not start
        prefs.edit().putBoolean(ConfigReceiver.KEY_UPDATE_AUTO_CHECK, false).commit()
        activity.maybeAutoCheckForUpdates(nowMs = now)
        assertFalse(activity.isCheckingForUpdate.get())

        // 2. Checked recently (< 6h) -> does not start
        prefs.edit()
            .putBoolean(ConfigReceiver.KEY_UPDATE_AUTO_CHECK, true)
            .putLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, now - 60_000L)
            .commit()
        activity.maybeAutoCheckForUpdates(nowMs = now)
        assertFalse(activity.isCheckingForUpdate.get())

        // 3. Already in flight -> remains true without spawning another check
        prefs.edit().putLong(ConfigReceiver.KEY_LAST_UPDATE_CHECK_MS, 0L).commit()
        activity.isCheckingForUpdate.set(true)
        activity.maybeAutoCheckForUpdates(nowMs = now)
        assertTrue(activity.isCheckingForUpdate.get())
    }
}
