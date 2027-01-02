/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.candidates

import androidx.paging.PagingSource.LoadParams
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidatesPagingSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CandidatesPagingSourceTest {
    private fun words(vararg text: String) = text.map { CandidateWord("", it, "") }.toTypedArray()

    @Test
    fun insertedCorrectionDoesNotSkipTheNextEngineWord() = runBlocking {
        val source = CandidatesPagingSource(
            words("中国", "中共过", "中共", "周公", "重工", "中耕", "周更"),
            intArrayOf(-2, 0, 1, 2, 3, 4, 5), shown = 5, fetched = 6, total = 6
        ) { _, _ -> error("all candidates already loaded") }
        val page = source.load(LoadParams.Refresh(null, 48, false))
        assertEquals(listOf(4 to "中耕", 5 to "周更"), page.data.map { it.index to it.value.text })
        assertNull(page.nextKey)
    }

    @Test
    fun promotedWordsAreNotRepeatedAndTheLastEngineItemIsKept() = runBlocking {
        val source = CandidatesPagingSource(
            words("吃饭", "吃法", "吃饭那", "吃饭呢", "吃饭难", "迟发"),
            intArrayOf(-2, -2, 0, 1, 2, 5), shown = 4, fetched = 6, total = 9
        ) { from, size -> words("吃法", "尺幅", "赤发").drop(from - 6).take(size).toTypedArray() }
        val page = source.load(LoadParams.Refresh(null, 4, false))
        assertEquals(listOf(2 to "吃饭难", 5 to "迟发", 7 to "尺幅"), page.data.map { it.index to it.value.text })
        assertEquals(8, page.nextKey)
        val end = source.load(LoadParams.Append(8, 4, false))
        assertEquals(listOf(8 to "赤发"), end.data.map { it.index to it.value.text })
        assertNull(end.nextKey)
    }

    @Test
    fun hiddenGlideAlternateKeepsItsActionAndEngineIds() = runBlocking {
        val source = CandidatesPagingSource(
            words("中国", "中火", "重托", "纵火", "种过"),
            intArrayOf(0, -3, -3, -3, 1), shown = 3, fetched = 2, total = -1
        ) { from, _ -> assertEquals(2, from); words("中过") }
        val page = source.load(LoadParams.Refresh(null, 48, false))
        assertEquals(listOf(-3 to "纵火", 1 to "种过", 2 to "中过"), page.data.map { it.index to it.value.text })
        assertNull(page.nextKey)
    }
}
