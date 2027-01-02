// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import android.app.Dialog
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.ifboard.CandidateOrder.Row
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import java.io.File

class CandidateOrderDialog : DialogFragment() {
    private val rows = mutableListOf<Row>()
    private var names = emptyMap<String, String>()
    private lateinit var hint: TextView
    private lateinit var list: RecyclerView
    private var saving = false
    private fun dp(n: Int) = WarmPaperUi.dp(requireContext(), n.toFloat())

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val colors = WarmPaperUi.palette(ctx)
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        hint = TextView(ctx).apply {
            textSize = 14f
            setTextColor(colors.muted)
            setPadding(0, 0, 0, dp(10))
        }
        column.addView(hint)
        list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = Entries()
        }
        column.addView(list, -1, minOf(dp(420), resources.displayMetrics.heightPixels / 2))
        ItemTouchHelper(Drag()).attachToRecyclerView(list)
        return AlertDialog.Builder(ctx).setTitle("候选词置顶与调序")
            .setView(column).setPositiveButton("完成", null).create()
    }

    override fun onStart() {
        super.onStart()
        WarmPaperUi.styleAlertDialog(requireDialog() as AlertDialog)
        load()
    }

    private fun load(from: Row? = null, to: Row? = null) {
        if (saving) return
        saving = true
        val app = requireContext().applicationContext
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val file = File(WordLearner.rimeDir(app), CandidateOrder.FILE)
                    val body = synchronized(WordLearner.fileLock) {
                        val raw = if (file.isFile) file.readText() else ""
                        val changed = from?.let { CandidateOrder.edit(raw, it, to, System.currentTimeMillis()) }
                        if (changed != null) SettingsSync.writeAtomically(file, changed.toByteArray(), 0L)
                        changed ?: raw
                    }
                    if (from != null) {
                        WordLearner.onSynced(file)
                        IfboardSync.requestLightPush(app)
                    }
                    val labels = names.ifEmpty { RimeSchemas.list(app).associate { it.id to it.name } }
                    labels to CandidateOrder.visible(CandidateOrder.parse(body))
                }
            }
            saving = false
            result.onSuccess { (labels, entries) ->
                names = labels
                rows.clear()
                rows.addAll(entries)
                hint.text = if (rows.isEmpty()) "还没有记录。打字时长按候选词，就能置顶、调整顺序或隐藏。"
                    else "长按拖动同一方案、同一编码下的词。取消固定后恢复自动排序。"
            }.onFailure {
                Toast.makeText(app, "候选记录读写失败，请重试", Toast.LENGTH_SHORT).show()
                if (from != null) load()
            }
            list.adapter?.notifyDataSetChanged()
        }
    }

    private inner class Holder(val line: LinearLayout) : RecyclerView.ViewHolder(line) {
        private val colors = WarmPaperUi.palette(line.context)
        val handle = TextView(line.context).apply { text = "≡"; textSize = 20f; setTextColor(colors.muted) }
        val word = TextView(line.context).apply { textSize = 17f; setTextColor(colors.text) }
        val detail = TextView(line.context).apply { textSize = 12f; setTextColor(colors.muted) }
        val undo = TextView(line.context).apply {
            textSize = 14f
            setTextColor(colors.brandInk)
            gravity = Gravity.CENTER
            setOnClickListener { rows.getOrNull(bindingAdapterPosition)?.let { load(it) } }
        }
        init {
            line.gravity = Gravity.CENTER_VERTICAL
            line.setPadding(0, dp(6), 0, dp(6))
            line.addView(handle, dp(26), -2)
            line.addView(LinearLayout(line.context).apply {
                orientation = LinearLayout.VERTICAL
                addView(word)
                addView(detail)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(undo, dp(72), dp(48))
        }
    }

    private inner class Entries : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(LinearLayout(parent.context))
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val r = rows[position]
            val scheme = names[r.schema] ?: r.schema
            holder.word.text = r.word
            holder.detail.text = "$scheme  ·  " + r.code + if (r.hidden) "  ·  已隐藏" else ""
            holder.handle.alpha = if (r.hidden) 0f else 1f
            holder.undo.text = if (r.hidden) "恢复" else "取消固定"
        }
    }

    private inner class Drag : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        private var original: List<Row> = emptyList()
        private var moving: Row? = null
        override fun getDragDirs(rv: RecyclerView, h: RecyclerView.ViewHolder) =
            if (saving || rows.getOrNull(h.bindingAdapterPosition)?.hidden != false) 0 else super.getDragDirs(rv, h)

        override fun onMove(rv: RecyclerView, h: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val i = h.bindingAdapterPosition
            val j = target.bindingAdapterPosition
            val a = rows.getOrNull(i) ?: return false
            val b = rows.getOrNull(j) ?: return false
            if (saving || b.hidden || !a.sameGroup(b)) return false
            if (moving == null) { original = rows.toList(); moving = a }
            rows.add(j, rows.removeAt(i))
            rv.adapter?.notifyItemMoved(i, j)
            return true
        }

        override fun clearView(rv: RecyclerView, h: RecyclerView.ViewHolder) {
            super.clearView(rv, h)
            val a = moving ?: return
            moving = null
            val target = original.getOrNull(rows.indexOf(a)) ?: return
            if (target != a) load(a, target)
        }
        override fun onSwiped(h: RecyclerView.ViewHolder, direction: Int) = Unit
    }
}
