/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.ui.main.settings.category.SkinPreference

open class SimpleThemeListAdapter<T : Theme>(private val entries: List<T>) :
    RecyclerView.Adapter<SimpleThemeListAdapter.ViewHolder>() {

    class ViewHolder(val ui: CaptionedUi<ThemeThumbnailUi>) : RecyclerView.ViewHolder(ui.root)

    var selected = -1
        set(value) {
            val last = field
            field = value
            if (last != -1)
                notifyItemChanged(last)
            if (field != -1)
                notifyItemChanged(field)
        }

    val selectedTheme
        get() = selected.takeIf { it != -1 }?.let { entries[it] }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(CaptionedUi(parent.context, ThemeThumbnailUi(parent.context)))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.ui.thumb.apply {
            val theme = entries[position]
            holder.ui.setCaption(SkinPreference.listNameOf(theme))
            setTheme(theme)
            editButton.visibility = View.GONE
            setChecked(position == selected)
            root.setOnClickListener {
                onClick(theme)
                selected = position
            }
        }
    }

    override fun getItemCount(): Int = entries.size

    open fun onClick(theme: T) {}
}