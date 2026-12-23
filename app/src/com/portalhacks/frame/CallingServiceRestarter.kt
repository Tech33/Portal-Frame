package com.portalhacks.frame

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Guarded, accessibility-driven state machine for restarting Portal's calling services
 * (`com.facebook.aloha.app.whatsapp` and `com.facebook.aloha.app.messenger`) via Android's
 * App Info screen (`ACTION_APPLICATION_DETAILS_SETTINGS`) without ADB.
 *
 * Portal Go auto-restarts both processes within ~10s of a force-stop, so no manual relaunch
 * step is performed.
 */
object CallingServiceRestarter {

    const val TAG = "CallingServiceRestarter"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val FORCE_STOP_BUTTON_ID = "com.android.settings:id/button3"
    const val DISABLE_BUTTON_ID = "com.android.settings:id/button2"
    const val CONFIRM_POSITIVE_BUTTON_ID = "android:id/button1"
    const val CONFIRM_NEGATIVE_BUTTON_ID = "android:id/button2"
    const val BUTTON_CLASS_NAME = "android.widget.Button"

    const val PER_STEP_TIMEOUT_MS = 5_000L
    const val OVERALL_TIMEOUT_MS = 20_000L
    const val DRY_RUN_PAUSE_MS = 800L
    const val STOP_SETTLE_DELAY_MS = 600L

    const val MSG_CALL_ACTIVE_START =
        "Cannot restart calling services while a call is active or ringing."
    const val MSG_CALL_ACTIVE_ABORT = "Aborted: call became active"
    const val MSG_DRY_RUN_COMPLETE =
        "Dry run complete — check logcat (CallingServiceRestarter); no clicks sent."
    const val MSG_LIVE_COMPLETE =
        "Calling services restarted (recovery typically takes ~10s)."

    val TARGETS: List<Pair<String, String>> = listOf(
        "com.facebook.aloha.app.whatsapp" to "WhatsApp",
        "com.facebook.aloha.app.messenger" to "Messenger",
    )

    enum class State {
        IDLE,
        WAITING_APP_INFO,
        WAITING_CONFIRM_DIALOG,
        WAITING_STOP_SETTLE,
    }

    data class StatusSnapshot(
        val state: State = State.IDLE,
        val dryRun: Boolean = true,
        val currentTargetLabel: String? = null,
        val message: String? = null,
    ) {
        val isRestarting: Boolean get() = state != State.IDLE
    }

    /**
     * Lightweight abstraction over [AccessibilityNodeInfo] so the state machine and
     * all safety checks can be deterministically unit-tested.
     */
    interface NodeRef {
        val packageName: String?
        val viewIdResourceName: String?
        val text: String?
        val contentDescription: String?
        val className: String?
        val isEnabled: Boolean
        val isClickable: Boolean
        val boundsInScreen: String
        val children: List<NodeRef>
        fun performClick(): Boolean
    }

    /** Wraps a real [AccessibilityNodeInfo] tree into a [NodeRef] snapshot. */
    class AccessibilityNodeRef(private val node: AccessibilityNodeInfo) : NodeRef {
        override val packageName: String? = node.packageName?.toString()
        override val viewIdResourceName: String? = node.viewIdResourceName
        override val text: String? = node.text?.toString()
        override val contentDescription: String? = node.contentDescription?.toString()
        override val className: String? = node.className?.toString()
        override val isEnabled: Boolean = node.isEnabled
        override val isClickable: Boolean = node.isClickable
        override val boundsInScreen: String = try {
            Rect().also { node.getBoundsInScreen(it) }.toShortString()
        } catch (_: Exception) {
            "unknown"
        }
        override val children: List<NodeRef> by lazy {
            buildList {
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    add(AccessibilityNodeRef(child))
                }
            }
        }

