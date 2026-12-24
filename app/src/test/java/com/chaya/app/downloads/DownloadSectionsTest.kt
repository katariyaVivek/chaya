package com.chaya.app.downloads

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadStep
import com.chaya.app.download.DownloadTask
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins how downloads are split into sections and how each one is titled and described. */
class DownloadSectionsTest {

    /** Wednesday 8 October 2026, noon UTC. */
    private val now = Instant.parse("2026-10-08T12:00:00Z")
    private val day = 24 * 60 * 60 * 1000L

    private fun at(daysAgo: Int) = now.toEpochMilli() - daysAgo * day

    private fun task(
        id: Long,
        state: DownloadState,
        updatedDaysAgo: Int = 0,
        createdDaysAgo: Int = updatedDaysAgo,
    ) = DownloadTask(
        id = id,
        url = "https://cdn.example.com/$id.mp4",
        pageUrl = "https://www.example.com/watch",
        fileName = "file$id.mp4",
        mimeType = "video/mp4",
        state = state,
        createdAt = at(createdDaysAgo),
        updatedAt = at(updatedDaysAgo),
    )

    private val tasks = listOf(
        task(1, DownloadState.DOWNLOADING),
        task(2, DownloadState.PAUSED, createdDaysAgo = 1),
        task(3, DownloadState.FAILED),
        task(4, DownloadState.COMPLETED, updatedDaysAgo = 0),
        task(5, DownloadState.COMPLETED, updatedDaysAgo = 1),
        task(6, DownloadState.COMPLETED, updatedDaysAgo = 5),
        task(7, DownloadState.COMPLETED, updatedDaysAgo = 0),
    )

    private fun group(filter: DownloadFilter) =
        groupDownloads(tasks, filter, now, ZoneOffset.UTC, Locale.ENGLISH)

    @Test
    fun `all shows running work first, then what needs attention, then finished days`() {
        val sections = group(DownloadFilter.ALL)

        assertEquals(
            listOf("In progress", "Needs attention", "Today", "Yesterday", "3 Oct"),
            sections.map { it.title },
        )
        // Newest started first; same-day finishes keep the most recently updated first.
        assertEquals(listOf(1L, 2L), sections[0].items.map { it.id })
        assertEquals(listOf(3L), sections[1].items.map { it.id })
        assertEquals(setOf(4L, 7L), sections[2].items.map { it.id }.toSet())
        assertEquals(listOf(5L), sections[3].items.map { it.id })
        assertEquals(listOf(6L), sections[4].items.map { it.id })
    }

    @Test
    fun `active keeps unfinished work and failures but drops finished downloads`() {
        val sections = group(DownloadFilter.ACTIVE)

        assertEquals(listOf("In progress", "Needs attention"), sections.map { it.title })
    }

    @Test
    fun `done keeps only finished downloads`() {
        val sections = group(DownloadFilter.DONE)

        assertEquals(listOf("Today", "Yesterday", "3 Oct"), sections.map { it.title })
    }

    @Test
    fun `empty sections are left out`() {
        val onlyDone = listOf(task(1, DownloadState.COMPLETED))

        val sections = groupDownloads(onlyDone, DownloadFilter.ALL, now, ZoneOffset.UTC, Locale.ENGLISH)

        assertEquals(listOf("Today"), sections.map { it.title })
        assertTrue(groupDownloads(emptyList(), DownloadFilter.ALL, now, ZoneOffset.UTC, Locale.ENGLISH).isEmpty())
    }

    @Test
    fun `a download finished late in the evening stays on its own day in the viewer's time zone`() {
        // 23:30 UTC on 7 Oct is already 8 Oct in UTC+2, so it counts as today there.
        val late = task(1, DownloadState.COMPLETED).copy(updatedAt = Instant.parse("2026-10-07T23:30:00Z").toEpochMilli())

        val inUtc = groupDownloads(listOf(late), DownloadFilter.DONE, now, ZoneOffset.UTC, Locale.ENGLISH)
        val inPlusTwo = groupDownloads(listOf(late), DownloadFilter.DONE, now, ZoneOffset.ofHours(2), Locale.ENGLISH)

        assertEquals(listOf("Yesterday"), inUtc.map { it.title })
        assertEquals(listOf("Today"), inPlusTwo.map { it.title })
    }

    @Test
    fun `title prefers the saved title and falls back to the file name`() {
        val base = task(1, DownloadState.COMPLETED)

        assertEquals("Big Buck Bunny", displayTitle(base.copy(title = "Big Buck Bunny")))
        assertEquals("file1.mp4", displayTitle(base))
        assertEquals("file1.mp4", displayTitle(base.copy(title = "   ")))
    }

