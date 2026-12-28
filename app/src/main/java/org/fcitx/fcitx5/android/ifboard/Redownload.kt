/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 下载来的词库和模型不进备份，只记下有哪些。恢复以后照着补下载。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ifboard.handwriting.HandwritingModel
import org.fcitx.fcitx5.android.ifboard.translate.OfflineTranslate
import org.fcitx.fcitx5.android.ifboard.translate.TranslateLangs
import org.fcitx.fcitx5.android.ifboard.voice.OfflineVoiceModel
import org.fcitx.fcitx5.android.ifboard.voice.PreciseVoiceModel
import org.fcitx.fcitx5.android.input.keyboard.KeyboardCatalog
import java.io.File

object Redownload {
    /** 备份里的名字，也是恢复后放在 files/ 下的名字。一行一项 */
    const val FILE = "ifb_redownload.txt"
    /** 在就是还没问过 */
    const val FRESH = "ifb_redownload.new"

    class Item(
        val id: String, private val name: String, private val size: Long,
        val installed: () -> Boolean, val busy: () -> Boolean, val start: () -> Unit
    ) {
        val title get() = "$name（${LanguagePacks.formatSize(size)}）"
    }

    private fun languageName(dictCode: String) = KeyboardCatalog.languages.firstOrNull { it.dictCode == dictCode }?.zhName ?: dictCode

    private fun item(ctx: Context, id: String): Item? {
        val arg = id.substringAfter(':', "")
        return when (id.substringBefore(':')) {
            "wanxiang" -> Item(id, "万象词库", WanxiangDict.SIZE, { WanxiangDict.active(ctx) && WanxiangDict.downloaded(ctx) }, { WanxiangDict.busy }) { WanxiangDict.enable(ctx) }
            "gram" -> GrammarModel.Kind.entries.firstOrNull { it.name == arg }?.let { k ->
                Item(id, k.label, k.size, { GrammarModel.installed(ctx) }, { GrammarModel.busy }) { GrammarModel.start(ctx, k) }
            }
            "voice" -> Item(id, "离线语音", OfflineVoiceModel.SIZE, { OfflineVoiceModel.installed(ctx) }, { OfflineVoiceModel.busy }) { OfflineVoiceModel.start(ctx) }
            "voice2" -> Item(id, "语音的精准识别", PreciseVoiceModel.SIZE, { PreciseVoiceModel.installed(ctx) }, { PreciseVoiceModel.busy }) { PreciseVoiceModel.start(ctx) }
            "handwriting" -> Item(id, "手写识别", HandwritingModel.SIZE, { HandwritingModel.ready }, { HandwritingModel.busy }) { HandwritingModel.start() }
            "japanese" -> Item(id, "日语词库", JapaneseDict.SIZE, { JapaneseDict.installed(ctx) }, { JapaneseDict.busy }) { JapaneseDict.startAndEnable(ctx) }
            "fcitx" -> arg.split(',').filter { it in FcitxChineseData.imes }.takeIf { it.isNotEmpty() }?.let { imes ->
                Item(id, imes.joinToString("、") { FcitxChineseData.imes.getValue(it) } + "的词库", FcitxChineseData.SIZE, { FcitxChineseData.installed(ctx) }, { FcitxChineseData.busy }) {
                    FcitxChineseData.startAndEnable(ctx, imes)
                }
            }
            "lang" -> LanguagePacks.PACKS[arg]?.let { p ->
                Item(id, languageName(arg) + "词典", p.size, { LanguagePacks.installed(ctx, arg) }, { LanguagePacks.busy(arg) }) { LanguagePacks.download(ctx, arg) }
            }
            "translate" -> OfflineTranslate.packSize(arg).takeIf { it > 0 }?.let { size ->
                Item(id, TranslateLangs.name(arg) + "离线翻译", size, { OfflineTranslate.packInstalled(ctx, arg) }, { OfflineTranslate.busy(arg) }) { OfflineTranslate.download(ctx, arg) }
            }
            else -> null
        }
    }

    /** 写进备份的：现在有的，加上上次恢复后还没补下载的 */
    fun toBackup(ctx: Context) = (current(ctx) + missing(ctx).map { it.id }).distinct()

    /** 这台手机上现在有哪些 */
    private fun current(ctx: Context): List<String> = buildList {
        if (WanxiangDict.active(ctx) && WanxiangDict.downloaded(ctx)) add("wanxiang")
        GrammarModel.installedKind(ctx)?.let { add("gram:${it.name}") }
        if (OfflineVoiceModel.installed(ctx)) add("voice")
        if (PreciseVoiceModel.installed(ctx)) add("voice2")
        if (HandwritingModel.ready) add("handwriting")
        val profile = runCatching { File(ctx.getExternalFilesDir(null), "config/profile").readText() }.getOrDefault("")
        val on = enabledIn(profile)
        if (JapaneseDict.installed(ctx) && JapaneseDict.IME in on) add("japanese")
        if (FcitxChineseData.installed(ctx)) on.filter { it in FcitxChineseData.imes }.takeIf { it.isNotEmpty() }?.let { add("fcitx:" + it.joinToString(",")) }
        LanguagePacks.PACKS.keys.filter { LanguagePacks.installed(ctx, it) }.forEach { add("lang:$it") }
        TranslateLangs.ALL.map { it.code }.filter { it != "en" && OfflineTranslate.packSize(it) > 0 && OfflineTranslate.packInstalled(ctx, it) }
            .forEach { add("translate:$it") }
    }

    /** 输入法配置里启用着的 */
    internal fun enabledIn(profile: String): List<String> =
        profile.lineSequence().filter { it.startsWith("Name=") }.map { it.substring(5).trim() }.distinct().toList()

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /** 恢复以后还缺的。都齐了就把清单删掉 */
    fun missing(ctx: Context): List<Item> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()
        val left = runCatching { f.readLines() }.getOrDefault(emptyList())
            .map { it.trim() }.distinct().mapNotNull { item(ctx, it) }.filterNot { it.installed() }
        if (left.isEmpty()) forget(ctx)
        return left
    }

    fun forget(ctx: Context) {
        file(ctx).delete()
        File(ctx.filesDir, FRESH).delete()
    }

    fun shouldAsk(ctx: Context) = File(ctx.filesDir, FRESH).isFile

    fun asked(ctx: Context) {
        File(ctx.filesDir, FRESH).delete()
    }

    private var job: Job? = null

    /** 一个下完再下一个：有几个装好后要重启引擎，同时来会互相打断 */
    fun download(items: List<Item>) {
        val before = job
        job = FcitxApplication.getInstance().coroutineScope.launch {
            before?.join()
            for (i in items) {
                if (i.installed()) continue
                i.start()
                delay(500)
                while (i.busy()) delay(1000)
            }
        }
    }
}
