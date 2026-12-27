package org.fcitx.fcitx5.android.ifboard.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipOutboxTest {
    private class Item(val id: String, val ts: Long)

    private val t0 = 1_765_000_000_000L
    private val box = ClipOutbox<Item>({ it.ts })

    @Test
    fun failedCopyIsStillThereAfterReconnect() {
        val a = Item("a", t0)
        box.put(a, newestTs = t0, nowMs = t0 + 100)
        assertSame(a, box.take(newestTs = t0, nowMs = t0 + 60_000)) // 同一个对象：编号和时间都不变
        box.delivered(a)
        assertNull(box.take(t0, t0 + 60_000))
    }

    @Test
    fun onlyTheNewestCopyIsKept() {
        val a = Item("a", t0)
        val b = Item("b", t0 + 1_000)
        box.put(a, t0, t0)
        box.put(b, b.ts, b.ts)
        assertSame(b, box.take(b.ts, b.ts))
        // 旧的那条很晚才报失败，不能把新的换下来
        box.put(a, b.ts, t0 + 5_000)
        assertSame(b, box.take(b.ts, t0 + 5_000))
        // 旧的那条很晚才送到，新的还要接着发
        box.delivered(a)
        assertSame(b, box.take(b.ts, t0 + 5_000))
    }

    @Test
    fun nothingNewerGetsOverwritten() {
        val a = Item("a", t0)
        box.put(a, t0, t0)
        assertNull(box.take(newestTs = t0 + 1, nowMs = t0 + 1_000))
        assertTrue(box.isEmpty)
        // 发送途中收到了更新的内容
        box.put(a, newestTs = t0 + 1, nowMs = t0 + 1_000)
        assertTrue(box.isEmpty)
    }

    @Test
    fun newerCopyDeliveredClearsTheOldOne() {
        box.put(Item("a", t0), t0, t0)
        box.delivered(Item("b", t0 + 10))
        assertTrue(box.isEmpty)
    }

    @Test
    fun tooOldIsDropped() {
        val a = Item("a", t0)
        box.put(a, t0, t0)
        assertSame(a, box.take(t0, t0 + 30 * 60_000L))
        assertNull(box.take(t0, t0 + 30 * 60_000L + 1))
        assertTrue(box.isEmpty)
    }

    @Test
    fun retriesSlowDown() {
        val a = Item("a", t0)
        var now = t0
        for (wait in listOf(15_000L, 30_000L, 60_000L, 120_000L, 120_000L)) {
            box.put(a, t0, now)
            assertNull(box.take(t0, now + wait - 1, due = true))
            assertSame(a, box.take(t0, now + wait, due = true))
            assertSame(a, box.take(t0, now)) // 刚连上时不用等
            now += wait
        }
        assertEquals(t0 + 345_000L, now)
    }

    @Test
    fun clockMovedBackDoesNotStall() {
        val a = Item("a", t0)
        box.put(a, t0, t0)
        assertSame(a, box.take(t0, t0 - 3_600_000L, due = true))
    }
}
