package com.chaya.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Pins the crash-report contract: write → list → read round-trip, text
 * rendering includes trace + recent events, deletion is path-safe, and the
 * installed handler chains to the previous one instead of swallowing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrashReporterTest {

    private fun context() = RuntimeEnvironment.getApplication()

    @Test
    fun `writeReport persists trace plus recent events and reads back`() {
        val log = EventLog(context())
        // Synchronous seed so the report deterministically includes events.
        kotlinx.coroutines.runBlocking {
            log.recordSync(ChayaEvent.PageLoaded(url = "https://example.com/a"))
            log.recordSync(ChayaEvent.DownloadFailed(taskId = 3, errorKind = "HttpStatus", retryable = false))
        }
        val seed = kotlinx.coroutines.runBlocking { log.snapshot() }
        assertEquals("seed must hold 2 events, got $seed", 2, seed.size)
        val file = CrashReporter.writeReport(
            context(), log, Thread.currentThread(), RuntimeException("boom-test"),
            fileName = "crash-test-write.log",
        ) ?: throw AssertionError("writeReport returned null")
        val content = file.readText()
        // Report must contain the trace and both events verbatim.
        for (needle in listOf("boom-test", "https://example.com/a", "HttpStatus", "RuntimeException")) {
            assertTrue("report file missing [$needle], got:\n$content", content.contains(needle))
        }
        // Header markers the parser depends on.
        for (marker in listOf(CrashReport.TRACE_MARKER, CrashReport.EVENTS_MARKER, "App:", "Thread:")) {
            assertTrue("report file missing marker [$marker], got:\n$content", content.contains(marker))
        }

        assertTrue(file.exists())
        val report = runCatching { CrashReport.read(file) }.getOrElse {
            throw AssertionError("CrashReport.read threw ${it::class.simpleName}: ${it.message}")
        }
        assertTrue(report.exceptionName.contains("RuntimeException"))
        assertTrue("trace missing boom-test, got:\n" + report.stackTrace, report.stackTrace.contains("boom-test"))
        assertEquals("events wrong: " + report.recentEvents, 2, report.recentEvents.size)
        val text = report.toText()
        assertTrue(text.contains("boom-test"))
        assertTrue(text.contains("https://example.com/a"))
        assertTrue(text.contains("HttpStatus"))
    }

    @Test
    fun `report text round-trips through the parser`() {
        val original = CrashReport(
            fileName = "crash-x.log",
            timestamp = 123L,
            threadName = "main",
            exceptionName = "java.lang.RuntimeException",
            stackTrace = "java.lang.RuntimeException: k\n\tat a.B.c(B.java:1)",
            appVersion = "0.3.0",
            apiLevel = 35,
            deviceModel = "m d",
            recentEvents = listOf("page: https://example.com/"),
        )

        val dir = createTempDirectory("crash-parse").toFile()
        try {
            val file = File(dir, "crash-x.log")
            file.writeText(original.toText())
            val parsed = runCatching { CrashReport.read(file) }.getOrElse {
                throw AssertionError("parse threw ${it::class.simpleName}: ${it.message}")
            }

            assertEquals("main", parsed.threadName)
            assertEquals("java.lang.RuntimeException", parsed.exceptionName)
            assertEquals("0.3.0, got [" + parsed.appVersion + "]", "0.3.0", parsed.appVersion)
            assertEquals(35, parsed.apiLevel)
            assertEquals("m d", parsed.deviceModel)
            assertTrue("trace missing B.c, got:\n" + parsed.stackTrace, parsed.stackTrace.contains("B.c"))
            assertEquals(listOf("page: https://example.com/"), parsed.recentEvents)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `deleteReport removes one file and rejects path tricks`() {
        val log = EventLog(context())
        File(context().filesDir, CrashReport.DIR_NAME).deleteRecursively()
        val file = CrashReporter.writeReport(
            context(), log, Thread.currentThread(), RuntimeException("del"),
            fileName = "crash-test-delete.log",
        )!!

        assertTrue(CrashReporter.deleteReport(context(), file.name))
        assertTrue(!file.exists())
        assertTrue(!CrashReporter.deleteReport(context(), "../shared_prefs/x"))
        assertTrue(!CrashReporter.deleteReport(context(), "other.log"))
        assertNull(runCatching { CrashReport.read(File(context().filesDir, "nope.log")) }.getOrNull())
    }

    @Test
    fun `installed handler chains to previous instead of swallowing`() {
        CrashReporter.resetForTests()
        val previousCalls = mutableListOf<Pair<Thread, Throwable>>()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> previousCalls += t to e }
        val log = EventLog(context())
        CrashReporter.install(context(), log)

        val error = RuntimeException("chain-test")
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), error)

        assertEquals(1, previousCalls.size)
        assertEquals(error, previousCalls.single().second)
        assertTrue(
            CrashReporter.listReports(context()).any { it.stackTrace.contains("chain-test") }
        )
        // Restore a neutral handler so later tests start clean.
        CrashReporter.resetForTests()
        Thread.setDefaultUncaughtExceptionHandler(null)
    }

    @Test
    fun `writeReport scrubs credentials, query tokens, and fragments from stack traces`() {
        val log = EventLog(context())
        val cause = IllegalStateException(
            "upstream https://bob:hunter2@origin.example.com:8443/seg.ts?auth=topsecret#part failed",
        )
        val error = RuntimeException(
            "download failed for https://alice:pass123@cdn.example.com/hls/master.m3u8?token=signed#frag",
            cause,
        )

        val file = CrashReporter.writeReport(
            context(), log, Thread.currentThread(), error,
            fileName = "crash-test-scrubbed.log",
        ) ?: throw AssertionError("writeReport returned null")

        val content = file.readText()
        assertTrue(content.contains("https://cdn.example.com/hls/master.m3u8"))
        assertTrue(content.contains("https://origin.example.com:8443/seg.ts"))
        for (secret in listOf("alice:pass123", "bob:hunter2", "token=signed", "auth=topsecret", "#frag", "#part")) {
            assertTrue("persisted crash file leaked [$secret]:\n$content", !content.contains(secret))
        }
    }

    @Test
    fun `CrashReport toText scrubs unscrubbed legacy crash files on disk`() {
        val dir = createTempDirectory("crash-legacy").toFile()
        try {
            val legacyFile = File(dir, "crash-legacy.log")
            legacyFile.writeText(
                """
                ${CrashReport.HEADER_PREFIX}${CrashReport.HEADER_SEPARATOR}crash-legacy.log
                App:${CrashReport.FIELD_SEPARATOR}0.4.0${CrashReport.FIELD_SEPARATOR}35${CrashReport.FIELD_SEPARATOR}Pixel
                Thread:${CrashReport.FIELD_SEPARATOR}main${CrashReport.FIELD_SEPARATOR}java.io.IOException

                ${CrashReport.TRACE_MARKER}
                java.io.IOException: failed https://user:secret@cdn.example.com/video.mp4?sig=abc123#t=10
                	at com.chaya.app.Test.run(Test.kt:1)
                ${CrashReport.EVENTS_MARKER}
                page: https://admin:pw@site.example.com/watch?session=xyz#top
                """.trimIndent(),
            )

            val parsed = CrashReport.read(legacyFile)
            val shared = parsed.toText()

            assertTrue(shared.contains("https://cdn.example.com/video.mp4"))
            assertTrue(shared.contains("https://site.example.com/watch"))
            for (secret in listOf("user:secret", "admin:pw", "sig=abc123", "session=xyz", "#t=10", "#top")) {
                assertTrue("shared legacy crash report leaked [$secret]:\n$shared", !shared.contains(secret))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `writeReport scrubs magnet URIs in any case from exception cause chains and recent events`() {
        val log = EventLog(context())
        kotlinx.coroutines.runBlocking {
            log.recordSync(
                ChayaEvent.CaughtException(
                    tag = "Torrent",
                    message = "queued Magnet:?xt=urn:btih:1122334455&dn=Private+File&tr=https%3A%2F%2Ft.example%2Fa%3Fpasskey%3Deventkey#ev",
                ),
            )
        }
        val cause = IllegalArgumentException(
            "invalid magnet uri: magnet:?xt=urn:btih:deadbeef99&dn=Secret+Clip&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dcausekey#frag",
        )
        val error = RuntimeException(
            "failed to add MAGNET:?xt=urn:btih:cafebabe88&dn=Outer+Name&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Douterkey",
            cause,
        )

        val file = CrashReporter.writeReport(
            context(), log, Thread.currentThread(), error,
            fileName = "crash-test-magnet.log",
        ) ?: throw AssertionError("writeReport returned null")

        val content = file.readText()
        assertTrue(content.contains("MAGNET:"))
        assertTrue(content.contains("magnet:"))
        assertTrue(content.contains("Magnet:"))
        for (secret in listOf("1122334455", "Private+File", "eventkey", "#ev", "deadbeef99", "Secret+Clip", "causekey", "#frag", "cafebabe88", "Outer+Name", "outerkey")) {
            assertTrue("persisted crash file leaked [$secret]:\n$content", !content.contains(secret))
        }
    }

    @Test
    fun `CrashReport toText scrubs magnet URIs in legacy crash files on disk`() {
        val dir = createTempDirectory("crash-legacy-magnet").toFile()
        try {
            val legacyFile = File(dir, "crash-legacy-magnet.log")
            legacyFile.writeText(
                """
                ${CrashReport.HEADER_PREFIX}${CrashReport.HEADER_SEPARATOR}crash-legacy-magnet.log
                App:${CrashReport.FIELD_SEPARATOR}0.4.0${CrashReport.FIELD_SEPARATOR}35${CrashReport.FIELD_SEPARATOR}Pixel
                Thread:${CrashReport.FIELD_SEPARATOR}main${CrashReport.FIELD_SEPARATOR}java.lang.IllegalArgumentException

                ${CrashReport.TRACE_MARKER}
                java.lang.IllegalArgumentException: bad link magnet:?xt=urn:btih:abcdef1234&dn=Legacy+Torrent&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dlegacy1#frag
                	at com.chaya.app.torrent.LibtorrentDownloader.start(LibtorrentDownloader.kt:142)
                ${CrashReport.EVENTS_MARKER}
                Torrent: open MAGNET:?xt=urn:btih:fedcba4321&dn=Legacy+Event&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dlegacy2
                """.trimIndent(),
            )

            val parsed = CrashReport.read(legacyFile)
            val shared = parsed.toText()

            assertTrue(shared.contains("bad link magnet:"))
            assertTrue(shared.contains("open MAGNET:"))
            for (secret in listOf("abcdef1234", "Legacy+Torrent", "legacy1", "#frag", "fedcba4321", "Legacy+Event", "legacy2")) {
                assertTrue("shared legacy crash report leaked [$secret]:\n$shared", !shared.contains(secret))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
