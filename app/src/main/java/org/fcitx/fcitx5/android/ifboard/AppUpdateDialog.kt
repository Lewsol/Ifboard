/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.ui.common.WarmPaperUi
import org.fcitx.fcitx5.android.utils.parcelable
import java.io.File
import java.util.UUID

class AppUpdateDialog : DialogFragment() {
    private val release by lazy { requireArguments().parcelable<IfboardSync.Release>("release")!! }
    private lateinit var message: TextView
    private lateinit var progress: ProgressBar
    private var download: Job? = null
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (canInstall()) {
            downloadApk()
        } else {
            message.text = "尚未允许 Ifboard 安装应用。授权后才能继续更新。"
        }
    }

    private fun canInstall() = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        requireContext().packageManager.canRequestPackageInstalls()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = WarmPaperUi.palette(ctx)
        val margin = WarmPaperUi.dp(ctx, 24f)
        val details = buildList {
            if (!release.canDownload) {
                add("安装包缺少有效的大小或 SHA-256，无法在应用内安装。请查看发布页。")
            } else if (!canInstall()) {
                add("首次更新需要在系统设置中允许 Ifboard 安装应用，返回后开始下载。")
            }
            if (release.notes.isNotBlank()) add(UpdateUi.formatReleaseNotes(release.notes))
        }

        message = TextView(ctx).apply {
            text = details.joinToString("\n\n")
            textSize = 14.5f
            setTextColor(palette.textSecondary)
            setLineSpacing(WarmPaperUi.dpf(ctx, 2f), 1.05f)
        }
        progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
        }

        // 只用一个内容面板，让弹窗先给按钮留出空间，再把剩余高度分给可滚动的说明。
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, 0, margin, 0)
            addView(TextView(ctx).apply {
                text = "当前版本 ${BuildConfig.VERSION_NAME}   ·   ${UpdateUi.formatSize(release.size)}"
                textSize = 14.5f
                setTextColor(palette.text)
                setPadding(0, 0, 0, WarmPaperUi.dp(ctx, 12f))
            })
            addView(progress)
            addView(ScrollView(ctx).apply { addView(message) })
        }

        return AlertDialog.Builder(ctx)
            .setTitle("发现新版本 ${release.version}")
            .setView(content)
            .setNegativeButton("以后再说", null)
            .setNeutralButton("发布页") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(ctx, "未找到浏览器", Toast.LENGTH_SHORT).show()
                }
            }
            .apply { if (release.canDownload) setPositiveButton("立即更新", null) }
            .create()
    }

    override fun onStart() {
        super.onStart()
        val alert = requireDialog() as AlertDialog
        WarmPaperUi.styleAlertDialog(alert)
        if (!release.canDownload) return

        alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (canInstall()) {
                downloadApk()
            } else {
                try {
                    val pkg = Uri.fromParts("package", requireContext().packageName, null)
                    permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg))
                } catch (_: ActivityNotFoundException) {
                    message.text = "无法打开授权页面，请在系统设置中允许 Ifboard 安装应用。"
                }
            }
        }
    }

    private fun downloadApk() {
        val ctx = requireContext()
        UpdateUi.confirmDownload(ctx, "更新 Ifboard", release.size, alreadyConfirmedSize = true) {
            val alert = requireDialog() as AlertDialog
            val update = alert.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancel = alert.getButton(AlertDialog.BUTTON_NEGATIVE)
            val page = alert.getButton(AlertDialog.BUTTON_NEUTRAL)
            update.visibility = View.GONE
            page.visibility = View.GONE
            cancel.text = "取消下载"
            progress.visibility = View.VISIBLE
            progress.progress = 0
            message.text = "正在连接 GitHub…"

            download = lifecycleScope.launch {
                val dir = File(ctx.cacheDir, "app_updates")
                val apk = File(dir, "${BuildConfig.VERSION_CODE}-${UUID.randomUUID()}.apk")
                var handedOff = false
                try {
                    // 每次使用独立路径，避免复用仅大小一致但尚未核验的旧文件。
                    ModelDownload.fetch(release.apkUrl, apk, release.size, release.sha256) { done ->
                        launch(Dispatchers.Main) {
                            progress.progress = (done * 100 / release.size).toInt()
                            message.text = if (done == release.size) "正在校验安装包…"
                            else "正在下载 ${progress.progress}%   ·   ${UpdateUi.formatSize(done)} / ${UpdateUi.formatSize(release.size)}"
                        }
                    }
                    withContext(Dispatchers.IO) { verifyApk(ctx, apk) }

                    lifecycle.withResumed {
                        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.clipimage", apk)
                        startActivity(Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        })
                        handedOff = true
                        dismiss()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    progress.visibility = View.GONE
                    message.text = when (e) {
                        is ActivityNotFoundException -> "无法打开系统安装程序，请从发布页下载安装。"
                        is SecurityException -> "系统不允许安装，请检查安装应用权限。"
                        else -> e.message ?: "更新失败，请重试。"
                    }
                    update.text = "重试"
                    update.visibility = View.VISIBLE
                    page.visibility = View.VISIBLE
                    cancel.text = "关闭"
                } finally {
                    if (!handedOff) apk.delete()
                    File(apk.path + ".part").delete()
                }
            }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        download?.cancel()
        super.onDismiss(dialog)
    }
}

@Suppress("DEPRECATION")
internal fun verifyApk(ctx: Context, apk: File) {
    val pm = ctx.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(ctx.packageName, flags)
    val candidate = pm.getPackageArchiveInfo(apk.path, flags) ?: error("无法读取安装包，请重新下载。")

    fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28) {
        signingInfo?.apkContentsSigners
    } else {
        signatures
    }?.map { it.toCharsString() }?.toSet().orEmpty()

    checkUpdateIdentity(
        installed.packageName, PackageInfoCompat.getLongVersionCode(installed), installed.signers(),
        candidate.packageName, PackageInfoCompat.getLongVersionCode(candidate), candidate.signers()
    )
}

internal fun checkUpdateIdentity(
    packageName: String, code: Long, signers: Set<String>,
    newPackage: String, newCode: Long, newSigners: Set<String>
) {
    check(newPackage == packageName) { "安装包与当前应用的包名不一致，无法覆盖更新。" }
    check(newCode > code) { "安装包的版本号没有提高，已停止安装。" }
    check(newSigners.isNotEmpty() && newSigners == signers) { "安装包签名与当前应用不一致，已停止安装。" }
}
