package io.github.wsimon98.baktraq.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonTest {
    @Test fun readsTheGadgetMessages() {
        val m = Json.obj("""{"type":"start","id":"0123abcd","sample_rate":16000,"frame_ms":60}""")!!
        assertEquals("start", m.string("type"))
        assertEquals(16000, m.int("sample_rate"))
        assertNull(Json.obj("""["not", "an", "object"]"""))
        assertNull(Json.obj("""{"type":"""))
        assertNull(Json.obj("""{"a":1} extra"""))
    }

    @Test fun roundTrip() {
        val v = mapOf("s" to "quote \" slash \\ line\n tab\t é ☃", "n" to 12L, "d" to 1.5, "b" to true, "z" to null,
            "l" to listOf(1L, "x", listOf<Any>()), "o" to mapOf("k" to "v"))
        assertEquals(v, Json.parse(Json.write(v)))
        assertEquals("\u00e9", Json.parse("\"\\u00e9\""))
        assertTrue(Json.parse("-2.5e3") == -2500.0)
    }
}
