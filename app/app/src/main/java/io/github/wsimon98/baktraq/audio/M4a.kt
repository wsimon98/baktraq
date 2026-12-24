package io.github.wsimon98.baktraq.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileInputStream

/** Encode a 16-bit mono PCM WAV (as written by SegmentRing) to AAC in an .m4a file. */
object M4a {
    fun fromWav(wav: File, out: File, rate: Int = 16_000, bitRate: Int = 48_000) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxing = false
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            val info = MediaCodec.BufferInfo()
            FileInputStream(wav).use { ins ->
                var skip = 44L
                while (skip > 0) { val s = ins.skip(skip); if (s <= 0) break; skip -= s }
                val buf = ByteArray(8_192)
                var samples = 0L
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val ix = codec.dequeueInputBuffer(10_000)
                        if (ix >= 0) {
                            val ib = codec.getInputBuffer(ix)!!
                            ib.clear()
                            val n = ins.read(buf, 0, minOf(buf.size, ib.remaining()) and 1.inv())
                            val pts = samples * 1_000_000L / rate
                            if (n <= 0) {
                                codec.queueInputBuffer(ix, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                ib.put(buf, 0, n)
                                codec.queueInputBuffer(ix, 0, n, pts, 0)
                                samples += n / 2
                            }
                        }
                    }
                    val ox = codec.dequeueOutputBuffer(info, 10_000)
                    if (ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start(); muxing = true
                    } else if (ox >= 0) {
                        val ob = codec.getOutputBuffer(ox)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) {
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            muxer.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(ox, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxing) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }
}
