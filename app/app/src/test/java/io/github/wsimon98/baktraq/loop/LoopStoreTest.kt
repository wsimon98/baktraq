package io.github.wsimon98.baktraq.loop

import io.github.wsimon98.baktraq.receiver.LoopPiece
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LoopStoreTest {
    private val root = Files.createTempDirectory("loop").toFile()
    private val id = "abcdef12"
    private fun load() = LoopStore(File(root, "loop")) { src, dest ->
        dest.writeBytes(ByteArray(44) + ByteArray(3200) { src.readBytes().first() })
    }
    private val store = load()

    private fun add(n: Long, time: Long) {
        val file = File(root, "input")
        file.writeBytes(byteArrayOf(n.toByte()))
        store.add(LoopPiece(id, file, n, 100, time, emptyList()))
    }

    @After fun clean() { root.deleteRecursively() }

    @Test fun gapAndClipping() {
        add(2, 300)
        add(1, 100)
        val kept = load().keep(150, 325)!!
        assertEquals(150L, kept.startedAtMs)
        assertEquals(75L, kept.durationMs)
        assertArrayEquals(ByteArray(1600) { 1 } + ByteArray(800) { 2 }, kept.file.readBytes().copyOfRange(44, 2444))
        assertNull(store.keep(200, 300))
    }

    @Test fun retentionAndWipe() {
        add(1, 100)
        add(2, 300)
        store.trim(500, 0)
        assertEquals(200L, load().spanMs())
        store.trim(500, 100)
        assertEquals(300L, load().oldestStartMs())
        store.wipe()
        assertEquals(0L, load().spanMs())
    }

    @Test fun pendingSurvivesAndProtects() {
        add(1, 100)
        store.mark(id, 220, "begin", 50)
        val reloaded = load()
        reloaded.trim(1000, 10)
        assertEquals(100L, reloaded.spanMs())
        reloaded.advance(id, 450, true)
        val request = load().pending.single()
        assertEquals(LoopStore.Request(id, 170, 450, true), request)
        reloaded.complete(request)
        reloaded.trim(1000, 10)
        assertEquals(0L, load().spanMs())
    }

    @Test fun waitForEndPiece() {
        store.mark(id, 200, "begin", 100)
        store.mark(id, 500, "end", 100)
        store.mark(id, 450, "keep", 50)
        store.advance(id, 460)
        assertEquals(listOf(LoopStore.Request(id, 100, 500), LoopStore.Request(id, 400, 450, true)), load().pending)
    }
}
