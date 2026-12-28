/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 「参考刚打的字」——排候选时看刚上屏的那段字（Rime 的 contextual_suggestions）。
 *
 * 开关靠用户目录里的一个标记文件告诉引擎（见 ifb_context.lua），不改方案配置：
 * 不会跟着设置同步到没装模型的手机，旧版本也不受影响。
 * 引擎换了输入框也还记着前面打的字，所以文件里写着第几个输入框，数字变了引擎就不再参考。
 * 密码框用的是英文键盘，隐私模式打的字引擎不记（ifb_private.lua），都不会被拿来参考。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import android.view.inputmethod.EditorInfo
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import timber.log.Timber
import java.io.File

object ContextSuggest {

    const val PREF = "ifb_context_suggest"
    private const val FLAG = "ifb_context"

    @Volatile
    private var active = false
    private var field = System.currentTimeMillis()

    fun wanted(ctx: Context) = PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(PREF, false)

    private fun flag(ctx: Context) = File(ctx.getExternalFilesDir(null), "data/rime/$FLAG")

    /** 按开关和有没有模型写好标记。引擎启动时才看有没有这个文件，启动以后再调就要重启引擎 */
    fun apply(ctx: Context) {
        active = wanted(ctx) && GrammarModel.installed(ctx)
        runCatching {
            val f = flag(ctx)
            if (active) {
                f.parentFile?.mkdirs()
                f.writeText(field.toString())
            } else f.delete()
        }.onFailure { Timber.w(it, "context flag") }
    }

    fun set(ctx: Context, on: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit { putBoolean(PREF, on) }
        apply(ctx)
        runCatching { FcitxDaemon.restartFcitx() }.onFailure { Timber.w(it, "restart fcitx failed") }
    }

    /** 换了输入框，要在开始打字之前调 */
    fun onField(info: EditorInfo) {
        // 没点输入框时系统也会来一次，那里打不了字
        if (!active || info.inputType == 0) return
        field++
        runCatching { flag(FcitxApplication.getInstance()).writeText(field.toString()) }
            .onFailure { Timber.w(it, "context field") }
    }
}
