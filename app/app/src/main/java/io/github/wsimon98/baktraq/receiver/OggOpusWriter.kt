package io.github.wsimon98.baktraq.receiver

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom

/** Length of one Opus packet in 48 kHz samples, from its first byte(s) (RFC 6716, section 3.1). 0 if unreadable. */
fun opusSamples48k(packet: ByteArray, length: Int = packet.size): Int {
    if (length <= 0) return 0
    val toc = packet[0].toInt() and 0xff
    val config = toc shr 3
    val code = toc and 3
    val size = when {
        config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
        config < 16 -> intArrayOf(480, 960)[config and 1]
        else -> intArrayOf(120, 240, 480, 960)[config and 3]
    }
    val frames = when (code) {
        0 -> 1
        1, 2 -> 2
        else -> if (length > 1) packet[1].toInt() and 0x3f else 0
    }
    return size * frames
}

/** Ogg page checksum: CRC-32, polynomial 0x04C11DB7, initial value 0, no reflection. */
object OggCrc {
    private val table = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
        r
    }

    fun update(crc: Int, data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var c = crc
        for (k in off until off + len) c = (c shl 8) xor table[((c ushr 24) xor (data[k].toInt() and 0xff)) and 0xff]
        return c
    }
}

/**
 * Append-only Ogg Opus writer, mono. Packets are written to the file as they come, a few per page, so a
 * crash loses at most the last half second. The granule position counts 48 kHz samples (pre-skip 0).
 */
