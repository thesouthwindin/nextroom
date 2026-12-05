package app.nextroom.android

import org.junit.Assert.assertEquals
import org.junit.Test

class NodeTest {
    /** A peer that closes right after the hellos backs off to 30 s; a link that lasted starts over at 1 s. */
    @Test fun backoffGrowsUntilALinkLasts() {
        var attempts = 0
        val delays = (1..7).map { attempts = Node.nextAttempt(attempts, lasted = false); Node.retryDelay(attempts) }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), delays)
        assertEquals(1000L, Node.retryDelay(Node.nextAttempt(attempts, lasted = true)))
    }
}
