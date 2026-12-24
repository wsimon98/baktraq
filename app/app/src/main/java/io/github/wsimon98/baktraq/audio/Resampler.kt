package io.github.wsimon98.baktraq.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Streaming mono resampler (windowed sinc, polyphase table), for 16-bit PCM. Low-passes below the lower
 * of the two Nyquist rates, so 48 kHz to 16 kHz does not fold high sounds down. Plain Kotlin.
 */
class Resampler(private val inRate: Int, private val outRate: Int) {
    private val same = inRate == outRate
    private val step = inRate.toDouble() / outRate
    private val scale = min(1.0, outRate.toDouble() / inRate)
    private val half = ceil(HALF_TAPS / scale).toInt()
    private val taps = 2 * half
    private val table: Array<FloatArray> = Array(PHASES + 1) { p ->
        val frac = p.toDouble() / PHASES
        val fc = 0.5 * scale * 0.94
        val row = DoubleArray(taps) { k ->
            val j = k - half + 1
            val d = frac - j
            val x = 2 * fc * d
            val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
            val w = d / half
            val win = if (w <= -1.0 || w >= 1.0) 0.0 else 0.42 + 0.5 * cos(PI * w) + 0.08 * cos(2 * PI * w)
            2 * fc * sinc * win
        }
        val sum = row.sum()
        FloatArray(taps) { (row[it] / sum).toFloat() }
    }

    private var buf = FloatArray(4096)
    private var bufLen = 0
    private var bufStart = 0L       // input index of buf[0]
    private var total = 0L          // input samples received
    private var t = 0.0             // input position of the next output sample
    private var out = ShortArray(4096)

    /** Feed [n] samples; finished output goes to [sink] (the array is reused after the call returns). */
    fun process(pcm: ShortArray, n: Int, sink: (ShortArray, Int) -> Unit) {
        if (same) { sink(pcm, n); return }
        ensure(bufLen + n)
        for (k in 0 until n) buf[bufLen + k] = pcm[k].toFloat()
        bufLen += n
        total += n
        produce(total, sink)
    }

    /** Flush the tail. Call once at the end. */
    fun finish(sink: (ShortArray, Int) -> Unit) {
        if (same) return
        val real = total
        ensure(bufLen + half + 1)
        for (k in 0..half) buf[bufLen + k] = 0f
        bufLen += half + 1
        total += half + 1
        produce(real, sink, limit = real)
    }

    private fun produce(available: Long, sink: (ShortArray, Int) -> Unit, limit: Long = -1) {
        var n = 0
        while (true) {
            var i0 = floor(t).toLong()
            if (limit >= 0) { if (t >= limit) break } else if (i0 + half >= available) break
            var p = ((t - i0) * PHASES).roundToInt()
            if (p > PHASES) { p = 0; i0++ }
            val row = table[p]
            var acc = 0f
            val first = i0 - half + 1
            for (k in 0 until taps) {
                val idx = first + k - bufStart
                if (idx >= 0 && idx < bufLen) acc += buf[idx.toInt()] * row[k]
            }
            if (n == out.size) { sink(out, n); n = 0 }
            out[n++] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
            t += step
        }
        if (n > 0) sink(out, n)
        // Drop input no longer needed.
        val keepFrom = floor(t).toLong() - half
        val drop = (keepFrom - bufStart).coerceIn(0, bufLen.toLong()).toInt()
        if (drop > 0) {
            System.arraycopy(buf, drop, buf, 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
        }
    }

    private fun ensure(size: Int) {
        if (size > buf.size) buf = buf.copyOf(maxOf(size, buf.size * 2))
    }

    companion object {
        private const val PHASES = 256
        private const val HALF_TAPS = 16
    }
}
