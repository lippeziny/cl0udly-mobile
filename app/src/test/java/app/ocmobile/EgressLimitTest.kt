package app.ocmobile

import app.ocmobile.runtime.EgressLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The IP ring follows real use on the exit IP, not the clock. */
class EgressLimitTest {
    private fun track(key: String = EgressLimit.MAIN) = EgressLimit.track(key)

    @Test fun idleIpStaysStill() {
        EgressLimit.reset()
        EgressLimit.onClean("203.0.113.7")
        // nothing was sent: no use, whatever the time
        Thread.sleep(50)
        assertEquals(0, track().percent())
        assertEquals(0f, track().ratio(), 0f)
    }

    @Test fun limitCalibratesAndNewIpStartsAtZero() {
        EgressLimit.reset()
        EgressLimit.onClean("203.0.113.7")
        EgressLimit.onReply("msg_a", "s1", 400)
        EgressLimit.onReply("msg_a", "s1", 400) // the same event again: counted once
        EgressLimit.onReply("msg_b", "s1", 600)
        assertEquals(1000L, track().consumed)
        // no limit seen yet: no forecast, ring empty
        assertEquals(0, track().percent())

        EgressLimit.onLimit()
        assertTrue(track().limited)
        assertEquals(1000L, track().avgTokens)
        assertEquals(100, track().percent())

        // a new IP starts from zero and uses half of what the last one held
        EgressLimit.onClean("198.51.100.9")
        assertEquals("198.51.100.9", track().ip)
        assertEquals(0, track().percent())
        EgressLimit.onReply("msg_c", "s1", 500)
        assertEquals(50, track().percent())
    }

    @Test fun tokensGrowOnlyByWhatChanged() {
        EgressLimit.reset()
        EgressLimit.onClean("203.0.113.7")
        EgressLimit.onReply("m", "s1", 200)
        EgressLimit.onReply("m", "s1", 350)
        EgressLimit.onReply("m", "s1", 350)
        EgressLimit.onReply("m", "s1", 300) // never shrinks the count
        assertEquals(350L, track().consumed)
    }

    @Test fun aReplyThatGetsThroughStopsTheBlink() {
        EgressLimit.reset()
        EgressLimit.onClean("203.0.113.7")
        EgressLimit.onReply("a", "s1", 800)
        EgressLimit.onLimit()
        assertTrue(track().limited)
        EgressLimit.onReply("b", "s1", 100)
        assertTrue(!track().limited)
        assertEquals(900L, track().consumed)
    }
}