        override fun performClick(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // Injectable seams for unit testing (default to production Android implementations).
    private val mainHandler = Handler(Looper.getMainLooper())
    internal var clockMs: () -> Long = { System.currentTimeMillis() }
    internal var logger: (String) -> Unit = { msg -> Log.i(TAG, msg) }
    internal var audioModeProvider: (Context?) -> Int = { ctx ->
        try {
            (ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                ?: AudioManager.MODE_NORMAL
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
    }
    internal var launchAppInfo: (Context, String) -> Boolean = { ctx, pkg ->
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$pkg"),
            ).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
            ctx.startActivity(intent)
            true
        } catch (e: Exception) {
            logger("Failed to launch App Info for $pkg: ${e.message}")
            false
        }
    }
    internal fun buildReturnToSettingsIntent(context: Context): Intent =
        Intent(context, SettingsActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }

    internal var launchSettingsIntent: (Context, Intent) -> Unit = { ctx, intent ->
        ctx.startActivity(intent)
    }

    internal fun returnToSettings(context: Context, reason: String = "unspecified") {
        val launcherCtx: Context = PortalAccessibilityService.instance ?: context
        val intent = buildReturnToSettingsIntent(launcherCtx)
        try {
            logger("Returning to SettingsActivity (reason=$reason)")
            launchSettingsIntent(launcherCtx, intent)
        } catch (e: Exception) {
            logger("Failed to return to SettingsActivity (reason=$reason): ${e.message}")
        }
    }
    internal var scheduleDelayed: (Long, Runnable) -> Unit = { delayMs, runnable ->
        mainHandler.postDelayed(runnable, delayMs)
    }
    internal var cancelScheduled: (Runnable) -> Unit = { runnable ->
        mainHandler.removeCallbacks(runnable)
    }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var dryRun: Boolean = true
        private set

    @Volatile
    var lastStatusMessage: String? = null
        private set

    private var appContext: Context? = null
    private var targetIndex: Int = 0
    private var startedAtMs: Long = 0L
    private var stepStartedAtMs: Long = 0L
    private var waitingForDryRunPause: Boolean = false
    private var confirmDialogTextSeen: Boolean = false
    private val loggedDryRunKeys = mutableSetOf<String>()

    private val _statusFlow = MutableStateFlow(StatusSnapshot())
    val statusFlow: StateFlow<StatusSnapshot> = _statusFlow.asStateFlow()

    val isRestarting: Boolean
        get() = state != State.IDLE

    val currentTarget: Pair<String, String>?
        get() = if (state == State.IDLE) null else TARGETS.getOrNull(targetIndex)

    private val stepTimeoutRunnable = Runnable { onStepTimeout() }
    private val overallTimeoutRunnable = Runnable { onOverallTimeout() }
    private val dryRunPauseRunnable = Runnable { onDryRunPauseFinished() }
    private val settleRunnable = Runnable { onSettleTimerFinished() }

    /**
     * Initiates the guarded restart sequence (or read-only dry run).
     * Returns `true` if started, `false` if already running or blocked by an active call.
     */
    @Synchronized
    fun start(context: Context, dryRun: Boolean = true): Boolean {
        if (state != State.IDLE) {
            logger("start ignored: restart already in progress (state=$state)")
            return false
        }
        val audioMode = audioModeProvider(context)
        if (IdleReclaimCoordinator.isCallActive(audioMode, null)) {
            logger("start blocked: call active or ringing (audioMode=$audioMode)")
            publishStatus(MSG_CALL_ACTIVE_START, targetLabel = null)
            return false
        }

        val now = clockMs()
        this.appContext = context.applicationContext ?: context
        this.dryRun = dryRun
        this.targetIndex = 0
        this.startedAtMs = now
        this.stepStartedAtMs = now
        this.waitingForDryRunPause = false
        this.confirmDialogTextSeen = false
        this.loggedDryRunKeys.clear()
        this.state = State.WAITING_APP_INFO
        IdleReclaimCoordinator.isCallingRestartActive = true

        cancelAllTimers()
        scheduleDelayed(OVERALL_TIMEOUT_MS, overallTimeoutRunnable)
        scheduleDelayed(PER_STEP_TIMEOUT_MS, stepTimeoutRunnable)

        val (pkg, label) = TARGETS[0]
        logger(
            "Starting calling service restart (dryRun=$dryRun, target=$label [$pkg])"
        )
        publishStatus(
            if (dryRun) "Dry run: inspecting $label…" else "Restarting $label…",
            targetLabel = label,
        )

        val launched = launchAppInfo(this.appContext!!, pkg)
        if (!launched) {
            failAndFinish(
                "Failed at WAITING_APP_INFO for $label ($pkg): could not open App Info.",
                reason = "launch_app_info_failed",
            )
            return false
        }
        return true
    }

    /** Called by [PortalAccessibilityService.onAccessibilityEvent] for each incoming window event. */
    fun onAccessibilityEvent(eventPackageName: String?, root: AccessibilityNodeInfo?) {
        if (state == State.IDLE) return
        val wrapped = root?.let { AccessibilityNodeRef(it) }
        onWindowEvent(eventPackageName, wrapped)
    }

    /**
     * Core event/step processor. Safe to call directly from unit tests with a fake [NodeRef].
     */
    @Synchronized
    fun onWindowEvent(eventPackageName: String?, root: NodeRef?) {
        // Never act on manual Settings browsing or unrelated events when IDLE.
        if (state == State.IDLE) return

        // Active-call guard runs BEFORE any matching, clicking, or advancing.
        if (checkAndAbortIfCallActive(eventPackageName)) return

        // Timeout checks run on every event as well as scheduled runnables.
        val now = clockMs()
        if (now - startedAtMs >= OVERALL_TIMEOUT_MS) {
            onOverallTimeout()
            return
        }
        if (now - stepStartedAtMs >= PER_STEP_TIMEOUT_MS) {
            onStepTimeout()
            return
        }

        val target = TARGETS.getOrNull(targetIndex) ?: run {
            completeSequence()
            return
        }

        when (state) {
            State.IDLE -> Unit
            State.WAITING_APP_INFO -> handleWaitingAppInfo(eventPackageName, root, target)
            State.WAITING_CONFIRM_DIALOG -> handleWaitingConfirmDialog(eventPackageName, root, target)
            State.WAITING_STOP_SETTLE -> handleWaitingStopSettle(root, target)
        }
    }

    private fun handleWaitingAppInfo(
        eventPackageName: String?,
        root: NodeRef?,
        target: Pair<String, String>,
    ) {
        if (waitingForDryRunPause) return
        val rootPkg = root?.packageName ?: eventPackageName
        if (rootPkg != SETTINGS_PACKAGE) return
        if (root == null) return

        val (pkg, label) = target
        val allNodes = flatten(root)

        // Guard against stale reused Settings tasks by verifying the displayed app label.
        val labelVisible = allNodes.any { node ->
            val t = node.text?.trim()
            val cd = node.contentDescription?.trim()
            (!t.isNullOrEmpty() && t.equals(label, ignoreCase = true)) ||
                (!t.isNullOrEmpty() && t.contains(label, ignoreCase = true)) ||
                (!cd.isNullOrEmpty() && cd.equals(label, ignoreCase = true)) ||
                (!cd.isNullOrEmpty() && cd.contains(label, ignoreCase = true))
        }
        if (!labelVisible) {
            logDeduplicated("STALE:$targetIndex:$pkg", "STALE_TASK_WAITING: expected app label '$label' ($pkg) not visible yet")
            return
        }

        val button3 = allNodes.firstOrNull {
            it.viewIdResourceName.equals(FORCE_STOP_BUTTON_ID, ignoreCase = true)
        }

        // In dry-run mode, log every android.widget.Button node inspected (deduplicated per
        // window state) so both button2 and button3 appear even if a lookup fails.
        if (dryRun) {
            val allButtons = allNodes.filter { it.className == BUTTON_CLASS_NAME }
            for (candidate in allButtons) {
                val (decision, reason) = classifyAppInfoButton(candidate, button3, label, pkg)
                val line = "$decision | ${describeNode(candidate)} | reason=$reason"
                logDeduplicated("APP_INFO_BTN:$targetIndex:$line", line)
            }
        } else {
            // Log any Disable / button2 candidate as explicitly rejected for safety.
            val disableCandidates = allNodes.filter { isHardRejectedButton(it) }
            for (candidate in disableCandidates) {
                val line = "REJECTED_SAFETY | ${describeNode(candidate)} | reason=hard-rejected Disable/Cancel/button2"
                logDeduplicated("APP_INFO_REJECT:$targetIndex:$line", line)
            }
        }

        if (button3 == null) {
            logDeduplicated(
                "MISSING_BTN3:$targetIndex:$pkg",
                "WAITING_APP_INFO: $FORCE_STOP_BUTTON_ID not found for $label ($pkg)"
            )
            return
        }

        if (isHardRejectedButton(button3)) {
            val line = "REJECTED_SAFETY | ${describeNode(button3)} | reason=button3 matched hard-reject rule"
            logDeduplicated("BTN3_REJECT:$targetIndex:$line", line)
            return
        }

        val btnText = button3.text?.trim() ?: ""
        if (!btnText.equals("Force stop", ignoreCase = true)) {
            val line = "REJECTED_SAFETY | ${describeNode(button3)} | reason=unexpected text='$btnText' (expected 'Force stop')"
            logDeduplicated("BTN3_TEXT:$targetIndex:$line", line)
            return
        }

        if (!button3.isEnabled) {
            if (!dryRun) {
                logger("Already stopped: $label ($pkg) button3 is disabled; advancing")
            }
            advanceToNextTargetOrFinish()
            return
        }

        if (!button3.isClickable) {
            val line = "REJECTED_SAFETY | ${describeNode(button3)} | reason=button3 is enabled but not clickable"
            logDeduplicated("BTN3_CLICKABLE:$targetIndex:$line", line)
            return
        }

        if (dryRun) {
            waitingForDryRunPause = true
            cancelScheduled(stepTimeoutRunnable)
            scheduleDelayed(DRY_RUN_PAUSE_MS, dryRunPauseRunnable)
            return
        }

        // Final call check immediately before performing the click.
        if (checkAndAbortIfCallActive(eventPackageName)) return

        logger("Clicking Force stop for $label ($pkg): ${describeNode(button3)}")
        if (!button3.performClick()) {
            failAndFinish(
                "Failed at WAITING_APP_INFO for $label ($pkg): performAction(ACTION_CLICK) returned false.",
                reason = "click_failed",
            )
            return
        }

        state = State.WAITING_CONFIRM_DIALOG
        confirmDialogTextSeen = false
        loggedDryRunKeys.clear()
        stepStartedAtMs = clockMs()
        cancelScheduled(stepTimeoutRunnable)
        scheduleDelayed(PER_STEP_TIMEOUT_MS, stepTimeoutRunnable)
        publishStatus("Confirming Force stop for $label…", targetLabel = label)
    }

    private fun handleWaitingConfirmDialog(
        eventPackageName: String?,
        root: NodeRef?,
        target: Pair<String, String>,
    ) {
        if (root == null) return
        val (pkg, label) = target
        val allNodes = flatten(root)

        val dialogTextMatches = allNodes.any { node ->
            val combined = buildString {
                node.text?.let { append(it).append(' ') }
                node.contentDescription?.let { append(it) }
            }.lowercase()
            combined.contains("force stop") || combined.contains("misbehave")
        }
        if (!dialogTextMatches) {
            logger("STALE_TASK_WAITING: confirmation dialog text ('force stop'/'misbehave') not found for $label ($pkg)")
            return
        }
        confirmDialogTextSeen = true
        logger("CONFIRM_DIALOG_TEXT_OK: verified dialog warning text for $label ($pkg)")

        val buttonCandidates = allNodes.filter { node ->
            val id = node.viewIdResourceName ?: ""
            val cls = node.className ?: ""
            cls == BUTTON_CLASS_NAME ||
                id.endsWith(":id/button1", ignoreCase = true) ||
                id.endsWith(":id/button2", ignoreCase = true) ||
                id.endsWith(":id/button3", ignoreCase = true)
        }

        // Primary match: android:id/button1 with text "OK" or "Force stop".
        var positiveButton: NodeRef? = buttonCandidates.firstOrNull { node ->
            !isHardRejectedButton(node) &&
                node.viewIdResourceName.equals(CONFIRM_POSITIVE_BUTTON_ID, ignoreCase = true) &&
                isPositiveConfirmText(node.text) &&
                node.isEnabled &&
                node.isClickable
        }

        // Fallback match: clickable android.widget.Button with exact text "OK" or "Force stop"
        // and resource ID NOT button2 / button3.
        if (positiveButton == null) {
            positiveButton = buttonCandidates.firstOrNull { node ->
                val id = node.viewIdResourceName?.lowercase() ?: ""
                !isHardRejectedButton(node) &&
                    node.className == BUTTON_CLASS_NAME &&
                    !id.endsWith(":id/button2") &&
                    !id.endsWith(":id/button3") &&
                    isPositiveConfirmText(node.text) &&
                    node.isEnabled &&
                    node.isClickable
            }
        }

        // Log every button candidate with explicit decision.
        for (candidate in buttonCandidates) {
            if (candidate === positiveButton) {
                if (dryRun) {
                    logButtonDecision("WOULD_CLICK", candidate, "dry-run confirm button for $label ($pkg)")
                } else {
                    logger("MATCHED_CONFIRM_BUTTON: ${describeNode(candidate)}")
                }
            } else {
                val reason = when {
                    isHardRejectedButton(candidate) -> "hard-rejected Cancel/Disable/button2"
                    candidate.viewIdResourceName?.lowercase()?.endsWith(":id/button3") == true ->
                        "button3 rejected in confirm dialog"
                    !isPositiveConfirmText(candidate.text) ->
                        "text='${candidate.text?.trim().orEmpty()}' is not OK/Force stop"
                    !candidate.isEnabled || !candidate.isClickable ->
                        "button not enabled/clickable"
                    else -> "did not match primary/fallback confirm rule"
                }
                logButtonDecision("REJECTED_SAFETY", candidate, reason)
            }
        }

        if (dryRun) {
            if (positiveButton == null) {
                logger("Dry run: confirm dialog positive button was not matched for $label ($pkg)")
            }
            completeSequence()
            return
        }

        if (positiveButton == null) {
            logger("WAITING_CONFIRM_DIALOG: positive button not matched yet for $label ($pkg)")
            return
        }

        // Final call check immediately before performing the click.
        if (checkAndAbortIfCallActive(eventPackageName)) return

        logger("Clicking confirmation button for $label ($pkg): ${describeNode(positiveButton)}")
        if (!positiveButton.performClick()) {
            failAndFinish(
                "Failed at WAITING_CONFIRM_DIALOG for $label ($pkg): performAction(ACTION_CLICK) returned false.",
                reason = "click_failed",
            )
            return
        }

        state = State.WAITING_STOP_SETTLE
        stepStartedAtMs = clockMs()
        cancelScheduled(stepTimeoutRunnable)
        scheduleDelayed(PER_STEP_TIMEOUT_MS, stepTimeoutRunnable)
        scheduleDelayed(STOP_SETTLE_DELAY_MS, settleRunnable)
        publishStatus("Waiting for $label to stop…", targetLabel = label)
    }

    private fun handleWaitingStopSettle(root: NodeRef?, target: Pair<String, String>) {
        if (root == null) return
        val button3 = flatten(root).firstOrNull {
            it.viewIdResourceName.equals(FORCE_STOP_BUTTON_ID, ignoreCase = true)
        }
        if (button3 != null && !button3.isEnabled) {
            logger("Stop settled early: ${target.second} (${target.first}) button3 is now disabled")
            cancelScheduled(settleRunnable)
            advanceToNextTargetOrFinish()
        }
    }

    @Synchronized
    private fun onDryRunPauseFinished() {
        if (state != State.WAITING_APP_INFO || !waitingForDryRunPause) return
        waitingForDryRunPause = false
        if (checkAndAbortIfCallActive(null)) return
        advanceToNextTargetOrFinish()
    }

    @Synchronized
    private fun onSettleTimerFinished() {
        if (state != State.WAITING_STOP_SETTLE) return
        if (checkAndAbortIfCallActive(null)) return
        advanceToNextTargetOrFinish()
    }

    private fun advanceToNextTargetOrFinish() {
        cancelScheduled(dryRunPauseRunnable)
        cancelScheduled(settleRunnable)
        cancelScheduled(stepTimeoutRunnable)
        waitingForDryRunPause = false
        confirmDialogTextSeen = false

        val nextIndex = targetIndex + 1
        if (nextIndex >= TARGETS.size) {
            completeSequence()
            return
        }

        if (checkAndAbortIfCallActive(null)) return

        targetIndex = nextIndex
        state = State.WAITING_APP_INFO
        loggedDryRunKeys.clear()
        stepStartedAtMs = clockMs()
        scheduleDelayed(PER_STEP_TIMEOUT_MS, stepTimeoutRunnable)

        val (pkg, label) = TARGETS[nextIndex]
        logger("Advancing to next target: $label ($pkg) [dryRun=$dryRun]")
        publishStatus(
            if (dryRun) "Dry run: inspecting $label…" else "Restarting $label…",
            targetLabel = label,
        )

        val ctx = appContext
        if (ctx == null || !launchAppInfo(ctx, pkg)) {
            failAndFinish(
                "Failed at WAITING_APP_INFO for $label ($pkg): could not open App Info.",
                reason = "launch_app_info_failed",
            )
        }
    }

    private fun completeSequence() {
        val wasDryRun = dryRun
        val ctx = appContext
        val msg = if (wasDryRun) MSG_DRY_RUN_COMPLETE else MSG_LIVE_COMPLETE
        val reason = if (wasDryRun) "dry_run_complete" else "live_complete"
        resetInternal(clearReclaimSuppression = false)
        logger(msg)
        publishStatus(msg, targetLabel = null)
        try {
            if (ctx != null) {
                returnToSettings(ctx, reason)
            }
        } finally {
            IdleReclaimCoordinator.isCallingRestartActive = false
        }
    }

    private fun failAndFinish(message: String, reason: String = "error") {
        val ctx = appContext
        resetInternal(clearReclaimSuppression = false)
        logger(message)
        publishStatus(message, targetLabel = null)
        try {
            if (ctx != null) {
                returnToSettings(ctx, reason)
            }
        } finally {
            IdleReclaimCoordinator.isCallingRestartActive = false
        }
    }

    @Synchronized
    private fun onStepTimeout() {
        if (state == State.IDLE) return
        if (checkAndAbortIfCallActive(null)) return
        val target = TARGETS.getOrNull(targetIndex)
        val pkg = target?.first ?: "unknown"
        val label = target?.second ?: "unknown"
        val extra = if (state == State.WAITING_CONFIRM_DIALOG) {
            if (confirmDialogTextSeen) {
                " (confirm dialog button was not matched — inspect logcat for button IDs)"
            } else {
                " (confirm dialog warning text not seen)"
            }
        } else {
            ""
        }
        failAndFinish("Timed out at $state for $label ($pkg)$extra.", reason = "step_timeout")
    }

    @Synchronized
    private fun onOverallTimeout() {
        if (state == State.IDLE) return
        if (checkAndAbortIfCallActive(null)) return
        val target = TARGETS.getOrNull(targetIndex)
        val pkg = target?.first ?: "unknown"
        val label = target?.second ?: "unknown"
        failAndFinish(
            "Overall timeout (20s) reached at $state for $label ($pkg).",
            reason = "overall_timeout",
        )
    }

    /**
     * Checks active call state via audio mode and (when not in Settings) foreground package.
     * On active call: immediately resets to IDLE, clears reclaim suppression, skips any click,
     * reports [MSG_CALL_ACTIVE_ABORT], and does NOT relaunch SettingsActivity.
     */
    private fun checkAndAbortIfCallActive(eventPackageName: String?): Boolean {
        val audioMode = audioModeProvider(appContext)
        val nonSettingsPkg = eventPackageName?.takeIf { !it.equals(SETTINGS_PACKAGE, ignoreCase = true) }
        if (!IdleReclaimCoordinator.isCallActive(audioMode, nonSettingsPkg)) {
            return false
        }
        logger(
            "$MSG_CALL_ACTIVE_ABORT (state=$state, audioMode=$audioMode, pkg=${eventPackageName ?: "none"})"
        )
        resetInternal()
        publishStatus(MSG_CALL_ACTIVE_ABORT, targetLabel = null)
        return true
    }

    private fun resetInternal(clearReclaimSuppression: Boolean = true) {
        cancelAllTimers()
        state = State.IDLE
        targetIndex = 0
        startedAtMs = 0L
        stepStartedAtMs = 0L
        waitingForDryRunPause = false
        confirmDialogTextSeen = false
        loggedDryRunKeys.clear()
        appContext = null
        if (clearReclaimSuppression) {
            IdleReclaimCoordinator.isCallingRestartActive = false
        }
    }

    private fun cancelAllTimers() {
        cancelScheduled(stepTimeoutRunnable)
        cancelScheduled(overallTimeoutRunnable)
        cancelScheduled(dryRunPauseRunnable)
        cancelScheduled(settleRunnable)
    }

    private fun publishStatus(message: String, targetLabel: String?) {
        lastStatusMessage = message
        _statusFlow.value = StatusSnapshot(
            state = state,
            dryRun = dryRun,
            currentTargetLabel = targetLabel,
            message = message,
        )
    }

    internal fun isHardRejectedButton(node: NodeRef): Boolean {
        val id = node.viewIdResourceName?.trim()?.lowercase() ?: ""
        val text = node.text?.trim()?.lowercase() ?: ""
        return id == DISABLE_BUTTON_ID ||
            id == CONFIRM_NEGATIVE_BUTTON_ID ||
            text == "disable" ||
            text == "cancel"
    }

    private fun isPositiveConfirmText(raw: String?): Boolean {
        val t = raw?.trim()?.lowercase() ?: return false
        return t == "ok" || t == "force stop"
    }

    private fun classifyAppInfoButton(
        candidate: NodeRef,
        matchedButton3: NodeRef?,
        label: String,
        pkg: String,
    ): Pair<String, String> = when {
        isHardRejectedButton(candidate) ->
            "REJECTED_SAFETY" to "hard-rejected Disable/Cancel/button2"
        candidate.viewIdResourceName.isNullOrBlank() ->
            "REJECTED_SAFETY" to "missing viewIdResourceName (expected $FORCE_STOP_BUTTON_ID)"
        candidate !== matchedButton3 ->
            "REJECTED_SAFETY" to "id='${candidate.viewIdResourceName}' is not $FORCE_STOP_BUTTON_ID"
        !(candidate.text?.trim().equals("Force stop", ignoreCase = true)) ->
            "REJECTED_SAFETY" to "unexpected text='${candidate.text?.trim().orEmpty()}' (expected 'Force stop')"
        !candidate.isEnabled ->
            "WOULD_SKIP_ALREADY_STOPPED" to "button3 disabled for $label ($pkg)"
        !candidate.isClickable ->
            "REJECTED_SAFETY" to "button3 is enabled but not clickable"
        else ->
            "WOULD_CLICK" to "dry-run Force stop for $label ($pkg)"
    }

    private fun logDeduplicated(key: String, message: String) {
        if (loggedDryRunKeys.add(key)) {
            logger(message)
        }
    }

    private fun logButtonDecision(decision: String, node: NodeRef, reason: String) {
        logger("$decision | ${describeNode(node)} | reason=$reason")
    }

    private fun describeNode(node: NodeRef): String =
        "id=${node.viewIdResourceName ?: "null"}, text='${node.text ?: ""}', " +
            "class=${node.className ?: "null"}, enabled=${node.isEnabled}, " +
            "clickable=${node.isClickable}, bounds=${node.boundsInScreen}"

    private fun flatten(root: NodeRef): List<NodeRef> {
        val result = ArrayList<NodeRef>()
        fun visit(n: NodeRef) {
            result.add(n)
            for (child in n.children) {
                visit(child)
            }
        }
        visit(root)
        return result
    }

    /** Resets state and restores default production dependencies (for unit tests). */
    @Synchronized
    internal fun resetForTesting() {
        resetInternal()
        dryRun = true
        lastStatusMessage = null
        _statusFlow.value = StatusSnapshot()
        clockMs = { System.currentTimeMillis() }
        logger = { msg -> Log.i(TAG, msg) }
        audioModeProvider = { ctx ->
            try {
                (ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                    ?: AudioManager.MODE_NORMAL
            } catch (_: Exception) {
                AudioManager.MODE_NORMAL
            }
        }
        launchAppInfo = { ctx, pkg ->
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$pkg"),
                ).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
                ctx.startActivity(intent)
                true
            } catch (e: Exception) {
                logger("Failed to launch App Info for $pkg: ${e.message}")
                false
            }
        }
        launchSettingsIntent = { ctx, intent ->
            ctx.startActivity(intent)
        }
        scheduleDelayed = { delayMs, runnable -> mainHandler.postDelayed(runnable, delayMs) }
        cancelScheduled = { runnable -> mainHandler.removeCallbacks(runnable) }
    }
}
