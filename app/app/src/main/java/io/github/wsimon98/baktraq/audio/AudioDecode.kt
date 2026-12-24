package io.github.wsimon98.baktraq.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteOrder

/**
 * Turns an audio file the platform can read (the gadget's Ogg Opus) into the app's own format:
 * a 16-bit mono PCM WAV at [rate], the same as phone recordings. Uses MediaExtractor + MediaCodec.
 */
object AudioDecode {
    /** Returns the number of samples written. Throws if the file cannot be decoded. */
    fun toWav(src: File, dest: File, rate: Int = 16_000): Long {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(src.path)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio in the file")
            ex.selectTrack(track)
            val inFmt = ex.getTrackFormat(track)
            val c = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(inFmt, null, null, 0)
            c.start()

            var srcRate = inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var float = false
            var resampler: Resampler? = null
            var written = 0L
            val info = MediaCodec.BufferInfo()
            var mono = ShortArray(8_192)

            BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { os ->
                SegmentRing.writeWavHeader(os, rate, 0)
                val bytes = ByteArray(16_384)
                val sink: (ShortArray, Int) -> Unit = { s, n ->
                    var k = 0
                    while (k < n) {
                        val take = minOf(n - k, bytes.size / 2)
                        for (j in 0 until take) {
                            val v = s[k + j].toInt()
                            bytes[2 * j] = v.toByte(); bytes[2 * j + 1] = (v shr 8).toByte()
                        }
                        os.write(bytes, 0, take * 2)
                        k += take
                    }
                    written += n
                }
                var inputDone = false
                var outputDone = false
                var idle = 0
                while (!outputDone) {
                    if (!inputDone) {
                        val ix = c.dequeueInputBuffer(10_000)
                        if (ix >= 0) {
                            val ib = c.getInputBuffer(ix)!!
                            val n = ex.readSampleData(ib, 0)
                            if (n < 0) {
                                c.queueInputBuffer(ix, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                c.queueInputBuffer(ix, 0, n, ex.sampleTime.coerceAtLeast(0), 0)
                                ex.advance()
                            }
                        }
                    }
                    val ox = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = c.outputFormat
                            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        ox >= 0 -> {
                            idle = 0
                            val ob = c.getOutputBuffer(ox)!!
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                ob.position(info.offset); ob.limit(info.offset + info.size)
                                val le = ob.slice().order(ByteOrder.LITTLE_ENDIAN)
                                val frames = if (float) info.size / 4 / channels else info.size / 2 / channels
                                if (mono.size < frames) mono = ShortArray(frames)
                                if (float) {
                                    val fb = le.asFloatBuffer()
                                    for (i in 0 until frames) {
                                        var s = 0f
                                        for (ch in 0 until channels) s += fb.get(i * channels + ch)
                                        mono[i] = (s / channels * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                    }
                                } else {
                                    val sb = le.asShortBuffer()
                                    for (i in 0 until frames) {
                                        var s = 0
                                        for (ch in 0 until channels) s += sb.get(i * channels + ch)
                                        mono[i] = (s / channels).toShort()
                                    }
                                }
                                val r = resampler ?: Resampler(srcRate, rate).also { resampler = it }
                                r.process(mono, frames, sink)
                            }
                            c.releaseOutputBuffer(ox, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        // Stop rather than spin if the decoder stops answering (a broken file).
                        inputDone && ++idle > 500 -> throw IOException("The decoder stopped answering")
                    }
                }
                resampler?.finish(sink)
            }
            if (written == 0L) throw IOException("No audio could be decoded")
            require(written * 2 <= 0xffffffffL - 36) { "Recording exceeds WAV size limit" }
            RandomAccessFile(dest, "rw").use { raf ->
                val dataLen = raf.length() - 44
                raf.seek(4); raf.write(le32(dataLen + 36))
                raf.seek(40); raf.write(le32(dataLen))
            }
            return written
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { ex.release() }
        }
    }

    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
}
