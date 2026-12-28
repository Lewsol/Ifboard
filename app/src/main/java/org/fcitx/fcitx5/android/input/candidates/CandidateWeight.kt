/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.candidates

import android.graphics.Paint
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

/**
 * 候选字的粗细。用描边加粗，不用字体自带的粗体：很多手机的中文字体只有一个粗细，
 * 换成 Medium 看不出差别。[stroke] 是描边占字号的比例。
 */
enum class CandidateWeight(override val stringRes: Int, private val stroke: Float) : ManagedPreferenceEnum {
    Normal(R.string.ifb_candidate_weight_normal, 0f),
    Medium(R.string.ifb_candidate_weight_medium, 0.022f),
    Bold(R.string.ifb_candidate_weight_bold, 0.045f);

    /** 要在设好字号之后调用 */
    fun applyTo(view: TextView) {
        val paint = view.paint
        paint.style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.FILL_AND_STROKE
        paint.strokeWidth = paint.textSize * stroke
        paint.strokeJoin = Paint.Join.ROUND
        view.invalidate()
    }
}
