package dev.hatak.carplayprobe

import org.junit.Assert.assertEquals
import org.junit.Test

class KnobHoldTest {
    private val sent = ArrayList<Int>()
    private val timers = ArrayList<Runnable>()
    private var side = true
    private val knob = KnobHold({ side }, { sent.add(it) }, { _, t -> timers.add(t) }, { timers.remove(it) })

    private fun fire() { timers.toList().also { timers.clear() }.forEach { it.run() } }
    private fun click() { knob.press(true); knob.press(false) }
    private fun hold() { knob.press(true); fire(); knob.press(false) }

    private fun toBar(key: Int) = List(KnobHold.TO_BAR_STEPS) { key }

    @Test fun shortPressSelectsOnRelease() {
        knob.press(true)
        assertEquals(emptyList<Int>(), sent)
        knob.press(false)
        assertEquals(listOf(KnobHold.SELECT), sent)
        assertEquals(0, timers.size)
    }

    @Test fun holdsAlternateAndDoNotSelect() {
        hold(); hold(); hold()
        assertEquals(listOf(KnobHold.RIGHT) + toBar(KnobHold.LEFT) + KnobHold.RIGHT, sent)
    }

    @Test fun bottomBarUsesUpAndDown() {
        side = false
        hold(); hold(); hold()
        assertEquals(listOf(KnobHold.UP) + toBar(KnobHold.DOWN) + KnobHold.UP, sent)
    }

    @Test fun afterASelectTheHoldGoesToTheBar() {
        side = false
        click(); hold(); hold()
        assertEquals(listOf(KnobHold.SELECT) + toBar(KnobHold.DOWN) + KnobHold.UP, sent)
    }

    @Test fun barPositionFollowsTheShape() {
        for ((w, h) in listOf(800 to 480, 840 to 480, 870 to 480, 900 to 540, 900 to 720)) assertEquals("$w x $h", false, KnobHold.barAtSide(w, h))
        for ((w, h) in listOf(860 to 400, 880 to 480, 900 to 480, 1280 to 480)) assertEquals("$w x $h", true, KnobHold.barAtSide(w, h))
    }

    @Test fun twoQuickPressesSelectTwice() {
        click(); click()
        assertEquals(listOf(KnobHold.SELECT, KnobHold.SELECT), sent)
    }

    @Test fun repeatedReportsCountOnce() {
        knob.press(true); knob.press(true)
        assertEquals(1, timers.size)
        knob.press(false); knob.press(false)
        assertEquals(listOf(KnobHold.SELECT), sent)
    }

    @Test fun timerThatLostTheRaceDoesNothing() {
        knob.press(true)
        val late = timers.single()
        knob.press(false)
        late.run()
        assertEquals(listOf(KnobHold.SELECT), sent)
    }

    @Test fun resetDropsAPressAndStartsFromTheBar() {
        hold()
        knob.press(true)
        knob.reset()
        fire()
        hold()
        assertEquals(listOf(KnobHold.RIGHT, KnobHold.RIGHT), sent)
    }
}
