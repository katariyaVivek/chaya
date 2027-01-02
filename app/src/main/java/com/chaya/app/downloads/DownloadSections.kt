package com.chaya.app.downloads

import com.chaya.app.detection.MediaUrlClassifier
import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadNotification.formatTransferRate
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadStep
import com.chaya.app.download.DownloadTask
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.sourceName
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Which slice of the list the filter chips show. */
enum class DownloadFilter(val label: String) {
    ALL("All"),

    /** Unfinished work: running, queued, paused, and anything that needs attention. */
    ACTIVE("Active"),

    DONE("Done");

    /** Whether a download in [state] is in this slice. */
    fun shows(state: DownloadState): Boolean = when (this) {
        ALL -> true
        ACTIVE -> state != DownloadState.COMPLETED
        DONE -> state == DownloadState.COMPLETED
    }
}

/** One titled run of downloads in the list. */
data class DownloadSection(val title: String, val items: List<DownloadTask>)

private val attentionStates = setOf(DownloadState.FAILED, DownloadState.CANCELLED)

/**
 * Splits downloads into the sections the list shows: what is running, what
 * needs attention, then finished ones grouped by the day they finished.
 * Empty sections are left out.
 */
fun groupDownloads(
    tasks: List<DownloadTask>,
    filter: DownloadFilter,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<DownloadSection> {
    val sections = mutableListOf<DownloadSection>()

    if (filter != DownloadFilter.DONE) {
        tasks.filter { it.state.isUnfinished }
            .sortedByDescending { it.createdAt }
            .takeIf { it.isNotEmpty() }
            ?.let { sections += DownloadSection("In progress", it) }
        tasks.filter { it.state in attentionStates }
            .sortedByDescending { it.updatedAt }
            .takeIf { it.isNotEmpty() }
            ?.let { sections += DownloadSection("Needs attention", it) }
    }

    if (filter != DownloadFilter.ACTIVE) {
        // Not LocalDate.ofInstant: Android has it only from API 34, and the app runs from 26.
        val today = now.atZone(zone).toLocalDate()
        val dayFormat = DateTimeFormatter.ofPattern("d MMM", locale)
        val byDay = linkedMapOf<LocalDate, MutableList<DownloadTask>>()
        tasks.filter { it.state == DownloadState.COMPLETED }
            .sortedByDescending { it.updatedAt }
            .forEach { task ->
                byDay.getOrPut(Instant.ofEpochMilli(task.updatedAt).atZone(zone).toLocalDate()) { mutableListOf() } += task
            }
        byDay.forEach { (day, items) -> sections += DownloadSection(dayTitle(day, today, dayFormat), items) }
    }

    return sections
}

private fun dayTitle(day: LocalDate, today: LocalDate, format: DateTimeFormatter): String = when (day) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> day.format(format)
}

/** One day of the Library's cards (Stage): its title, as the list's ("Today", "Yesterday", "14 Nov"), and its cards. */
data class LibraryDay(val title: String, val items: List<LibraryItem>)

