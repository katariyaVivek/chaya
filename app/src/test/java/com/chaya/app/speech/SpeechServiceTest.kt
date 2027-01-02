package com.chaya.app.speech

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.chaya.app.ChayaApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/**
 * Robolectric lifecycle tests for [SpeechService]: notification channel registration, immediate
 * foreground promotion, [SpeechService.ACTION_STOP], auto-stop when no lanes are working, Android 15
 * [SpeechService.onTimeout], non-reference-counted [android.os.PowerManager.PARTIAL_WAKE_LOCK]
 * acquisition and [SpeechService.onDestroy] release, and API 33+ POST_NOTIFICATIONS gating.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechServiceTest {

    private val app: ChayaApplication
        get() = RuntimeEnvironment.getApplication() as ChayaApplication

    private lateinit var testDispatcher: TestDispatcher
    private lateinit var statesFlow: MutableStateFlow<Map<Long, Making>>
    private lateinit var mockSpeech: SpeechJobs
    private var originalSpeechDelegate: Any? = null

    @Before
    fun setUp() {
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        ShadowPowerManager.reset()

        statesFlow = MutableStateFlow(emptyMap())
        mockSpeech = mockk(relaxed = true)
        every { mockSpeech.states } returns statesFlow

        val field = ChayaApplication::class.java.getDeclaredField("speech\$delegate")
        field.isAccessible = true
        originalSpeechDelegate = field.get(app)
        field.set(app, lazyOf(mockSpeech))
    }

    @After
    fun tearDown() {
        val field = ChayaApplication::class.java.getDeclaredField("speech\$delegate")
        field.isAccessible = true
        field.set(app, originalSpeechDelegate)
        ShadowPowerManager.reset()
        Dispatchers.resetMain()
    }

    private fun notificationManager(): NotificationManager =
        app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    fun `onCreate registers the chaya_subtitles notification channel`() {
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        try {
            val channel = notificationManager().getNotificationChannel(SpeechService.CHANNEL_ID)
            assertNotNull(channel)
            assertEquals("Making subtitles", channel.name.toString())
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertFalse(channel.canShowBadge())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `onStartCommand promotes immediately to foreground, acquires wake lock, and auto-stops when idle`() {
        statesFlow.value = mapOf(1L to Making.Listening(percent = 25))
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            val startResult = service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
            assertEquals("started again if Android closes the app", Service.START_STICKY, startResult)

            val shadowService = shadowOf(service)
            assertEquals(2, shadowService.lastForegroundNotificationId)
            assertNotNull(shadowService.lastForegroundNotification)

            val wakeLock = ShadowPowerManager.getLatestWakeLock()
            assertNotNull(wakeLock)
            assertTrue(wakeLock!!.isHeld)
            assertFalse(shadowOf(wakeLock).isReferenceCounted)

            // Re-entering onStartCommand while already holding wake lock reuses it
            service.onStartCommand(Intent(app, SpeechService::class.java), 0, 2)
            assertSame(wakeLock, ShadowPowerManager.getLatestWakeLock())

            testDispatcher.scheduler.runCurrent()
            assertFalse(shadowService.isStoppedBySelf)
            assertFalse(shadowService.isForegroundStopped)

            // Transitioning to no working lanes stops foreground and calls stopSelf()
            statesFlow.value = mapOf(1L to Making.Idle)
            testDispatcher.scheduler.runCurrent()
            assertTrue(shadowService.isForegroundStopped)
            assertTrue(shadowService.isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `onStartCommand with ACTION_STOP calls stopAll on speech jobs`() {
        statesFlow.value = mapOf(1L to Making.Listening(percent = 50))
        every { mockSpeech.stopAll() } answers {
            statesFlow.value = mapOf(1L to Making.Idle)
        }
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            val stopIntent = Intent(app, SpeechService::class.java).setAction(SpeechService.ACTION_STOP)
            service.onStartCommand(stopIntent, 0, 1)
            verify(exactly = 1) { mockSpeech.stopAll() }

            testDispatcher.scheduler.runCurrent()
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `onTimeout pauses all speech jobs, to be carried on with, leaves foreground, and stops self`() {
        statesFlow.value = mapOf(1L to Making.Listening(percent = 60))
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
            testDispatcher.scheduler.runCurrent()

            service.onTimeout(1, 0)
            verify(exactly = 1) { mockSpeech.pauseAll() }
            verify(exactly = 0) { mockSpeech.stopAll() }
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `started again by Android, it carries on with what was being made before it looks whether to stop`() {
        SpeechWanted.from(app).keep(Wanted(1, Engine.OnPhone(SpeechModel.NANO), 60_000))
        every { mockSpeech.resume(any()) } answers { statesFlow.value = mapOf(1L to Making.Listening(percent = 30)) }
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(null, 0, 1)
            assertNotNull("in front at once", shadowOf(service).lastForegroundNotification)
            val until = System.currentTimeMillis() + 10_000
            while (statesFlow.value.isEmpty() && System.currentTimeMillis() < until) {
                testDispatcher.scheduler.runCurrent()
                assertFalse("it doesn't stop before it has asked", shadowOf(service).isStoppedBySelf)
                Thread.sleep(5)
            }
            testDispatcher.scheduler.runCurrent()
            verify(exactly = 1) { mockSpeech.resume(any()) }
            assertFalse(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
            SpeechWanted.from(app).forget(1)
        }
    }

    @Test
    fun `onDestroy releases wake lock and cancels state collection`() {
        statesFlow.value = mapOf(1L to Making.Listening(percent = 10))
        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull(wakeLock)
        assertTrue(wakeLock!!.isHeld)

        controller.destroy()
        assertFalse(wakeLock.isHeld)

        // After onDestroy, emitting an idle state does not stop the already-destroyed service
        statesFlow.value = emptyMap()
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `safeNotify and finished do not post notifications on API 35 when POST_NOTIFICATIONS is denied`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        statesFlow.value = mapOf(1L to Making.Listening(percent = 40))

        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
            testDispatcher.scheduler.runCurrent()

            // Emit a progress update; safeNotify must skip notify() while POST_NOTIFICATIONS is denied.
            statesFlow.value = mapOf(1L to Making.Listening(percent = 85))
            testDispatcher.scheduler.runCurrent()

            val nm = shadowOf(notificationManager())
            val currentText = nm.getNotification(2)
                ?.extras
                ?.getCharSequence(NotificationCompat.EXTRA_TEXT)
                ?.toString()
            assertFalse("safeNotify should not update notification when permission is denied", currentText?.contains("85%") == true)

            SpeechService.finished(app, 7L, "Denied Video", Making.Idle)
            assertNull(nm.getNotification(3007))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `safeNotify and finished post notifications on API 35 when POST_NOTIFICATIONS is granted`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        statesFlow.value = mapOf(1L to Making.Listening(percent = 40))

        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
            testDispatcher.scheduler.runCurrent()

            statesFlow.value = mapOf(1L to Making.Listening(percent = 75))
            testDispatcher.scheduler.runCurrent()

            val nm = shadowOf(notificationManager())
            val progressNotification = nm.getNotification(2)
            assertNotNull(progressNotification)
            assertTrue(
                progressNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)
                    .toString()
                    .contains("75%"),
            )

            SpeechService.finished(app, 7L, "Finished Video", Making.Idle)
            val doneNotification = nm.getNotification(3007)
            assertNotNull(doneNotification)
            assertEquals(
                "Finished Video",
                doneNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString(),
            )
            assertEquals(
                "Subtitles made",
                doneNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString(),
            )

            SpeechService.finished(app, 8L, "Broken Video", Making.Failed("No sound track"))
            val failedNotification = nm.getNotification(3008)
            assertNotNull(failedNotification)
            assertEquals(
                "Broken Video",
                failedNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString(),
            )
            assertEquals(
                "No sound track",
                failedNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString(),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [28])
    fun `safeNotify and finished post notifications on API 28 without POST_NOTIFICATIONS permission`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        statesFlow.value = mapOf(1L to Making.Listening(percent = 15))

        val controller = Robolectric.buildService(SpeechService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, SpeechService::class.java), 0, 1)
            testDispatcher.scheduler.runCurrent()

            statesFlow.value = mapOf(1L to Making.Listening(percent = 33))
            testDispatcher.scheduler.runCurrent()

            val nm = shadowOf(notificationManager())
            val progressNotification = nm.getNotification(2)
            assertNotNull(progressNotification)
            assertTrue(
                progressNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)
                    .toString()
                    .contains("33%"),
            )

            SpeechService.finished(app, 9L, "API 28 Video", Making.Idle)
            val doneNotification = nm.getNotification(3009)
            assertNotNull(doneNotification)
            assertEquals(
                "API 28 Video",
                doneNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString(),
            )
            assertEquals(
                "Subtitles made",
                doneNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString(),
            )
        } finally {
            controller.destroy()
        }
    }
}
