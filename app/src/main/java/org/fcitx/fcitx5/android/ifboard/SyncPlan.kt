/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 同步方式和自动同步的时间安排。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync
import java.util.Calendar

object SyncPlan {
    const val PREF_METHOD = "ifb_sync_method"

    const val PREF_AUTO = "ifb_auto_sync_daily"
    const val PREF_AUTO_MODE = "ifb_auto_sync_mode"
    const val PREF_AUTO_INTERVAL = "ifb_auto_sync_interval_min"
    const val PREF_AUTO_TIMES = "ifb_auto_sync_times"
    const val PREF_AUTO_WIFI = "ifb_auto_sync_wifi_only"
    const val DEFAULT_INTERVAL_MIN = 1440
    const val MAX_TIMES = 6

    enum class Method(val key: String, val label: String) {
        Cloudflare("cloudflare", "Cloudflare"),
        SelfHosted("selfhosted", "自建中继服务器"),
        Lan("lan", "同一个 Wi-Fi");

        val isRelay get() = this == Cloudflare || this == SelfHosted

        companion object {
            fun of(key: String?): Method? = entries.firstOrNull { it.key == key }
        }
    }

    private val app: Context get() = FcitxApplication.getInstance()
    private val sp: SharedPreferences get() = PreferenceManager.getDefaultSharedPreferences(app)

    fun relayFilled(): Boolean = !sp.getString(ClipSync.PREF_RELAY_URL, null).isNullOrBlank()

    // 只有从未选择过方式的老配置才按中转地址推断，已停用的方式不能重新启用旧地址。
    fun resolveMethod(key: String?, hasRelay: Boolean): Method =
        Method.of(key) ?: if (key.isNullOrBlank() && hasRelay) Method.Cloudflare else Method.Lan

    fun method(): Method = resolveMethod(sp.getString(PREF_METHOD, null), relayFilled())

    fun setMethod(m: Method) {
        sp.edit().putString(PREF_METHOD, m.key).apply()
    }

    // ---------------------------------------------------------------- 自动同步

    /** 「08:00,21:30」→ 一天里的分钟数，从小到大、去重，写错的忽略 */
    fun parseTimes(raw: String?): List<Int> = raw.orEmpty().split(',').mapNotNull { part ->
        val bits = part.trim().split(':')
        val h = bits.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
        val m = bits.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
        if (bits.size == 2 && h in 0..23 && m in 0..59) h * 60 + m else null
    }.distinct().sorted().take(MAX_TIMES)

    fun formatTimes(times: List<Int>): String =
        times.distinct().sorted().take(MAX_TIMES).joinToString(",") { "%02d:%02d".format(java.util.Locale.ROOT, it / 60, it % 60) }

    /**
     * 现在该不该自动同步。固定时间的错过了就在下次有机会时补一次，连着错过几个也只补一次。
     */
    fun due(nowMs: Long, lastOkMs: Long, fixedTimes: Boolean, intervalMin: Int, times: List<Int>, cal: Calendar = Calendar.getInstance()): Boolean {
        if (lastOkMs > nowMs) return true // 手机时间往回调过
        if (!fixedTimes || times.isEmpty()) return nowMs - lastOkMs >= intervalMin.coerceAtLeast(15) * 60_000L
        cal.timeInMillis = nowMs
        val today = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val slot = times.lastOrNull { it <= today }
        if (slot == null) cal.add(Calendar.DAY_OF_YEAR, -1)
        val at = slot ?: times.last()
        cal.set(Calendar.HOUR_OF_DAY, at / 60)
        cal.set(Calendar.MINUTE, at % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return lastOkMs < cal.timeInMillis
    }

    fun autoDue(nowMs: Long, lastOkMs: Long): Boolean = due(
        nowMs, lastOkMs,
        fixedTimes = sp.getString(PREF_AUTO_MODE, null) == "times",
        intervalMin = sp.getString(PREF_AUTO_INTERVAL, null)?.toIntOrNull() ?: DEFAULT_INTERVAL_MIN,
        times = parseTimes(sp.getString(PREF_AUTO_TIMES, null))
    )

    fun wifiOnly(): Boolean = sp.getBoolean(PREF_AUTO_WIFI, false)

    val INTERVALS = listOf(
        30 to "每 30 分钟", 60 to "每小时", 180 to "每 3 小时", 360 to "每 6 小时",
        720 to "每 12 小时", 1440 to "每天", 4320 to "每 3 天", 10080 to "每周"
    )

    /** 给界面看的一句话 */
    fun autoSummary(): String {
        if (!sp.getBoolean(PREF_AUTO, true)) return "已关闭，只在点「立即同步」时同步"
        val wifi = if (wifiOnly()) "，只在 Wi-Fi 下" else ""
        val times = parseTimes(sp.getString(PREF_AUTO_TIMES, null))
        if (sp.getString(PREF_AUTO_MODE, null) == "times" && times.isNotEmpty()) {
            return "每天 " + formatTimes(times).replace(",", "、") + wifi
        }
        val min = sp.getString(PREF_AUTO_INTERVAL, null)?.toIntOrNull() ?: DEFAULT_INTERVAL_MIN
        return (INTERVALS.firstOrNull { it.first == min }?.second ?: "每 $min 分钟") + "一次" + wifi
    }
}
