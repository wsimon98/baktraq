package io.github.wsimon98.baktraq.transcribe

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import io.github.wsimon98.baktraq.audio.SegmentRing
import io.github.wsimon98.baktraq.data.Prefs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** Receives transcription output. Sample indexes are positions in the session's audio stream. */
interface TranscriptListener {
    fun onPartial(text: String)
    fun onLine(sampleIndex: Long, text: String)
    fun onError(msg: String)
}

interface Transcriber {
    /** Called on the capture thread; must return quickly. */
    fun accept(pcm: ShortArray, n: Int, firstSample: Long)
    /** Flush pending audio and block until all output is delivered (bounded wait). */
    fun finish()
    /** Queued work not yet processed; file transcription throttles on this. */
    fun backlog(): Int = 0
}

fun rms(pcm: ShortArray, from: Int, to: Int): Double {
    if (to <= from) return 0.0
    var s = 0.0
    for (i in from until to) { val v = pcm[i].toDouble(); s += v * v }
    return sqrt(s / (to - from))
}

// ---------------------------------------------------------------- on-device

object DeviceModel {
    private const val HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-2023-06-26/resolve/main/"
    private val FILES = listOf(
        "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx" to "encoder.onnx",
        "decoder-epoch-99-avg-1-chunk-16-left-128.onnx" to "decoder.onnx",
        "joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx" to "joiner.onnx",
        "tokens.txt" to "tokens.txt",
    )

    fun dir(ctx: Context) = File(ctx.filesDir, "models/zipformer-en")
    fun installed(ctx: Context) = FILES.all { File(dir(ctx), it.second).length() > 0 }

    /** Blocking download. [progress] gets 0..1. */
    fun download(ctx: Context, progress: (Float) -> Unit) {
        val d = dir(ctx).apply { mkdirs() }
        FILES.forEachIndexed { idx, (remote, local) ->
            val dest = File(d, local)
            if (dest.length() > 0) return@forEachIndexed
            val tmp = File(d, "$local.part")
            var url = URL(HF + remote)
            var c: HttpURLConnection
            var hops = 0
            while (true) {
                c = url.openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 20_000; c.readTimeout = 60_000
                val code = c.responseCode
                if (code in 300..399 && hops++ < 5) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); continue }
                if (code != 200) throw java.io.IOException("Download failed: HTTP $code")
                break
            }
            val total = c.contentLengthLong.coerceAtLeast(1)
            var got = 0L
            c.inputStream.use { ins ->
                tmp.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = ins.read(buf); if (r < 0) break
                        os.write(buf, 0, r); got += r
                        progress((idx + got.toFloat() / total) / FILES.size)
                    }
                }
            }
            tmp.renameTo(dest)
        }
        progress(1f)
    }

    fun recognizer(ctx: Context, sampleRate: Int): OnlineRecognizer {
        val d = dir(ctx)
        val cfg = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(d, "encoder.onnx").path,
                    decoder = File(d, "decoder.onnx").path,
                    joiner = File(d, "joiner.onnx").path,
                ),
                tokens = File(d, "tokens.txt").path,
                numThreads = 2,
                modelType = "zipformer2",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.0f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
        )
        return OnlineRecognizer(null, cfg)
    }

    /** Model emits ALL CAPS; make it readable. */
    fun tidy(raw: String): String {
        val t = raw.trim().lowercase().replace(Regex("\\bi\\b"), "I").replace(Regex("\\bi'"), "I'")
        return t.replaceFirstChar { it.uppercase() }
    }
}

