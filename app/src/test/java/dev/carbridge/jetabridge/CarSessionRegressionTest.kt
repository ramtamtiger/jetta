package dev.carbridge.jetabridge

import dev.carbridge.jetabridge.core.qinglink.startPcmChannel
import dev.carbridge.jetabridge.core.sandbox.parseStacks
import org.junit.Assert.*
import org.junit.Test

class CarSessionRegressionTest {
    @Test fun missingInitAckRetriesBeforePlay() {
        var attempts = 0
        var plays = 0
        assertTrue(startPcmChannel({ ++attempts == 2 }, { plays++; true }))
        assertEquals(2, attempts)
        assertEquals(1, plays)
    }

    @Test fun musicMissingFromStackListIsFoundInActivityHistory() {
        val tasks = parseStacks("""
            Display #0 (activities from top to bottom):
              * Task{abcd #23 type=standard}
                * Hist  #0: ActivityRecord{abc u0 ru.yandex.music/.Home t23}
            Display #7 (activities from top to bottom):
              * Task{abcd #54 type=standard}
                * Task{abcd #55 type=standard}
                  * Hist  #0: ActivityRecord{abc u0 ru.yandex.music/.Player t55}
                  * Hist  #1: ActivityRecord{abc u0 ru.yandex.music/.Other t99}
        """.trimIndent())
        val music = tasks.single { it.displayId == 7 }
        assertEquals(55, music.taskId)
        assertEquals(54, music.rootTaskId)
        assertEquals("ru.yandex.music/.Player", music.component)
    }

    @Test fun successfulInitPlaysOnce() {
        var attempts = 0
        assertTrue(startPcmChannel({ ++attempts == 1 }, { true }))
        assertEquals(1, attempts)
    }

    @Test fun musicTaskWithExtraWhitespaceBelongsToVirtualDisplay() {
        val tasks = parseStacks("""
            RootTask id=5 displayId=0
              taskId=17: ru.yandex.music/.Main
            RootTask id=9 displayId=7
              taskId=18:   ru.yandex.music/.Main
        """.trimIndent())
        val music = tasks.single { it.displayId == 7 && it.component.startsWith("ru.yandex.music/") }
        assertEquals(18, music.taskId)
    }
}
