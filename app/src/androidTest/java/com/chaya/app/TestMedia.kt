package com.chaya.app

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import com.chaya.app.download.JoinContainer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Makes tiny but real media on the device, with its own encoders, and reads back what a media file holds.
 * Tests get genuine H.264, HEVC, AV1, VP9, AAC, and Opus without shipping fixtures or needing ffmpeg.
 */
object TestMedia {
    const val VIDEO_FRAMES = 30
    const val VIDEO_FPS = 15
    const val AUDIO_SECONDS = 2

    private const val TIMEOUT_US = 10_000L
    private const val GIVE_UP_AFTER_NANOS = 30_000_000_000L

    /** Whether this device exposes an encoder for [mimeType]. */
    fun hasEncoder(mimeType: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }

    /** A video-only file: [frames] frames of a moving gradient encoded as [mimeType]. */
    @OptIn(UnstableApi::class)
    fun pictureOnly(
        file: File,
        frames: Int = VIDEO_FRAMES,
        fps: Int = VIDEO_FPS,
        width: Int = 320,
        height: Int = 180,
        rotation: Int = 0,
        mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC,
        container: JoinContainer = JoinContainer.MP4,
    ) {
        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(mimeType)
        val sink = TrackSink.open(file, container, rotation)
        var codecStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            codecStarted = true

            val info = MediaCodec.BufferInfo()
            val frameBytes = width * height * 3 / 2
            val deadline = System.nanoTime() + GIVE_UP_AFTER_NANOS
            var started = false
            var submitted = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                check(System.nanoTime() < deadline) { "The video encoder took too long" }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val timeUs = submitted * 1_000_000L / fps
                        if (submitted == frames) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val image = requireNotNull(codec.getInputImage(index)) { "The encoder gave no input image" }
                            paint(image, submitted)
                            codec.queueInputBuffer(index, 0, frameBytes, timeUs, 0)
                            submitted++
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        sink.start(codec.outputFormat)
                        started = true
                    }
                    out >= 0 -> {
                        val data = requireNotNull(codec.getOutputBuffer(out))
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                        if (info.size > 0 && started) {
                            data.position(info.offset)
                            data.limit(info.offset + info.size)
                            sink.write(data, info)
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(out, false)
                    }
                }
            }
            sink.finish()
        } finally {
            runCatching { if (codecStarted) codec.stop() }
            runCatching { codec.release() }
            runCatching { sink.close() }
        }
    }

    /** An audio-only file: a 440 Hz tone, AAC-LC in M4A by default or Opus in WebM. */
    fun soundOnly(
        file: File,
        seconds: Int = AUDIO_SECONDS,
        sampleRate: Int = 44_100,
        mimeType: String = MediaFormat.MIMETYPE_AUDIO_AAC,
        container: JoinContainer = JoinContainer.MP4,
    ) {
        val format = MediaFormat.createAudioFormat(mimeType, sampleRate, 1).apply {
            if (mimeType == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
        }
        val codec = MediaCodec.createEncoderByType(mimeType)
        val outputFormat = when (container) {
            JoinContainer.MP4 -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            JoinContainer.WEBM -> MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        }
        val muxer = MediaMuxer(file.absolutePath, outputFormat)
        var codecStarted = false
        var muxerStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            codecStarted = true

            val info = MediaCodec.BufferInfo()
            val totalSamples = sampleRate * seconds
            val deadline = System.nanoTime() + GIVE_UP_AFTER_NANOS
            var track = -1
            var submitted = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                check(System.nanoTime() < deadline) { "The audio encoder took too long" }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = requireNotNull(codec.getInputBuffer(index))
                        buffer.clear()
                        buffer.order(ByteOrder.LITTLE_ENDIAN)
                        val timeUs = submitted * 1_000_000L / sampleRate
                        val count = minOf(buffer.capacity() / 2, 1024, totalSamples - submitted)
                        if (count <= 0) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            repeat(count) { i ->
                                val phase = 2.0 * PI * 440.0 * (submitted + i) / sampleRate
                                buffer.putShort((sin(phase) * 0.3 * Short.MAX_VALUE).toInt().toShort())
                            }
                            codec.queueInputBuffer(index, 0, count * 2, timeUs, 0)
                            submitted += count
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    out >= 0 -> {
                        val data = requireNotNull(codec.getOutputBuffer(out))
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                        if (info.size > 0 && muxerStarted) {
                            data.position(info.offset)
                            data.limit(info.offset + info.size)
                            muxer.writeSampleData(track, data, info)
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(out, false)
                    }
                }
            }
        } finally {
            runCatching { if (codecStarted) codec.stop() }
            runCatching { codec.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    /** Writes one encoded track to MP4 (via Media3 [Mp4Muxer]) or WebM (via Android [MediaMuxer]). */
    @OptIn(UnstableApi::class)
    private sealed class TrackSink {
        abstract fun start(format: MediaFormat)
        abstract fun write(data: ByteBuffer, info: MediaCodec.BufferInfo)
        abstract fun finish()
        abstract fun close()

        private class Mp4(file: File, private val rotation: Int) : TrackSink() {
            private val stream = FileOutputStream(file)
            private val muxer = Mp4Muxer.Builder(stream).build()
            private var track: Muxer.TrackToken? = null
            private var closed = false

            override fun start(format: MediaFormat) {
                if (rotation != 0) muxer.addMetadataEntry(Mp4OrientationData(rotation))
                track = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(format))
            }

            override fun write(data: ByteBuffer, info: MediaCodec.BufferInfo) {
                val token = requireNotNull(track) { "TrackSink.start must be called before write" }
                muxer.writeSampleData(token, data, info)
            }

            override fun finish() {
                muxer.close()
                closed = true
            }

            override fun close() {
                if (!closed) {
                    runCatching { muxer.close() }
                    runCatching { stream.close() }
                }
            }
        }

        private class Webm(file: File) : TrackSink() {
            private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
            private var track = -1
            private var started = false
            private var stopped = false

            override fun start(format: MediaFormat) {
                track = muxer.addTrack(format)
                muxer.start()
                started = true
            }

            override fun write(data: ByteBuffer, info: MediaCodec.BufferInfo) {
                muxer.writeSampleData(track, data, info)
            }

            override fun finish() {
                if (started) {
                    muxer.stop()
                    stopped = true
                }
            }

            override fun close() {
                if (started && !stopped) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }

        companion object {
            fun open(file: File, container: JoinContainer, rotation: Int): TrackSink = when (container) {
                JoinContainer.MP4 -> Mp4(file, rotation)
                JoinContainer.WEBM -> Webm(file)
            }
        }
    }

    /** Fills one raw frame: a diagonal gradient that shifts with [frame], on neutral colour. */
    private fun paint(image: Image, frame: Int) {
        image.planes.forEachIndexed { index, plane ->
            val width = if (index == 0) image.width else image.width / 2
            val height = if (index == 0) image.height else image.height / 2
            val buffer = plane.buffer
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val value = if (index == 0) (x + y + frame * 6) and 0xFF else 128
                    buffer.put(y * plane.rowStride + x * plane.pixelStride, value.toByte())
                }
            }
        }
    }

    /** What a media file holds, as a media framework reads it back. */
    class Inspection(
        val mimeTypes: List<String>,
        /** Sample times in microseconds, per track. */
        val sampleTimesUs: List<List<Long>>,
        val durationMs: Long?,
        val rotation: Int?,
    ) {
        fun trackOf(mimePrefix: String): Int = mimeTypes.indexOfFirst { it.startsWith(mimePrefix) }

        fun times(mimePrefix: String): List<Long> = sampleTimesUs.getOrElse(trackOf(mimePrefix)) { emptyList() }
    }

    fun inspect(file: File): Inspection {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val mimeTypes = (0 until extractor.trackCount).map {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
            repeat(extractor.trackCount) { extractor.selectTrack(it) }
            val times = List(extractor.trackCount) { mutableListOf<Long>() }
            while (true) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                times[track] += extractor.sampleTime
                if (!extractor.advance()) break
            }
            val (durationMs, rotation) = metadata(file)
            return Inspection(mimeTypes, times, durationMs, rotation)
        } finally {
            extractor.release()
        }
    }

    /** The file's duration in milliseconds and its picture rotation, when it says. */
    private fun metadata(file: File): Pair<Long?, Int?> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            return retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() to
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        } finally {
            retriever.release()
        }
    }
}