/** The Library's cards by the day each was saved, newest first, as the list groups what is finished. */
fun libraryDays(
    items: List<LibraryItem>,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<LibraryDay> {
    val today = now.atZone(zone).toLocalDate()
    val format = DateTimeFormatter.ofPattern("d MMM", locale)
    val byDay = linkedMapOf<LocalDate, MutableList<LibraryItem>>()
    items.sortedByDescending { it.finishedAt }.forEach { item ->
        byDay.getOrPut(Instant.ofEpochMilli(item.finishedAt).atZone(zone).toLocalDate()) { mutableListOf() } += item
    }
    return byDay.map { (day, dayItems) -> LibraryDay(dayTitle(day, today, format), dayItems) }
}

/**
 * What the Library holds, under its title: "12 saved · 1.4 GB", led by what is saving now ("1 saving · 12 saved"):
 * "0 saved" alone, above a download at 38%, read as nothing happening. The size only when some is known.
 */
fun librarySummary(tasks: List<DownloadTask>): String {
    val saving = tasks.count { it.state.isActive || it.state == DownloadState.WAITING_FOR_NETWORK }
    val saved = tasks.filter { it.state == DownloadState.COMPLETED }
    val bytes = saved.sumOf { task -> (task.totalBytes?.takeIf { it > 0 } ?: task.downloadedBytes).coerceAtLeast(0) }
    return listOfNotNull(
        saving.takeIf { it > 0 }?.let { "$it saving" },
        "${saved.size} saved",
        bytes.takeIf { it > 0 }?.let(::formatFileSize),
    ).joinToString(" · ")
}

/** What the list calls a download: its title, or the file name for downloads saved before titles existed. */
fun displayTitle(task: DownloadTask): String =
    task.title?.takeIf { it.isNotBlank() } ?: task.fileName

/** Site the media came from, e.g. "youtube.com"; null when the address has no host. */
fun sourceHost(task: DownloadTask): String? =
    MediaUrlClassifier.hostOf(task.pageUrl ?: task.url)?.removePrefix("www.")

/** Facts shown under a finished download, as on its card in the grid: "YouTube · 720p · 48.0 MB". */
fun finishedDetails(task: DownloadTask): String {
    val size = (task.totalBytes?.takeIf { it > 0 } ?: task.downloadedBytes)
        .takeIf { it > 0 }
        ?.let { bytes -> formatFileSize(bytes) }
    val quality = task.qualityHeight?.takeIf { it >= 144 }?.let { "${it}p" }
    return listOfNotNull(sourceName(task), quality, size).joinToString(" · ")
}

/**
 * What a running download's card shows: how far it has got, or null when that can't be told (the bar then moves
 * on its own), the label on the left and the detail on the right.
 */
internal data class CardProgress(
    val fraction: Float?,
    val label: String,
    val detail: String,
    val rate: String = "",
)

/** The card's progress for [task], from what it is doing ([DownloadTask.step]) or, failing that, its bytes. */
internal fun progressOf(task: DownloadTask): CardProgress {
    val size = if (task.downloadedBytes > 0) formatFileSize(task.downloadedBytes) else ""
    return when (val step = task.step) {
        is DownloadStep.SavingAsMp4 -> CardProgress(step.fraction, "Saving as MP4 · ${percent(step.fraction)}", size)
        // An archive counts files, not bytes: it cannot know its size until every file has arrived.
        is DownloadStep.FindingPosts ->
            CardProgress(null, "Finding posts", if (step.found > 0) "${step.found} so far" else "")
        is DownloadStep.FetchingFiles ->
            if (step.packing) CardProgress(null, "Making the ZIP", formatFileSize(task.downloadedBytes))
            else CardProgress(
                step.saved.toFloat() / step.found,
                "${step.saved} of ${step.found} files",
                formatFileSize(task.downloadedBytes),
                rate = formatTransferRate(task.bytesPerSecond, task.downloadedBytes, null),
            )
        DownloadStep.Joining -> CardProgress(null, "Joining picture and sound", size)
        // Which half of a quality whose picture and sound come apart is on its way, as Chaya for Windows says it.
        DownloadStep.FetchingPicture -> transfer(task, "Picture")
        DownloadStep.FetchingSound -> transfer(task, "Sound")
        DownloadStep.FindingVideo -> CardProgress(null, "Finding video…", "")
        // How far it had got stays in sight: nobody sharing it for a while is not a start from nothing.
        DownloadStep.FindingPeople ->
            CardProgress(task.progressFraction.takeIf { it > 0f }, "Finding people who share it", size)
        is DownloadStep.FromPeople ->
            transfer(task, if (step.people == 1) "From 1 person" else "From ${step.people} people")
        is DownloadStep.GettingPart -> {
            if (step.downloadedBytes > 0L && step.totalBytes > 0L) {
                val fraction = (step.downloadedBytes.toFloat() / step.totalBytes).coerceIn(0f, 1f)
                CardProgress(
                    fraction = fraction,
                    label = "Getting ${step.label} · ${percent(fraction)}",
                    detail = "${formatFileSize(step.downloadedBytes)} of ${formatFileSize(step.totalBytes)}",
                )
            } else {
                val mb = ((step.totalBytes + 500_000L) / 1_000_000L).coerceAtLeast(1L)
                CardProgress(
                    fraction = null,
                    label = "Getting ${step.label}, $mb MB",
                    detail = "",
                )
            }
        }
        null -> transfer(task, null)
    }
}

/** Bytes on their way: the share of a known size, or a moving bar without one; [part] names the half fetched. */
private fun transfer(task: DownloadTask, part: String?): CardProgress {
    val total = task.totalBytes ?: 0L
    val rate = formatTransferRate(task.bytesPerSecond, task.downloadedBytes, task.totalBytes)
    return if (total > 0L) {
        val share = percent(task.progressFraction)
        CardProgress(
            task.progressFraction,
            part?.let { "$it · $share" } ?: share,
            "${formatFileSize(task.downloadedBytes)} of ${formatFileSize(total)}",
            rate = rate,
        )
    } else {
        CardProgress(
            null,
            part ?: "Downloading",
            if (task.downloadedBytes > 0) formatFileSize(task.downloadedBytes) else "",
            rate = rate,
        )
    }
}

private fun percent(fraction: Float) = "${(fraction.coerceIn(0f, 1f) * 100).toInt()}%"
