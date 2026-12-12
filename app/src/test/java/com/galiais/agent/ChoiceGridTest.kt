package com.galiais.agent

import com.galiais.agent.ui.ds.planChoiceRows
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class ChoiceGridTest {
    @Test fun balancesTheEightEffortsAndKeepsSpeedTiersTogether() {
        val efforts = listOf(48, 48, 48, 48, 48, 48, 48, 80)
        for (width in listOf(240, 268, 296, 320, 380)) {
            val plan = planChoiceRows(efforts, width)
            assertEquals(listOf(4, 4), plan.map { it.size })
            assertTrue(plan.last().last() >= 80)
            assertEquals(1, planChoiceRows(listOf(48, 48, 72, 48), width).size)
        }
    }

    @Test fun reflowsWithoutTinyTargetsOrOrphaningTheLastChoice() {
        assertEquals(listOf(3, 3), planChoiceRows(List(6) { 48 }, 280).map { it.size })
        assertEquals(listOf(3, 2), planChoiceRows(List(5) { 66 }, 288).map { it.size })
        assertEquals(listOf(2, 1, 2), planChoiceRows(listOf(48, 48, 599, 48, 48), 220).map { it.size })
        assertEquals(listOf(1, 1, 1), planChoiceRows(listOf(96, 136, 185), 200).map { it.size })
        assertTrue(planChoiceRows(emptyList(), 320).isEmpty())
        assertEquals(0, planChoiceRows(listOf(50), 0).single().single())
    }

    @Test fun randomizedPlansFitWithoutLossAndUseTheFewestRows() {
        val random = Random(482)
        repeat(2000) {
            val width = random.nextInt(1, 1000)
            val widths = List(random.nextInt(1, 55)) { random.nextInt(48, 520) }
            val plan = planChoiceRows(widths, width)
            val expected = widths.map { it.coerceAtMost(width) }
            var index = 0
            for (row in plan) {
                assertTrue(row.size in 1..5)
                assertEquals(width, row.sum())
                row.forEach { assertTrue(it >= expected[index++]) }
            }
            assertEquals(expected.size, index)
            var remaining = 0
            var used = 0
            var minimum = 0
            for (item in expected) {
                if (remaining < item || used == 5) {
                    minimum++
                    remaining = width
                    used = 0
                }
                remaining -= item
                used++
            }
            assertEquals(minimum, plan.size)
        }
    }
}
