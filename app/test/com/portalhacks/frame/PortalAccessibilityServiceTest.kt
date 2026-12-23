package com.portalhacks.frame

import android.accessibilityservice.AccessibilityServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalAccessibilityServiceTest {

    @Test
    fun testIsFramePackage_identifiesFrameAndVariants() {
        assertTrue(PortalAccessibilityService.isFramePackage("com.portalhacks.frame"))
        assertTrue(PortalAccessibilityService.isFramePackage("com.portalhacks.frame.debug"))
        assertTrue(PortalAccessibilityService.isFramePackage("COM.PORTALHACKS.FRAME"))
        assertTrue(PortalAccessibilityService.isFramePackage("some.portalhacks.other"))

        assertFalse(PortalAccessibilityService.isFramePackage("com.android.packageinstaller"))
        assertFalse(PortalAccessibilityService.isFramePackage("com.google.android.packageinstaller"))
        assertFalse(PortalAccessibilityService.isFramePackage("com.android.settings"))
        assertFalse(PortalAccessibilityService.isFramePackage(null))
        assertFalse(PortalAccessibilityService.isFramePackage(""))
    }

    @Test
    fun testIsTargetInstallerPackage_acceptsInstallersAndBlocksFrame() {
        // Must reject Frame packages even if somehow named installer
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage("com.portalhacks.frame"))
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage("com.portalhacks.frame.installer"))

        // Standard Android package installers
        assertTrue(PortalAccessibilityService.isTargetInstallerPackage("com.android.packageinstaller"))
        assertTrue(PortalAccessibilityService.isTargetInstallerPackage("com.google.android.packageinstaller"))
        assertTrue(PortalAccessibilityService.isTargetInstallerPackage("com.google.android.packageinstaller.v2"))

        // Settings (for unknown app sources toggle)
        assertTrue(PortalAccessibilityService.isTargetInstallerPackage("com.android.settings"))
        assertTrue(PortalAccessibilityService.isTargetInstallerPackage("com.google.android.settings"))

        // Unrelated apps must be rejected
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage("com.spotify.music"))
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage("com.google.android.youtube"))
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage(null))
        assertFalse(PortalAccessibilityService.isTargetInstallerPackage(""))
    }

    @Test
    fun testIsTargetSettingsPackage_acceptsSettingsAndBlocksFrame() {
        assertFalse(PortalAccessibilityService.isTargetSettingsPackage("com.portalhacks.frame"))
        assertFalse(PortalAccessibilityService.isTargetSettingsPackage("com.portalhacks.frame.settings"))

        assertTrue(PortalAccessibilityService.isTargetSettingsPackage("com.android.settings"))
        assertTrue(PortalAccessibilityService.isTargetSettingsPackage("com.google.android.settings"))

        assertFalse(PortalAccessibilityService.isTargetSettingsPackage("com.android.packageinstaller"))
        assertFalse(PortalAccessibilityService.isTargetSettingsPackage(null))
        assertFalse(PortalAccessibilityService.isTargetSettingsPackage(""))
    }

    @Test
    fun testApplyReportViewIdsFlag_addsFlagAndPreservesExistingFlags() {
        val existingFlags = AccessibilityServiceInfo.DEFAULT or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        val info = AccessibilityServiceInfo().apply { flags = existingFlags }

        val updated = PortalAccessibilityService.applyReportViewIdsFlag(info)

        val expected = existingFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        assertEquals(expected, updated?.flags)
        assertTrue((updated!!.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
        assertTrue((updated.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0)
        assertTrue((updated.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS) != 0)
    }

    @Test
    fun testApplyReportViewIdsFlag_handlesNullInfo() {
        assertNull(PortalAccessibilityService.applyReportViewIdsFlag(null))
    }
}
