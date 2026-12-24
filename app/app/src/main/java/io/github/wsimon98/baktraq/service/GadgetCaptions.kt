package io.github.wsimon98.baktraq.service

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import io.github.wsimon98.baktraq.audio.Resampler
import io.github.wsimon98.baktraq.receiver.opusSamples48k
import io.github.wsimon98.baktraq.transcribe.DeviceModel
import io.github.wsimon98.baktraq.transcribe.DeviceTranscriber
import io.github.wsimon98.baktraq.transcribe.TranscriptListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** One disposable preview for the live card. No codec or model work on the socket thread. */
internal class GadgetCaptions(private val ctx: Context, val id: String) : TranscriptListener {
    private val packets = ArrayBlockingQueue<ByteArray>(24)
    @Volatile private var closed = false
    @Volatile private var failed = false

    init {
        Thread({
            runCatching { if (DeviceModel.installed(ctx)) decode() }
                .onFailure { onError("Captions unavailable") }
        }, "gadget-captions").start()
    }

    fun offer(source: String, data: ByteArray) {
        if (source == id && !closed && !failed) packets.offer(data)
    }

    fun close() {
        closed = true
        packets.clear()
        GadgetReceiver.update { it.copy(lines = emptyList(), partial = "", captionsAvailable = false) }
    }

    private fun update(f: (ReceiverState) -> ReceiverState) =
        GadgetReceiver.update { if (closed || failed) it else f(it) }

    override fun onPartial(text: String) = update { it.copy(partial = text) }
    override fun onLine(sampleIndex: Long, text: String) =
        update { it.copy(lines = (it.lines + text).takeLast(30), partial = "") }
    override fun onError(msg: String) {
        failed = true
        GadgetReceiver.update { if (closed) it else it.copy(captionsAvailable = false, partial = "") }
    }

    private fun decode() {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1)
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        head.put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(16000).putShort(0).put(0)
        head.flip()
        fmt.setByteBuffer("csd-0", head)
        fmt.setByteBuffer("csd-1", ByteBuffer.allocate(8))
        fmt.setByteBuffer("csd-2", ByteBuffer.allocate(8))
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            codec.configure(fmt, null, null, 0)
            codec.start()
            val transcriber = DeviceTranscriber(ctx, 16000, this)
            try {
                update { it.copy(captionsAvailable = true) }
                var samples = 0L
                var timeUs = 0L
                var resampler = Resampler(48000, 16000)
                val info = MediaCodec.BufferInfo()
                while (!closed && !failed) {
                    val packet = packets.poll(100, TimeUnit.MILLISECONDS)
                    if (packet != null) {
                        val input = codec.dequeueInputBuffer(10000)
                        if (input >= 0) {
                            codec.getInputBuffer(input)!!.put(packet)
                            codec.queueInputBuffer(input, 0, packet.size, timeUs, 0)
                            timeUs += opusSamples48k(packet) * 1000L / 48
                        }
                    }
                    while (!closed) {
                        val output = codec.dequeueOutputBuffer(info, 0)
                        if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val format = codec.outputFormat
                            check(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
                            resampler = Resampler(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), 16000)
                            continue
                        }
                        if (output < 0) break
                        try {
                            val data = codec.getOutputBuffer(output)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val pcm = ShortArray(data.remaining())
                            data.get(pcm)
                            resampler.process(pcm, pcm.size) { chunk, n ->
                                if (transcriber.backlog() < 24) transcriber.accept(chunk, n, samples)
                                samples += n
                            }
                        } finally { codec.releaseOutputBuffer(output, false) }
                    }
                }
            } finally { transcriber.finish() }
        } finally { codec.release() }
    }
}