    @Test
    fun `finished details list size, quality and site, skipping what is unknown`() {
        val base = task(1, DownloadState.COMPLETED).copy(totalBytes = 50_331_648L, qualityHeight = 720)

        assertEquals("example.com · 720p · 48.0 MB", finishedDetails(base))
        assertEquals("example.com · 48.0 MB", finishedDetails(base.copy(qualityHeight = null)))
        assertEquals("example.com", finishedDetails(base.copy(totalBytes = null, downloadedBytes = 0, qualityHeight = 0)))
    }

    @Test
    fun `finished details fall back to downloaded bytes when no total was reported`() {
        val stream = task(1, DownloadState.COMPLETED).copy(totalBytes = null, downloadedBytes = 2_097_152L, pageUrl = null)

        assertEquals("cdn.example.com · 2.0 MB", finishedDetails(stream))
    }

    // ---- what a running download's card says ---- //

    private fun running(step: DownloadStep?, downloaded: Long = 512, total: Long? = null) =
        task(1, DownloadState.DOWNLOADING).copy(step = step, downloadedBytes = downloaded, totalBytes = total)

    @Test
    fun `joining a picture and its sound says so, with a moving bar`() {
        val card = progressOf(running(DownloadStep.Joining))

        assertEquals("Joining picture and sound", card.label)
        assertEquals("512 B", card.detail)
        assertNull("how long a join takes can't be told", card.fraction)
    }

    @Test
    fun `an account's ZIP finds posts, counts its files, then makes the ZIP`() {
        val finding = progressOf(running(DownloadStep.FindingPosts(found = 0)))
        assertEquals(CardProgress(null, "Finding posts", ""), finding)
        assertEquals("30 so far", progressOf(running(DownloadStep.FindingPosts(found = 30))).detail)

        val fetching = progressOf(running(DownloadStep.FetchingFiles(saved = 40, found = 120)))
        assertEquals("40 of 120 files", fetching.label)
        assertEquals(1f / 3, fetching.fraction!!, 0.0001f)

        val packing = progressOf(running(DownloadStep.FetchingFiles(saved = 120, found = 120)))
        assertEquals("Making the ZIP", packing.label)
        assertNull(packing.fraction)
    }

    @Test
    fun `saving a stream as an MP4 shows how far it has got`() {
        assertEquals(
            CardProgress(0.5f, "Saving as MP4 · 50%", "512 B"),
            progressOf(running(DownloadStep.SavingAsMp4(0.5f))),
        )
    }

    @Test
    fun `a plain transfer shows its share of a known size, and a moving bar without one`() {
        assertEquals(CardProgress(0.5f, "50%", "500 B of 1000 B"), progressOf(running(null, downloaded = 500, total = 1000)))
        assertEquals(CardProgress(null, "Downloading", "512 B"), progressOf(running(null)))
        assertEquals(CardProgress(null, "Downloading", ""), progressOf(running(null, downloaded = 0)))
    }

    @Test
    fun `a quality whose picture and sound come apart says which half is on its way`() {
        assertEquals(
            CardProgress(0.25f, "Picture · 25%", "250 B of 1000 B"),
            progressOf(running(DownloadStep.FetchingPicture, downloaded = 250, total = 1000)),
        )
        assertEquals(
            CardProgress(0.75f, "Sound · 75%", "750 B of 1000 B"),
            progressOf(running(DownloadStep.FetchingSound, downloaded = 750, total = 1000)),
        )
        assertEquals(CardProgress(null, "Picture", "512 B"), progressOf(running(DownloadStep.FetchingPicture)))
    }

    @Test
    fun `active byte transfers show live speed and ETA when total size is known`() {
        val mb = 1_048_576L
        val plain = running(null, downloaded = 24 * mb, total = 48 * mb).copy(bytesPerSecond = 4 * mb)
        assertEquals("4.0 MB/s · 6 s left", progressOf(plain).rate)

        val picture = running(DownloadStep.FetchingPicture, downloaded = 12 * mb, total = 50 * mb)
            .copy(bytesPerSecond = 2 * mb)
        assertEquals("2.0 MB/s · 19 s left", progressOf(picture).rate)

        val sound = running(DownloadStep.FetchingSound, downloaded = 40 * mb, total = 50 * mb)
            .copy(bytesPerSecond = 2 * mb)
        assertEquals("2.0 MB/s · 5 s left", progressOf(sound).rate)
    }

