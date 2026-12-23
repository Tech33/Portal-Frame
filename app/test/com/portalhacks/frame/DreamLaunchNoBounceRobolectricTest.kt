package com.portalhacks.frame

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class DreamLaunchNoBounceRobolectricTest {

    @Before
    fun setUp() {
        ScreenControl.markAwake()
        IdleReclaimCoordinator.resetReclaimState()
    }

    private fun buildAttachedSlideshowActivity(): SlideshowComposeActivity {
        val ctx = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(SlideshowComposeActivity::class.java).get()
        // Provide mApplication so startActivity() routes through Robolectric's ShadowApplication.
        val appField = Activity::class.java.getDeclaredField("mApplication")
        appField.isAccessible = true
        appField.set(activity, ctx)
        val instrField = Activity::class.java.getDeclaredField("mInstrumentation")
        instrField.isAccessible = true
        instrField.set(activity, android.app.Instrumentation())
        return activity
    }

    @Test
    fun `frameDreamLaunchIntent_includesSingleTopToReuseExistingActivity`() {
        val ctx = RuntimeEnvironment.getApplication()
        val intent = FrameDreamService.buildLaunchIntent(ctx)

        assertEquals(SlideshowComposeActivity::class.java.name, intent.component?.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0)
    }

    @Test
    fun `idleReclaimIntent_usesSingleTopAndReorderToFront`() {
        val ctx = RuntimeEnvironment.getApplication()
        val intent = IdleReclaimCoordinator.buildReclaimIntent(ctx)

        assertEquals(SlideshowComposeActivity::class.java.name, intent.component?.className)
        assertEquals(ConfigReceiver.ACTION_WAKE, intent.action)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test
    fun `manifest_declaresSlideshowComposeActivityAsSingleTop`() {
        val manifestFile = sequenceOf(
            File("AndroidManifest.xml"),
            File("app/AndroidManifest.xml"),
        ).firstOrNull { it.exists() }
            ?: error("Could not locate app/AndroidManifest.xml from ${File(".").absolutePath}")

        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile)

        val activities = doc.getElementsByTagName("activity")
        var launchMode: String? = null
        val androidNs = "http://schemas.android.com/apk/res/android"
        for (i in 0 until activities.length) {
            val el = activities.item(i) as org.w3c.dom.Element
            val name = el.getAttributeNS(androidNs, "name")
            if (name == ".SlideshowComposeActivity" || name == SlideshowComposeActivity::class.java.name) {
                launchMode = el.getAttributeNS(androidNs, "launchMode")
                break
            }
        }
        assertEquals("singleTop", launchMode)
    }

    @Test
    fun `onDestroyWithoutExplicitExit_doesNotBounceToHomeLauncher`() {
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val activity = buildAttachedSlideshowActivity()
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        val onDestroy = SlideshowComposeActivity::class.java.getDeclaredMethod("onDestroy")
        onDestroy.isAccessible = true
        onDestroy.invoke(activity)

        val started = shadowApp.nextStartedActivity
        assertNull(
            "onDestroy() must never launch CATEGORY_HOME / bounce back to launcher; saw $started",
            started
        )
        assertFalse(activity.isFinishing)

        val cleanedField = SlideshowComposeActivity::class.java.getDeclaredField("isCleanedUp")
        cleanedField.isAccessible = true
        assertTrue("onDestroy() must still run cleanupActivityResources()", cleanedField.getBoolean(activity))
    }

    @Test
    fun `exitToHome_isIdempotentAndMarksExiting`() {
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val activity = buildAttachedSlideshowActivity()
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        activity.exitToHome()
        val exitingField = SlideshowComposeActivity::class.java.getDeclaredField("isExiting")
        exitingField.isAccessible = true
        assertTrue(exitingField.getBoolean(activity))

        val cleanedField = SlideshowComposeActivity::class.java.getDeclaredField("isCleanedUp")
        cleanedField.isAccessible = true
        assertTrue(cleanedField.getBoolean(activity))

        // Second call and subsequent onDestroy must be safe no-ops without launching extra intents
        activity.exitToHome()
        val onDestroy = SlideshowComposeActivity::class.java.getDeclaredMethod("onDestroy")
        onDestroy.isAccessible = true
        onDestroy.invoke(activity)
        assertNull(shadowApp.nextStartedActivity)
    }

    @Test
    fun `frameDreamService_suppressesLaunchWhenPostCallIdleDelayIsNever`() {
        val ctx = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(ctx)
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, IdleReclaimCoordinator.POST_CALL_IDLE_NEVER_MS)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        val service = Robolectric.buildService(FrameDreamService::class.java).create().get()
        service.onDreamingStarted()

        assertNull(
            "FrameDreamService must not launch SlideshowComposeActivity when post-call idle delay is Never",
            shadowApp.nextStartedActivity
        )
    }

    @Test
    fun `frameDreamService_suppressesLaunchWhenCallIsActive`() {
        val ctx = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(ctx)
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 45_000L)
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        audioManager.mode = android.media.AudioManager.MODE_IN_CALL
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        try {
            val service = Robolectric.buildService(FrameDreamService::class.java).create().get()
            service.onDreamingStarted()

            assertNull(
                "FrameDreamService must not launch SlideshowComposeActivity during an active call",
                shadowApp.nextStartedActivity
            )
        } finally {
            audioManager.mode = android.media.AudioManager.MODE_NORMAL
        }
    }

    @Test
    fun `frameDreamService_suppressesLaunchBeforePostCallIdleDelayElapses`() {
        val ctx = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(ctx)
        val now = System.currentTimeMillis()
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 120_000L)
        IdleReclaimCoordinator.onSlideshowPaused(now - 30_000L)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        val service = Robolectric.buildService(FrameDreamService::class.java).create().get()
        service.onDreamingStarted()

        assertNull(
            "FrameDreamService must defer launching SlideshowComposeActivity until configured idle delay elapses",
            shadowApp.nextStartedActivity
        )
    }

    @Test
    fun `frameDreamService_launchesAfterPostCallIdleDelayElapses`() {
        val ctx = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(ctx)
        val now = System.currentTimeMillis()
        IdleReclaimCoordinator.writePostCallIdleDelayMs(ctx, 45_000L)
        IdleReclaimCoordinator.onSlideshowPaused(now - 60_000L)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        val service = Robolectric.buildService(FrameDreamService::class.java).create().get()
        service.onDreamingStarted()

        val started = shadowApp.nextStartedActivity
        assertNotNull("FrameDreamService should launch SlideshowComposeActivity after idle delay elapses", started)
        assertEquals(SlideshowComposeActivity::class.java.name, started?.component?.className)
    }
}
