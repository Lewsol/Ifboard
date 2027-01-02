// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

/** 与 ifb_candidates.lua 和 Windows CandidateOrder.cs 共用的逐词记录。0 是撤销，-1 是隐藏。 */
internal object CandidateOrder {
    const val FILE = "ifb_candidates.txt"

    data class Row(
        val schema: String, val code: String, val word: String,
        val position: Int, val span: Int, val revision: Long
    ) {
        val key get() = "$schema\t$code\t$word"
        val hidden get() = position == -1
        fun sameGroup(other: Row) = schema == other.schema && code == other.code
        fun line() = "$key\t$position\t$span\t$revision\n"
    }

    // 同版本时撤销优先，其次隐藏。相同输入得到逐字节相同的文件，不会来回上传。
    private val latest = compareByDescending<Row> { it.revision }.thenByDescending { it.position == 0 }
        .thenBy { it.position }.thenBy { it.span }

    fun parse(text: String): List<Row> {
        val entries = HashMap<String, Row>()
        for (line in text.removePrefix("\uFEFF").lineSequence()) {
            val fields = line.split('\t')
            if (fields.size != 6 || fields.any { it.isEmpty() }) continue
            val position = fields[3].toIntOrNull() ?: continue
            val span = fields[4].toIntOrNull() ?: continue
            val revision = fields[5].toLongOrNull() ?: continue
            if (position !in -1..65536 || span !in 1..fields[1].toByteArray().size ||
                revision !in 1 until 9007199254740991L) continue
            val row = Row(fields[0], fields[1], fields[2], position, span, revision)
            val old = entries[row.key]
            if (old == null || latest.compare(row, old) < 0) entries[row.key] = row
        }
        return entries.values.toList()
    }

    private fun encode(rows: List<Row>) = rows.sortedBy { it.key }.joinToString("") { it.line() }

    fun merge(local: String, remote: String) = encode(parse(local + "\n" + remote.removePrefix("\uFEFF")))

    fun visible(rows: List<Row>) = rows.filter { it.position != 0 }.sortedWith(
        compareBy<Row> { it.schema }.thenBy { it.code }.thenBy { it.hidden }.thenBy { it.position }
            .thenByDescending { it.revision }.thenBy { it.word }
    )

    /** 在磁盘上最新的一组记录中移动，保留未固定的位置和其他编码。目标为空时撤销。 */
    fun edit(text: String, from: Row, to: Row?, now: Long): String? {
        val rows = parse(text)
        if (from !in rows || from.position == 0) return null
        val group = visible(rows.filter(from::sameGroup))
        val rev = maxOf(now, group.maxOf { it.revision } + 1)
        if (to == null) return encode(rows.map { if (it == from) it.copy(position = 0, revision = rev) else it })
        val order = group.filterNot { it.hidden }.toMutableList()
        if (from !in order || to !in order || from == to) return null
        var slot = 0
        val slots = order.map { slot = maxOf(slot + 1, it.position); slot }
        val target = order.indexOf(to)
        order.add(target, order.removeAt(order.indexOf(from)))
        val positions = order.zip(slots).toMap()
        return encode(rows.map { r ->
            val pos = positions[r]
            if (pos == null || pos == r.position) r else r.copy(position = pos, revision = rev)
        })
    }
}
