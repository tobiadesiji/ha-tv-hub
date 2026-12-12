package uk.co.tsasystems.tvhub

import org.junit.Assert.*
import org.junit.Test
import uk.co.tsasystems.tvhub.ha.HaOrigin
import uk.co.tsasystems.tvhub.setup.PairAttempt

class PairingTest {
    @Test fun resourcesOnlyAuthenticateTheConfiguredOrigin() {
        fun auth(url: String, base: String = "https://hub.local") =
            HaOrigin.resource(url, base, "test").build().header("Authorization")
        assertEquals("Bearer test", auth("/local/room.jpg"))
        assertEquals("Bearer test", auth("https://HUB.local:443/local/file"))
        assertNull(auth("https://other.local/photo"))
        assertNull(auth("http://hub.local/photo"))
        assertNull(auth("https://hub.local:8123/photo"))
        assertNull(auth("https://hub.local/photo", ""))
        assertThrows(IllegalArgumentException::class.java) { auth("https://user@hub.local/photo") }
        assertThrows(IllegalArgumentException::class.java) { HaOrigin.server("https://host/?key=test") }
    }

    @Test fun approvalIsSpecificAndSingleUse() {
        val flow = PairAttempt()
        val first = flow.begin("https://first.local")
        val second = flow.begin("https://second.local")
        flow.answer(first, true)
        assertNull(flow.poll(second.state))
        assertThrows(IllegalArgumentException::class.java) { flow.claim(first.state) }
        flow.answer(second, true)
        val accepted = flow.claim(second.state)
        assertEquals("https://second.local", accepted.server)
        assertThrows(IllegalArgumentException::class.java) { flow.claim(second.state) }
        var saved = false
        flow.finish(accepted) { saved = true }
        assertTrue(saved)
        assertThrows(IllegalArgumentException::class.java) { flow.finish(accepted) { fail() } }
    }

    @Test fun expiryAndLeavingTheScreenPreventSaving() {
        var now = 0L
        val flow = PairAttempt { now }
        val first = flow.begin("http://home.local")
        flow.answer(first, true)
        now = 600_001
        assertThrows(IllegalArgumentException::class.java) { flow.claim(first.state) }
        val second = flow.begin(first.server)
        flow.answer(second, true)
        val pending = flow.claim(second.state)
        flow.close()
        assertThrows(IllegalArgumentException::class.java) { flow.finish(pending) { fail() } }
    }
}
