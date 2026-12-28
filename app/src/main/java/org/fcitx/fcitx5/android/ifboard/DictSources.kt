/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 词库检查更新时 GitHub 和备用源共用的小工具：换源、报错说人话。
 */
package org.fcitx.fcitx5.android.ifboard

import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal object DictSources {
    /** GitHub 对没登录的查询按 IP 限次数，用代理时很多人共用一个 IP，很容易用完 */
    class RateLimited : IllegalStateException("对方服务器说查询太频繁，过一会儿再试")

    fun requireOk(code: Int) {
        when (code) {
            in 200..299 -> return
            403, 429 -> throw RateLimited()
            404 -> error("对方服务器上找不到这个文件，过几天再试")
            else -> error("对方服务器暂时有问题，过一会儿再试")
        }
    }

    /** 试一个备用源，不成就返回 null 换下一个；用户取消要照样往外抛 */
    fun <T> orNull(source: () -> T): T? = try {
        source()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "dictionary mirror failed")
        null
    }

    fun githubProblem(e: Throwable): String =
        if (e is RateLimited) "GitHub 的查询次数用完了" else "没连上 GitHub"

    fun allFailed(github: Throwable) = IllegalStateException(
        if (github is RateLimited) "GitHub 的查询次数用完了，备用源也没连上，过一会儿再试"
        else "没连上 GitHub，备用源也没连上。检查一下网络，过一会儿再试",
        github
    )
}
