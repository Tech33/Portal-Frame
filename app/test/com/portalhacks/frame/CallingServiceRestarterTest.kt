package com.portalhacks.frame

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class CallingServiceRestarterTest {

    private data class ScheduledTask(
        val runAtMs: Long,
        val runnable: Runnable,
    )

    private class FakeNode(
        override val packageName: String? = CallingServiceRestarter.SETTINGS_PACKAGE,
        override val viewIdResourceName: String? = null,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val className: String? = null,
        override val isEnabled: Boolean = true,
        override val isClickable: Boolean = false,
        override val boundsInScreen: String = "Rect(0, 0 - 100, 48)",
        override val children: List<CallingServiceRestarter.NodeRef> = emptyList(),
        private val clickResult: Boolean = true,
    ) : CallingServiceRestarter.NodeRef {
        var clickCount: Int = 0
            private set

        override fun performClick(): Boolean {
            clickCount++
            return clickResult
        }
    }

    private lateinit var ctx: Application
    private var nowMs = 1_000L
    private var currentAudioMode = AudioManager.MODE_NORMAL
    private val logs = mutableListOf<String>()
    private val launchedPackages = mutableListOf<String>()
    private val launchedSettingsIntents = mutableListOf<Intent>()
    private val reclaimActiveDuringLaunch = mutableListOf<Boolean>()
    private val scheduledTasks = mutableListOf<ScheduledTask>()

    private fun assertSettingsReturnIntent(intent: Intent) {
        assertEquals(SettingsActivity::class.java.name, intent.component?.className)
        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_NO_ANIMATION
        assertEquals(expectedFlags, intent.flags and expectedFlags)
    }

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        IdleReclaimCoordinator.resetReclaimState()
        CallingServiceRestarter.resetForTesting()
        nowMs = 1_000L
        currentAudioMode = AudioManager.MODE_NORMAL
        logs.clear()
        launchedPackages.clear()
        launchedSettingsIntents.clear()
        reclaimActiveDuringLaunch.clear()
        scheduledTasks.clear()

        CallingServiceRestarter.clockMs = { nowMs }
        CallingServiceRestarter.logger = { msg -> logs.add(msg) }
        CallingServiceRestarter.audioModeProvider = { currentAudioMode }
        CallingServiceRestarter.launchAppInfo = { _, pkg ->
            launchedPackages.add(pkg)
            true
        }
        CallingServiceRestarter.launchSettingsIntent = { _, intent ->
            reclaimActiveDuringLaunch.add(IdleReclaimCoordinator.isCallingRestartActive)
            launchedSettingsIntents.add(intent)
        }
        CallingServiceRestarter.scheduleDelayed = { delayMs, runnable ->
            scheduledTasks.add(ScheduledTask(nowMs + delayMs, runnable))
        }
        CallingServiceRestarter.cancelScheduled = { runnable ->
            scheduledTasks.removeAll { it.runnable === runnable }
        }
    }

    @After
    fun tearDown() {
        CallingServiceRestarter.resetForTesting()
        IdleReclaimCoordinator.resetReclaimState()
    }

    private fun advanceTimeBy(ms: Long) {
        val target = nowMs + ms
        while (true) {
            val next = scheduledTasks.filter { it.runAtMs <= target }.minByOrNull { it.runAtMs } ?: break
            scheduledTasks.remove(next)
            nowMs = next.runAtMs
            next.runnable.run()
        }
        nowMs = target
    }

    private fun buildAppInfoRoot(
        appLabel: String,
        forceStopEnabled: Boolean = true,
        forceStopClickable: Boolean = true,
        forceStopText: String = "Force stop",
        includeDisable: Boolean = true,
    ): Pair<FakeNode, Pair<FakeNode, FakeNode?>> {
        val title = FakeNode(text = appLabel, className = "android.widget.TextView")
        val disableBtn = if (includeDisable) {
            FakeNode(
                viewIdResourceName = CallingServiceRestarter.DISABLE_BUTTON_ID,
                text = "Disable",
                className = CallingServiceRestarter.BUTTON_CLASS_NAME,
                isEnabled = true,
                isClickable = true,
            )
        } else {
            null
        }
        val forceStopBtn = FakeNode(
            viewIdResourceName = CallingServiceRestarter.FORCE_STOP_BUTTON_ID,
            text = forceStopText,
            className = CallingServiceRestarter.BUTTON_CLASS_NAME,
            isEnabled = forceStopEnabled,
            isClickable = forceStopClickable,
        )
        val children = listOfNotNull(title, disableBtn, forceStopBtn)
        return FakeNode(children = children) to (forceStopBtn to disableBtn)
    }

    private fun buildConfirmDialogRoot(
        messageText: String = "If you force stop an app, it may misbehave.",
        positiveId: String? = CallingServiceRestarter.CONFIRM_POSITIVE_BUTTON_ID,
        positiveText: String = "OK",
        positiveClass: String = CallingServiceRestarter.BUTTON_CLASS_NAME,
        positiveClickable: Boolean = true,
        negativeId: String? = CallingServiceRestarter.CONFIRM_NEGATIVE_BUTTON_ID,
        negativeText: String = "Cancel",
    ): Triple<FakeNode, FakeNode, FakeNode> {
        val msg = FakeNode(text = messageText, className = "android.widget.TextView")
        val posBtn = FakeNode(
            viewIdResourceName = positiveId,
            text = positiveText,
            className = positiveClass,
            isEnabled = true,
            isClickable = positiveClickable,
        )
        val negBtn = FakeNode(
            viewIdResourceName = negativeId,
            text = negativeText,
            className = CallingServiceRestarter.BUTTON_CLASS_NAME,
            isEnabled = true,
            isClickable = true,
        )
        val root = FakeNode(children = listOf(msg, negBtn, posBtn))
        return Triple(root, posBtn, negBtn)
    }

    @Test
    fun `liveHappyPath_restartsWhatsAppAndSkipsAlreadyStoppedMessenger`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        assertEquals(CallingServiceRestarter.State.WAITING_APP_INFO, CallingServiceRestarter.state)
        assertTrue(IdleReclaimCoordinator.isCallingRestartActive)
        assertEquals(listOf("com.facebook.aloha.app.whatsapp"), launchedPackages)

        // WhatsApp App Info -> clicks button3
        val (waRoot, waBtns) = buildAppInfoRoot("WhatsApp", forceStopEnabled = true)
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)
        assertEquals(1, waBtns.first.clickCount)
        assertEquals(0, waBtns.second?.clickCount ?: 0)
        assertEquals(CallingServiceRestarter.State.WAITING_CONFIRM_DIALOG, CallingServiceRestarter.state)

        // Confirm dialog -> clicks android:id/button1 ("OK"), never Cancel
        val (dlgRoot, okBtn, cancelBtn) = buildConfirmDialogRoot()
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, dlgRoot)
        assertEquals(1, okBtn.clickCount)
        assertEquals(0, cancelBtn.clickCount)
        assertEquals(CallingServiceRestarter.State.WAITING_STOP_SETTLE, CallingServiceRestarter.state)

        // Wait 600ms settle -> advances to Messenger
        advanceTimeBy(CallingServiceRestarter.STOP_SETTLE_DELAY_MS)
        assertEquals(
            listOf("com.facebook.aloha.app.whatsapp", "com.facebook.aloha.app.messenger"),
            launchedPackages,
        )
        assertEquals(CallingServiceRestarter.State.WAITING_APP_INFO, CallingServiceRestarter.state)

        // Messenger already stopped (button3 disabled) -> skips click and completes
        val (msRoot, msBtns) = buildAppInfoRoot("Messenger", forceStopEnabled = false)
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, msRoot)
        assertEquals(0, msBtns.first.clickCount)
        assertEquals(0, msBtns.second?.clickCount ?: 0)
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertEquals(1, launchedSettingsIntents.size)
        assertSettingsReturnIntent(launchedSettingsIntents[0])
        assertEquals(listOf(true), reclaimActiveDuringLaunch)
        assertTrue(logs.any { it.contains("Returning to SettingsActivity (reason=live_complete)") })
        assertEquals(CallingServiceRestarter.MSG_LIVE_COMPLETE, CallingServiceRestarter.lastStatusMessage)
    }

    @Test
    fun `liveConfirmDialog_supportsFallbackButtonWhenIdIsNotButton1`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        val (waRoot, _) = buildAppInfoRoot("WhatsApp")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)

        // Non-standard resource ID, exact text "Force stop", class android.widget.Button
        val (dlgRoot, posBtn, cancelBtn) = buildConfirmDialogRoot(
            positiveId = "com.android.settings:id/custom_confirm_ok",
            positiveText = "Force stop",
        )
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, dlgRoot)
        assertEquals(1, posBtn.clickCount)
        assertEquals(0, cancelBtn.clickCount)
        assertEquals(CallingServiceRestarter.State.WAITING_STOP_SETTLE, CallingServiceRestarter.state)
    }

    @Test
    fun `dryRun_neverClicksInAppInfoOrConfirmDialog_logsDecisionsAndClearsSuppression`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = true))
        assertTrue(IdleReclaimCoordinator.isCallingRestartActive)

        // 1. Dry run on WhatsApp App Info
        val (waRoot, waBtns) = buildAppInfoRoot("WhatsApp", forceStopEnabled = true)
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)
        assertEquals(0, waBtns.first.clickCount)
        assertEquals(0, waBtns.second?.clickCount ?: 0)
        assertTrue(logs.any { it.contains("WOULD_CLICK") && it.contains(CallingServiceRestarter.FORCE_STOP_BUTTON_ID) })
        assertTrue(logs.any { it.contains("REJECTED_SAFETY") && it.contains(CallingServiceRestarter.DISABLE_BUTTON_ID) })

        // Still paused for 800ms before advancing
        assertEquals(1, launchedPackages.size)
        advanceTimeBy(CallingServiceRestarter.DRY_RUN_PAUSE_MS)
        assertEquals(2, launchedPackages.size)

        // 2. Dry run on Messenger already stopped
        val (msRoot, msBtns) = buildAppInfoRoot("Messenger", forceStopEnabled = false)
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, msRoot)
        assertEquals(0, msBtns.first.clickCount)
        assertTrue(logs.any { it.contains("WOULD_SKIP_ALREADY_STOPPED") })
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertEquals(1, launchedSettingsIntents.size)
        assertSettingsReturnIntent(launchedSettingsIntents[0])
        assertEquals(listOf(true), reclaimActiveDuringLaunch)
        assertTrue(logs.any { it.contains("Returning to SettingsActivity (reason=dry_run_complete)") })
        assertEquals(CallingServiceRestarter.MSG_DRY_RUN_COMPLETE, CallingServiceRestarter.lastStatusMessage)

        // 3. Dry run evaluated directly in WAITING_CONFIRM_DIALOG
        logs.clear()
        launchedSettingsIntents.clear()
        reclaimActiveDuringLaunch.clear()
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = true))
        val stateField = CallingServiceRestarter::class.java.getDeclaredField("state")
        stateField.isAccessible = true
        stateField.set(CallingServiceRestarter, CallingServiceRestarter.State.WAITING_CONFIRM_DIALOG)

        val (dlgRoot, okBtn, cancelBtn) = buildConfirmDialogRoot()
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, dlgRoot)
        assertEquals(0, okBtn.clickCount)
        assertEquals(0, cancelBtn.clickCount)
        assertTrue(logs.any { it.contains("WOULD_CLICK") && it.contains(CallingServiceRestarter.CONFIRM_POSITIVE_BUTTON_ID) })
        assertTrue(logs.any { it.contains("REJECTED_SAFETY") && it.contains(CallingServiceRestarter.CONFIRM_NEGATIVE_BUTTON_ID) })
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertEquals(1, launchedSettingsIntents.size)
        assertSettingsReturnIntent(launchedSettingsIntents[0])
        assertEquals(listOf(true), reclaimActiveDuringLaunch)
        assertTrue(logs.any { it.contains("Returning to SettingsActivity (reason=dry_run_complete)") })
        assertEquals(CallingServiceRestarter.MSG_DRY_RUN_COMPLETE, CallingServiceRestarter.lastStatusMessage)
    }

    @Test
    fun `start_refusesWhenCallActiveOrRinging`() {
        val activeModes = listOf(
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE,
        )
        for (mode in activeModes) {
            currentAudioMode = mode
            val started = CallingServiceRestarter.start(ctx, dryRun = false)
            assertFalse("Expected start() to refuse for audioMode=$mode", started)
            assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
            assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
            assertTrue(launchedPackages.isEmpty())
            assertEquals(CallingServiceRestarter.MSG_CALL_ACTIVE_START, CallingServiceRestarter.lastStatusMessage)
        }
    }

    @Test
    fun `midSequence_activeCallAudioMode_abortsWithoutClickingOrReturningToSettings`() {
        val activeModes = listOf(
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE,
        )
        for (mode in activeModes) {
            setUp()
            assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
            val (waRoot, waBtns) = buildAppInfoRoot("WhatsApp")
            currentAudioMode = mode

            CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)
            assertEquals(0, waBtns.first.clickCount)
            assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
            assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
            assertTrue(launchedSettingsIntents.isEmpty())
            assertEquals(CallingServiceRestarter.MSG_CALL_ACTIVE_ABORT, CallingServiceRestarter.lastStatusMessage)
        }
    }

    @Test
    fun `midSequence_callPackageForegroundInConfirmDialog_abortsWithoutClickingOrReturningToSettings`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        val (waRoot, _) = buildAppInfoRoot("WhatsApp")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)
        assertEquals(CallingServiceRestarter.State.WAITING_CONFIRM_DIALOG, CallingServiceRestarter.state)

        val (dlgRoot, okBtn, _) = buildConfirmDialogRoot()
        CallingServiceRestarter.onWindowEvent("com.facebook.aloha.app.whatsapp", dlgRoot)
        assertEquals(0, okBtn.clickCount)
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertTrue(launchedSettingsIntents.isEmpty())
        assertEquals(CallingServiceRestarter.MSG_CALL_ACTIVE_ABORT, CallingServiceRestarter.lastStatusMessage)
    }

    @Test
    fun `staleAppInfoTask_doesNotClickButton3`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        val (staleRoot, btns) = buildAppInfoRoot("Spotify")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, staleRoot)
        assertEquals(0, btns.first.clickCount)
        assertEquals(CallingServiceRestarter.State.WAITING_APP_INFO, CallingServiceRestarter.state)
        assertTrue(logs.any { it.contains("STALE_TASK_WAITING") })
    }

    @Test
    fun `confirmDialogSafety_rejectsMissingWarningTextAndDangerousButtons`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        val (waRoot, _) = buildAppInfoRoot("WhatsApp")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)

        // 1. Missing "force stop" / "misbehave" text
        val (wrongTextRoot, ok1, _) = buildConfirmDialogRoot(messageText = "Do you want to uninstall this app?")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, wrongTextRoot)
        assertEquals(0, ok1.clickCount)

        // 2. Rejects button2 / Disable / Cancel even when dialog text matches
        val dangerous = listOf(
            buildConfirmDialogRoot(positiveId = CallingServiceRestarter.DISABLE_BUTTON_ID, positiveText = "OK"),
            buildConfirmDialogRoot(positiveId = CallingServiceRestarter.CONFIRM_NEGATIVE_BUTTON_ID, positiveText = "OK"),
            buildConfirmDialogRoot(positiveId = CallingServiceRestarter.CONFIRM_POSITIVE_BUTTON_ID, positiveText = "Disable"),
            buildConfirmDialogRoot(positiveId = CallingServiceRestarter.CONFIRM_POSITIVE_BUTTON_ID, positiveText = "Cancel"),
        )
        for ((root, posBtn, negBtn) in dangerous) {
            CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, root)
            assertEquals(0, posBtn.clickCount)
            assertEquals(0, negBtn.clickCount)
        }
        assertEquals(CallingServiceRestarter.State.WAITING_CONFIRM_DIALOG, CallingServiceRestarter.state)
    }

    @Test
    fun `idleState_ignoresManualSettingsBrowsingEvents`() {
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        val (root, btns) = buildAppInfoRoot("WhatsApp")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, root)
        assertEquals(0, btns.first.clickCount)
        assertEquals(0, btns.second?.clickCount ?: 0)
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `timeout_resetsToIdleClearsSuppressionAndReportsConfirmDialogHint`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        val (waRoot, _) = buildAppInfoRoot("WhatsApp")
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, waRoot)

        // Dialog text appears, but no button matches
        val (dlgRoot, _, _) = buildConfirmDialogRoot(
            positiveId = "com.android.settings:id/button2",
            positiveText = "Cancel",
        )
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, dlgRoot)

        advanceTimeBy(CallingServiceRestarter.PER_STEP_TIMEOUT_MS)
        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertEquals(1, launchedSettingsIntents.size)
        assertSettingsReturnIntent(launchedSettingsIntents[0])
        assertEquals(listOf(true), reclaimActiveDuringLaunch)
        assertTrue(logs.any { it.contains("Returning to SettingsActivity (reason=step_timeout)") })
        val msg = CallingServiceRestarter.lastStatusMessage ?: ""
        assertTrue(msg.contains("WAITING_CONFIRM_DIALOG"))
        assertTrue(msg.contains("com.facebook.aloha.app.whatsapp"))
        assertTrue(msg.contains("button was not matched"))
    }

    @Test
    fun `idleReclaimCoordinator_suppressedWhileCallingRestartActive`() {
        IdleReclaimCoordinator.onSlideshowPaused(nowMs = 1_000L)
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = true))
        assertTrue(IdleReclaimCoordinator.isCallingRestartActive)

        assertFalse(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 120_000L,
                launcherIdleMs = 119_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = CallingServiceRestarter.SETTINGS_PACKAGE,
            )
        )
        assertFalse(IdleReclaimCoordinator.reclaimSlideshow(ctx, nowMs = 120_000L))

        // Clearing via reset restores normal reclaim eligibility
        CallingServiceRestarter.resetForTesting()
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertTrue(
            IdleReclaimCoordinator.shouldAutoReclaim(
                nowMs = 120_000L,
                launcherIdleMs = 119_000L,
                audioMode = AudioManager.MODE_NORMAL,
                foregroundPackage = IdleReclaimCoordinator.LAUNCHER_PACKAGE,
            )
        )
    }

    @Test
    fun `dryRun_logsAllButtonCandidatesEvenWhenViewIdNull_neverClicksAndDeduplicates`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = true))

        val title = FakeNode(text = "WhatsApp", className = "android.widget.TextView")
        val disableBtn = FakeNode(
            viewIdResourceName = null,
            text = "Disable",
            className = CallingServiceRestarter.BUTTON_CLASS_NAME,
            isEnabled = true,
            isClickable = true,
            boundsInScreen = "[198,184][636,256]",
        )
        val forceStopBtn = FakeNode(
            viewIdResourceName = null,
            text = "Force stop",
            className = CallingServiceRestarter.BUTTON_CLASS_NAME,
            isEnabled = true,
            isClickable = true,
            boundsInScreen = "[652,184][1082,256]",
        )
        val root = FakeNode(children = listOf(title, disableBtn, forceStopBtn))

        // Send the exact same window twice to verify deduplication.
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, root)
        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, root)

        assertEquals(0, disableBtn.clickCount)
        assertEquals(0, forceStopBtn.clickCount)
        assertEquals(CallingServiceRestarter.State.WAITING_APP_INFO, CallingServiceRestarter.state)

        val disableLogs = logs.filter { it.contains("text='Disable'") && it.contains("id=null") }
        val forceStopLogs = logs.filter { it.contains("text='Force stop'") && it.contains("id=null") }
        assertEquals("Expected Disable candidate logged exactly once", 1, disableLogs.size)
        assertEquals("Expected Force stop candidate logged exactly once", 1, forceStopLogs.size)
        assertTrue(disableLogs[0].contains("REJECTED_SAFETY"))
        assertTrue(forceStopLogs[0].contains("REJECTED_SAFETY"))
        assertTrue(forceStopLogs[0].contains("missing viewIdResourceName"))
    }

    @Test
    fun `liveAppInfo_neverClicksButtonWithNullViewId`() {
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))

        val title = FakeNode(text = "WhatsApp", className = "android.widget.TextView")
        val forceStopNullId = FakeNode(
            viewIdResourceName = null,
            text = "Force stop",
            className = CallingServiceRestarter.BUTTON_CLASS_NAME,
            isEnabled = true,
            isClickable = true,
        )
        val root = FakeNode(children = listOf(title, forceStopNullId))

        CallingServiceRestarter.onWindowEvent(CallingServiceRestarter.SETTINGS_PACKAGE, root)
        assertEquals(0, forceStopNullId.clickCount)
        assertEquals(CallingServiceRestarter.State.WAITING_APP_INFO, CallingServiceRestarter.state)
    }

    @Test
    fun `returnToSettings_exceptionStillClearsReclaimSuppressionAndLogsFailure`() {
        CallingServiceRestarter.launchSettingsIntent = { _, _ ->
            assertTrue(IdleReclaimCoordinator.isCallingRestartActive)
            throw SecurityException("BAL blocked")
        }
        assertTrue(CallingServiceRestarter.start(ctx, dryRun = false))
        advanceTimeBy(CallingServiceRestarter.PER_STEP_TIMEOUT_MS)

        assertEquals(CallingServiceRestarter.State.IDLE, CallingServiceRestarter.state)
        assertFalse(IdleReclaimCoordinator.isCallingRestartActive)
        assertTrue(logs.any { it.contains("Failed to return to SettingsActivity") && it.contains("BAL blocked") })
    }
}
