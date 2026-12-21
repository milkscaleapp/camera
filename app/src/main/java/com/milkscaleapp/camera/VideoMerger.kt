package com.milkscaleapp.camera

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Joins CameraX MP4 segments into one MP4 without re-encoding.
 * All segments are recorded with the same quality settings.
 */
object VideoMerger {
    fun merge(inputs: List<File>, output: File) {
        require(inputs.isNotEmpty()) { "No video segments to join" }
        if (inputs.size == 1) {
            inputs.first().copyTo(output, overwrite = true)
            return
        }

        val first = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            first.setDataSource(inputs.first().absolutePath)
            val formats = mutableMapOf<String, MediaFormat>()
            val outputTracks = mutableMapOf<String, Int>()
            for (i in 0 until first.trackCount) {
                val format = first.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    formats[mime] = format
                }
            }
            require(formats.keys.any { it.startsWith("video/") }) { "First segment has no video track" }

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            formats.forEach { (mime, format) -> outputTracks[mime] = muxer.addTrack(format) }
            muxer.start()

            var timeOffsetUs = 0L
            for (file in inputs) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    val inputTracks = mutableMapOf<Int, Int>()
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        val outTrack = outputTracks[mime] ?: continue
                        extractor.selectTrack(i)
                        inputTracks[i] = outTrack
                    }

                    val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
                    val info = MediaCodec.BufferInfo()
                    var segmentEndUs = 0L
                    while (true) {
                        val inTrack = extractor.sampleTrackIndex
                        if (inTrack < 0) break
                        val outTrack = inputTracks[inTrack]
                        if (outTrack == null) {
                            extractor.advance()
                            continue
                        }
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = extractor.sampleTime
                        info.set(0, size, pts + timeOffsetUs, extractor.sampleFlags)
                        muxer.writeSampleData(outTrack, buffer, info)
                        segmentEndUs = maxOf(segmentEndUs, pts)
                        if (!extractor.advance()) break
                    }
                    timeOffsetUs += segmentEndUs + 1L
                } finally {
                    extractor.release()
                }
            }
            muxer.stop()
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            first.release()
        }
    }
}