class DeviceTranscriber(
    private val ctx: Context,
    private val sampleRate: Int,
    private val listener: TranscriptListener,
) : Transcriber {
    private class Chunk(val data: FloatArray, val first: Long)

    private val queue = LinkedBlockingQueue<Chunk>()
    private val END = Chunk(FloatArray(0), -1)
    private val worker = Thread(::run, "device-stt").apply { start() }

    override fun accept(pcm: ShortArray, n: Int, firstSample: Long) {
        val f = FloatArray(n) { pcm[it] / 32768f }
        queue.offer(Chunk(f, firstSample))
    }

    override fun backlog() = queue.size

    override fun finish() {
        queue.offer(END)
        worker.join(15_000)
    }

    private fun run() {
        val rec = try {
            DeviceModel.recognizer(ctx, sampleRate)
        } catch (t: Throwable) {
            Log.e("baktraq", "model load failed", t)
            listener.onError("On-device model failed to load: ${t.message}")
            while (queue.take() !== END) { /* drain */ }
            return
        }
        val stream = rec.createStream("")
        var pos = 0L
        var lineStart = -1L
        var last = ""
        fun emit(force: Boolean) {
            val text = rec.getResult(stream).text
            if (text.isNotBlank() && lineStart < 0) lineStart = (pos - sampleRate).coerceAtLeast(0)
            if (text != last) { last = text; listener.onPartial(DeviceModel.tidy(text)) }
            if ((force || rec.isEndpoint(stream))) {
                if (text.isNotBlank()) listener.onLine(lineStart.coerceAtLeast(0), DeviceModel.tidy(text))
                rec.reset(stream)
                lineStart = -1; last = ""
                listener.onPartial("")
            }
        }
        try {
            while (true) {
                val c = queue.take()
                if (c === END) {
                    stream.acceptWaveform(FloatArray(sampleRate / 2), sampleRate) // tail padding
                    stream.inputFinished()
                    while (rec.isReady(stream)) rec.decode(stream)
                    emit(force = true)
                    break
                }
                stream.acceptWaveform(c.data, sampleRate)
                pos = c.first + c.data.size
                while (rec.isReady(stream)) rec.decode(stream)
                emit(force = false)
            }
        } catch (t: Throwable) {
            Log.e("baktraq", "device stt", t)
            listener.onError("Transcription error: ${t.message}")
        } finally {
            stream.release(); rec.release()
        }
    }
}

// ---------------------------------------------------------------- cloud (chunked, near-live)

class CloudTranscriber(
    private val prefs: Prefs,
    private val sampleRate: Int,
    private val listener: TranscriptListener,
    chunkSeconds: Int = prefs.chunkSeconds,
) : Transcriber {
    private val target = chunkSeconds * sampleRate
    private val hardMax = (chunkSeconds + 5) * sampleRate
    private var buf = ShortArray(hardMax + sampleRate)
    private var len = 0
    private var bufStart = 0L
    private val exec = Executors.newSingleThreadExecutor()
    private val pending = java.util.concurrent.atomic.AtomicInteger()

    override fun accept(pcm: ShortArray, n: Int, firstSample: Long) {
        if (len == 0) bufStart = firstSample
        if (len + n > buf.size) buf = buf.copyOf(len + n + sampleRate)
        System.arraycopy(pcm, 0, buf, len, n)
        len += n
        if (len >= target) {
            // Prefer cutting during a pause so words are not split between uploads.
            val tail = sampleRate * 3 / 10
            val quiet = rms(buf, len - tail, len) < 300
            if (quiet || len >= hardMax) cut()
        }
    }

    private fun cut() {
        if (len == 0) return
        val data = buf.copyOf(len)
        val start = bufStart
        len = 0
        if (rms(data, 0, data.size) < 120) return // silence: skip upload (saves money, avoids hallucinations)
        pending.incrementAndGet()
        listener.onPartial("…")
        exec.execute {
            try {
                val text = CloudApi.transcribe(prefs, SegmentRing.wavBytes(data, data.size, sampleRate))
                if (text.isNotBlank()) listener.onLine(start, text)
            } catch (t: Throwable) {
                listener.onError(t.message ?: t.toString())
            } finally {
                if (pending.decrementAndGet() == 0) listener.onPartial("")
            }
        }
    }

    override fun backlog() = pending.get()

    override fun finish() {
        cut()
        exec.shutdown()
        exec.awaitTermination(90, TimeUnit.SECONDS)
    }
}
