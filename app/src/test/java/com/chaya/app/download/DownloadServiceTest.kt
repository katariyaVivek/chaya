package com.chaya.app.download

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
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Robolectric lifecycle tests for [DownloadService]: notification channel registration,
 * [DownloadNotification.ACTION_CANCEL] and [DownloadNotification.ACTION_PAUSE] routing, immediate
 * foreground promotion (idle, active, waiting), single observer reuse, collector transitions and
 * auto-stop, offline waiting timeout scheduling and cancellation, completion notification dispatch,
 * API 28/35 POST_NOTIFICATIONS gating, [DownloadService.onBind], and [DownloadService.onDestroy]
 * cleanup.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadServiceTest {

    private val app: ChayaApplication
        get() = RuntimeEnvironment.getApplication() as ChayaApplication

    private lateinit var testDispatcher: TestDispatcher
    private lateinit var downloadsFlow: MutableStateFlow<List<DownloadTask>>
    private lateinit var mockDownloadManager: DownloadManager
    private lateinit var originalDownloadManager: DownloadManager
    private lateinit var originalCompletionNotices: CompletionNotices
    private val activeControllers = mutableListOf<ServiceController<DownloadService>>()

    @Before
    fun setUp() {
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)

        downloadsFlow = MutableStateFlow(emptyList())
        mockDownloadManager = mockk(relaxed = true)
        every { mockDownloadManager.downloads } returns downloadsFlow

        val dmField = ChayaApplication::class.java.getDeclaredField("downloadManager")
        dmField.isAccessible = true
        originalDownloadManager = dmField.get(app) as DownloadManager
        dmField.set(app, mockDownloadManager)

        val noticesField = ChayaApplication::class.java.getDeclaredField("completionNotices")
        noticesField.isAccessible = true
        originalCompletionNotices = noticesField.get(app) as CompletionNotices
        noticesField.set(app, CompletionNotices(appStartedAt = System.currentTimeMillis()))
    }

    @After
    fun tearDown() {
        activeControllers.toList().forEach { controller ->
            runCatching { controller.destroy() }
        }
        activeControllers.clear()

        val dmField = ChayaApplication::class.java.getDeclaredField("downloadManager")
        dmField.isAccessible = true
        dmField.set(app, originalDownloadManager)

        val noticesField = ChayaApplication::class.java.getDeclaredField("completionNotices")
        noticesField.isAccessible = true
        noticesField.set(app, originalCompletionNotices)

        DownloadService.offlineGraceMillis = DownloadService.OFFLINE_GRACE_WINDOW_MILLIS
        Dispatchers.resetMain()
    }

    private fun notificationManager(): NotificationManager =
        app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createController(): ServiceController<DownloadService> =
        Robolectric.buildService(DownloadService::class.java).create().also {
            activeControllers += it
        }

    private fun destroyController(controller: ServiceController<DownloadService>) {
        activeControllers.remove(controller)
        controller.destroy()
    }

    private fun sampleTask(
        id: Long = 1L,
        state: DownloadState = DownloadState.DOWNLOADING,
        title: String? = "Sample Video",
        fileName: String = "sample.mp4",
        downloadedBytes: Long = 512L * 1024L,
        totalBytes: Long? = 1024L * 1024L,
        updatedAt: Long = System.currentTimeMillis(),
    ): DownloadTask = DownloadTask(
        id = id,
        url = "https://example.com/$fileName",
        pageUrl = "https://example.com",
        fileName = fileName,
        mimeType = "video/mp4",
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        state = state,
        updatedAt = updatedAt,
        title = title,
    )

    @Test
    fun `onCreate registers the chaya_downloads notification channel`() {
        createController()
        val channel = notificationManager().getNotificationChannel(DownloadNotification.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals("Downloads", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())
    }

    @Test
    fun `onStartCommand routes ACTION_CANCEL with EXTRA_DOWNLOAD_ID and -1L fallback`() {
        val service = createController().get()

        val withId = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_CANCEL)
            .putExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, 42L)
        service.onStartCommand(withId, 0, 1)
        verify(exactly = 1) { mockDownloadManager.cancelDownload(42L) }

        val withoutId = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_CANCEL)
        service.onStartCommand(withoutId, 0, 2)
        verify(exactly = 1) { mockDownloadManager.cancelDownload(-1L) }
    }

    @Test
    fun `onStartCommand routes ACTION_PAUSE with EXTRA_DOWNLOAD_ID and -1L fallback`() {
        val service = createController().get()

        val withId = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_PAUSE)
            .putExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, 77L)
        service.onStartCommand(withId, 0, 1)
        verify(exactly = 1) { mockDownloadManager.pauseDownload(77L) }

        val withoutId = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_PAUSE)
        service.onStartCommand(withoutId, 0, 2)
        verify(exactly = 1) { mockDownloadManager.pauseDownload(-1L) }
    }

    @Test
    fun `onStartCommand returns START_NOT_STICKY and promotes immediately then stops foreground when idle`() {
        downloadsFlow.value = emptyList()
        val service = createController().get()

        val startResult = service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        assertEquals(Service.START_NOT_STICKY, startResult)

        val shadowService = shadowOf(service)
        assertEquals(DownloadNotification.NOTIFICATION_ID, shadowService.lastForegroundNotificationId)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(1, shadowService.stopSelfId)
    }

    @Test
    fun `onStartCommand promotes immediately with progress notification for active and waiting tasks`() {
        val activeTask = sampleTask(id = 10L, state = DownloadState.DOWNLOADING, title = "Active Clip")
        downloadsFlow.value = listOf(activeTask)
        val activeController = createController()
        val activeService = activeController.get()

        val activeResult = activeService.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        assertEquals(Service.START_NOT_STICKY, activeResult)

        val activeShadow = shadowOf(activeService)
        assertEquals(DownloadNotification.NOTIFICATION_ID, activeShadow.lastForegroundNotificationId)
        val activeNotification = activeShadow.lastForegroundNotification
        assertNotNull(activeNotification)
        assertEquals(
            "Active Clip",
            activeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            DownloadNotification.progressText(activeTask),
            activeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
        )
        destroyController(activeController)

        val waitingTask = sampleTask(id = 11L, state = DownloadState.WAITING_FOR_NETWORK, title = "Waiting Clip")
        downloadsFlow.value = listOf(waitingTask)
        val waitingService = createController().get()

        val waitingResult = waitingService.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        assertEquals(Service.START_NOT_STICKY, waitingResult)

        val waitingShadow = shadowOf(waitingService)
        assertEquals(DownloadNotification.NOTIFICATION_ID, waitingShadow.lastForegroundNotificationId)
        val waitingNotification = waitingShadow.lastForegroundNotification
        assertNotNull(waitingNotification)
        assertEquals(
            "Waiting Clip",
            waitingNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            "Waiting for connection",
            waitingNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
        )
    }

    @Test
    fun `repeated onStartCommand reuses single observerJob without duplicating completion notifications`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val task = sampleTask(id = 20L, state = DownloadState.DOWNLOADING, title = "Single Observer Clip")
        downloadsFlow.value = listOf(task)
        val service = createController().get()

        val observerField = DownloadService::class.java.getDeclaredField("observerJob")
        observerField.isAccessible = true

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        val firstObserverJob = observerField.get(service)
        assertNotNull(firstObserverJob)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 2)
        val secondObserverJob = observerField.get(service)
        assertSame(firstObserverJob, secondObserverJob)

        testDispatcher.scheduler.runCurrent()

        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()

        val nm = shadowOf(notificationManager())
        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + task.id).toInt()
        assertNotNull(nm.getNotification(expectedId))

        // Clear posted notifications and re-emit the same completed task; must not repost.
        notificationManager().cancelAll()
        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED, downloadedBytes = 1024L * 1024L))
        testDispatcher.scheduler.runCurrent()
        assertNull(nm.getNotification(expectedId))
    }

    @Test
    fun `transitioning from active to idle stops foreground and calls stopSelf`() {
        val task = sampleTask(id = 30L, state = DownloadState.DOWNLOADING)
        downloadsFlow.value = listOf(task)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowService.isForegroundStopped)
        assertFalse(shadowService.isStoppedBySelf)

        downloadsFlow.value = listOf(task.copy(state = DownloadState.PAUSED))
        testDispatcher.scheduler.runCurrent()
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)
    }

    @Test
    fun `transitioning from waiting to idle stops foreground, calls stopSelf, and cancels waitingTimeoutJob`() {
        DownloadService.offlineGraceMillis = 5_000L
        val waitingTask = sampleTask(id = 31L, state = DownloadState.WAITING_FOR_NETWORK)
        downloadsFlow.value = listOf(waitingTask)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowService.isForegroundStopped)
        assertFalse(shadowService.isStoppedBySelf)

        downloadsFlow.value = emptyList()
        testDispatcher.scheduler.runCurrent()
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)

        testDispatcher.scheduler.advanceTimeBy(DownloadService.offlineGraceMillis + 1_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }
    }

    @Test
    fun `waiting task schedules waitingTimeoutJob and calls pauseWaitingTasks after offlineGraceMillis`() {
        DownloadService.offlineGraceMillis = 10_000L
        val waitingTask = sampleTask(id = 40L, state = DownloadState.WAITING_FOR_NETWORK, title = "Offline Clip")
        downloadsFlow.value = listOf(waitingTask)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        testDispatcher.scheduler.advanceTimeBy(9_999L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }

        testDispatcher.scheduler.advanceTimeBy(1L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 1) { mockDownloadManager.pauseWaitingTasks() }
    }

    @Test
    fun `resuming an active task before grace window expiry cancels waitingTimeoutJob`() {
        DownloadService.offlineGraceMillis = 10_000L
        val waitingTask = sampleTask(id = 41L, state = DownloadState.WAITING_FOR_NETWORK, title = "Resumed Clip")
        downloadsFlow.value = listOf(waitingTask)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        testDispatcher.scheduler.advanceTimeBy(5_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }

        downloadsFlow.value = listOf(waitingTask.copy(state = DownloadState.DOWNLOADING))
        testDispatcher.scheduler.runCurrent()

        testDispatcher.scheduler.advanceTimeBy(10_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }
    }

    @Test
    fun `a download that finished before the service started is still announced, once`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val finished = sampleTask(id = 45L, state = DownloadState.COMPLETED, title = "Small File")
        downloadsFlow.value = listOf(finished)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        val nm = shadowOf(notificationManager())
        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + finished.id).toInt()
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNotNull(nm.getNotification(expectedId))

        notificationManager().cancelAll()
        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 2)
        testDispatcher.scheduler.runCurrent()
        assertNull(nm.getNotification(expectedId))
    }

    @Test
    fun `onBind returns null`() {
        val service = createController().get()
        assertNull(service.onBind(Intent(app, DownloadService::class.java)))
    }

    @Test
    fun `onDestroy cancels waitingTimeoutJob and scope so later emissions have no effect`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DownloadService.offlineGraceMillis = 5_000L
        val waitingTask = sampleTask(id = 50L, state = DownloadState.WAITING_FOR_NETWORK, title = "Destroyed Clip")
        downloadsFlow.value = listOf(waitingTask)

        val controller = createController()
        val service = controller.get()
        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        destroyController(controller)

        // Emit completed and idle states after destroy, and advance past grace window.
        downloadsFlow.value = listOf(waitingTask.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()
        downloadsFlow.value = emptyList()
        testDispatcher.scheduler.advanceTimeBy(DownloadService.offlineGraceMillis + 1_000L)
        testDispatcher.scheduler.runCurrent()

        assertFalse(shadowOf(service).isStoppedBySelf)
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }
        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + waitingTask.id).toInt()
        assertNull(shadowOf(notificationManager()).getNotification(expectedId))
    }

    @Test
    fun `completing a tracked task posts completion notification once on API 35 when POST_NOTIFICATIONS is granted`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val task = sampleTask(id = 60L, state = DownloadState.DOWNLOADING, title = "Finished Video")
        downloadsFlow.value = listOf(task)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()

        val nm = shadowOf(notificationManager())
        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + task.id).toInt()
        val completeNotification = nm.getNotification(expectedId)
        assertNotNull(completeNotification)
        assertEquals(
            "Finished Video",
            completeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            "Download complete",
            completeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
        )

        // Re-emitting the already-announced completed task must not post again.
        notificationManager().cancelAll()
        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED, filePath = "/tmp/sample.mp4"))
        testDispatcher.scheduler.runCurrent()
        assertNull(nm.getNotification(expectedId))
    }

    @Test
    fun `safeNotify skips completion notification on API 35 when POST_NOTIFICATIONS is denied`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val task = sampleTask(id = 61L, state = DownloadState.DOWNLOADING, title = "Denied Video")
        downloadsFlow.value = listOf(task)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()

        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + task.id).toInt()
        assertNull(shadowOf(notificationManager()).getNotification(expectedId))
    }

    @Test
    @Config(sdk = [28])
    fun `safeNotify posts completion notification on API 28 when POST_NOTIFICATIONS is denied`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val task = sampleTask(id = 62L, state = DownloadState.DOWNLOADING, title = "API 28 Video")
        downloadsFlow.value = listOf(task)
        val service = createController().get()

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()

        val nm = shadowOf(notificationManager())
        val expectedId = (DownloadNotification.COMPLETE_ID_BASE + task.id).toInt()
        val completeNotification = nm.getNotification(expectedId)
        assertNotNull(completeNotification)
        assertEquals(
            "API 28 Video",
            completeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            "Download complete",
            completeNotification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
        )
    }

    @Test
    fun `late ACTION_PAUSE when observerJob is already active and no task is underway stops foreground and calls stopSelf with lastStartId`() {
        val task = sampleTask(id = 70L, state = DownloadState.DOWNLOADING)
        downloadsFlow.value = listOf(task)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowService.isForegroundStopped)

        // Task completes, observer stops service (startId = 1), then user taps Pause on stale notification (startId = 2).
        downloadsFlow.value = listOf(task.copy(state = DownloadState.COMPLETED))
        testDispatcher.scheduler.runCurrent()

        val stalePause = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_PAUSE)
            .putExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, task.id)
        service.onStartCommand(stalePause, 0, 2)

        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(2, shadowService.stopSelfId)
    }

    @Test
    fun `late ACTION_CANCEL when observerJob is already active and no task is underway stops foreground and calls stopSelf with lastStartId`() {
        val task = sampleTask(id = 71L, state = DownloadState.DOWNLOADING)
        downloadsFlow.value = listOf(task)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()

        downloadsFlow.value = emptyList()
        testDispatcher.scheduler.runCurrent()

        val staleCancel = Intent(app, DownloadService::class.java)
            .setAction(DownloadNotification.ACTION_CANCEL)
            .putExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, task.id)
        service.onStartCommand(staleCancel, 0, 3)

        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(3, shadowService.stopSelfId)
    }

    @Test
    fun `bare start intent when observerJob is already active and no task is underway stops foreground and cancels waitingTimeoutJob`() {
        DownloadService.offlineGraceMillis = 5_000L
        val waitingTask = sampleTask(id = 72L, state = DownloadState.WAITING_FOR_NETWORK)
        downloadsFlow.value = listOf(waitingTask)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 1)
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowService.isForegroundStopped)

        // Task becomes paused (no longer underway) and a bare start intent arrives before observer runs.
        downloadsFlow.value = listOf(waitingTask.copy(state = DownloadState.PAUSED))
        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 4)

        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(4, shadowService.stopSelfId)

        testDispatcher.scheduler.advanceTimeBy(DownloadService.offlineGraceMillis + 1_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { mockDownloadManager.pauseWaitingTasks() }
    }

    @Test
    fun `observerJob stops with lastStartId rather than bare stopSelf so a newer startId is not cancelled`() {
        val task = sampleTask(id = 73L, state = DownloadState.DOWNLOADING)
        downloadsFlow.value = listOf(task)
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 5)
        testDispatcher.scheduler.runCurrent()
        assertFalse(shadowService.isStoppedBySelf)

        downloadsFlow.value = emptyList()
        testDispatcher.scheduler.runCurrent()

        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(5, shadowService.stopSelfId)

        // A newer onStartCommand arrives with startId = 6 and an active task: the earlier stopSelf(5) does not match 6,
        // and the service promotes to the new active task's notification.
        val nextTask = sampleTask(id = 74L, state = DownloadState.DOWNLOADING, title = "Next Video")
        downloadsFlow.value = listOf(nextTask)
        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 6)
        testDispatcher.scheduler.runCurrent()

        assertEquals(5, shadowService.stopSelfId)
        assertFalse(shadowService.isForegroundStopped)
        assertEquals(
            "Next Video",
            shadowService.lastForegroundNotification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
        )
    }

    @Test
    fun `fresh onStartCommand when idle promotes immediately then stops foreground with startId`() {
        downloadsFlow.value = emptyList()
        val service = createController().get()
        val shadowService = shadowOf(service)

        service.onStartCommand(Intent(app, DownloadService::class.java), 0, 9)

        assertEquals(DownloadNotification.NOTIFICATION_ID, shadowService.lastForegroundNotificationId)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(9, shadowService.stopSelfId)
    }
}