class OggOpusWriter(
    file: File,
    inputRate: Int,
    private val serial: Int = SecureRandom().nextInt(),
    private val now: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val out = FileOutputStream(file)
    private var seq = 0
    private val pending = ArrayList<ByteArray>()
    private var pendingLacing = 0
    private var lastFlush = now()
    private var closed = false

    /** 48 kHz samples written so far. */
    var granule = 0L
        private set

    val seconds: Double get() = granule / 48_000.0

    init {
        val head = java.nio.ByteBuffer.allocate(19).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("OpusHead".toByteArray(Charsets.US_ASCII))
        head.put(1)                 // version
        head.put(1)                 // channels
        head.putShort(0)            // pre-skip
        head.putInt(inputRate)      // input sample rate
        head.putShort(0)            // output gain
        head.put(0)                 // mapping family
        page(listOf(head.array()), 0, FLAG_BOS)
        val vendor = "baktraq".toByteArray(Charsets.US_ASCII)
        val tags = java.nio.ByteBuffer.allocate(8 + 4 + vendor.size + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        tags.put("OpusTags".toByteArray(Charsets.US_ASCII)).putInt(vendor.size).put(vendor).putInt(0)
        page(listOf(tags.array()), 0, 0)
        out.flush()
    }

    /** Add one Opus packet. Returns false (and writes nothing) for a packet that cannot be an Opus packet. */
    @Synchronized
    fun write(packet: ByteArray): Boolean {
        check(!closed) { "Closed" }
        val n = opusSamples48k(packet)
        if (n <= 0 || packet.size > MAX_PACKET) return false
        granule += n
        pending += packet
        pendingLacing += packet.size / 255 + 1
        if (pending.size >= 8 || pendingLacing >= 200 || now() - lastFlush >= 500) flush()
        return true
    }

    /** Write what is pending as a page, so it is on disk. */
    @Synchronized
    fun flush() {
        if (closed || pending.isEmpty()) return
        page(pending, granule, 0)
        pending.clear(); pendingLacing = 0
        lastFlush = now()
    }

    /** Write the last page (end of stream) and close the file. */
    @Synchronized
    override fun close() {
        if (closed) return
        page(pending, granule, FLAG_EOS)
        pending.clear(); pendingLacing = 0
        closed = true
        out.close()
    }

    private fun page(packets: List<ByteArray>, granulePos: Long, flags: Int) {
        val lacing = java.io.ByteArrayOutputStream()
        for (p in packets) {
            repeat(p.size / 255) { lacing.write(255) }
            lacing.write(p.size % 255)
        }
        val lace = lacing.toByteArray()
        check(lace.size <= 255) { "Too many packets for one page" }
        val bodyLen = packets.sumOf { it.size }
        val buf = java.nio.ByteBuffer.allocate(27 + lace.size + bodyLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("OggS".toByteArray(Charsets.US_ASCII)).put(0).put(flags.toByte()).putLong(granulePos)
            .putInt(serial).putInt(seq++).putInt(0).put(lace.size.toByte()).put(lace)
        packets.forEach { buf.put(it) }
        val bytes = buf.array()
        val crc = OggCrc.update(0, bytes)
        bytes[22] = crc.toByte(); bytes[23] = (crc shr 8).toByte(); bytes[24] = (crc shr 16).toByte(); bytes[25] = (crc shr 24).toByte()
        out.write(bytes)
    }

    companion object {
        const val FLAG_BOS = 2
        const val FLAG_EOS = 4
        const val MAX_PACKET = 4000

        /**
         * Make a file cut off by a crash readable: keep the pages whose checksums are right, drop a torn
         * last page, and add an end-of-stream page if there is none. Returns the last granule position
         * (48 kHz samples), or -1 if the file has no valid Ogg pages at all.
         */
        fun repair(file: File): Long = repairInfo(file).samples

        internal data class Repaired(val samples: Long, val packets: Long)

        internal fun repairInfo(file: File): Repaired {
            RandomAccessFile(file, "rw").use { raf ->
                val size = raf.length()
                var pos = 0L
                var goodEnd = 0L
                var granule = -1L
                var packets = 0L
                var serial = 0
                var seq = -1
                var flags = 0
                val head = ByteArray(27)
                while (pos + 27 <= size) {
                    raf.seek(pos)
                    raf.readFully(head)
                    if (String(head, 0, 4, Charsets.US_ASCII) != "OggS") break
                    val nseg = head[26].toInt() and 0xff
                    if (pos + 27 + nseg > size) break
                    val lace = ByteArray(nseg).also { raf.readFully(it) }
                    val bodyLen = lace.sumOf { it.toInt() and 0xff }
                    if (pos + 27 + nseg + bodyLen > size) break
                    val body = ByteArray(bodyLen).also { raf.readFully(it) }
                    val want = le32(head, 22)
                    for (k in 22..25) head[k] = 0
                    var crc = OggCrc.update(0, head)
                    crc = OggCrc.update(crc, lace)
                    crc = OggCrc.update(crc, body)
                    if (crc != want) break
                    flags = head[5].toInt()
                    val g = le64(head, 6)
                    if (g >= 0) granule = g
                    serial = le32(head, 14)
                    seq = le32(head, 18)
                    if (seq >= 2) packets += lace.count { (it.toInt() and 0xff) < 255 }
                    pos += 27 + nseg + bodyLen
                    goodEnd = pos
                }
                if (seq < 0) return Repaired(-1, 0)
                raf.setLength(goodEnd)
                if (flags and FLAG_EOS == 0) {
                    val g = granule.coerceAtLeast(0)
                    val p = java.nio.ByteBuffer.allocate(27).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    p.put("OggS".toByteArray(Charsets.US_ASCII)).put(0).put(FLAG_EOS.toByte()).putLong(g)
                        .putInt(serial).putInt(seq + 1).putInt(0).put(0)
                    val bytes = p.array()
                    val crc = OggCrc.update(0, bytes)
                    bytes[22] = crc.toByte(); bytes[23] = (crc shr 8).toByte(); bytes[24] = (crc shr 16).toByte(); bytes[25] = (crc shr 24).toByte()
                    raf.seek(goodEnd)
                    raf.write(bytes)
                }
                return Repaired(granule.coerceAtLeast(0), packets)
            }
        }

        private fun le32(b: ByteArray, o: Int) =
            (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or (b[o + 3].toInt() shl 24)

        private fun le64(b: ByteArray, o: Int) =
            (le32(b, o).toLong() and 0xffffffffL) or (le32(b, o + 4).toLong() shl 32)
    }
}