    @Test
    fun `unknown-size streams, completed byte counts, and archive file fetches show speed without ETA`() {
        val mb = 1_048_576L
        val unknownSize = running(null, downloaded = 5 * mb, total = null).copy(bytesPerSecond = 2 * mb)
        assertEquals("2.0 MB/s", progressOf(unknownSize).rate)

        val zeroTotal = running(null, downloaded = 5 * mb, total = 0L).copy(bytesPerSecond = 2 * mb)
        assertEquals("2.0 MB/s", progressOf(zeroTotal).rate)

        val atTotal = running(null, downloaded = 5 * mb, total = 5 * mb).copy(bytesPerSecond = 2 * mb)
        assertEquals("2.0 MB/s", progressOf(atTotal).rate)

        val archiveFetching = running(DownloadStep.FetchingFiles(saved = 10, found = 40), downloaded = 12 * mb)
            .copy(bytesPerSecond = 3 * mb)
        assertEquals("3.0 MB/s", progressOf(archiveFetching).rate)
    }

    @Test
    fun `non-transfer steps never show a transfer rate`() {
        val mb = 1_048_576L
        assertEquals("", progressOf(running(DownloadStep.Joining, downloaded = 10 * mb).copy(bytesPerSecond = 2 * mb)).rate)
        assertEquals("", progressOf(running(DownloadStep.SavingAsMp4(0.5f), downloaded = 10 * mb).copy(bytesPerSecond = 2 * mb)).rate)
        assertEquals("", progressOf(running(DownloadStep.FindingPosts(found = 12)).copy(bytesPerSecond = 2 * mb)).rate)
        assertEquals(
            "",
            progressOf(running(DownloadStep.FetchingFiles(saved = 40, found = 40), downloaded = 10 * mb).copy(bytesPerSecond = 2 * mb)).rate,
        )
    }

    @Test
    fun `the Library's cards are grouped by the day each was saved, titled as the list's days are`() {
        val days = libraryDays(com.chaya.app.library.libraryItems(tasks), now, ZoneOffset.UTC, Locale.ENGLISH)

        assertEquals(listOf("Today", "Yesterday", "3 Oct"), days.map { it.title })
        assertEquals(setOf("task:4", "task:7"), days[0].items.map { it.key }.toSet())
        assertEquals(listOf("task:5"), days[1].items.map { it.key })
        assertEquals(listOf("task:6"), days[2].items.map { it.key })
    }

    @Test
    fun `a card saved late in the evening is on its own day in the viewer's time zone, as in the list`() {
        val late = task(1, DownloadState.COMPLETED).copy(updatedAt = Instant.parse("2026-10-07T23:30:00Z").toEpochMilli())
        val items = com.chaya.app.library.libraryItems(listOf(late))

        assertEquals(listOf("Yesterday"), libraryDays(items, now, ZoneOffset.UTC, Locale.ENGLISH).map { it.title })
        assertEquals(listOf("Today"), libraryDays(items, now, ZoneOffset.ofHours(2), Locale.ENGLISH).map { it.title })
    }

    @Test
    fun `the Library says how many are saved and how much room they take, leaving what is still going out of the size`() {
        val saved = listOf(
            task(1, DownloadState.COMPLETED).copy(totalBytes = 50_331_648L),
            task(2, DownloadState.COMPLETED).copy(totalBytes = null, downloadedBytes = 1_048_576L),
            task(3, DownloadState.DOWNLOADING).copy(totalBytes = 900_000_000L),
        )

        assertEquals("1 saving · 2 saved · 49.0 MB", librarySummary(saved))
        assertEquals("1 saved", librarySummary(listOf(task(4, DownloadState.COMPLETED))))
        assertEquals("0 saved", librarySummary(emptyList()))
    }

    @Test
    fun `a first download under way is counted as saving, not left under 0 saved`() {
        // The CI walkthrough's Library at 38%: "0 saved · everything stays on this phone" above the download
        assertEquals("1 saving · 0 saved", librarySummary(listOf(task(1, DownloadState.DOWNLOADING))))
        assertEquals("2 saving · 0 saved", librarySummary(listOf(task(1, DownloadState.DOWNLOADING), task(2, DownloadState.QUEUED))))
        // Paused, failed or cancelled is not saving: the list's In progress shows them, with Resume or Retry
        assertEquals("0 saved", librarySummary(listOf(task(1, DownloadState.PAUSED), task(2, DownloadState.FAILED), task(3, DownloadState.CANCELLED))))
    }

    @Test
    fun `waiting for network appears under In progress and counts as saving`() {
        val waiting = task(1, DownloadState.WAITING_FOR_NETWORK)
        val sections = groupDownloads(listOf(waiting), DownloadFilter.ALL, now, ZoneOffset.UTC, Locale.ENGLISH)

        assertEquals(listOf("In progress"), sections.map { it.title })
        assertEquals(listOf(1L), sections[0].items.map { it.id })
        assertEquals("1 saving · 0 saved", librarySummary(listOf(waiting)))
    }
}
