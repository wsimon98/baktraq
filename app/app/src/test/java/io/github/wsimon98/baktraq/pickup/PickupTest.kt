package io.github.wsimon98.baktraq.pickup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PickupTest {
    private val listBody = """
        {"recordings": [
          {"id": "0123abcd4567ef89", "source": "gadget", "gadget": "pocket", "title": "", "started_at": "2026-12-24T09:30:00Z",
           "seconds": 754, "bookmarks": [12, 300], "status": "waiting_for_phone", "has_transcript": false,
           "expires_in": 1500, "bytes": 190000},
          {"id": "feedfacecafe0001", "source": "gadget", "gadget": "pocket", "title": "Standup",
           "started_at": "2026-12-24T08:00:00+01:00", "seconds": 5, "bookmarks": [], "status": "waiting_for_phone",
           "has_transcript": false, "expires_in": 30, "bytes": 1200},
          {"id": "", "status": "waiting_for_phone"},
          {"id": "1111222233334444", "status": "transcribed"}
        ],
        "recording_now": [{"id": "abcdabcd", "gadget": "pocket", "seconds": 40}]}
    """.trimIndent()

    @Test fun parsesTheWaitingList() {
        val items = PickupParse.waiting(listBody)
        assertEquals(2, items.size)
        val a = items[0]
        assertEquals("0123abcd4567ef89", a.id)
        assertEquals("pocket", a.gadget)
        assertEquals(754L, a.seconds)
        assertEquals(listOf(12L, 300L), a.bookmarks)
        assertEquals(1500L, a.expiresIn)
        assertEquals(190000L, a.bytes)
        assertEquals(java.time.Instant.parse("2026-12-24T09:30:00Z").toEpochMilli(), a.startedAtMs)
        assertEquals("Standup", items[1].title)
        assertEquals(java.time.Instant.parse("2026-12-24T07:00:00Z").toEpochMilli(), items[1].startedAtMs)
    }

    @Test fun emptyAndBadLists() {
        assertEquals(emptyList<WaitingItem>(), PickupParse.waiting("""{"recordings": [], "recording_now": []}"""))
        assertEquals(emptyList<WaitingItem>(), PickupParse.waiting("""{}"""))
        assertTrue(runCatching { PickupParse.waiting("<html>") }.isFailure)
    }

    @Test fun parsesStatusAndErrors() {
        assertEquals("phone" to 3, PickupParse.transcriber("""{"server":"baktraq","api":1,"transcriber":"phone","waiting_for_phone":3,"gadgets":[]}"""))
        assertEquals("" to 0, PickupParse.transcriber("""{"server":"baktraq"}"""))
        assertEquals("ALREADY_DONE" to "The server has already turned this recording into text.",
            PickupParse.error("""{"error": "The server has already turned this recording into text.", "code": "ALREADY_DONE"}"""))
        assertEquals("Hello there.\nSecond line.", PickupParse.transcript("""{"id":"x","transcript":"Hello there.\nSecond line."}"""))
        assertNull(PickupParse.epochMs(""))
    }

    @Test fun ledgerNeverPicksTheSameRecordingTwice() {
        val dir = Files.createTempDirectory("baktraq-ledger").toFile()
        try {
            val file = File(dir, "pickup.json")
            val library = mutableSetOf<String>()
            var l = PickupLedger(file)
            assertEquals(PickupStep.Fetch, l.plan("s1", null) { it in library })

            // Saved into the library, then the app died before the text was handed in.
            l.picked("s1", "local-1"); library += "local-1"
            l = PickupLedger(file)                                            // read back from the file
            assertEquals(PickupStep.Finish("local-1"), l.plan("s1", null) { it in library })

            l.done("s1")
            assertEquals(PickupStep.Skip, PickupLedger(file).plan("s1", "local-1") { it in library })

            // The user deleted the library copy of a picked one: it is not fetched again.
            l.picked("s2", "local-2")
            assertEquals(PickupStep.Skip, l.plan("s2", null) { it in library })

            // The ledger file was lost, but the library still knows the server id.
            file.delete()
            l = PickupLedger(file)
            assertEquals(PickupStep.Finish("local-1"), l.plan("s1", "local-1") { it in library })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun ledgerGivesUpAfterRepeatedFailures() {
        val dir = Files.createTempDirectory("baktraq-ledger").toFile()
        try {
            val l = PickupLedger(File(dir, "pickup.json"))
            repeat(PickupLedger.MAX_FAILURES - 1) { l.failed("s3") }
            assertEquals(PickupStep.Fetch, l.plan("s3", null) { false })
            assertEquals(PickupLedger.MAX_FAILURES, l.failed("s3"))
            assertEquals(PickupStep.Skip, l.plan("s3", null) { false })
            l.gaveUp("s4")
            assertEquals(PickupStep.Skip, PickupLedger(File(dir, "pickup.json")).plan("s4", null) { false })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun ledgerStaysBounded() {
        val dir = Files.createTempDirectory("baktraq-ledger").toFile()
        try {
            var t = 0L
            val l = PickupLedger(File(dir, "pickup.json")) { t++ }
            repeat(PickupLedger.MAX_ENTRIES + 10) { l.done("s$it") }
            assertEquals(PickupLedger.MAX_ENTRIES, l.size())
            assertNull(l.get("s0"))
            assertEquals(PickupLedger.MAX_ENTRIES, PickupLedger(File(dir, "pickup.json")).size())
        } finally {
            dir.deleteRecursively()
        }
    }
}
