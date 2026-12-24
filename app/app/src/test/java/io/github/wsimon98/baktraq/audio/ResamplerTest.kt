package io.github.wsimon98.baktraq.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class ResamplerTest {
    private fun sine(rate: Int, hz: Double, seconds: Double, amp: Double = 10_000.0) =
        ShortArray((rate * seconds).toInt()) { (amp * sin(2 * PI * hz * it / rate)).toInt().toShort() }

    /** Resample in uneven chunks, as a decoder hands them over. */
    private fun run(r: Resampler, input: ShortArray): ShortArray {
        val out = ArrayList<Short>()
        var i = 0
        var chunk = 1
        while (i < input.size) {
            val n = minOf(chunk, input.size - i)
            r.process(input.copyOfRange(i, i + n), n) { b, k -> for (j in 0 until k) out += b[j] }
            i += n
            chunk = chunk * 3 % 4093 + 1
        }
        r.finish { b, k -> for (j in 0 until k) out += b[j] }
        return out.toShortArray()
    }

    private fun rms(a: ShortArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from until to) s += a[i].toDouble() * a[i]
        return sqrt(s / (to - from))
    }

    @Test fun from48kTo16kKeepsLengthAndSpeech() {
        val out = run(Resampler(48_000, 16_000), sine(48_000, 1_000.0, 1.0))
        assertTrue("length ${out.size}", abs(out.size - 16_000) <= 1)
        val level = rms(out, 1_000, 15_000)
        assertEquals(10_000 / sqrt(2.0), level, 300.0)
        // Matches the original wave in time (no shift).
        val expect = sine(16_000, 1_000.0, 1.0)
        for (i in 1_000 until 15_000 step 97) assertEquals(expect[i].toDouble(), out[i].toDouble(), 400.0)
    }

    @Test fun from48kTo16kRemovesWhatCannotFit() {
        val out = run(Resampler(48_000, 16_000), sine(48_000, 11_000.0, 1.0))
        assertTrue("an 11 kHz tone must not fold down into 5 kHz", rms(out, 1_000, 15_000) < 200)
    }

    @Test fun oddRates() {
        val out = run(Resampler(44_100, 16_000), sine(44_100, 440.0, 2.0))
        assertTrue("length ${out.size}", abs(out.size - 32_000) <= 1)
        assertEquals(10_000 / sqrt(2.0), rms(out, 2_000, 30_000), 300.0)
        val up = run(Resampler(8_000, 16_000), sine(8_000, 300.0, 1.0))
        assertTrue("length ${up.size}", abs(up.size - 16_000) <= 1)
        assertEquals(10_000 / sqrt(2.0), rms(up, 1_000, 15_000), 300.0)
    }

    @Test fun sameRatePassesThrough() {
        val input = sine(16_000, 500.0, 0.1)
        val out = run(Resampler(16_000, 16_000), input)
        assertTrue(input.contentEquals(out))
    }
}
