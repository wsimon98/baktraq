package io.github.wsimon98.baktraq.receiver

import io.github.wsimon98.baktraq.util.Json
import io.github.wsimon98.baktraq.util.int
import io.github.wsimon98.baktraq.util.string
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RecordReceiverTest {
    private val key = "k3y-for-the-tests_0123456789abcd"
    /** Wideband speech, one 60 ms frame: 2880 samples at 48 kHz. */
    private val packet = byteArrayOf(0x58) + ByteArray(20)

    private lateinit var dir: File
    private lateinit var rx: RecordReceiver
    private val finished = LinkedBlockingQueue<Finished>()
    private val dropped = LinkedBlockingQueue<Pair<String, Int>>()
    private var port = 0

    private fun startReceiver(idleMs: Long = 10 * 60_000L) {
        rx = RecordReceiver(dir, key, 0, object : RecordReceiver.Listener {
            override fun onFinished(rec: Finished) { finished.add(rec) }
            override fun onDropped(id: String, seconds: Int) { dropped.add(id to seconds) }
        }, idleFinishMs = idleMs, bind = InetAddress.getLoopbackAddress())
        rx.start()
        port = rx.localPort
    }

    @Before fun setUp() {
        dir = Files.createTempDirectory("baktraq-rx").toFile()
        startReceiver()
    }

    @After fun tearDown() {
        rx.stop()
        dir.deleteRecursively()
    }

    private fun start(c: TestClient, id: String): Map<String, Any?> {
        c.text("""{"type":"start","id":"$id","sample_rate":16000,"frame_ms":60}""")
        return Json.obj(c.readText() ?: error("no answer to start"))!!
    }

    private fun audioFiles() = dir.listFiles { f -> f.name.endsWith(".ogg") }.orEmpty()

    @Test fun wholePath() {
        val id = "0123abcd4567ef89"
        val c1 = TestClient.connect(port, key)
        assertEquals(101, c1.status)
        val a1 = start(c1, id)
        assertEquals("recording", a1.string("type"))
        assertEquals(id, a1.string("id"))
        assertEquals(0, a1.int("seconds"))
        repeat(100) { c1.binary(packet) }
        c1.text("""{"type":"mark"}""")
        c1.drop()

        val c2 = TestClient.connect(port, key)
        val a2 = start(c2, id)
        assertEquals("recording", a2.string("type"))
        assertEquals(6, a2.int("seconds"))
        repeat(100) { c2.binary(packet) }
        c2.text("""{"type":"stop"}""")
        val saved = Json.obj(c2.readText() ?: error("no answer to stop"))!!
        assertEquals("saved", saved.string("type"))
        assertEquals(12, saved.int("seconds"))
        assertNull("the connection ends after saved", c2.readText())

        val rec = finished.poll(5, TimeUnit.SECONDS)
        assertNotNull(rec); rec!!
        assertEquals(id, rec.id)
        assertEquals(12, rec.seconds)
        assertEquals(listOf(6), rec.bookmarks)
        assertTrue(rec.startedAtMs > 0)

        val pages = OggReader.pages(rec.file.readBytes())
        assertTrue("every page checksum is right", pages.all { it.crcOk })
        val packets = pages.flatMap { it.packets }
        assertEquals("OpusHead", String(packets[0], 0, 8, Charsets.US_ASCII))
        assertEquals(1, packets[0][8].toInt())                 // version
        assertEquals(1, packets[0][9].toInt())                 // channels
        assertEquals(16000, java.nio.ByteBuffer.wrap(packets[0], 12, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        assertEquals("OpusTags", String(packets[1], 0, 8, Charsets.US_ASCII))
        assertEquals(2, pages[0].flags)                         // beginning of stream
        assertEquals(200, packets.size - 2)
        packets.drop(2).forEach { assertArrayEquals(packet, it) }
        assertEquals(200L * 2880, pages.last().granule)
        assertTrue("last page has the end-of-stream flag", pages.last().flags and 4 != 0)
        assertEquals((0 until pages.size).toList(), pages.map { it.seq })
        assertEquals(1, pages.map { it.serial }.distinct().size)
    }

    @Test fun wrongKeyGets401() {
        val c = TestClient.connect(port, "not-the-key")
        assertEquals(401, c.status)
        c.drop()
        assertEquals(0, audioFiles().size)
    }

    @Test fun missingKeyGets401() {
        val c = TestClient.connect(port, null)
        assertEquals(401, c.status)
        c.drop()
        assertEquals(0, audioFiles().size)
    }

    @Test fun badIdStoresNothing() {
        for (bad in listOf("ABCDEF12", "abc", "0123456789abcdef0123456789abcdef0", "../../etc", "abcdefgz")) {
            val c = TestClient.connect(port, key)
            assertEquals(101, c.status)
            c.text("""{"type":"start","id":"$bad","sample_rate":16000,"frame_ms":60}""")
            assertNull("closed without an answer", c.readText())
            c.drop()
        }
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test fun shortRecordingIsThrownAway() {
        val c = TestClient.connect(port, key)
        start(c, "aaaabbbb")
        repeat(20) { c.binary(packet) }    // 1.2 s
        c.text("""{"type":"stop"}""")
        val saved = Json.obj(c.readText()!!)!!
        assertEquals(1, saved.int("seconds"))
        assertEquals("aaaabbbb" to 1, dropped.poll(5, TimeUnit.SECONDS))
        assertNull(finished.poll(200, TimeUnit.MILLISECONDS))
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test fun pingGetsPong() {
        val c = TestClient.connect(port, key)
        c.sendFrame(9, "hello".toByteArray())
        val f = c.read()!!
        assertEquals(10, f.op)
        assertEquals("hello", f.text)
        c.drop()
    }

    @Test fun fragmentedTextIsJoined() {
        val c = TestClient.connect(port, key)
        c.sendFrame(1, """{"type":"start","id":"""".toByteArray(), fin = false)
        c.sendFrame(9, "between".toByteArray())          // a control frame may come between fragments
        assertEquals(10, c.read()!!.op)
        c.sendFrame(0, """cafe0123","sample_rate":16000,""".toByteArray(), fin = false)
        c.sendFrame(0, """"frame_ms":60}""".toByteArray(), fin = true)
        val a = Json.obj(c.readText()!!)!!
        assertEquals("recording", a.string("type"))
        assertEquals("cafe0123", a.string("id"))
        c.drop()
    }

    @Test fun oversizedFrameIsRefused() {
        val c = TestClient.connect(port, key)
        c.sendFrame(2, ByteArray(70_000))
        val f = c.read()
        assertEquals(8, f?.op)
        assertEquals(1009, ((f!!.data[0].toInt() and 0xff) shl 8) or (f.data[1].toInt() and 0xff))
    }

    @Test fun unmaskedFrameIsRefused() {
        val c = TestClient.connect(port, key)
        c.socket.getOutputStream().write(byteArrayOf(0x81.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()))
        assertEquals(8, c.read()?.op)
    }

    @Test fun healthAndOtherPaths() {
        assertEquals(200 to """{"ok":true}""", TestClient.get(port, "/health"))
        assertEquals(404, TestClient.get(port, "/api/status").first)
        assertEquals(404, TestClient.connect(port, key, "/other/").status)
        assertEquals(101, TestClient.connect(port, key, "/record").status)
        assertEquals(101, TestClient.connect(port, key, "/record/?x=1").status)
    }

    @Test fun idleRecordingIsClosedBySelf() {
        rx.stop()
        startReceiver(idleMs = 300)
        val c = TestClient.connect(port, key)
        start(c, "deadbeef")
        repeat(50) { c.binary(packet) }   // 3 s
        c.drop()
        val rec = finished.poll(5, TimeUnit.SECONDS)
        assertNotNull(rec)
        assertEquals(3, rec!!.seconds)
        assertTrue(OggReader.pages(rec.file.readBytes()).last().flags and 4 != 0)
    }

    @Test fun stopSavesOpenRecordings() {
        val c = TestClient.connect(port, key)
        start(c, "feedface")
        repeat(50) { c.binary(packet) }
        c.text("""{"type":"mark"}""")    // a frame after the packets: once answered below, all were read
        c.sendFrame(9, ByteArray(0)); c.read()
        rx.stop()
        val rec = finished.poll(5, TimeUnit.SECONDS)
        assertNotNull(rec)
        assertEquals(3, rec!!.seconds)
        assertEquals(listOf(3), rec.bookmarks)
    }

    @Test fun leftoverFileIsRepaired() {
        val c = TestClient.connect(port, key)
        start(c, "0badc0de")
        repeat(60) { c.binary(packet) }
        c.text("""{"type":"mark"}""")
        c.sendFrame(9, ByteArray(0)); c.read()
        val file = audioFiles().single()
        // Pretend the app was killed: copy the file as it is now, with a torn page at the end.
        val copyDir = Files.createTempDirectory("baktraq-left").toFile()
        try {
            val copy = File(copyDir, file.name)
            file.copyTo(copy)
            File(dir, file.name.removeSuffix(".ogg") + ".json").copyTo(File(copyDir, file.name.removeSuffix(".ogg") + ".json"))
            copy.appendBytes("OggS".toByteArray() + ByteArray(10))
            assertEquals(listOf(copy), RecordReceiver.leftovers(copyDir))
            val rec = RecordReceiver.recover(copy)
            assertNotNull(rec)
            assertEquals("0badc0de", rec!!.id)
            assertEquals(listOf(3), rec.bookmarks)
            val pages = OggReader.pages(copy.readBytes())
            assertTrue(pages.all { it.crcOk })
            assertTrue(pages.last().flags and 4 != 0)
            assertEquals(pages.last().granule / 48000, rec.seconds.toLong())
            assertEquals(3, rec.seconds)  // the first 56 packets were flushed (7 pages of 8): 3.36 s
        } finally {
            copyDir.deleteRecursively()
        }
    }

    @Test fun packetLengths() {
        assertEquals(2880, opusSamples48k(byteArrayOf(0x58)))
        assertEquals(960, opusSamples48k(byteArrayOf(0x48)))
        assertEquals(1920, opusSamples48k(byteArrayOf(0x49, 0x00)))
        assertEquals(2880, opusSamples48k(byteArrayOf(0xFB.toByte(), 0x03)))
        assertEquals(0, opusSamples48k(ByteArray(0)))
    }

    @Test fun acceptKeyMatchesTheRfcExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsServer.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }
}
