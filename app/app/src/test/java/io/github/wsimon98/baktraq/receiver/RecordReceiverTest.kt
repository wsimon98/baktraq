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
    private val pieces = LinkedBlockingQueue<LoopPiece>()
    private val loopEnds = LinkedBlockingQueue<String>()
    private val dropped = LinkedBlockingQueue<Pair<String, Int>>()
    private var port = 0

    private fun startReceiver(
        idleMs: Long = 10 * 60_000L,
        now: () -> Long = System::currentTimeMillis,
        cut: Long = RecordReceiver.LOOP_PIECE_MS,
        sound: String? = null,
        keep: Int? = null,
        caption: (ByteArray) -> Unit = {},
        live: (List<LiveRecording>) -> Unit = {},
    ) {
        rx = RecordReceiver(dir, key, 0, object : RecordReceiver.Listener {
            override fun onLive(recordings: List<LiveRecording>, hasOpenSession: Boolean) = live(recordings)
            override fun onFinished(rec: Finished) { finished.add(rec) }
            override fun onCaptionPacket(id: String, data: ByteArray) = caption(data)
            override fun onLoopPiece(piece: LoopPiece) { pieces.add(piece) }
            override fun onLoopEnd(id: String, endMs: Long) { loopEnds.add(id) }
            override fun onDropped(id: String, seconds: Int) { dropped.add(id to seconds) }
        }, idleFinishMs = idleMs, bind = InetAddress.getLoopbackAddress(), now = now, loopPieceMs = cut, sounds = { sound },
            keepMinutes = { keep })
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

    private fun start(c: TestClient, id: String, from: Long? = null, endedAgo: Long? = null, loop: Boolean = false,
                      more: Boolean = false): Map<String, Any?> {
        val message = mutableMapOf<String, Any?>("type" to "start", "id" to id, "sample_rate" to 16000, "frame_ms" to 60)
        if (loop) message["loop"] = true
        if (more) message["more"] = true
        from?.let { message["from"] = it }
        endedAgo?.let { message["ended_ago"] = it }
        c.text(Json.write(message))
        return Json.obj(c.answer() ?: error("no answer to start"))!!
    }

    private fun audioFiles() = dir.listFiles { f -> f.name.endsWith(".ogg") }.orEmpty()

    @Test fun loopCutsAndReplay() {
        rx.stop()
        startReceiver(cut = 180, sound = "low")
        val id = "abcd1234"
        val a = TestClient.connect(port, key)
        assertEquals(mapOf("sounds" to "low"), start(a, id, 0, loop = true)["settings"])
        fun send(c: TestClient, n: Int) = c.binary(packet + n.toByte())
        send(a, 0)
        mark(a)
        send(a, 1)
        a.text("""{"type":"mark","kind":"begin"}""")
        send(a, 2)
        send(a, 3)
        a.drop()
        val b = TestClient.connect(port, key)
        assertEquals(4, start(b, id, 1, loop = true).int("packets"))
        mark(b)
        for (n in 1..4) send(b, n)
        b.text("""{"type":"mark","kind":"end"}""")
        send(b, 5)
        send(b, 6)
        stop(b)
        assertEquals(listOf(0L, 3L, 6L), pieces.map { it.firstPacket })
        assertEquals(listOf(180L, 180L, 60L), pieces.map { it.durationMs })
        assertEquals(listOf(LoopMark(60, "keep"), LoopMark(120, "begin")), pieces.first().marks)
        assertEquals(listOf(LoopMark(120, "end")), pieces.elementAt(1).marks)
        assertEquals((0..6).toList(), pieces.flatMap { p ->
            OggReader.pages(p.file.readBytes()).flatMap { it.packets }.drop(2).map { it.last().toInt() }
        })
        assertNull(finished.poll())
    }

    @Test fun loopGapAndOptionalSettings() {
        val a = TestClient.connect(port, key)
        assertTrue("settings" !in start(a, "abcd1234", 0, loop = true))
        a.binary(packet)
        a.drop()
        val b = TestClient.connect(port, key)
        start(b, "abcd1234", 9, loop = true)
        b.binary(packet)
        stop(b)
        assertEquals(listOf(0L, 9L), pieces.map { it.firstPacket })
    }

    @Test fun throwingCaptionSinkOnlySeesNewLiveAudio() {
        rx.stop()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        startReceiver(caption = { calls.incrementAndGet(); error("caption failure") })
        fun send(from: Long, ago: Long? = null) {
            val c = TestClient.connect(port, key)
            start(c, "abcd1234", from, ago)
            repeat(10) { c.binary(packet) }
            stop(c)
        }
        send(0)
        send(5)
        send(15, 20)
        assertEquals(15, calls.get())
        assertEquals(listOf(10, 5, 10), finished.map { audioPackets(it) })
    }

    @Test fun aStretchWithMoreToComeDoesNotEndTheLoop() {
        val a = TestClient.connect(port, key)
        start(a, "abcd1234", 0, 30, loop = true, more = true)
        repeat(5) { a.binary(packet) }
        stop(a)
        assertEquals(1, pieces.size)
        assertTrue(loopEnds.isEmpty())
        val b = TestClient.connect(port, key)
        start(b, "abcd1234", 5, 10, loop = true)
        repeat(5) { b.binary(packet) }
        stop(b)
        assertEquals(listOf(0L, 5L), pieces.map { it.firstPacket })
        assertEquals(listOf("abcd1234"), loopEnds.toList())
    }

    @Test fun aLiveLoopCanBeCutAtOnce() {
        val c = TestClient.connect(port, key)
        start(c, "abcd1234", 0, loop = true)
        repeat(7) { c.binary(packet) }
        c.text("{\"type\":\"mark\"}")
        c.text("{\"type\":\"mark\",\"kind\":\"bookmark\"}")
        repeat(18) { c.binary(packet) }
        assertTrue(c.readText()!!.contains("have"))   // the receiver has read this far, marks included
        rx.cutLoop("abcd1234")
        assertEquals(1, pieces.size)
        assertEquals(listOf("keep", "bookmark"), pieces.first().marks.map { it.kind })
        repeat(3) { c.binary(packet) }
        stop(c)
        assertEquals(listOf(0L, 25L), pieces.map { it.firstPacket })
        assertEquals(listOf("abcd1234"), loopEnds.toList())
    }

    @Test fun settingsCarrySoundsAndKeepMinutes() {
        rx.stop()
        startReceiver(sound = "high", keep = 15)
        val c = TestClient.connect(port, key)
        val settings = Json.asObj(start(c, "abcd1234", 0, loop = true)["settings"])!!
        assertEquals("high", settings.string("sounds"))
        assertEquals(15, settings.int("keep_minutes"))
        c.drop()
    }

    @Test fun uploadedLoopTimesCountBackFromEnd() {
        rx.stop()
        startReceiver(cut = 120, now = { 20000L })
        val c = TestClient.connect(port, key)
        start(c, "abcd1234", 0, 5, loop = true)
        repeat(5) { c.binary(packet) }
        stop(c)
        val expected = listOf(14700L, 14820L, 14940L)
        assertEquals(expected, pieces.map { it.startedAtMs })
        assertEquals(expected, pieces.map { RecordReceiver.recover(it.file)!!.startedAtMs })
    }

    @Test fun idleLoopKeepsOnePacket() {
        rx.stop()
        startReceiver(idleMs = 250)
        val c = TestClient.connect(port, key)
        start(c, "abcd1234", 0, loop = true)
        c.binary(packet)
        assertEquals(60L, pieces.poll(4, TimeUnit.SECONDS)?.durationMs)
        assertNull(finished.poll())
        c.drop()
    }

    @Test fun wipeCutsOpenPieceWithoutResettingPacketHistory() {
        val c = TestClient.connect(port, key)
        start(c, "abcd1234", 0, loop = true)
        repeat(25) { c.binary(packet) }
        assertEquals("have", Json.obj(c.readText()!!)!!.string("type"))
        rx.wipeLoop { pieces.clear() }
        c.binary(packet)
        stop(c)
        assertEquals(25L, pieces.single().firstPacket)
        assertEquals(60L, pieces.single().durationMs)
    }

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
        val saved = Json.obj(c2.answer() ?: error("no answer to stop"))!!
        assertEquals("saved", saved.string("type"))
        assertEquals(12, saved.int("seconds"))
        assertNull("the connection ends after saved", c2.answer())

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

    @Test fun replayAfterLostSavedStoresOnlyOneRecording() {
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(100) { first.binary(packet) }
        first.text("""{"type":"stop"}""")
        val rec = takeFinished()
        first.drop() // The gadget never reads saved.

        val replay = TestClient.connect(port, key)
        assertEquals(100, start(replay, id, from = 0).int("packets"))
        repeat(100) { replay.binary(packet) }
        assertEquals(6, stop(replay).int("seconds"))
        assertEquals(100, audioPackets(rec))
        assertEquals(1, audioFiles().size)
        assertNull(finished.poll())
    }

    @Test fun reconnectSkipsThirtyPacketsAndTheirBookmarks() {
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(80) { first.binary(packet) }
        mark(first)
        repeat(20) { first.binary(packet) }
        first.drop()

        val second = TestClient.connect(port, key)
        assertEquals(100, start(second, id, from = 70).int("packets"))
        repeat(10) { second.binary(packet) }
        mark(second)
        repeat(40) { second.binary(packet) }
        mark(second)
        stop(second)
        val rec = takeFinished()
        assertEquals(120, audioPackets(rec))
        assertEquals(listOf(4_800L, 7_200L), rec.bookmarksMs)
    }

    @Test fun reconnectWithGapKeepsAudioOnBothSides() {
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(50) { first.binary(packet) }
        first.drop()

        val second = TestClient.connect(port, key)
        assertEquals(50, start(second, id, from = 70).int("packets"))
        repeat(50) { second.binary(packet) }
        stop(second)
        assertEquals(100, audioPackets(takeFinished()))
        val replay = TestClient.connect(port, key)
        assertEquals(120, start(replay, id, from = 120).int("packets"))
        stop(replay)
    }

    @Test fun lateReconnectMakesASeparatePieceAndKeepsItsShortTail() {
        rx.stop()
        startReceiver(idleMs = 300)
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(50) { first.binary(packet) }
        // Leave the socket open. The recording itself has gone quiet.
        assertEquals(50, audioPackets(takeFinished()))
        first.drop()

        val second = TestClient.connect(port, key)
        assertEquals(50, start(second, id, from = 40).int("packets"))
        repeat(5) { second.binary(packet) }
        mark(second)
        repeat(10) { second.binary(packet) }
        mark(second)
        repeat(5) { second.binary(packet) }
        stop(second)
        val piece = takeFinished()
        assertEquals(id, piece.continues)
        assertEquals(10, audioPackets(piece))
        assertEquals(listOf(300L), piece.bookmarksMs)
        assertEquals(600L, piece.durationMs)
    }

    @Test fun interruptedPieceCanBeReplayedFromItsBeginning() {
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(50) { first.binary(packet) }
        stop(first)
        assertEquals(50, audioPackets(takeFinished()))

        val piece = TestClient.connect(port, key)
        start(piece, id, from = 50)
        repeat(25) { piece.binary(packet) }
        mark(piece)
        piece.drop()

        val again = TestClient.connect(port, key)
        assertEquals(75, start(again, id, from = 50).int("packets"))
        repeat(25) { again.binary(packet) }
        mark(again)
        repeat(25) { again.binary(packet) }
        stop(again)
        val rec = takeFinished()
        assertEquals(id, rec.continues)
        assertEquals(50, audioPackets(rec))
        assertEquals(listOf(1_500L), rec.bookmarksMs)
    }

    @Test fun fastUploadUsesStopTimeAndKeepsAllThousandPackets() {
        rx.stop()
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000)
        startReceiver(now = clock::get)
        val c = TestClient.connect(port, key)
        start(c, "1234abcd", from = 0, endedAgo = 120)
        repeat(1_000) { c.binary(packet) }
        clock.addAndGet(7_000)
        stop(c)
        val rec = takeFinished()
        assertEquals(827_000L, rec.startedAtMs)
        assertEquals(60, rec.seconds)
        assertEquals(1_000, audioPackets(rec))
    }

    @Test fun heldPacketsSurviveReceiverRestartAndInboxCleanup() {
        val id = "1234abcd"
        val c = TestClient.connect(port, key)
        start(c, id, from = 0)
        repeat(75) { c.binary(packet) }
        stop(c)
        takeFinished().cleanUp()
        rx.stop()
        File(dir, "held-packets.json.tmp").writeText("{") // A torn replacement must leave the old file usable.
        startReceiver()

        val replay = TestClient.connect(port, key)
        assertEquals(75, start(replay, id, from = 0).int("packets"))
        repeat(75) { replay.binary(packet) }
        stop(replay)
        assertTrue(audioFiles().isEmpty())
        assertNull(finished.poll())
    }

    @Test fun historyKeepsTheMostRecentThreeHundredIds() {
        val ids = (1..301).map { it.toString(16).padStart(8, '0') }
        writeNote(File(dir, "held-packets.json"), ids.take(300).associateWith { listOf(1, 2_880) })
        HeldPackets(dir).save(ids.last(), HeldPackets.Entry(2, 5_760))

        val reopened = HeldPackets(dir)
        assertEquals(0L, reopened[ids.first()].next)
        assertEquals(1L, reopened[ids[1]].next)
        assertEquals(2L, reopened[ids.last()].next)
        assertEquals(300, readNote(File(dir, "held-packets.json"))!!.size)
    }

    @Test fun crashRecoveryCountsOnlyPacketsOnCompletePagesAcrossAGap() {
        rx.stop()
        startReceiver(now = { 1_000_000L })
        val id = "1234abcd"
        val first = TestClient.connect(port, key)
        start(first, id, from = 0)
        repeat(40) { first.binary(packet) }
        first.drop()
        val second = TestClient.connect(port, key)
        assertEquals(40, start(second, id, from = 50).int("packets"))
        repeat(11) { second.binary(packet) }
        second.sendFrame(9, ByteArray(0))
        assertEquals(10, second.read()!!.op)

        val original = dir
        val copy = Files.createTempDirectory("baktraq-crash").toFile()
        try {
            original.listFiles().orEmpty().forEach { it.copyTo(File(copy, it.name)) }
            File(copy, audioFiles().single().name).appendBytes("OggS".toByteArray() + ByteArray(10))
            second.drop()
            rx.stop()
            takeFinished()
            dir = copy
            startReceiver()
            val replay = TestClient.connect(port, key)
            assertEquals(58, start(replay, id, from = 50).int("packets"))
            repeat(11) { replay.binary(packet) }
            stop(replay)
            assertEquals(3, audioPackets(takeFinished()))
            assertEquals(51, audioFiles().sumOf { file ->
                OggReader.pages(file.readBytes()).sumOf { it.packets.size } - 2
            })
        } finally {
            rx.stop()
            original.deleteRecursively()
        }
    }

    @Test fun liveViewFailuresDoNotInterruptAudio() {
        rx.stop()
        val seen = LinkedBlockingQueue<List<LiveRecording>>()
        startReceiver(live = { seen.add(it); error("live view failed") })
        val c = TestClient.connect(port, key)
        start(c, "1234abcd", from = 0, endedAgo = 10)
        repeat(50) { c.binary(packet) }
        mark(c)
        stop(c)
        assertTrue(seen.contains(listOf(LiveRecording(3, 1, true))))
        assertEquals(emptyList<LiveRecording>(), seen.last())
        assertEquals(50, audioPackets(takeFinished()))
    }

    /** The next answer that is not a "have"; those go into [haves]. */
    private val haves = ArrayList<Long>()
    private fun TestClient.answer(): String? {
        while (true) {
            val text = readText() ?: return null
            val msg = Json.obj(text)
            if (msg?.get("type") != "have") return text
            haves += msg["packets"] as Long
        }
    }

    @Test fun saysWhatItHoldsWhileAudioComesIn() {
        val id = "00aa11bb22cc4400"
        val c1 = TestClient.connect(port, key)
        start(c1, id, from = 0)
        repeat(60) { c1.binary(packet) }
        stop(c1)
        assertEquals(listOf(25L, 50L), haves)
        haves.clear()
        // Sent again from the start with twenty more: nothing below 60 is taken twice, and it says so.
        val c2 = TestClient.connect(port, key)
        assertEquals(60L, start(c2, id, from = 0)["packets"])
        repeat(80) { c2.binary(packet) }
        stop(c2)
        assertEquals(listOf(60L, 60L, 75L), haves)
    }

    private fun mark(c: TestClient) = c.text("""{"type":"mark"}""")

    private fun stop(c: TestClient): Map<String, Any?> {
        c.text("""{"type":"stop"}""")
        val saved = Json.obj(c.answer() ?: error("no answer to stop"))!!
        assertEquals("saved", saved.string("type"))
        c.drop()
        return saved
    }

    private fun takeFinished(): Finished = finished.poll(5, TimeUnit.SECONDS) ?: error("no recording saved")

    private fun audioPackets(rec: Finished): Int =
        OggReader.pages(rec.file.readBytes()).sumOf { it.packets.size } - 2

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
            assertNull("closed without an answer", c.answer())
            c.drop()
        }
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test fun shortRecordingIsThrownAway() {
        val c = TestClient.connect(port, key)
        start(c, "aaaabbbb")
        repeat(20) { c.binary(packet) }    // 1.2 s
        c.text("""{"type":"stop"}""")
        val saved = Json.obj(c.answer()!!)!!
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
        val a = Json.obj(c.answer()!!)!!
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
