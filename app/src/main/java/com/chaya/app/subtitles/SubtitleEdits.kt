package com.chaya.app.subtitles

/**
 * Subtitles put right from the player ([SubtitleFixes]), written to the file Chaya keeps with the video, so the player,
 * the transcript and the Library's search all read them. Each change keeps the file as it was before it, so Undo puts
 * it back exactly: the last [UNDOS] changes of each video, while the app runs, as on Windows. Plain Kotlin, no Android.
 */
class SubtitleEdits(private val store: SubtitleStore) {

    /** What the person asked to change: its new lines from the old, or null when it cannot be done. */
    fun interface Change {
        fun of(lines: List<SubtitleLine>): List<SubtitleLine>?
    }

    private data class Snapshot(val name: String, val srt: String, val words: String?, val wordsChanged: Boolean)

    /** Each video's files as they were before each change, the latest last. */
    private val undos = HashMap<Long, ArrayDeque<Snapshot>>()

    /**
     * Changes download [id]'s subtitles by [change], keeping them as they were for Undo. Their lines after; null when
     * the video has none, the change cannot be made, or the file could not be written (nothing changed then).
     */
    @Synchronized
    fun change(id: Long, change: Change): List<SubtitleLine>? = apply(id, change, retime = null)

    /**
     * Shifts or stretches download [id]'s subtitles by [retime], keeping `<id>.words.json` synchronized when present,
     * and recording both files for Undo.
     */
    @Synchronized
    fun retime(id: Long, retime: Retime): List<SubtitleLine>? = apply(id, Change { retime.apply(it) }, retime = retime)

    private fun apply(id: Long, change: Change, retime: Retime?): List<SubtitleLine>? {
        val (name, before) = store.raw(id) ?: return null
        val lines = Subtitles.parse(before)
        val changed = change.of(lines) ?: return null
        if (changed == lines) return lines
        val beforeWords = if (retime != null) store.rawWords(id) else null
        if (!store.write(id, name, Subtitles.toSrt(changed))) return null
        var wordsChanged = false
        if (retime != null && beforeWords != null) {
            val retimedWords = retime.applyWords(CaptionLooks.decodeWords(beforeWords))
            store.saveWords(id, retimedWords)
            wordsChanged = true
        }
        val kept = undos.getOrPut(id) { ArrayDeque() }
        kept.addLast(Snapshot(name, before, beforeWords, wordsChanged))
        if (kept.size > UNDOS) kept.removeFirst()
        return changed
    }

    /** Puts download [id]'s subtitles back as they were before its last change. Their lines after; null with nothing to undo. */
    @Synchronized
    fun undo(id: Long): List<SubtitleLine>? {
        val kept = undos[id] ?: return null
        val snapshot = kept.removeLastOrNull() ?: return null
        if (kept.isEmpty()) undos.remove(id)
        if (!store.write(id, snapshot.name, snapshot.srt)) {
            kept.addLast(snapshot)
            undos[id] = kept
            return null
        }
        if (snapshot.wordsChanged) {
            store.writeWordsRaw(id, snapshot.words)
        }
        return Subtitles.parse(snapshot.srt)
    }

    /** How many of download [id]'s changes can be undone. */
    @Synchronized
    fun undoable(id: Long): Int = undos[id]?.size ?: 0

    /** A download deleted: its changes can no longer be undone. */
    @Synchronized
    fun forget(id: Long) {
        undos.remove(id)
    }

    companion object {
        /** The most changes of one video that can be undone. */
        const val UNDOS = 20
    }
}
