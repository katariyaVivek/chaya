package com.chaya.app.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale

/** Container format produced when joining a separate picture track and sound track. */
enum class JoinContainer {
    MP4,
    WEBM,
    ;

    companion object {
        /** Picks the container from a target file's name (such as `video.webm` or `video.mp4`). */
        fun forFile(file: File): JoinContainer =
            if (file.extension.equals("webm", ignoreCase = true)) WEBM else MP4
    }
}

/** Joins a file that has only a picture and a file that has only sound into one container file. */
interface MediaMerger {
    /**
     * Writes [picture] and [sound] into [output] as one [container] file without re-encoding.
     * @throws CombineException when they cannot be joined; nothing is left at [output] in that case.
     */
    fun merge(
        picture: File,
        sound: File,
        output: File,
        container: JoinContainer = JoinContainer.MP4,
    )
}

/** The picture and the sound could not be joined into one file. */
class CombineException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Joins tracks without re-encoding: MP4 outputs (H.264, HEVC, AV1 with AAC) use Media3's [Mp4Muxer] so
 * every Android version from API 26 onward behaves uniformly and throws catchable exceptions instead of
 * aborting natively; WebM outputs (VP8, VP9 with Opus or Vorbis) use Android's [MediaMuxer].
 *
 * The picture and the sound are interleaved by timestamp so the result plays and seeks smoothly instead of
 * holding all the picture first.
 */
class Mp4Merger : MediaMerger {

