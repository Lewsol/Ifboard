/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard

import org.fcitx.fcitx5.android.ifboard.EmailSuffixBook.Added
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmailSuffixBookTest {

    private val day = 24L * 3600 * 1000

    private fun type(w: EmailSuffixBook.Watcher, vararg steps: String) = steps.map { w.onText(it) }

    @Test
    fun usedOftenComesFirstAndOldUseFades() {
        val b = EmailSuffixBook()
        assertEquals("qq.com", b.ranked(0).first())
        repeat(3) { b.onPicked("gmail.com", 0) }
        b.onPicked("163.com", 0)
        assertEquals(listOf("gmail.com", "163.com", "qq.com"), b.ranked(0).take(3))
        repeat(2) { b.onPicked("163.com", 90 * day) }
        assertEquals("163.com", b.ranked(90 * day).first())
    }

    @Test
    fun pinnedStayInFrontInTheOrderChosen() {
        val b = EmailSuffixBook()
        repeat(9) { b.onPicked("qq.com", 0) }
        b.pin("sina.com", true); b.pin("126.com", true)
        assertEquals(listOf("sina.com", "126.com", "qq.com"), b.ranked(0).take(3))
        b.reorderPins(listOf("126.com", "sina.com"))
        assertEquals(listOf("126.com", "sina.com"), b.pinned)
        b.pin("126.com", false)
        assertEquals(listOf("sina.com", "qq.com"), b.ranked(0).take(2))
    }

    @Test
    fun newSuffixShowsAfterTypedTwiceAndRemovedStaysAway() {
        val b = EmailSuffixBook()
        b.onTyped("corp.example", 0)
        assertFalse("corp.example" in b.ranked(0))
        b.onTyped("corp.example", 0)
        assertEquals("corp.example", b.ranked(0).first())
        b.remove("corp.example")
        repeat(5) { b.onTyped("corp.example", 0) }
        assertFalse("corp.example" in b.ranked(0))
        b.remove("qq.com")
        assertFalse("qq.com" in EmailSuffixBook.parse(b.serialize()).ranked(0))
        assertEquals(Added.Ok, b.add("@corp.example"))
        assertTrue("corp.example" in b.ranked(0))
    }

    @Test
    fun addAcceptsBothFormsAndRejectsNonsense() {
        val b = EmailSuffixBook()
        assertEquals(Added.Ok, b.add(" @School.edu.cn "))
        assertEquals(Added.Exists, b.add("school.edu.cn"))
        assertEquals(Added.Exists, b.add("qq.com"))
        for (bad in listOf("", "@", "abc", "a b.com", "me@qq.com", ".com", "a..com", "-a.com", "a.c")) assertEquals(bad, Added.Invalid, b.add(bad))
    }

    @Test
    fun suggestionsFollowWhatIsTyped() {
        val b = EmailSuffixBook()
        assertEquals(listOf("gmail.com"), b.suggest("G", 0))
        assertEquals(emptyList<String>(), b.suggest("qq.com", 0))
        assertEquals("wang" to "", EmailSuffixBook.partialAt("你好 wang@"))
        assertEquals("a.b" to "gm", EmailSuffixBook.partialAt("a.b@gm"))
        assertNull(EmailSuffixBook.partialAt("你好@"))
        assertNull(EmailSuffixBook.partialAt("a@b@"))
        assertNull(EmailSuffixBook.partialAt("a@qq.com "))
    }

    @Test
    fun roundTrip() {
        val b = EmailSuffixBook()
        b.onPicked("qq.com", 5); b.add("x.org"); b.pin("x.org", true); b.pin("163.com", true); b.remove("yahoo.com"); b.onTyped("y.net", 7)
        val c = EmailSuffixBook.parse(b.serialize())
        assertEquals(b.ranked(9), c.ranked(9))
        assertEquals(b.pinned, c.pinned)
        assertEquals(b.serialize(), c.serialize())
        assertEquals(EmailSuffixBook().ranked(0), EmailSuffixBook.parse("坏掉的文件\n|||\n").ranked(0))
    }

    @Test
    fun watcherOnlyCountsWhatWasTyped() {
        val w = EmailSuffixBook.Watcher()
        assertEquals(listOf(null, null, null, "corp.example"), type(w, "me@", "me@corp", "me@corp.example", "me@corp.example "))
        // 最后一段和空格一起到
        assertEquals(listOf(null, null, "corp.example"), type(w, "me@", "me@corp.", "me@corp.example "))
        // 发出去了
        assertEquals("corp.example", type(w, "me@", "me@corp.example", "").last())
        // 本来就在那里的、粘贴的
        assertEquals(listOf(null, null), type(w, "me@corp.example", "me@corp.example "))
        // 往回删
        assertEquals(listOf(null, null, null, null), type(w, "me@", "me@corp.example", "me@corp.exam", "me"))
        // 没打完
        assertEquals(listOf(null, null, null), type(w, "me@", "me@corp", "me@corp "))
        type(w, "me@", "me@corp.example")
        assertEquals("corp.example", w.onLeave())
        assertNull(w.onLeave())
    }

    @Test
    fun seedsFromSavedPhrases() {
        val b = EmailSuffixBook()
        b.seed(EmailSuffixBook.domainsIn(listOf("me@Corp.example", "上海市", "看 a@126.com", "x@")), 0)
        assertEquals(setOf("corp.example", "126.com"), b.ranked(0).take(2).toSet())
    }
}
