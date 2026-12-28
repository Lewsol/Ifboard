/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 打出 @ 后提示邮箱后缀。只在这台手机上记后缀和次数，不记邮箱本身，也不同步。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import timber.log.Timber
import java.io.File

/** 都在主线程上用 */
object EmailSuffix {

    internal const val FILE = "ifb_email_suffix.txt"

    val enabled get() = AppPrefs.getInstance().keyboard.emailSuffix.getValue()

    private var book: EmailSuffixBook? = null
    private val watcher = EmailSuffixBook.Watcher()
    private val writeLock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    fun book(ctx: Context): EmailSuffixBook = book ?: run {
        val saved = runCatching { file(ctx).takeIf(File::isFile)?.readText() }.getOrNull()
        if (saved != null) EmailSuffixBook.parse(saved) else EmailSuffixBook().also { fresh ->
            runCatching { CompletionsStore.parse(WordLearner.readManual(ctx)).entries.map { it.value } }
                .onSuccess { fresh.seed(EmailSuffixBook.domainsIn(it), System.currentTimeMillis()) }
        }
    }.also { book = it }

    fun save(ctx: Context) {
        val app = ctx.applicationContext
        val text = book(ctx).serialize()
        FcitxApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
            synchronized(writeLock) {
                runCatching { SettingsSync.writeAtomically(file(app), text.toByteArray(), 0L) }
                    .onFailure { Timber.w(it, "save email suffixes failed") }
            }
        }
    }

    /** 普通文字框和邮箱框；密码框、网址栏、数字框不管 */
    fun allowedFor(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        return when (type and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_URI -> false
            else -> true
        }
    }

    /** 光标前的字变了：该记的记下，返回「已经打了的后缀」和可以接上的后缀 */
    fun onText(ctx: Context, info: EditorInfo?, before: CharSequence): Pair<String, List<String>>? {
        if (!enabled || !allowedFor(info)) {
            watcher.cancel()
            return null
        }
        record(ctx, watcher.onText(before))
        val (_, partial) = EmailSuffixBook.partialAt(before) ?: return null
        val list = book(ctx).suggest(partial, System.currentTimeMillis())
        return if (list.isEmpty()) null else partial to list
    }

    fun onPicked(ctx: Context, domain: String) {
        watcher.cancel()
        if (PrivateMode.active) return
        book(ctx).onPicked(domain, System.currentTimeMillis())
        save(ctx)
    }

    /** 换了输入框、收起了键盘 */
    fun onLeave(ctx: Context) = record(ctx, watcher.onLeave())

    private fun record(ctx: Context, domain: String?) {
        if (domain == null || !enabled || PrivateMode.active) return
        book(ctx).onTyped(domain, System.currentTimeMillis())
        save(ctx)
    }
}
