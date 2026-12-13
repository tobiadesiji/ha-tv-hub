package uk.co.tsasystems.tvhub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uk.co.tsasystems.tvhub.launcher.MusicPress
import uk.co.tsasystems.tvhub.launcher.MusicPress.Action

class MusicPressTest {
    private val press = MusicPress()

    @Test fun longHoldWithRepeatsEndsOnce() {
        press.down(23, 10, 0, false)
        press.down(23, 510, 1, true)
        press.down(23, 610, 2, false)
        assertEquals(Action.PICK, press.up(23, 620, false, 500))
        assertNull(press.up(23, 625, false, 500))
    }

    @Test fun supportsNoRepeatsAndShortPressAfterHold() {
        press.down(66, 0, 0, false)
        assertEquals(Action.PICK, press.up(66, 700, false, 500))
        press.down(66, 800, 0, false)
        assertEquals(Action.PLAY, press.up(66, 870, false, 500))
    }

    @Test fun cancelledOrUnpairedKeysDoNothing() {
        press.down(23, 0, 0, false)
        press.cancel()
        press.down(23, 500, 1, true)
        assertNull(press.up(23, 600, false, 500))
        press.down(23, 700, 0, false)
        assertNull(press.up(23, 800, true, 500))
    }
}