    override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
        val pictureSource = MediaExtractor()
        val soundSource = MediaExtractor()
        try {
            pictureSource.setDataSource(picture.absolutePath)
            soundSource.setDataSource(sound.absolutePath)
            val pictureTrack = firstTrack(pictureSource, "video/")
                ?: throw CombineException("There is no picture in ${picture.name}")
            val soundTrack = firstTrack(soundSource, "audio/")
                ?: throw CombineException("There is no sound in ${sound.name}")
            pictureSource.selectTrack(pictureTrack)
            soundSource.selectTrack(soundTrack)
            val pictureFormat = pictureSource.getTrackFormat(pictureTrack)
            val soundFormat = soundSource.getTrackFormat(soundTrack)

            output.delete()
            when (container) {
                JoinContainer.MP4 -> mergeMp4(picture, pictureSource, pictureFormat, soundSource, soundFormat, output)
                JoinContainer.WEBM -> mergeWebm(pictureSource, pictureFormat, soundSource, soundFormat, output)
            }
        } catch (e: CombineException) {
            output.delete()
            throw e
        } catch (e: Exception) {
            output.delete()
            throw CombineException("Couldn't combine ${picture.name} and ${sound.name}", e)
        } finally {
            runCatching { pictureSource.release() }
            runCatching { soundSource.release() }
        }
    }

    @OptIn(UnstableApi::class)
    private fun mergeMp4(
        picture: File,
        pictureSource: MediaExtractor,
        pictureFormat: MediaFormat,
        soundSource: MediaExtractor,
        soundFormat: MediaFormat,
        output: File,
    ) {
        requireMp4AudioMime(soundFormat.getString(MediaFormat.KEY_MIME))
        val stream = FileOutputStream(output)
        var muxer: Mp4Muxer? = null
        var closed = false
        try {
            val writer = Mp4Muxer.Builder(stream).build()
            muxer = writer
            rotationOf(picture)?.let { writer.addMetadataEntry(Mp4OrientationData(it)) }
            val pictureOut = writer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(pictureFormat))
            val soundOut = writer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(soundFormat))

            copyInterleaved(
                first = pictureSource,
                second = soundSource,
                bufferSize = bufferSizeFor(pictureFormat, soundFormat),
            ) { isFirst, buffer, info ->
                writer.writeSampleData(if (isFirst) pictureOut else soundOut, buffer, info)
            }
            writer.close()
            closed = true
        } finally {
            if (!closed) {
                if (muxer != null) {
                    runCatching { muxer.close() }
                } else {
                    runCatching { stream.close() }
                }
            }
        }
    }

    private fun mergeWebm(
        pictureSource: MediaExtractor,
        pictureFormat: MediaFormat,
        soundSource: MediaExtractor,
        soundFormat: MediaFormat,
        output: File,
    ) {
        var muxer: MediaMuxer? = null
        var started = false
        var finished = false
        try {
            // Android's MediaMuxer supports setOrientationHint only for MP4, so omit it for WebM.
            val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
            muxer = writer
            val pictureOut = writer.addTrack(pictureFormat)
            val soundOut = writer.addTrack(soundFormat)
            writer.start()
            started = true

            copyInterleaved(
                first = pictureSource,
                second = soundSource,
                bufferSize = bufferSizeFor(pictureFormat, soundFormat),
            ) { isFirst, buffer, info ->
                writer.writeSampleData(if (isFirst) pictureOut else soundOut, buffer, info)
            }
            writer.stop()
            finished = true
        } finally {
            if (started && !finished) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun firstTrack(extractor: MediaExtractor, mimePrefix: String): Int? =
        (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
        }

    /** Writes whichever source has the earlier next sample, so the two stay in step. */
    private inline fun copyInterleaved(
        first: MediaExtractor,
        second: MediaExtractor,
        bufferSize: Int,
        write: (isFirst: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) -> Unit,
    ) {
        val buffer = ByteBuffer.allocateDirect(bufferSize)
        val info = MediaCodec.BufferInfo()
        var firstTime = first.sampleTime
        var secondTime = second.sampleTime
        while (firstTime >= 0 || secondTime >= 0) {
            val useFirst = secondTime < 0 || (firstTime in 0L..secondTime)
            val source = if (useFirst) first else second
            buffer.clear()
            val size = source.readSampleData(buffer, 0)
            if (size < 0) {
                if (useFirst) firstTime = -1 else secondTime = -1
                continue
            }
            buffer.position(0)
            buffer.limit(size)
            val keyFrame = (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            info.set(0, size, source.sampleTime, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            write(useFirst, buffer, info)
            source.advance()
            if (useFirst) firstTime = source.sampleTime else secondTime = source.sampleTime
        }
    }

    /** Large enough for the biggest sample either track says it has, within sane limits. */
    private fun bufferSizeFor(vararg formats: MediaFormat): Int {
        val advertised = formats.maxOf { format ->
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        }
        return advertised.coerceIn(MIN_SAMPLE_BUFFER_BYTES, MAX_SAMPLE_BUFFER_BYTES)
    }

    /** A portrait video recorded sideways says so in its metadata; keep that, or it would play rotated. */
    private fun rotationOf(file: File): Int? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()
                ?.takeIf { it == 90 || it == 180 || it == 270 }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    companion object {
        private const val MIN_SAMPLE_BUFFER_BYTES = 2 * 1024 * 1024
        private const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024

        /** Picture codecs that Media3's [Mp4Muxer] can join into an MP4 on every phone Chaya runs on. */
        fun canJoinMp4Picture(videoCodec: String?): Boolean {
            val codec = videoCodec?.lowercase(Locale.ROOT) ?: return false
            return codec.startsWith("avc1") ||
                codec.startsWith("avc3") ||
                codec.startsWith("hvc1") ||
                codec.startsWith("hev1") ||
                codec.startsWith("av01")
        }

        /** Sound codecs that Media3's [Mp4Muxer] can join into an MP4 on every phone Chaya runs on. */
        fun canJoinMp4Audio(audioCodec: String?): Boolean {
            val codec = audioCodec?.trim()?.lowercase(Locale.ROOT) ?: return false
            return codec == "aac" ||
                codec.startsWith("aac.") ||
                codec == "mp4a.40" ||
                codec.startsWith("mp4a.40.")
        }

        /** Whether an extracted audio track MIME type is AAC that Media3's [Mp4Muxer] can write into MP4. */
        internal fun isMp4AudioMime(mime: String?): Boolean =
            mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true)

        /** Verifies that an extracted MP4 audio track uses AAC before calling [Mp4Muxer.addTrack]. */
        internal fun requireMp4AudioMime(mime: String?) {
            if (!isMp4AudioMime(mime)) {
                throw CombineException(
                    "Unsupported MP4 audio track (${mime ?: "unknown"}); expected ${MediaFormat.MIMETYPE_AUDIO_AAC}",
                )
            }
        }

        /** Picture codecs that Android's [MediaMuxer] can join into a WebM on every phone Chaya runs on. */
        fun canJoinWebmPicture(videoCodec: String?): Boolean {
            val codec = videoCodec?.lowercase(Locale.ROOT) ?: return false
            return codec.startsWith("vp8") ||
                codec.startsWith("vp9") ||
                codec.startsWith("vp09")
        }

        /** Whether the merger can join a picture track with [videoCodec] into MP4 or WebM. */
        fun canJoinPicture(videoCodec: String?): Boolean =
            canJoinMp4Picture(videoCodec) || canJoinWebmPicture(videoCodec)
    }
}
