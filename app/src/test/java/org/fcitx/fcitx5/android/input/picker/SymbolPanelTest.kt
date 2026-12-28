/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolPanelTest {

    @Test
    fun legacySymbolsAreAllPreserved() {
        val current = SymbolData.Categories.flatMap { it.symbols }.toSet()
        val missing = LEGACY_SYMBOLS.distinct().filterNot { it in current }
        assertTrue("旧符号面板中的符号不能丢失，缺少: $missing", missing.isEmpty())
    }

    @Test
    fun noDuplicatesWithinCategory() {
        SymbolData.Categories.forEach { category ->
            val seen = HashSet<String>(category.symbols.size)
            val duplicates = category.symbols.filterNot { seen.add(it) }
            assertTrue("分类「${category.name}」存在重复符号: $duplicates", duplicates.isEmpty())
        }
    }

    @Test
    fun categoryNamesAndOrderMatchSpec() {
        assertEquals(
            listOf("最近", "中文", "英文", "数学", "序号", "括号", "箭头", "拼音", "网址", "其他"),
            SymbolData.AllCategoryNames
        )
        assertEquals("中文", SymbolData.AllCategoryNames[SymbolData.DEFAULT_CATEGORY_INDEX])
    }

    @Test
    fun chineseCategoryExcludesHalfWidthPunctuation() {
        val chinese = SymbolData.Categories.firstOrNull { it.name == SymbolData.CHINESE_LABEL }
        assertNotNull(chinese)
        val symbols = chinese!!.symbols
        val forbidden = listOf(",", ".", "?", "!")
        forbidden.forEach { half ->
            assertFalse("「中文」分类不应混入半角符号 $half", half in symbols)
        }
        assertTrue("「中文」分类不应混入 ASCII 字符", symbols.all { s -> s.all { it.code > 0x7F } })
        assertTrue("「——」应作为一个独立格子", "——" in symbols)
        assertTrue("「……」应作为一个独立格子", "……" in symbols)
    }

    @Test
    fun englishCategoryContainsOnlyAscii() {
        val english = SymbolData.Categories.firstOrNull { it.name == SymbolData.ENGLISH_LABEL }
        assertNotNull(english)
        val nonAscii = english!!.symbols.filter { s -> s.isEmpty() || s.any { it.code !in 0x20..0x7E } }
        assertTrue("「英文」分类应只包含 ASCII 字符，发现: $nonAscii", nonAscii.isEmpty())
    }

    @Test
    fun bracketsArePairedAndAdjacent() {
        val brackets = SymbolData.Categories.first { it.name == "括号" }.symbols
        assertEquals("「括号」分类应成对排列", 0, brackets.size % 2)
        val expectedPairs = listOf(
            "（" to "）", "【" to "】", "《" to "》", "「" to "」", "『" to "』",
            "〈" to "〉", "(" to ")", "[" to "]", "{" to "}", "<" to ">",
            "“" to "”", "‘" to "’", "«" to "»", "‹" to "›"
        )
        expectedPairs.forEach { (open, close) ->
            val idx = brackets.indexOf(open)
            assertTrue("缺少左括号 $open", idx >= 0 && idx % 2 == 0)
            assertEquals("括号 $open 和 $close 应成对挨着", close, brackets[idx + 1])
        }
    }

    @Test
    fun pinyinAndUrlCategoriesContainRequiredEntries() {
        val pinyin = SymbolData.Categories.first { it.name == "拼音" }.symbols.toSet()
        val requiredPinyin = listOf(
            "ā", "á", "ǎ", "à", "ō", "ó", "ǒ", "ò", "ē", "é", "ě", "è", "ê",
            "ī", "í", "ǐ", "ì", "ū", "ú", "ǔ", "ù", "ü", "ǖ", "ǘ", "ǚ", "ǜ",
            "ń", "ň", "ǹ", "ḿ", "ɡ", "ɑ", "ㄅ", "ㄩ", "ˉ", "ˊ", "ˇ", "ˋ", "˙"
        )
        requiredPinyin.forEach { assertTrue("「拼音」缺少 $it", it in pinyin) }

        val url = SymbolData.Categories.first { it.name == SymbolData.URL_LABEL }.symbols.toSet()
        val requiredUrl = listOf(
            ".com", ".cn", ".net", ".org", ".com.cn", "https://", "http://", "www.",
            "@", "/", ":", "?", "&", "=", "#", "_", "-", "."
        )
        requiredUrl.forEach { assertTrue("「网址」缺少 $it", it in url) }
    }

    @Test
    fun gridColumnsAndSpanCalculation() {
        assertEquals("手机竖屏（360dp 右侧约 295dp）", 6, SymbolData.columnsFor(295f))
        assertEquals("手机竖屏（411dp 右侧约 337dp）", 7, SymbolData.columnsFor(337f))
        assertEquals("单手/悬浮窄屏不低于下限", SymbolData.MIN_COLUMNS, SymbolData.columnsFor(220f))
        assertTrue("横屏/平板列数随宽度增加", SymbolData.columnsFor(656f) >= 12)
        assertEquals("宽屏不超过上限", SymbolData.MAX_COLUMNS, SymbolData.columnsFor(1200f))

        assertEquals("网址词条占两格", 2, SymbolData.spanFor(".com", 6))
        assertEquals("https:// 占两格", 2, SymbolData.spanFor("https://", 6))
        assertEquals("单字符占一格", 1, SymbolData.spanFor("@", 6))
        assertEquals("破折号占一格", 1, SymbolData.spanFor("——", 6))
        assertEquals("省略号占一格", 1, SymbolData.spanFor("……", 6))
    }

    companion object {
        /** 改版前 PickerData.Symbol 的完整副本，用于保证旧符号一个不丢 */
        private val LEGACY_SYMBOLS: List<String> = listOf(
            // 1?#
            "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
            "!", "@", "#", "$", "%", "^", "&", "*", "(", ")",
            "'", "\"", "=", "_", "`", ":", ";", "?",
            "~", "|", "+", "-", "\\", "/", "[", "]", "{", "}",
            "<", ">", "“", "”", "·", "‘", "’", "¡", "¿", "¥",
            "€", "£", "¢", "©", "®", "℗", "™", "℠",
            "°", "§", "№", "†", "‡", "‥", "…", "‰", "※", "‾",
            "⁄", "‼", "⁇", "⁈", "⁉", "√", "π", "±", "×", "÷",
            "¶", "∆", "¤", "µ", "‹", "›", "«", "»",
            // ( )
            "(", ")", "[", "]", "{", "}", "（", "）", "［", "］",
            "｛", "｝", "❨", "❩", "❲", "❳", "❴", "❵", "‘", "’",
            "“", "”", "❛", "❜", "❝", "❞", "<", ">",
            "〈", "〉", "《", "》", "〔", "〕", "【", "】", "〘", "〙",
            "「", "」", "『", "』", "︵", "︶", "︷", "︸", "︹", "︺",
            "︻", "︼", "︽", "︾", "︿", "﹀", "﹁", "﹂",
            // ⇄
            "←", "↑", "→", "↓", "↔", "↕", "↖", "↗", "↘", "↙",
            "↚", "↛", "↜", "↝", "↞", "↟", "↠", "↡", "↢", "↣",
            "↤", "↥", "↦", "↧", "↨", "↩", "↪", "↫",
            "↬", "↭", "↮", "↯", "↰", "↱", "↲", "↳", "↴", "↵",
            "↶", "↷", "↸", "↹", "↺", "↻", "↼", "↽", "↾", "↿",
            "⇀", "⇁", "⇂", "⇃", "⇄", "⇅", "⇆", "⇇",
            "⇈", "⇉", "⇊", "⇋", "⇌", "⇍", "⇎", "⇏", "⇐", "⇑",
            "⇒", "⇓", "⇔", "⇕", "⇖", "⇗", "⇘", "⇙", "⇚", "⇛",
            "⇜", "⇝", "⇞", "⇟", "⇠", "⇡", "⇢", "⇣",
            // ±
            "+", "-", "×", "÷", "±", "∓", "=", "≠", "∼", "≅",
            "<", ">", "≤", "≥", "√", "∛", "≈", "≡", "⁺", "⁻",
            "⊕", "⊗", "%", "‰", "∀", "∂", "∃", "∅",
            "∆", "∇", "∈", "∉", "∋", "∌", "∏", "∑", "ℵ", "∝",
            "∞", "∟", "∠", "∧", "∨", "∣", "∥", "∩", "∪", "∫",
            "∬", "∮", "∴", "∵", "∶", "∷", "⊂", "⊃",
            "⊄", "⊅", "⊆", "⊇", "∪", "∩", "ⁿ", "α", "β", "γ",
            "δ", "ε", "ζ", "η", "θ", "ι", "κ", "λ", "μ", "ν",
            "ξ", "ο", "π", "ρ", "ς", "σ", "τ", "υ",
            "φ", "χ", "ψ", "ω", "Α", "Β", "Γ", "Δ", "Ε", "Ζ",
            "Η", "Θ", "Ι", "Κ", "Λ", "Μ", "Ν", "Ξ", "Ο", "Π",
            "Ρ", "Σ", "Τ", "Υ", "Φ", "Χ", "Ψ", "Ω",
            // ①
            "①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩",
            "⑴", "⑵", "⑶", "⑷", "⑸", "⑹", "⑺", "⑻", "⑼", "⑽",
            "❶", "❷", "❸", "❹", "❺", "❻", "❼", "❽",
            "❾", "❿", "㈠", "㈡", "㈢", "㈣", "㈤", "㈥", "㈦", "㈧",
            "㈨", "㈩", "Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ", "Ⅴ", "Ⅵ", "Ⅶ", "Ⅷ",
            "Ⅸ", "Ⅹ", "Ⅺ", "Ⅻ", "Ⅼ", "Ⅽ", "Ⅾ", "Ⅿ",
            "ⅰ", "ⅱ", "ⅲ", "ⅳ", "ⅴ", "ⅵ", "ⅶ", "ⅷ", "ⅸ", "ⅹ",
            "ⅺ", "ⅻ", "ⅼ", "ⅽ", "ⅾ", "ⅿ", "¹", "²", "³", "⁴",
            "₁", "₂", "₃", "₄", "½", "⅓", "⅔", "㊣",
            // ◇
            "⚫", "⚪", "●", "○", "■", "□", "⬛", "⬜", "★", "☆",
            "◆", "◇", "▲", "△", "▶", "▷", "▼", "▽", "◀", "◁",
            "◐", "◑", "♀", "♂", "♤", "♡", "♧", "♢",
            "♠", "♥", "♣", "♦", "•", "❖", "✓", "✔", "✕", "✖",
            "✗", "✘", "✙", "✚", "✛", "✜", "✝", "✞", "✟", "✠",
            "✡", "✢", "✣", "✤", "✥", "✦", "✧", "✨",
            "✩", "✪", "✫", "✬", "✭", "✮", "✯", "✰", "✱", "✲",
            "✳", "✴", "✵", "✶", "✷", "✸", "✹", "✺", "✻", "✼",
            "✽", "✾", "✿", "❀", "❁", "❂", "❃", "❄",
            "❅", "❆", "❇", "❈", "❉", "❊", "❋", "❌", "❍", "❎",
            "❏", "❐", "❑", "❒", "◈", "◉", "◊", "○", "◢", "◣",
            "◤", "◥", "❢", "❣", "❤", "❥", "❦", "❧",
            // [全]
            "１", "２", "３", "４", "５", "６", "７", "８", "９", "０",
            "！", "＠", "＃", "＄", "％", "＾", "＆", "＊", "（", "）",
            "‘", "’", "＝", "＿", "｀", "：", "；", "？",
            "〜", "｜", "＋", "―", "＼", "／", "、", "．", "，", "。",
            "＜", "＞", "ー", "−", "・", "￥", "〒", "々", "仝", "〃",
            "ゝ", "ゞ", "ヽ", "ヾ"
        )
    }
}
