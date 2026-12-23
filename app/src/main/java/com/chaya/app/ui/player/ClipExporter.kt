package com.chaya.app.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMuxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.chaya.app.subtitles.CaptionCue
import com.chaya.app.subtitles.CaptionLook
import com.chaya.app.subtitles.CaptionLooks
import com.chaya.app.subtitles.ClipExport
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.SubtitleWord
import com.chaya.app.subtitles.Subtitles
import com.chaya.app.subtitles.WordMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A clip could not be saved as a video, in words. */
class ClipExportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * A clip saved as a video of its own with Media3 Transformer, on the phone's own hardware encoder: cut from the saved
 * video, its subtitles (and their translation, under them) drawn on as an overlay, and, with a size to fit, at the bit
 * rate and picture size [ClipExport.fit] works out. No ffmpeg.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object ClipExporter {
    /** How many times a clip is encoded, each at a lower bit rate, before Chaya says it can't fit the size asked. */
    private const val FIT_TRIES = 3

    /** What a clip is made from: the video, the span, the lines to draw (none for a clean cut), a size in MB, and caption style. */
    class Job(
        val video: Uri,
        val start: Long,
        val end: Long,
        val lines: List<SubtitleLine>,
        val sizeMb: Int?,
        val out: File,
        val look: CaptionLook = CaptionLook.BOX,
        val words: List<SubtitleWord> = emptyList(),
        val translated: List<String?>? = null,
    )

    /** The picture's size and whether it has sound, as the phone reads them. */
    private class Probe(val width: Int, val height: Int, val sound: Boolean)

    private fun probe(context: Context, video: Uri): Probe {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, video)
            fun read(key: Int) = retriever.extractMetadata(key)?.toIntOrNull()
            val rotated = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.let { it % 180 != 0 } == true
            val w = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: throw ClipExportException("This video has no picture to cut.")
            val h = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: throw ClipExportException("This video has no picture to cut.")
            val sound = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            return if (rotated) Probe(h, w, sound) else Probe(w, h, sound)
        } catch (e: RuntimeException) {
            throw ClipExportException("Chaya couldn't read this video.", e)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Saves [job], reporting how far from 0 to 1; cancelling stops it. */
    suspend fun export(context: Context, job: Job, onProgress: (Float) -> Unit) {
        val app = context.applicationContext
        val probe = withContext(Dispatchers.IO) { probe(app, job.video) }
        val length = (job.end - job.start).coerceAtLeast(1)
        val fit = job.sizeMb?.let { mb ->
            ClipExport.fit(mb * 1_000_000L, length, probe.width, probe.height, probe.sound)
                ?: throw ClipExportException("This clip is too long to fit in $mb MB. Trim it, or choose a larger size.")
        }
        // Made anew for each encode: the subtitles' overlay keeps what it last drew.
        fun item(): EditedMediaItem {
            val videoEffects = buildList {
                if (fit != null && (fit.width != probe.width || fit.height != probe.height)) {
                    add(Presentation.createForWidthAndHeight(fit.width, fit.height, Presentation.LAYOUT_SCALE_TO_FIT))
                }
                if (job.lines.isNotEmpty()) {
                    val cues = CaptionLooks.cues(job.lines, job.translated, job.words, job.look, job.start, job.end)
                    if (cues.isNotEmpty()) add(OverlayEffect(listOf(SubtitleBurn(cues, job.look))))
                }
            }
            return EditedMediaItem.Builder(
                MediaItem.Builder()
                    .setUri(job.video)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(job.start).setEndPositionMs(job.end).build(),
                    )
                    .build(),
            ).setEffects(Effects(emptyList(), videoEffects)).build()
        }
        val width = fit?.width ?: probe.width
        val height = fit?.height ?: probe.height
        var bitRate = fit?.video ?: ClipExport.bitRate(width, height)
        // Android raises a varying bit rate it finds too low for the picture, which made clips bigger than asked. A
        // constant one it leaves alone.
        var constant = fit != null
        var triesLeft = FIT_TRIES
        while (true) {
            try {
                encode(app, item(), bitRate, constant, fit?.audio ?: 0, job.out, onProgress)
            } catch (e: ClipExportException) {
                // A phone whose encoder has no constant rate still gets its clip, if it comes out small enough.
                if (!constant) throw e
                constant = false
                continue
            }
            if (!job.out.isFile || job.out.length() == 0L) throw ClipExportException("The saved clip is empty.")
            // The encoder decides how closely it keeps to a bit rate, so the size asked for is checked, not assumed.
            val limit = job.sizeMb?.let { it * 1_000_000L } ?: break
            val saved = job.out.length()
            if (saved <= limit) break
            triesLeft--
            val lower = ClipExport.lowerBitRate(bitRate, saved, limit)
            if (triesLeft == 0 || lower == null) {
                job.out.delete()
                throw ClipExportException("Chaya couldn't fit this clip in ${job.sizeMb} MB. Trim it, or choose a larger size.")
            }
            bitRate = lower
        }
        onProgress(1f)
    }

    /**
     * One encode of [item] into [out], with the picture at [video] bits a second ([constant], or varying around it) and
     * the sound at [audio] (0: as it comes).
     */
    private suspend fun encode(
        app: Context,
        item: EditedMediaItem,
        video: Int,
        constant: Boolean,
        audio: Int,
        out: File,
        onProgress: (Float) -> Unit,
    ) {
        val picture = VideoEncoderSettings.Builder().setBitrate(video)
        if (constant) picture.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        val encoders = DefaultEncoderFactory.Builder(app)
            .setRequestedVideoEncoderSettings(picture.build())
            .apply { if (audio > 0) setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(audio).build()) }
            .build()
        out.parentFile?.mkdirs()
        out.delete()
        withContext(Dispatchers.Main) {
            coroutineScope {
                val transformer = Transformer.Builder(app)
                    .setEncoderFactory(encoders)
                    .setMuxerFactory(InAppMuxer.Factory.Builder().build())
                    .build()
                val progress = launch {
                    val holder = ProgressHolder()
                    while (isActive) {
                        delay(250)
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                    }
                }
                try {
                    run(transformer, item, out)
                } finally {
                    progress.cancel()
                }
            }
        }
    }

    private suspend fun run(transformer: Transformer, item: EditedMediaItem, out: File): ExportResult =
        suspendCancellableCoroutine { continuation ->
            transformer.addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (continuation.isActive) continuation.resume(exportResult)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            ClipExportException("Chaya couldn't make the clip (${exportException.errorCodeName}).", exportException),
                        )
                    }
                }
            })
            continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { transformer.cancel() } }
            transformer.start(item, out.absolutePath)
        }

    /** Writes the clip's subtitles as an SRT timed from 0:00. */
    fun writeSrt(lines: List<SubtitleLine>, start: Long, end: Long, out: File) {
        out.parentFile?.mkdirs()
        out.writeText(Subtitles.toSrt(ClipExport.inside(lines, start, end)))
    }
}

