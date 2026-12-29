package com.portalhacks.frame

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

class PortalAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: PortalAccessibilityService? = null
        private const val TAG = "PortalAccessibility"
        @Volatile var autoInstallArmed = false
        @Volatile var autoUninstallArmed = false
        @Volatile var hasClickedInstall = false
        private var armedTimestamp = 0L
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        private val pollRunnable = object : Runnable {
            var attempts = 0
            override fun run() {
                if ((!autoInstallArmed && !autoUninstallArmed) || attempts++ > 60) {
                    disarmAutoInstall()
                    disarmAutoUninstall()
                    return
                }
                instance?.let { s ->
                    val root = s.rootInActiveWindow
                    if (root != null) {
                        val pkg = root.packageName?.toString() ?: ""
                        if (isTargetInstallerPackage(pkg)) {
                            if (s.clickInstallButton(root)) {
                                Log.i(TAG, "polling auto-installer performed action on $pkg")
                            }
                        }
                    }
                }
                mainHandler.postDelayed(this, 500L)
            }
        }

        @Volatile var notificationAccessArmed = false
        private var notificationArmedTimestamp = 0L

        fun isFramePackage(pkg: CharSequence?): Boolean {
            val name = pkg?.toString()?.lowercase() ?: return false
            return name == "com.portalhacks.frame" || name.contains("portalhacks")
        }

        fun isTargetInstallerPackage(pkg: CharSequence?): Boolean {
            val name = pkg?.toString()?.lowercase() ?: return false
            if (isFramePackage(name)) return false
            return name.contains("packageinstaller") ||
                   name.contains("installer") ||
                   name == "com.android.settings" ||
                   name == "com.google.android.settings"
        }

        fun isTargetSettingsPackage(pkg: CharSequence?): Boolean {
            val name = pkg?.toString()?.lowercase() ?: return false
            if (isFramePackage(name)) return false
            return name.contains("settings")
        }

        fun armNotificationAccessEnabler(context: Context) {
            if (ScreenControl.isNotificationListenerEnabled(context)) return
            notificationAccessArmed = true
            notificationArmedTimestamp = System.currentTimeMillis()
            mainHandler.post {
                try {
                    val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    Log.i(TAG, "Launched ACTION_NOTIFICATION_LISTENER_SETTINGS for auto-enabling")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed launching notification listener settings", e)
                }
            }
        }

        fun disarmNotificationAccess() {
            notificationAccessArmed = false
        }

        fun armAutoInstall() {
            autoInstallArmed = true
            hasClickedInstall = false
            armedTimestamp = System.currentTimeMillis()
            mainHandler.removeCallbacks(pollRunnable)
            pollRunnable.attempts = 0
            mainHandler.postDelayed(pollRunnable, 500L)
            Log.i(TAG, "armed auto-install with window polling and event interception")
        }

        fun disarmAutoInstall() {
            autoInstallArmed = false
            hasClickedInstall = false
            mainHandler.removeCallbacks(pollRunnable)
            Log.i(TAG, "disarmed auto-install")
        }

        fun armAutoUninstall() {
            autoUninstallArmed = true
            armedTimestamp = System.currentTimeMillis()
            mainHandler.removeCallbacks(pollRunnable)
            pollRunnable.attempts = 0
            mainHandler.postDelayed(pollRunnable, 300L)
            Log.i(TAG, "armed auto-uninstall with window polling")
        }

        fun disarmAutoUninstall() {
            autoUninstallArmed = false
            mainHandler.removeCallbacks(pollRunnable)
            Log.i(TAG, "disarmed auto-uninstall")
        }

        internal fun applyReportViewIdsFlag(info: AccessibilityServiceInfo?): AccessibilityServiceInfo? {
            if (info == null) return null
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            return info
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo?.let { info ->
            serviceInfo = applyReportViewIdsFlag(info)
            Log.i(TAG, "Applied FLAG_REPORT_VIEW_IDS (flags=0x${info.flags.toString(16)})")
        }
        ScreensaverGuardService.startIfEnabled(this)
        instance = this
        Log.i(TAG, "PortalAccessibilityService connected and ready")
        // Check if notification access needs auto-granting
        if (!ScreenControl.isNotificationListenerEnabled(this)) {
            armNotificationAccessEnabler(this)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        mainHandler.removeCallbacks(pollRunnable)
        Log.i(TAG, "PortalAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val eventType = event?.eventType
        val eventPkg = event?.packageName?.toString()
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            IdleReclaimCoordinator.onUserInteraction(eventPkg)
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val audioMode = try {
                (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
                    ?: AudioManager.MODE_NORMAL
            } catch (_: Exception) {
                AudioManager.MODE_NORMAL
            }
            if (IdleReclaimCoordinator.isSlideshowResumed) {
                if (IdleReclaimCoordinator.isCallActive(audioMode, eventPkg)) {
                    Log.i(TAG, "Call window state changed (pkg=${eventPkg ?: "unknown"}, audioMode=$audioMode); yielding slideshow")
                    DiagLogger.log("Accessibility", "call_yield", "pkg=${eventPkg ?: "unknown"} audioMode=$audioMode")
                    IdleReclaimCoordinator.onForegroundWindowChanged(eventPkg, audioMode)
                    IdleReclaimCoordinator.requestCallYield()
                    return
                }
            } else {
                IdleReclaimCoordinator.onForegroundWindowChanged(eventPkg, audioMode)
            }
        }

        val root = rootInActiveWindow ?: event?.source

        // Forward events while CallingServiceRestarter is explicitly running (including
        // call-package takeovers so mid-sequence active-call abort triggers immediately).
        if (CallingServiceRestarter.isRestarting) {
            CallingServiceRestarter.onAccessibilityEvent(eventPkg, root)
            return
        }

        if (root == null) return
        val pkg = (root.packageName ?: event?.packageName)?.toString() ?: ""

        // NEVER interact with Frame's own UI through accessibility automation!
        if (isFramePackage(pkg)) return

        if (notificationAccessArmed) {
            if (System.currentTimeMillis() - notificationArmedTimestamp > 30_000L) {
                disarmNotificationAccess()
            } else if (isTargetSettingsPackage(pkg) && handleNotificationAccessWindow(root)) {
                return
            }
        }

        if (!autoInstallArmed && !autoUninstallArmed) return
        if (System.currentTimeMillis() - armedTimestamp > 90_000L) {
            disarmAutoInstall()
            disarmAutoUninstall()
            return
        }
        if (isTargetInstallerPackage(pkg)) {
            clickInstallButton(root)
        }
    }

    fun handleNotificationAccessWindow(node: AccessibilityNodeInfo): Boolean {
        if (isFramePackage(node.packageName)) return false

        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        // 0. Check for Uninstall confirmation OK button
        if (autoUninstallArmed) {
            val isUninstallOk = (text == "ok" || desc == "ok" || viewId.endsWith(":id/button1") || viewId.endsWith(":id/ok_button"))
            if (isUninstallOk) {
                Log.i(TAG, "auto-uninstall: found OK button (text='$text', id='$viewId'), clicking...")
                if (performClick(node)) {
                    Log.i(TAG, "auto-uninstall clicked confirmation OK on $viewId")
                    disarmAutoUninstall()
                    return true
                }
            }
        }

        // 1. Check for Confirmation Dialog "Allow" / "OK" button
        val isAllowDialogBtn = (text == "allow" || text == "ok" || text == "turn on" ||
                desc == "allow" || desc == "ok" || desc == "turn on" ||
                viewId.endsWith(":id/button1") || viewId.endsWith(":id/ok_button"))
        if (isAllowDialogBtn && performClick(node)) {
            Log.i(TAG, "auto-enabled notification access: confirmed dialog [Allow]")
            disarmNotificationAccess()
            mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 300L)
            return true
        }

        // 2. Check for "Frame" / "Frame Media Controller" row switch
        val isFrameEntry = text.contains("frame") || desc.contains("frame") ||
                text.contains("portalhacks") || desc.contains("portalhacks")
        if (isFrameEntry) {
            val switchNode = findSwitchInRowOrParent(node)
            if (switchNode != null && switchNode.isCheckable && !switchNode.isChecked) {
                if (switchNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Log.i(TAG, "auto-enabled notification access: clicked switch for Frame")
                    return true
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (handleNotificationAccessWindow(child)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    private fun findSwitchInRowOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // Look in siblings/children of the parent
        val parent = node.parent ?: return null
        val found = findCheckable(parent)
        if (found != null) return found
        val grandParent = parent.parent ?: return null
        return findCheckable(grandParent)
    }

    private fun findCheckable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isCheckable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findCheckable(child)
            if (res != null) return res
            child.recycle()
        }
        return null
    }

    private fun performClick(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 3) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    fun clickInstallButton(node: AccessibilityNodeInfo): Boolean {
        if (isFramePackage(node.packageName)) return false

        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        // 0. Check for Uninstall confirmation OK button
        if (autoUninstallArmed) {
            val isUninstallOk = (text == "ok" || desc == "ok" || viewId.endsWith(":id/button1") || viewId.endsWith(":id/ok_button"))
            if (isUninstallOk) {
                Log.i(TAG, "auto-uninstall: found OK button (text='$text', id='$viewId'), clicking...")
                if (performClick(node)) {
                    Log.i(TAG, "auto-uninstall clicked confirmation OK on $viewId")
                    disarmAutoUninstall()
                    return true
                }
            }
        }

        // 1. Check for Unknown Sources Toggle ("Allow from this source")
        val isAllowSourceSwitch = (viewId.contains("switch") || text.contains("allow from this source") || desc.contains("allow from this source")) &&
                node.isCheckable && !node.isChecked
        if (isAllowSourceSwitch) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.i(TAG, "auto-install enabled unknown sources switch")
                mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 300L)
                return true
            }
        }

        // 2. Check for Done / Open button (installation complete)
        val isDoneOrOpen = (
            text == "open" || text == "done" ||
            desc == "open" || desc == "done" ||
            viewId.endsWith(":id/done_button") ||
            viewId.endsWith(":id/launch_button")
        )
        if (isDoneOrOpen) {
            val windowContent = findTextInNode(rootInActiveWindow)
            val hasFailed = windowContent.contains("not installed") ||
                    windowContent.contains("problem parsing") ||
                    windowContent.contains("failed")
            if (hasFailed) {
                Log.e(TAG, "auto-install detected installation failure: $windowContent")
                mainHandler.post {
                    Toast.makeText(this, "⚠️ Update failed: App not installed. Check storage/signature.", Toast.LENGTH_LONG).show()
                }
                disarmAutoInstall()
                return false
            }

            if (performClick(node)) {
                Log.i(TAG, "auto-install clicked completion button: text=$text, id=$viewId")
                disarmAutoInstall()
                // Auto-relaunch Frame into slideshow after install completion
                mainHandler.postDelayed({
                    try {
                        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                        if (launchIntent != null) {
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            startActivity(launchIntent)
                        }
                    } catch (_: Exception) {}
                }, 600L)
                return true
            }
        }

        // 3. Check for Install / Update button
        val isInstallTarget = !hasClickedInstall && (
            text == "install" || text == "update" || text == "install update" ||
            desc == "install" || desc == "update" || desc == "install update" ||
            viewId.endsWith(":id/ok_button") ||
            viewId.endsWith(":id/button1") ||
            viewId.endsWith(":id/install_confirm_button") ||
            viewId.endsWith(":id/package_installer_install_button")
        )
        if (isInstallTarget && performClick(node)) {
            Log.i(TAG, "auto-install clicked install/update button: text=$text, id=$viewId")
            hasClickedInstall = true
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (clickInstallButton(child)) {
                child.recycle()
                return true
            }
            child.recycle()
        }
        return false
    }

    private fun findTextInNode(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val sb = java.lang.StringBuilder()
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) sb.append(t).append(" ")
        val cd = node.contentDescription?.toString()?.trim()
        if (!cd.isNullOrEmpty()) sb.append(cd).append(" ")
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            sb.append(findTextInNode(child)).append(" ")
            child.recycle()
        }
        return sb.toString().lowercase(java.util.Locale.US)
    }

    override fun onInterrupt() = Unit

    fun lockScreen(): Boolean {
        Log.i(TAG, "lockScreen: triggering GLOBAL_ACTION_LOCK_SCREEN")
        return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    }
}
