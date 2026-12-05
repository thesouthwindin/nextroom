package app.nextroom.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.UUID

/** Round-trips every frame the Mac wrote to fixtures/ (WireTests.testWriteAndroidFixtures). */
class WireTest {
    private val fixtures = File("fixtures").listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }

    @Test fun everyMacFrameRoundTrips() {
        assertTrue("run `swift test` in Nextroom/ first", fixtures.size >= 16)
        val kinds = fixtures.map { file ->
            val bytes = file.readBytes()
            val frame = Wire.decode(bytes) ?: error("${file.name} did not decode")
            assertTrue(file.name, same(JSONObject(String(bytes)), Wire.json(frame)))
            // Through the stream framing too.
            val decoded = Wire.read(DataInputStream(ByteArrayInputStream(Wire.encode(frame))))!!
            assertTrue(file.name, same(Wire.json(decoded), Wire.json(frame)))
            frame::class
        }
        assertEquals(16, kinds.toSet().size) // every Frame kind is covered
    }

    @Test fun uuidsGoOutUppercaseLikeSwift() {
        val id = UUID.fromString("6f9619ff-8b86-4011-b42d-00c04fc964ff")
        assertEquals("""{"ack":{"id":"6F9619FF-8B86-4011-B42D-00C04FC964FF"}}""", Wire.json(Frame.Ack(id)).toString())
        assertEquals("""{"ping":{}}""", Wire.json(Frame.Ping).toString())
    }

    @Test fun unknownFramesAreIgnoredNotFatal() {
        assertNull(Wire.decode("""{"futureThing":{"x":1}}""".toByteArray()))
    }

    @Test fun lowerInstallIdDialsLikeSwift() {
        // Swift's String < and Kotlin's compareTo agree for lowercase UUID strings (ASCII).
        assertTrue("0b6c2a8e-31f4-4c5e-9d0a-5e1f2b3c4d5e" < "a1b2c3d4-0000-4000-8000-000000000001")
        assertTrue("9fff" < "a000")
    }

    /** Same JSON value, ignoring key order and number types (android.jar's JSONObject has no `similar`). */
    private fun same(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.keys().asSequence().toSet().let { k -> k == b.keys().asSequence().toSet() && k.all { same(a.get(it), b.get(it)) } }
        a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toLong() == b.toLong() && a.toDouble() == b.toDouble()
        else -> a == b
    }
}
