package com.portalhacks.frame

import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class MediaReceiversTest {

    @Test
    fun `ALL_RECEIVERS includes music_assistant_app`() {
        val maApp = MediaReceivers.ALL_RECEIVERS.firstOrNull { it.id == "music_assistant_app" }
        assertNotNull(maApp)
        assertTrue(maApp!!.packageNames.contains("io.music_assistant.client"))
    }

    @Test
    fun `getInstalledPackage resolves music_assistant_app when installed`() {
        val ctx = RuntimeEnvironment.getApplication()
        val pm = Shadows.shadowOf(ctx.packageManager)
        pm.installPackage(PackageInfo().apply { packageName = "io.music_assistant.client" })

        val maApp = MediaReceivers.ALL_RECEIVERS.first { it.id == "music_assistant_app" }

        assertEquals("io.music_assistant.client", MediaReceivers.getInstalledPackage(ctx, maApp))
        assertTrue(MediaReceivers.isInstalled(ctx, maApp))
    }
}
