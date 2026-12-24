package io.github.wsimon98.baktraq.audio

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Disk-backed loop buffer. Raw 16-bit mono PCM is appended to 10-second segment files.
 * When [loopSamples] > 0, segments that fall entirely outside the last [loopSamples] are deleted,
 * so the newest audio overwrites the oldest. loopSamples = 0 means keep everything (infinite).
 *
 * Writes happen on the capture thread; snapshots/exports happen on other threads. Exports "pin"
 * the ring so segments they are reading are not deleted underneath them.
 */
class SegmentRing(
    private val dir: File,
    val sampleRate: Int,
    private val loopSamples: Long,
) {
    private class Seg(val file: File, val startSample: Long, var samples: Long)

    data class Part(val file: File, val byteOffset: Long, val byteLength: Long)
    data class Snapshot(val startSample: Long, val samples: Long, val parts: List<Part>)

    private val segSamples = sampleRate * 10L
    private val segs = ArrayDeque<Seg>()
    private var out: FileOutputStream? = null
    private var pins = 0
    private var bytes = ByteArray(0)

    @Volatile var totalSamples = 0L
        private set

    init {
        check(!dir.exists()) { "Session directory already exists" }
        check(dir.mkdirs()) { "Cannot create recording directory" }
        File(dir, "loop_samples").writeText(loopSamples.toString())
    }

    @Synchronized
    fun write(pcm: ShortArray, n: Int) {
        var i = 0
        while (i < n) {
            var cur = segs.lastOrNull()
            if (cur == null || cur.samples >= segSamples) {
                out?.close()
                cur = Seg(File(dir, "seg_%08d.pcm".format(totalSamples / segSamples)), totalSamples, 0)
                segs.addLast(cur)
                out = FileOutputStream(cur.file)
                trim()
            }
            val take = minOf((n - i).toLong(), segSamples - cur.samples).toInt()
            if (bytes.size < take * 2) bytes = ByteArray(take * 2)
            for (k in 0 until take) {
                val s = pcm[i + k].toInt()
                bytes[2 * k] = s.toByte()
                bytes[2 * k + 1] = (s shr 8).toByte()
            }
            out!!.write(bytes, 0, take * 2)
            cur.samples += take
            totalSamples += take
            i += take
        }
    }

    private fun trim() {
        if (loopSamples <= 0 || pins > 0) return
        while (segs.size > 1) {
            val first = segs.first()
            if (totalSamples - (first.startSample + first.samples) >= loopSamples) {
                segs.removeFirst().file.delete()
            } else break
        }
    }

    /** Samples currently available for export (capped at the loop length). */
    @Synchronized
    fun availableSamples(): Long {
        val first = segs.firstOrNull() ?: return 0
        val avail = totalSamples - first.startSample
        return if (loopSamples > 0) minOf(avail, loopSamples) else avail
    }

    @Synchronized fun hold() { pins++ }

    /** Describe the newest [wantSamples] samples (or everything if <= 0) and pin them. Call [unpin] after. */
    @Synchronized
    fun snapshotAndPin(wantSamples: Long): Snapshot {
        val avail = availableSamples()
        val take = if (wantSamples <= 0) avail else minOf(wantSamples, avail)
        return snapshotRangeAndPin(totalSamples - take, totalSamples)
    }

    /** Sample-accurate bounded snapshot, including older segments held for a bookmark. */
    @Synchronized
    fun snapshotRangeAndPin(from: Long, to: Long): Snapshot {
        val end = minOf(to, totalSamples).coerceAtLeast(0)
        val start = maxOf(from, segs.firstOrNull()?.startSample ?: end).coerceAtMost(end)
        val parts = segs.mapNotNull { s ->
            val a = maxOf(start, s.startSample)
            val b = minOf(end, s.startSample + s.samples)
            if (a >= b) null else Part(s.file, (a - s.startSample) * 2, (b - a) * 2)
        }
        pins++
        return Snapshot(start, end - start, parts)
    }

    @Synchronized
    fun unpin() {
        pins = (pins - 1).coerceAtLeast(0)
        trim()
    }

    @Synchronized
    fun close() {
        out?.close(); out = null
    }

    @Synchronized
    fun destroy() {
        check(pins == 0) { "Snapshots are still pinned" }
        close()
        dir.deleteRecursively()
    }

    companion object {
        /** Write a snapshot as a 16-bit mono WAV file. */
        fun writeWav(snap: Snapshot, sampleRate: Int, dest: File) {
            require(snap.samples * 2 <= 0xffffffffL - 36) { "Recording exceeds WAV size limit" }
            FileOutputStream(dest).use { os ->
                writeWavHeader(os, sampleRate, snap.samples * 2)
                val buf = ByteArray(64 * 1024)
                for (p in snap.parts) {
                    FileInputStream(p.file).use { ins ->
                        ins.channel.position(p.byteOffset)
                        var left = p.byteLength
                        while (left > 0) {
                            val r = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (r <= 0) break
                            os.write(buf, 0, r); left -= r
                        }
                    }
                }
            }
            // Fix sizes in case a segment was shorter than expected.
            RandomAccessFile(dest, "rw").use { raf ->
                val dataLen = raf.length() - 44
                check(dataLen == snap.samples * 2) { "Incomplete audio snapshot" }
                raf.seek(4); raf.write(le32(dataLen + 36))
                raf.seek(40); raf.write(le32(dataLen))
            }
        }

        fun writeWavHeader(os: OutputStream, sampleRate: Int, dataBytes: Long) {
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt((36 + dataBytes).toInt()); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
            h.putInt(sampleRate); h.putInt(sampleRate * 2); h.putShort(2); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(dataBytes.toInt())
            os.write(h.array())
        }

        fun wavBytes(pcm: ShortArray, n: Int, sampleRate: Int): ByteArray {
            val bos = java.io.ByteArrayOutputStream(44 + n * 2)
            writeWavHeader(bos, sampleRate, n * 2L)
            val b = ByteArray(n * 2)
            for (k in 0 until n) { val s = pcm[k].toInt(); b[2 * k] = s.toByte(); b[2 * k + 1] = (s shr 8).toByte() }
            bos.write(b)
            return bos.toByteArray()
        }

        private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    }
}
