package com.chaya.app.ui.player

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.chaya.app.ChayaApplication
import com.chaya.app.MainActivity
import com.chaya.app.OpenedDownloads
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackServiceTest {

    private lateinit var app: ChayaApplication
    private lateinit var fakeClockMs: () -> Long
    private var nowElapsedMs: Long = 10_000L
    private var nowWallMs: Long = 1_700_000_000_000L
    private lateinit var fakeScheduler: FakeScheduler

    private class FakeScheduler : PlaybackSleepTimer.Scheduler {
        data class Entry(val delayMs: Long, val task: Runnable, var cancelled: Boolean = false)

        val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, task: Runnable): PlaybackSleepTimer.Handle {
            val entry = Entry(delayMs, task)
            entries += entry
            return PlaybackSleepTimer.Handle { entry.cancelled = true }
        }

        fun runNextPending(): Boolean {
            val next = entries.firstOrNull { !it.cancelled } ?: return false
            entries.remove(next)
            next.task.run()
            return true
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as ChayaApplication
        nowElapsedMs = 10_000L
        nowWallMs = 1_700_000_000_000L
        fakeClockMs = { nowElapsedMs }
        fakeScheduler = FakeScheduler()
        PlaybackService.testClock = fakeClockMs
        PlaybackService.testWallClock = { nowWallMs }
        PlaybackService.testScheduler = fakeScheduler
        PlaybackService.testPlayerFactory = null
    }

    @After
    fun tearDown() {
        PlaybackService.testClock = null
        PlaybackService.testWallClock = null
        PlaybackService.testScheduler = null
        PlaybackService.testPlayerFactory = null
    }

    private fun ownControllerInfo(): MediaSession.ControllerInfo =
        mockk<MediaSession.ControllerInfo>(relaxed = true) {
            every { packageName } returns app.packageName
            every { uid } returns Process.myUid()
            every { connectionHints } returns Bundle.EMPTY
        }

    private fun externalControllerInfo(
        pkg: String = "com.evil.other",
        trusted: Boolean = true,
    ): MediaSession.ControllerInfo =
        mockk<MediaSession.ControllerInfo>(relaxed = true) {
            every { packageName } returns pkg
            every { isTrusted } returns trusted
            every { uid } returns Process.myUid() + 99
            every { connectionHints } returns Bundle.EMPTY
        }

    private fun addSampleDownload(name: String = "Lecture.mp4"): Pair<Long, File> {
        val file = File(app.cacheDir, "playback-test-$name").apply { writeBytes(ByteArray(32)) }
        val taskId = runBlocking {
            app.downloadManager.addOwnVideo(
                uri = file.toURI().toString(),
                name = name,
                mimeType = "video/mp4",
                sizeBytes = file.length(),
            )
        }
        return taskId to file
    }

    private fun fakeExoPlayer(block: ExoPlayer.() -> Unit = {}): ExoPlayer =
        mockk<ExoPlayer>(relaxed = true) {
            every { applicationLooper } returns Looper.getMainLooper()
            every { canAdvertiseSession() } returns true
            every { availableCommands } returns Player.Commands.EMPTY
            every { currentTimeline } returns androidx.media3.common.Timeline.EMPTY
            every { playbackParameters } returns androidx.media3.common.PlaybackParameters.DEFAULT
            every { audioAttributes } returns androidx.media3.common.AudioAttributes.DEFAULT
            every { videoSize } returns androidx.media3.common.VideoSize.UNKNOWN
            every { currentTracks } returns androidx.media3.common.Tracks.EMPTY
            every { trackSelectionParameters } returns androidx.media3.common.TrackSelectionParameters.Builder(app).build()
            every { currentCues } returns androidx.media3.common.text.CueGroup.EMPTY_TIME_ZERO
            every { deviceInfo } returns androidx.media3.common.DeviceInfo.UNKNOWN
            every { mediaMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
            every { playlistMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
            every { playbackState } returns Player.STATE_IDLE
            every { playWhenReady } returns false
            every { repeatMode } returns Player.REPEAT_MODE_OFF
            block()
        }

    private fun withPlaybackService(block: (PlaybackService) -> Unit) {
        val controller = Robolectric.buildService(PlaybackService::class.java)
        try {
            val service = controller.create().get()
            block(service)
        } finally {
            controller.destroy()
            idleMain()
        }
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `buildExoPlayer configures USAGE_MEDIA and AUDIO_CONTENT_TYPE_MOVIE`() {
        val player = PlaybackService.buildExoPlayer(app)
        try {
            assertEquals(C.USAGE_MEDIA, player.audioAttributes.usage)
            assertEquals(C.AUDIO_CONTENT_TYPE_MOVIE, player.audioAttributes.contentType)
        } finally {
            player.release()
        }
    }

    @Test
    fun `buildPlaybackMediaItem populates title subtitle and local artwork only`() {
        val task = DownloadTask(
            id = 7L,
            url = "https://www.youtube.com/watch?v=abc",
            pageUrl = "https://www.youtube.com/watch?v=abc",
            fileName = "talk.mp4",
            mimeType = "video/mp4",
            state = DownloadState.COMPLETED,
            filePath = "/tmp/talk.mp4",
            title = "Keynote Talk",
            qualityHeight = 1080,
        )
        val source = PlaybackSource(Uri.parse("file:///tmp/talk.mp4"), null)

        val localArtwork = Uri.parse("file:///tmp/frame.jpg")
        val withLocal = buildPlaybackMediaItem(task, source, artworkUri = localArtwork)
        assertEquals("7", withLocal.mediaId)
        assertEquals("Keynote Talk", withLocal.mediaMetadata.title?.toString())
        assertEquals("YouTube · 1080p", withLocal.mediaMetadata.subtitle?.toString())
        assertEquals(localArtwork, withLocal.mediaMetadata.artworkUri)

        // Remote artwork URIs must never be attached so local playback triggers zero network requests.
        val withRemote = buildPlaybackMediaItem(task, source, artworkUri = Uri.parse("https://cdn.example/thumb.jpg"))
        assertNull(withRemote.mediaMetadata.artworkUri)
    }

    @Test
    fun `playbackActivityPendingIntent targets MainActivity with EXTRA_DOWNLOAD_ID`() {
        val pendingIntent = playbackActivityPendingIntent(app, 42L)
        val intent = shadowOf(pendingIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(42L, intent.getLongExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, -1L))
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
    }

    @Test
    fun `an app without media or notification access cannot connect`() {
        withPlaybackService { service ->
            val session = service.onGetSession(ownControllerInfo())!!
            val stranger = service.sessionCallback.onConnect(session, externalControllerInfo(trusted = false))
            assertFalse(stranger.isAccepted)
            assertTrue(service.sessionCallback.onConnect(session, externalControllerInfo(trusted = true)).isAccepted)
        }
    }

    @Test
    fun `external controller cannot set media items or invoke custom commands`() {
        withPlaybackService { service ->
            val session = service.onGetSession(ownControllerInfo())!!
            val external = externalControllerInfo()
            val own = ownControllerInfo()

            // onConnect strips set/change media item commands and custom commands for external apps.
            val extConnection = service.sessionCallback.onConnect(session, external)
            assertTrue(extConnection.isAccepted)
            assertFalse(extConnection.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
            assertFalse(extConnection.availablePlayerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
            assertTrue(extConnection.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
            assertFalse(extConnection.availableSessionCommands.contains(PlaybackCommands.PLAY_TASK))
            assertFalse(extConnection.availableSessionCommands.contains(PlaybackCommands.STOP_PLAYBACK))
            assertFalse(extConnection.availableSessionCommands.contains(PlaybackCommands.SET_SLEEP_TIMER))

            // Own controller receives custom playback commands.
            val ownConnection = service.sessionCallback.onConnect(session, own)
            assertTrue(ownConnection.isAccepted)
            assertTrue(ownConnection.availableSessionCommands.contains(PlaybackCommands.PLAY_TASK))
            assertTrue(ownConnection.availableSessionCommands.contains(PlaybackCommands.STOP_PLAYBACK))
            assertTrue(ownConnection.availableSessionCommands.contains(PlaybackCommands.SET_SLEEP_TIMER))

            // onAddMediaItems & onSetMediaItems reject arbitrary addresses unconditionally.
            val evilItem = MediaItem.fromUri("https://evil.example/stream.mp4")
            try {
                service.sessionCallback.onAddMediaItems(session, external, mutableListOf(evilItem)).get()
                fail("Expected SecurityException for onAddMediaItems")
            } catch (e: ExecutionException) {
                assertTrue(e.cause is SecurityException)
            }
            try {
                service.sessionCallback.onSetMediaItems(session, external, mutableListOf(evilItem), 0, 0L).get()
                fail("Expected SecurityException for onSetMediaItems")
            } catch (e: ExecutionException) {
                assertTrue(e.cause is SecurityException)
            }

            // onCustomCommand rejects external callers with ERROR_PERMISSION_DENIED.
            val result = service.sessionCallback.onCustomCommand(
                session,
                external,
                PlaybackCommands.PLAY_TASK,
                PlaybackCommands.playTaskArgs(1L, null),
            ).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, result.resultCode)
            assertNull(service.currentTaskId)
        }
    }

    @Test
    fun `playTask from library loads download, attaches sessionActivity, and stopPlayback stops service`() {
        val (taskId, file) = addSampleDownload("Intro.mp4")
        app.playbackPositions.put(taskId, Watched(atMs = 25_000L, lengthMs = 120_000L, stoppedAt = 1L))

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                val result = service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.PLAY_TASK,
                    PlaybackCommands.playTaskArgs(taskId, null),
                ).get()
                idleMain()

                assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
                assertEquals(taskId, service.currentTaskId)
                val player = service.activePlayerForTest!!
                assertEquals(taskId.toString(), player.currentMediaItem?.mediaId)
                assertEquals("Intro", player.currentMediaItem?.mediaMetadata?.title?.toString())
                assertTrue(player.playWhenReady)

                // Leaving the player with Back dispatches STOP_PLAYBACK: saves position, clears media, stops service.
                val stopResult = service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.STOP_PLAYBACK,
                    Bundle.EMPTY,
                ).get()
                idleMain()

                assertEquals(SessionResult.RESULT_SUCCESS, stopResult.resultCode)
                assertNull(service.currentTaskId)
                assertEquals(0, player.mediaItemCount)
                assertFalse(player.playWhenReady)
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertNotNull(app.playbackPositions.watched.value[taskId])
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `bindControllerToTask reuses already-loaded task on notification return and loads when idle or different`() {
        val loaded = mockk<MediaController>(relaxed = true)
        every { loaded.currentMediaItem } returns MediaItem.Builder().setMediaId("9").build()
        every { loaded.playbackState } returns Player.STATE_READY

        assertTrue(bindControllerToTask(loaded, taskId = 9L, startAtMs = null))
        verify(exactly = 0) { loaded.sendCustomCommand(any(), any()) }

        // Explicit startAtMs on already-loaded task seeks without reloading.
        assertTrue(bindControllerToTask(loaded, taskId = 9L, startAtMs = 15_000L))
        verify(exactly = 1) { loaded.seekTo(15_000L) }
        verify(exactly = 1) { loaded.play() }
        verify(exactly = 0) { loaded.sendCustomCommand(any(), any()) }

        // Different task dispatches PLAY_TASK.
        assertFalse(bindControllerToTask(loaded, taskId = 10L, startAtMs = null))
        verify(exactly = 1) { loaded.sendCustomCommand(PlaybackCommands.PLAY_TASK, any()) }

        // Idle player dispatches PLAY_TASK (e.g. after Android restarts Chaya).
        val idle = mockk<MediaController>(relaxed = true)
        every { idle.currentMediaItem } returns MediaItem.Builder().setMediaId("9").build()
        every { idle.playbackState } returns Player.STATE_IDLE
        assertFalse(bindControllerToTask(idle, taskId = 9L, startAtMs = null))
        verify(exactly = 1) { idle.sendCustomCommand(PlaybackCommands.PLAY_TASK, any()) }
    }

    @Test
    fun `sleep timer At pauses playback and persists position when expiry fires with screen off`() {
        val (taskId, file) = addSampleDownload("Podcast.mp4")
        val mockPlayer = fakeExoPlayer {
            every { currentPosition } returns 45_000L
            every { duration } returns 300_000L
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } returns true
            every { mediaItemCount } returns 1
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                service.playTask(taskId, startAtMs = null)
                idleMain()

                val timer = SleepTimer.after(minutes = 15, nowMs = nowElapsedMs)
                val result = service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.SET_SLEEP_TIMER,
                    PlaybackCommands.sleepTimerBundle(timer),
                ).get()
                assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
                assertEquals(timer, PlaybackCommands.sleepTimerFromBundle(session.sessionExtras))

                // Advance clock to expiry and execute scheduled callback (no fixed sleeps).
                nowElapsedMs += 15 * 60_000L
                assertTrue(fakeScheduler.runNextPending())

                verify(atLeast = 1) { mockPlayer.pause() }
                assertEquals(SleepTimer.Off, PlaybackCommands.sleepTimerFromBundle(session.sessionExtras))
                assertEquals(Watched(45_000L, 300_000L, nowWallMs), app.playbackPositions.watched.value[taskId])
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `sleep timer EndOfVideo clears repeat mode and persists position on playback end`() {
        val (taskId, file) = addSampleDownload("Short.mp4")
        val listeners = mutableListOf<Player.Listener>()
        val mockPlayer = fakeExoPlayer {
            every { addListener(any()) } answers {
                listeners += firstArg<Player.Listener>()
            }
            every { currentPosition } returns 60_000L
            every { duration } returns 60_000L
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } returns true
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                service.playTask(taskId, startAtMs = null)
                idleMain()

                service.applySleepTimer(SleepTimer.EndOfVideo)
                verify { mockPlayer.repeatMode = Player.REPEAT_MODE_OFF }
                assertEquals(SleepTimer.EndOfVideo, PlaybackCommands.sleepTimerFromBundle(session.sessionExtras))

                listeners.forEach { it.onPlaybackStateChanged(Player.STATE_ENDED) }
                verify { mockPlayer.playWhenReady = false }
                assertEquals(SleepTimer.Off, PlaybackCommands.sleepTimerFromBundle(session.sessionExtras))
                assertEquals(Watched(60_000L, 60_000L, nowWallMs), app.playbackPositions.watched.value[taskId])
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `onTaskRemoved stops service when paused or idle and keeps playing when active`() {
        val (taskId, file) = addSampleDownload("Background.mp4")
        var playingNow = true
        var stateNow = Player.STATE_READY
        var countNow = 1
        val mockPlayer = fakeExoPlayer {
            every { currentPosition } returns 30_000L
            every { duration } returns 120_000L
            every { playWhenReady } answers { playingNow }
            every { playbackState } answers { stateNow }
            every { mediaItemCount } answers { countNow }
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                service.playTask(taskId, startAtMs = null)
                idleMain()

                // Actively playing: task removal keeps background audio alive and saves position.
                service.onTaskRemoved(Intent())
                assertFalse(shadowOf(service).isStoppedBySelf)
                assertEquals(Watched(30_000L, 120_000L, nowWallMs), app.playbackPositions.watched.value[taskId])

                // Paused: task removal stops foreground service cleanly.
                playingNow = false
                service.onTaskRemoved(Intent())
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `player error does not overwrite previously saved PlaybackPositions`() {
        val (taskId, file) = addSampleDownload("Broken.mp4")
        val initial = Watched(atMs = 50_000L, lengthMs = 200_000L, stoppedAt = 123L)
        app.playbackPositions.put(taskId, initial)

        val listeners = mutableListOf<Player.Listener>()
        val mockPlayer = fakeExoPlayer {
            every { addListener(any()) } answers {
                listeners += firstArg<Player.Listener>()
            }
            every { currentPosition } returns 0L
            every { duration } returns 0L
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                service.playTask(taskId, startAtMs = null)
                idleMain()

                val err = PlaybackException("broken", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
                listeners.forEach { it.onPlayerError(err) }
                service.persistCurrentPosition()
                assertEquals(initial, app.playbackPositions.watched.value[taskId])
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `switching tasks persists previous task position, clears sleep timer, and resumes next task`() {
        val (firstId, firstFile) = addSampleDownload("First.mp4")
        val (secondId, secondFile) = addSampleDownload("Second.mp4")
        app.playbackPositions.put(secondId, Watched(atMs = 42_000L, lengthMs = 180_000L, stoppedAt = 5L))

        val mockPlayer = fakeExoPlayer {
            every { currentPosition } returns 19_000L
            every { duration } returns 100_000L
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } returns true
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                service.playTask(firstId, startAtMs = null)
                idleMain()

                service.applySleepTimer(SleepTimer.after(minutes = 15, nowMs = nowElapsedMs))
                assertTrue(PlaybackCommands.sleepTimerFromBundle(session.sessionExtras) is SleepTimer.At)

                // Switching to a second task saves the first task's position, clears the sleep timer,
                // and resumes the second task at its saved position.
                service.playTask(secondId, startAtMs = null)
                idleMain()

                assertEquals(secondId, service.currentTaskId)
                assertEquals(Watched(19_000L, 100_000L, nowWallMs), app.playbackPositions.watched.value[firstId])
                assertEquals(SleepTimer.Off, PlaybackCommands.sleepTimerFromBundle(session.sessionExtras))
                verify { mockPlayer.setMediaItem(match { it.mediaId == secondId.toString() }, 42_000L) }
            }
        } finally {
            firstFile.delete()
            secondFile.delete()
        }
    }

    @Test
    fun `sleepTimerBundle round-trips Off, At, and EndOfVideo`() {
        assertEquals(SleepTimer.Off, PlaybackCommands.sleepTimerFromBundle(PlaybackCommands.sleepTimerBundle(SleepTimer.Off)))
        assertEquals(
            SleepTimer.EndOfVideo,
            PlaybackCommands.sleepTimerFromBundle(PlaybackCommands.sleepTimerBundle(SleepTimer.EndOfVideo)),
        )
        val at = SleepTimer.At(atMs = 999_000L, minutes = 30)
        assertEquals(at, PlaybackCommands.sleepTimerFromBundle(PlaybackCommands.sleepTimerBundle(at)))
        assertEquals(SleepTimer.Off, PlaybackCommands.sleepTimerFromBundle(null))
    }

    @Test
    fun `SET_TIME_CUT and CLEAR_TIME_CUT reject external controllers and serialize in sessionExtras`() {
        withPlaybackService { service ->
            val session = service.onGetSession(ownControllerInfo())!!
            val external = externalControllerInfo()
            val own = ownControllerInfo()

            val extConn = service.sessionCallback.onConnect(session, external)
            assertFalse(extConn.availableSessionCommands.contains(PlaybackCommands.SET_TIME_CUT))
            assertFalse(extConn.availableSessionCommands.contains(PlaybackCommands.CLEAR_TIME_CUT))

            val ownConn = service.sessionCallback.onConnect(session, own)
            assertTrue(ownConn.availableSessionCommands.contains(PlaybackCommands.SET_TIME_CUT))
            assertTrue(ownConn.availableSessionCommands.contains(PlaybackCommands.CLEAR_TIME_CUT))

            val schedule = TimeCutSchedule(
                windows = listOf(CutWindow(0L, 60_000L), CutWindow(180_000L, 240_000L)),
                targetDurationMs = 120_000L,
            )
            val setExternal = service.sessionCallback.onCustomCommand(
                session,
                external,
                PlaybackCommands.SET_TIME_CUT,
                PlaybackCommands.timeCutArgs(schedule, seekToStart = true),
            ).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, setExternal.resultCode)
            assertNull(PlaybackCommands.timeCutFromBundle(session.sessionExtras))

            val clearExternal = service.sessionCallback.onCustomCommand(
                session,
                external,
                PlaybackCommands.CLEAR_TIME_CUT,
                Bundle.EMPTY,
            ).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, clearExternal.resultCode)

            val setOwn = service.sessionCallback.onCustomCommand(
                session,
                own,
                PlaybackCommands.SET_TIME_CUT,
                PlaybackCommands.timeCutArgs(schedule, seekToStart = false),
            ).get()
            assertEquals(SessionResult.RESULT_SUCCESS, setOwn.resultCode)
            assertEquals(schedule, PlaybackCommands.timeCutFromBundle(session.sessionExtras))

            val clearOwn = service.sessionCallback.onCustomCommand(
                session,
                own,
                PlaybackCommands.CLEAR_TIME_CUT,
                Bundle.EMPTY,
            ).get()
            assertEquals(SessionResult.RESULT_SUCCESS, clearOwn.resultCode)
            assertNull(PlaybackCommands.timeCutFromBundle(session.sessionExtras))
        }
    }

    @Test
    fun `time cut jumps across skipped gaps automatically and pauses cleanly at final kept segment`() {
        val (taskId, file) = addSampleDownload("Talk.mp4")
        var posMs = 0L
        var isPlaying = true
        val seeks = mutableListOf<Long>()
        val mockPlayer = fakeExoPlayer {
            every { currentPosition } answers { posMs }
            every { duration } returns 600_000L
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } answers { isPlaying }
            every { seekTo(any<Long>()) } answers {
                val target = firstArg<Long>()
                seeks += target
                posMs = target
            }
            every { pause() } answers { isPlaying = false }
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                service.playTask(taskId, startAtMs = null)
                idleMain()

                val schedule = TimeCutSchedule(
                    windows = listOf(
                        CutWindow(0L, 60_000L),
                        CutWindow(180_000L, 240_000L),
                        CutWindow(420_000L, 480_000L),
                    ),
                    targetDurationMs = 180_000L,
                )
                val res = service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.SET_TIME_CUT,
                    PlaybackCommands.timeCutArgs(schedule, seekToStart = true),
                ).get()
                assertEquals(SessionResult.RESULT_SUCCESS, res.resultCode)
                assertEquals(listOf(0L), seeks)

                // Advance to end of first window -> jumps automatically to 180_000L
                posMs = 60_000L
                assertTrue(fakeScheduler.runNextPending())
                assertEquals(listOf(0L, 180_000L), seeks)

                // Advance to end of second window -> jumps automatically to 420_000L
                posMs = 240_000L
                assertTrue(fakeScheduler.runNextPending())
                assertEquals(listOf(0L, 180_000L, 420_000L), seeks)

                // Advance to end of final window -> pauses cleanly and persists position
                posMs = 480_000L
                assertTrue(fakeScheduler.runNextPending())
                assertFalse(isPlaying)
                verify(atLeast = 1) { mockPlayer.pause() }
                assertEquals(Watched(480_000L, 600_000L, nowWallMs), app.playbackPositions.watched.value[taskId])
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `time cut updates live when a skipped segment is restored and continues after user seek into skipped gap`() {
        val (taskId, file) = addSampleDownload("LectureCut.mp4")
        var posMs = 30_000L
        val listeners = mutableListOf<Player.Listener>()
        val seeks = mutableListOf<Long>()
        val mockPlayer = fakeExoPlayer {
            every { addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
            every { currentPosition } answers { posMs }
            every { duration } returns 600_000L
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } returns true
            every { seekTo(any<Long>()) } answers {
                val target = firstArg<Long>()
                seeks += target
                posMs = target
            }
        }
        PlaybackService.testPlayerFactory = { mockPlayer }

        try {
            withPlaybackService { service ->
                val session = service.onGetSession(ownControllerInfo())!!
                service.playTask(taskId, startAtMs = null)
                idleMain()

                val initial = TimeCutSchedule(
                    windows = listOf(CutWindow(0L, 60_000L), CutWindow(300_000L, 360_000L)),
                    targetDurationMs = 120_000L,
                )
                service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.SET_TIME_CUT,
                    PlaybackCommands.timeCutArgs(initial, seekToStart = false),
                ).get()
                assertTrue("Live update without seekToStart should not jump away", seeks.isEmpty())

                // Restore a skipped segment [120_000, 180_000] live
                val restored = TimeCutSchedule(
                    windows = listOf(
                        CutWindow(0L, 60_000L),
                        CutWindow(120_000L, 180_000L),
                        CutWindow(300_000L, 360_000L),
                    ),
                    targetDurationMs = 120_000L,
                )
                service.sessionCallback.onCustomCommand(
                    session,
                    ownControllerInfo(),
                    PlaybackCommands.SET_TIME_CUT,
                    PlaybackCommands.timeCutArgs(restored, seekToStart = false),
                ).get()
                assertEquals(restored, PlaybackCommands.timeCutFromBundle(session.sessionExtras))

                // Reaching end of first window now jumps to restored window at 120_000L (not 300_000L)
                posMs = 60_000L
                assertTrue(fakeScheduler.runNextPending())
                assertEquals(listOf(120_000L), seeks)

                // User manually seeks into skipped gap at 220_000L: must NOT jump away immediately
                posMs = 220_000L
                val oldInfo = mockk<Player.PositionInfo>(relaxed = true)
                val newInfo = mockk<Player.PositionInfo>(relaxed = true)
                listeners.forEach { it.onPositionDiscontinuity(oldInfo, newInfo, Player.DISCONTINUITY_REASON_SEEK) }
                assertEquals("User seek into skipped part must play from there", listOf(120_000L), seeks)

                // Playback continues through 220_000 -> 300_000..360_000 and pauses cleanly at 360_000L
                posMs = 360_000L
                assertTrue(fakeScheduler.runNextPending())
                verify(atLeast = 1) { mockPlayer.pause() }
            }
        } finally {
            file.delete()
        }
    }
}
