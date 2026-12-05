package app.nextroom.android

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTest {
    @Test fun opusGets64kbitOnceLikeTheMac() {
        val sdp = "a=fmtp:111 minptime=10;useinbandfec=1\r\n"
        val tuned = VoiceEngine.tune(sdp)
        assertEquals("a=fmtp:111 minptime=10;useinbandfec=1;maxaveragebitrate=64000\r\n", tuned)
        assertEquals(tuned, VoiceEngine.tune(tuned))
    }

    @Test fun roomNamesMatchTheMac() {
        assertEquals("flat", Rooms.room("flat"))
        assertEquals("direct", Rooms.room("3539abcd"))
        assertEquals("flat", Rooms.conv("flat-cast", "x"))
        assertEquals("x", Rooms.conv("direct", "x"))
    }
}
