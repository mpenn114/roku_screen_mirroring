package com.rokumirror.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ThrottlePolicyTest {
    private fun decide(thermal: Int = 0, battery: Int = 80, charging: Boolean = false, saver: Boolean = false) =
        ThrottlePolicy.decide(ThrottlePolicy.Input(thermal, battery, charging, saver))

    @Test fun normalConditionsAreUntouched() {
        val d = decide()
        assertEquals(1.0, d.bitrateFactor); assertNull(d.stopReason); assertNull(d.note)
    }

    @Test fun thermalStepsDownThenStops() {
        assertEquals(1.0, decide(thermal = 1).bitrateFactor)
        assertEquals(0.75, decide(thermal = 2).bitrateFactor)
        assertEquals(0.5, decide(thermal = 3).bitrateFactor)
        assertNotNull(decide(thermal = 4).stopReason)
        assertNotNull(decide(thermal = 6).stopReason)
    }

    @Test fun lowBatteryOnlyMattersOffCharger() {
        assertEquals(0.75, decide(battery = 10).bitrateFactor)
        assertEquals(1.0, decide(battery = 10, charging = true).bitrateFactor)
        assertNotNull(decide(battery = 3).stopReason)
        assertNull(decide(battery = 3, charging = true).stopReason)
    }

    @Test fun unknownBatteryLevelIsIgnored() {
        assertNull(decide(battery = -1).stopReason)
        assertEquals(1.0, decide(battery = -1).bitrateFactor)
    }

    @Test fun strictestLimitWinsAndNoteMatchesIt() {
        val d = decide(thermal = 3, battery = 10, saver = true)
        assertEquals(0.5, d.bitrateFactor)
        assertEquals("Phone is hot: bitrate halved", d.note)
        assertEquals(0.75, decide(saver = true).bitrateFactor)
    }
}
