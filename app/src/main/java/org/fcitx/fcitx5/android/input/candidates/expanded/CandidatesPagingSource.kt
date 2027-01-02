/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.candidates.expanded

import androidx.paging.PagingSource
import androidx.paging.PagingState
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.ifboard.WordLearner

/** 首行和展开面板共用合并后的候选。分页键只记录已经从引擎读到了哪里。 */
class CandidatesPagingSource(
    private val words: Array<CandidateWord>,
    private val indices: IntArray,
    private val shown: Int,
    private val fetched: Int,
    private val total: Int,
    private val english: Boolean = false,
    private val fetch: suspend (Int, Int) -> Array<CandidateWord>
) : PagingSource<Int, IndexedValue<CandidateWord>>() {

    private fun key(word: CandidateWord) = if (english) word.text.lowercase() else word.text
    private val injected = words.indices.filter { indices[it] < 0 }.mapTo(HashSet()) { key(words[it]) }

    override suspend fun load(params: LoadParams<Int>): LoadResult.Page<Int, IndexedValue<CandidateWord>> {
        val page = mutableListOf<IndexedValue<CandidateWord>>()
        if (params.key == null) {
            // 首行放不下的额外候选也要保留，负数索引标识对应的上屏操作。
            for (i in shown until words.size) page.add(IndexedValue(indices[i], words[i]))
        }
        val from = params.key ?: fetched
        val limit = params.loadSize - page.size
        if (total >= 0 && from >= total) return LoadResult.Page(page, null, null)
        if (limit <= 0) return LoadResult.Page(page, null, from)

        val more = fetch(from, limit)
        more.forEachIndexed { i, word ->
            if (key(word) !in injected && (!english || !WordLearner.isBlocked(word.text)))
                page.add(IndexedValue(from + i, word))
        }
        val next = from + more.size
        val hasMore = more.size == limit && (total < 0 || next < total)
        return LoadResult.Page(page, null, next.takeIf { hasMore })
    }

    override fun getRefreshKey(state: PagingState<Int, IndexedValue<CandidateWord>>) = null
}
