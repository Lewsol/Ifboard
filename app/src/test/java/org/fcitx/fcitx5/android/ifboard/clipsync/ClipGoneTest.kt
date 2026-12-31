package org.fcitx.fcitx5.android.ifboard.clipsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipGoneTest {
    private val t0 = 1_765_000_000_000L
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)

    @Test
    fun deletedCopyIsNotTakenBack() {
        val g = ClipGone(now = t0)
        g.add(listOf(a), t0, t0)
        assertTrue(g.covers(a, t0 - 5_000))
        assertTrue(g.covers(a, t0))
        assertFalse(g.covers(b, t0 - 5_000))
    }

    @Test
    fun copyingItAgainWorksEvenInTheSameMoment() {
        val g = ClipGone(now = t0)
        g.add(listOf(a), t0, t0)
        val ts = g.tsForCopy(a, t0 - 30_000) // 这台的钟慢半分钟
        assertFalse(g.covers(a, ts))
        assertEquals(t0, g.tsForCopy(b, t0))
    }

    @Test
    fun onlyNewsIsPassedOn() {
        val phone = ClipGone(now = t0)
        phone.add(listOf(a, b), t0, t0)
        val pc = ClipGone(now = t0)
        assertEquals(2, pc.merge(phone.encode(), t0).size)
        assertEquals(0, pc.merge(phone.encode(), t0).size) // 转一圈回来不会没完没了
        assertEquals(1, pc.merge("${ClipGone.key(a)}:${t0 + 1}", t0 + 1).size)
    }

    @Test
    fun survivesRestartAndIsForgottenAfterADay() {
        var saved = ""
        ClipGone(now = t0) { saved = it }.add(listOf(a), t0, t0)
        assertTrue(ClipGone(saved, t0 + 60_000).covers(a, t0))
        assertFalse(ClipGone(saved, t0 + ClipGone.KEEP_MS + 1).covers(a, t0))
        assertEquals(0, ClipGone(now = t0 + ClipGone.KEEP_MS + 1).merge(saved, t0 + ClipGone.KEEP_MS + 1).size)
    }

    @Test
    fun wireFormatIsTheSameOnWindows() {
        val g = ClipGone(now = t0)
        g.add(listOf("AB".repeat(32)), t0, t0)
        assertEquals("abababababababababababababababab:1765000000000", g.encode())
        assertEquals(0, ClipGone.parse("x:1,:5,${ClipGone.key(a)}:-3,${ClipGone.key(a)}").size)
        assertEquals(0, ClipGone.parse(null).size)
    }

    @Test
    fun oldArchiveKeepsLastTimestampAtFirstPosition() {
        val x = ClipGone.key(a)
        val y = ClipGone.key(b)
        val gone = ClipGone("$x:100,$y:150,$x:200", 300)
        assertEquals("$x:200,$y:150", gone.encode())
        assertTrue(gone.covers(a, 150))
    }

    @Test
    fun keepsOnlyTheLatestFew() {
        val g = ClipGone(now = t0)
        fun hash(i: Int) = "%032x".format(i).padEnd(64, '0')
        for (i in 0 until 60) g.add(listOf(hash(i)), t0 + i, t0 + i)
        assertEquals(ClipGone.MAX, ClipGone.parse(g.encode()).size)
        assertTrue(g.covers(hash(59), t0))
        assertFalse(g.covers(hash(0), t0))
    }

    private fun gone(ts: Long, vararg hashes: String) = hashes.map { ClipGone.Entry(ClipGone.key(it), ts) }

    @Test
    fun erasingIgnoresHowFarTheClocksAreApart() {
        val s = ClipStamps()
        s.note(listOf(a), t0)
        // 这台的钟快 10 分钟，历史里记的时间比删除还晚：照样删
        assertTrue(s.erased(listOf(a), t0 + 10 * 60_000, gone(t0 + 5_000, a)))
        assertFalse(s.erased(listOf(b), t0, gone(t0 + 5_000, a)))
    }

    @Test
    fun aFreshCopyOfTheSameTextIsKept() {
        val s = ClipStamps()
        s.note(listOf(a), t0)
        s.note(listOf(a), t0 + 30_000) // 删除的消息还在路上，这边又复制了一次
        assertFalse(s.erased(listOf(a), t0 + 30_000, gone(t0 + 10_000, a)))
        s.note(listOf(a), t0) // 晚到的旧消息
        assertEquals(t0 + 30_000, s.of(listOf(a)))
    }

    @Test
    fun textThatWasNeverSentUsesItsOwnTime() {
        val s = ClipStamps()
        s.note(listOf(a), t0)
        s.forget(listOf(a)) // 同步关着的时候又复制了一次
        assertTrue(s.erased(listOf(a), t0, gone(t0 + 10_000, a)))
        assertFalse(s.erased(listOf(a), t0 + 10_001, gone(t0 + 10_000, a)))
    }

    /** 去掉跟踪参数的网址有两种写法，新复制的那种说了算 */
    @Test
    fun bothSpellingsOfALinkCountAsOne() {
        val s = ClipStamps()
        s.note(listOf(a, b), t0)
        assertTrue(s.erased(listOf(b, a), t0 + 60_000, gone(t0 + 1, a)))
        s.note(listOf(b), t0 + 60_000)
        assertFalse(s.erased(listOf(b, a), t0 + 60_000, gone(t0 + 1, a, b)))
    }

    @Test
    fun stampsSurviveRestartAndStayFew() {
        var saved = ""
        val s = ClipStamps { saved = it }
        for (i in 0 until 100) s.note(listOf("%032x".format(i).padEnd(64, '0')), t0 + i)
        val again = ClipStamps(saved)
        assertEquals(ClipStamps.MAX, saved.split(',').size)
        assertEquals(t0 + 99, again.of(listOf("%032x".format(99).padEnd(64, '0'))))
        assertEquals(t0 + 20, again.of(listOf("%032x".format(20).padEnd(64, '0'))))
        assertEquals(null, again.of(listOf("%032x".format(19).padEnd(64, '0'))))
        assertEquals(null, ClipStamps("x:1,").of(listOf(a)))
    }
}