/**
 * The clip's subtitles drawn on its frames with Android [Canvas] inside Media3's [BitmapOverlay]:
 * - Static looks ([CaptionLook.BOX], [CaptionLook.OUTLINE], [CaptionLook.LARGE]) and edited/unmatched lines draw once per cue.
 * - Discrete word looks ([CaptionLook.HIGHLIGHT], [CaptionLook.ONE_AT_A_TIME]) draw once per active word.
 * - Continuous word looks ([CaptionLook.KARAOKE], [CaptionLook.POP]) draw per frame onto a single reused [Bitmap] buffer.
 * - Bilingual cues animate only the primary language and draw the translation statically below it in the same block.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SubtitleBurn(
    private val cues: List<CaptionCue>,
    private val look: CaptionLook = CaptionLook.BOX,
) : BitmapOverlay() {
    private var frame = Size(1280, 720)
    private var buffer: Bitmap? = null
    private var canvas: Canvas? = null
    private var empty: Bitmap? = null
    private var cachedCue = -1
    private var cachedWord = Int.MIN_VALUE
    private var hasDrawn = false

    override fun configure(videoSize: Size) {
        super.configure(videoSize)
        if (videoSize != frame) {
            buffer?.recycle()
            buffer = null
            canvas = null
            empty?.recycle()
            empty = null
            cachedCue = -1
            cachedWord = Int.MIN_VALUE
            hasDrawn = false
            frame = videoSize
        }
    }

    override fun release() {
        super.release()
        buffer?.recycle()
        buffer = null
        canvas = null
        empty?.recycle()
        empty = null
    }

    private fun emptyBitmap(): Bitmap =
        empty ?: createBitmap(frame.width, frame.height).also { empty = it }

    private fun reusableCanvas(): Pair<Bitmap, Canvas> {
        val existing = buffer
        val existingCanvas = canvas
        if (existing != null && existingCanvas != null) return existing to existingCanvas
        val created = createBitmap(frame.width, frame.height)
        val createdCanvas = Canvas(created)
        buffer = created
        canvas = createdCanvas
        return created to createdCanvas
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val ms = presentationTimeUs / 1000L
        val index = cues.indexOfLast { ms >= it.start && ms < it.end }
        if (index < 0) return emptyBitmap()
        val cue = cues[index]
        val words = cue.words
        val animate = look.byWord && !words.isNullOrEmpty()
        if (!animate) {
            if (hasDrawn && cachedCue == index && cachedWord == -1) return buffer!!
            val (bmp, c) = reusableCanvas()
            bmp.eraseColor(Color.TRANSPARENT)
            drawStatic(c, cue)
            cachedCue = index
            cachedWord = -1
            hasDrawn = true
            return bmp
        }
        val activeWord = CaptionLooks.activeWordIndex(words, ms)
        if (!look.isContinuous) {
            val wordKey = activeWord ?: -1
            if (hasDrawn && cachedCue == index && cachedWord == wordKey) return buffer!!
            val (bmp, c) = reusableCanvas()
            bmp.eraseColor(Color.TRANSPARENT)
            drawAnimated(c, cue, words, activeWord, ms)
            cachedCue = index
            cachedWord = wordKey
            hasDrawn = true
            return bmp
        }
        val (bmp, c) = reusableCanvas()
        bmp.eraseColor(Color.TRANSPARENT)
        drawAnimated(c, cue, words, activeWord, ms)
        cachedCue = index
        cachedWord = Int.MIN_VALUE
        hasDrawn = true
        return bmp
    }

    private fun textPaint(size: Float, fillColor: Int = Color.WHITE): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        textSize = size
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun strokePaint(size: Float): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = size
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeMiter = 4f
        strokeWidth = maxOf(2f, size * 0.14f)
        setShadowLayer(size * 0.08f, 0f, size * 0.04f, Color.argb(180, 0, 0, 0))
    }

    private fun staticLayout(text: String, paint: TextPaint, widest: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, widest)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()

    private fun drawStatic(c: Canvas, cue: CaptionCue) {
        val narrow = minOf(frame.width, frame.height)
        val primarySize = narrow * look.sizeFraction
        val widest = (frame.width * 0.86f).toInt().coerceAtLeast(1)
        val bottomMargin = frame.height * (if (look.raised) 0.16f else 0.06f)
        val x = (frame.width - widest) / 2f

        if (look.boxed) {
            val combined = if (cue.translation != null) "${cue.text}\n${cue.translation}" else cue.text
            val paint = textPaint(primarySize)
            val layout = staticLayout(combined, paint, widest)
            val pad = primarySize * 0.35f
            val bottom = frame.height - bottomMargin
            val top = bottom - layout.height
            var left = Float.MAX_VALUE
            var right = 0f
            for (line in 0 until layout.lineCount) {
                left = minOf(left, layout.getLineLeft(line))
                right = maxOf(right, layout.getLineRight(line))
            }
            val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(158, 0, 0, 0) }
            c.drawRoundRect(RectF(x + left - pad, top - pad / 2, x + right + pad, bottom + pad / 2), pad, pad, band)
            c.withTranslation(x, top) { layout.draw(this) }
            return
        }

        val primaryFill = textPaint(primarySize)
        val primaryStroke = strokePaint(primarySize)
        val primaryFillLayout = staticLayout(cue.text, primaryFill, widest)
        val primaryStrokeLayout = staticLayout(cue.text, primaryStroke, widest)

        val translation = cue.translation
        val trSize = if (look == CaptionLook.ONE_AT_A_TIME) narrow * 0.052f else primarySize * 0.92f
        val trFill = translation?.let { staticLayout(it, textPaint(trSize), widest) }
        val trStroke = translation?.let { staticLayout(it, strokePaint(trSize), widest) }
        val gap = if (trFill != null) primarySize * 0.25f else 0f

        val blockBottom = frame.height - bottomMargin
        val trHeight = trFill?.height?.toFloat() ?: 0f
        val trTop = blockBottom - trHeight
        val primaryTop = (if (trFill != null) trTop - gap else blockBottom) - primaryFillLayout.height

        c.withTranslation(x, primaryTop) {
            primaryStrokeLayout.draw(this)
            primaryFillLayout.draw(this)
        }
        if (trFill != null && trStroke != null) {
            c.withTranslation(x, trTop) {
                trStroke.draw(this)
                trFill.draw(this)
            }
        }
    }

    private data class PlacedWord(val index: Int, val word: SubtitleWord, val xOffset: Float, val width: Float)
    private data class WordRow(val words: List<PlacedWord>, val totalWidth: Float)

    private fun layoutWords(indices: IntRange, words: List<SubtitleWord>, paint: TextPaint, maxWidth: Float): List<WordRow> {
        val spaceWidth = paint.measureText(" ")
        val rows = mutableListOf<WordRow>()
        val current = mutableListOf<PlacedWord>()
        var rowWidth = 0f
        for (i in indices) {
            val w = words[i]
            val width = paint.measureText(w.text)
            if (current.isNotEmpty() && rowWidth + spaceWidth + width > maxWidth) {
                rows += WordRow(current.toList(), rowWidth)
                current.clear()
                rowWidth = 0f
            }
            val xOffset = if (current.isEmpty()) 0f else rowWidth + spaceWidth
            current += PlacedWord(i, w, xOffset, width)
            rowWidth = xOffset + width
        }
        if (current.isNotEmpty()) rows += WordRow(current.toList(), rowWidth)
        return rows
    }

    private fun drawAnimated(c: Canvas, cue: CaptionCue, words: List<SubtitleWord>, activeWord: Int?, ms: Long) {
        val narrow = minOf(frame.width, frame.height)
        val primarySize = narrow * look.sizeFraction
        val widest = (frame.width * 0.86f).toInt().coerceAtLeast(1)
        val bottomMargin = frame.height * (if (look.raised) 0.16f else 0.06f)

        val fillWhite = textPaint(primarySize, Color.WHITE)
        val fillAccent = textPaint(primarySize, CaptionLooks.ACCENT_YELLOW)
        val stroke = strokePaint(primarySize)
        val fm = fillWhite.fontMetrics
        val rowHeight = fm.descent - fm.ascent
        val rowStep = rowHeight * 1.15f

        val shownRange = if (look.motion == WordMotion.ALONE) {
            CaptionLooks.groupFor(cue.groups, activeWord)
        } else {
            words.indices
        }
        val rows = layoutWords(shownRange, words, fillWhite, widest.toFloat())

        val translation = cue.translation
        val trSize = if (look == CaptionLook.ONE_AT_A_TIME) narrow * 0.052f else primarySize * 0.92f
        val trFill = translation?.let { staticLayout(it, textPaint(trSize), widest) }
        val trStroke = translation?.let { staticLayout(it, strokePaint(trSize), widest) }
        val gap = if (trFill != null) primarySize * 0.25f else 0f

        val blockBottom = frame.height - bottomMargin
        val trHeight = trFill?.height?.toFloat() ?: 0f
        val trTop = blockBottom - trHeight
        val primaryBottom = if (trFill != null) trTop - gap else blockBottom
        val primaryHeight = if (rows.isEmpty()) 0f else rows.size * rowStep - (rowStep - rowHeight)
        val primaryTop = primaryBottom - primaryHeight

        rows.forEachIndexed { r, row ->
            val rowX = (frame.width - row.totalWidth) / 2f
            val baselineY = primaryTop + r * rowStep - fm.ascent
            for (placed in row.words) {
                val wordX = rowX + placed.xOffset
                val text = placed.word.text
                when (look.motion) {
                    WordMotion.HIGHLIGHT, WordMotion.ALONE -> {
                        val paint = if (placed.index == activeWord) fillAccent else fillWhite
                        c.drawText(text, wordX, baselineY, stroke)
                        c.drawText(text, wordX, baselineY, paint)
                    }
                    WordMotion.POP -> {
                        if (placed.index == activeWord) {
                            val scale = CaptionLooks.popScale(placed.word, ms)
                            val cx = wordX + placed.width / 2f
                            val cy = baselineY + (fm.ascent + fm.descent) / 2f
                            c.withScale(scale, scale, cx, cy) {
                                drawText(text, wordX, baselineY, stroke)
                                drawText(text, wordX, baselineY, fillAccent)
                            }
                        } else {
                            c.drawText(text, wordX, baselineY, stroke)
                            c.drawText(text, wordX, baselineY, fillWhite)
                        }
                    }
                    WordMotion.FILL -> {
                        val fill = CaptionLooks.karaokeFill(placed.word, ms)
                        c.drawText(text, wordX, baselineY, stroke)
                        when {
                            fill <= 0f -> c.drawText(text, wordX, baselineY, fillWhite)
                            fill >= 1f -> c.drawText(text, wordX, baselineY, fillAccent)
                            else -> {
                                c.drawText(text, wordX, baselineY, fillWhite)
                                c.withClip(
                                    wordX,
                                    baselineY + fm.ascent - stroke.strokeWidth,
                                    wordX + placed.width * fill,
                                    baselineY + fm.descent + stroke.strokeWidth,
                                ) {
                                    drawText(text, wordX, baselineY, fillAccent)
                                }
                            }
                        }
                    }
                    WordMotion.NONE -> {
                        c.drawText(text, wordX, baselineY, stroke)
                        c.drawText(text, wordX, baselineY, fillWhite)
                    }
                }
            }
        }

        if (trFill != null && trStroke != null) {
            val x = (frame.width - widest) / 2f
            c.withTranslation(x, trTop) {
                trStroke.draw(this)
                trFill.draw(this)
            }
        }
    }
}
