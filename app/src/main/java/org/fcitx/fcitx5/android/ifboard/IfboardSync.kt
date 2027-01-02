/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 通过中继同步词库、设置和触摸习惯，并检查 GitHub 版本更新。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Parcelable
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.ifboard.clipsync.ClipSync
import org.fcitx.fcitx5.android.ifboard.clipsync.SyncInvite
import org.fcitx.fcitx5.android.ifboard.predict.NextWords
import org.fcitx.fcitx5.android.input.keyboard.TypoCorrector
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object IfboardSync {

    const val REPO = "Lewsol/Ifboard"
    private const val TOUCH_MODEL_DIR = "_touch_model"
    private const val TOUCH_MODEL_FILE = "touch_model.json"
    private const val AUTO_SYNC_RETRY_COOLDOWN_MS = 30L * 60 * 1000L

    data class Result(
        val uploaded: Int,
        val downloaded: Int,
        val devices: List<String>,
        val touchSynced: Boolean = false,
        val touchSamples: Int = 0,
        val settingsUploaded: Int = 0,
        val settingsDownloaded: Int = 0,
        /** 个人补全词条 / 学词屏蔽表这次有上传或下载 */
        val completionsSynced: Boolean = false
    )

    private val autoSyncRunning = AtomicBoolean(false)
    private val lastAutoAttemptMs = AtomicLong(0L)

    internal val http by lazy {
        IfboardHttp.shared.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun rimeDir(ctx: Context) = File(ctx.getExternalFilesDir(null), "data/rime")

    fun installationId(ctx: Context): String? =
        File(rimeDir(ctx), "installation.yaml").takeIf { it.exists() }?.readLines()
            ?.firstOrNull { it.trim().startsWith("installation_id:") }
            ?.substringAfter(":")?.trim()?.trim('"', '\'')

    /** 网络错误换成看得懂的中文 */
    fun friendly(e: java.io.IOException): String = when (e) {
        is java.net.UnknownHostException -> "网络无法连接或域名解析失败，请检查网络"
        is java.net.SocketTimeoutException -> "连接超时，请稍后再试"
        is javax.net.ssl.SSLException -> "安全连接（TLS）失败，请检查网络环境或系统时间"
        is java.net.ConnectException -> "无法连接到服务器，请检查地址与网络"
        else -> "网络请求失败：${e.localizedMessage ?: e.javaClass.simpleName}"
    }

    fun executeFriendly(client: OkHttpClient, req: Request): okhttp3.Response {
        return try {
            client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw IllegalStateException(friendly(e), e)
        }
    }

    /** 服务器繁忙时退避重试，最多请求三次。 */
    fun executePatient(client: OkHttpClient, req: Request): okhttp3.Response {
        var attempt = 0
        while (true) {
            val res = executeFriendly(client, req)
            if (attempt >= 2 || res.code !in intArrayOf(429, 502, 503, 504)) return res
            val wait = res.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 15) ?: (2L + 3L * attempt)
            res.close()
            Thread.sleep(wait * 1000)
            attempt++
        }
    }

    private val rimeMutex = Mutex()

    /** 英文键盘可能正处于活动状态，或上屏后就收起了。直接交由 Rime 合并，避免依赖下次拼音按键。 */
    private fun stageEnglish(dir: File): File? {
        val text = WordLearner.localSnapshot(dir) ?: return null
        val snapshot = "ifb_learn.userdb.txt"
        MoveSettings.prepareDict(dir, snapshot)
        val temp = File(dir, "sync/ifboard-english-" + java.util.UUID.randomUUID())
        return File(temp, snapshot).also { SettingsSync.writeAtomically(it, text.toByteArray(), 0L) }
    }

    /** 等待本机写盘、导出当前词频并合并其余设备的快照。 */
    suspend fun rimeSync() = withContext(Dispatchers.IO) {
        rimeMutex.withLock {
            WordLearner.flush()
            val app = FcitxApplication.getInstance()
            val staged = stageEnglish(rimeDir(app))
            try {
                syncEngine()
            } finally {
                staged?.let { it.delete(); it.parentFile?.delete() }
            }
            // 学词和联想都要马上看到本机刚导出、合并或清除的词频。
            ChineseUserDict.ownDir(app)?.let { WordLearner.onSynced(File(it, "ifb_learn.userdb.txt")) }
            NextWords.reloadHabits(app)
        }
    }

    private suspend fun syncEngine() {
        // librime 合并同步快照时会建临时库「.temp」，Android 上合并后删不干净；
        // 残留的空 .temp.userdb 会在下次同步时被当成用户词库去备份并报
        // 「failed synchronizing 1/2 user dicts」，表现为先报错再成功。同步前先清掉它。
        removeStaleTempUserDb()
        runCatching {
            val conn = FcitxDaemon.connect("IfboardSync")
            try {
                // 词多的手机要好几秒，固定等一会儿不可靠：没合并完就读快照，会丢词或删不掉词
                EngineTips.awaitMaintenance { conn.runOnReady {
                    val sync = statusArea().flatMap { listOf(it) + (it.menu?.toList() ?: emptyList()) }
                        .firstOrNull { it.name.contains("sync", ignoreCase = true) }
                    if (sync != null) {
                        activateAction(sync.id)
                    } else {
                        setAddonSubConfig("rime", "sync")
                    }
                } }
            } finally {
                FcitxDaemon.disconnect("IfboardSync")
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else Timber.w(it, "Rime sync failed") }
    }

    /**
     * 触发 Rime 重新部署（fullcheck=true），使同步下来的个人配置与自定义短语立即生效。
     * @return 引擎明确说失败时返回 false
     */
    suspend fun rimeDeploy(): Boolean {
        val result = runCatching {
            val conn = FcitxDaemon.connect("IfboardSyncDeploy")
            try {
                // 换成大词库时要编译几十秒，等它真正做完再让界面说「好了」
                EngineTips.awaitMaintenance { conn.runOnReady { setAddonSubConfig("rime", "deploy") } }
            } finally {
                FcitxDaemon.disconnect("IfboardSyncDeploy")
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        if (result == null) runCatching { FcitxDaemon.restartFcitx() }
        return result != EngineTips.Result.Failed
    }

    /** 换词库后部署；失败就用 [rollback] 换回旧的再部署一次，并抛出说明 */
    suspend fun deployOrRollback(rollback: suspend () -> Unit) {
        if (rimeDeploy()) return
        rollback()
        val recovered = rimeDeploy()
        error(
            if (recovered) "新词库编译没有成功，已经换回原来的词库"
            else "词库编译没有成功，已经换回原来的词库。仍不能打中文的话，请检查自己添加的输入方案"
        )
    }

    private fun removeStaleTempUserDb() = runCatching {
        val dir = File(rimeDir(FcitxApplication.getInstance()), ".temp.userdb")
        if (dir.isDirectory) dir.deleteRecursively()
    }

    /** Cloudflare 文件存储里的根目录名（路径整体加密，看不出来） */
    private const val CLOUD_BASE = "Ifboard"
    /** 收到 "files" 通知触发的同步，两次至少间隔这么久；这次同步的上传也不再通知别的设备（防止几台设备互相触发） */
    private const val NOTIFY_SYNC_COOLDOWN_MS = 4L * 60 * 60 * 1000L
    private const val NOTIFY_SYNC_DELAY_MS = 15_000L
    private val cloudMutex = Mutex()
    private val lastNotifySyncMs = AtomicLong(0L)
    @Volatile
    private var notifyJob: Job? = null

    /** 进度和合并用的词表快照按中继、房间隔离，文件名不含访问密钥。 */
    internal fun relayState(access: ClipSync.CloudAccess): String {
        if (!SyncInvite.isSelfHosted(access.baseUrl)) return "ifboard_settings_sync_cf.json"

        val id = CloudStore.sha256Hex("${access.baseUrl}/v1/${access.room}".toByteArray())
        return "ifboard_settings_sync_self_$id.json"
    }

    fun configured(): Boolean = ClipSync.cloudAccess() != null

    internal fun backupStore(): Triple<String, String, SettingsSync.RemoteStore>? =
        ClipSync.cloudAccess()?.let { Triple(SyncPlan.method().label, CLOUD_BASE, CloudStore(it)) }

    private const val PREF_LAST_VIA = "ifb_sync_last_via"

    /** 上一次同步实际走的通道，给界面显示 */
    fun lastVia(ctx: Context): String =
        PreferenceManager.getDefaultSharedPreferences(ctx).getString(PREF_LAST_VIA, null) ?: SyncPlan.method().label

    /** [quiet]：上传不通知其他设备，收到通知后做的同步用 */
    suspend fun syncNow(ctx: Context, quiet: Boolean = false): Result = withContext(Dispatchers.IO) {
        check(Features.syncEnabled) { "同步已关闭，请先在「同步与传输」里打开" }
        val access = ClipSync.cloudAccess() ?: error("请先设置中继并完成配对")
        val id = installationId(ctx) ?: error("还没有生成本机的 Rime 设备号，请先打一会儿字")
        cloudMutex.withLock {
            rimeSync()
            val result = syncWith(ctx, CloudStore(access, quiet), CLOUD_BASE, id, File(ctx.filesDir, relayState(access)))
            val method = if (SyncInvite.isSelfHosted(access.baseUrl)) SyncPlan.Method.SelfHosted else SyncPlan.Method.Cloudflare
            PreferenceManager.getDefaultSharedPreferences(ctx).edit().putString(PREF_LAST_VIA, method.label).apply()
            ClipSync.recordRelaySync(access, force = true)
            result
        }
    }

    /** 和放在内存里的「云端」同步一次：手机和电脑配对后搬词库、短语用（见 [MoveSettings]），不影响平时同步的进度 */
    internal suspend fun exchange(ctx: Context, store: SettingsSync.RemoteStore, base: String) = withContext(Dispatchers.IO) {
        val id = installationId(ctx) ?: error("还没有生成本机的 Rime 设备号，请先打一会儿字")
        val dir = File(ctx.cacheDir, "move_state").apply { deleteRecursively(); mkdirs() }
        try {
            cloudMutex.withLock {
                rimeSync()
                syncWith(ctx, store, base, id, File(dir, "state.json"), touch = false)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- 个人补全词条 / 屏蔽表：改完马上同步

    /** 这几份词表和候选偏好不用导出词库或重新部署。 */
    val LIGHT_FILES = setOf(WordLearner.MANUAL_FILE, WordLearner.BLOCK_FILE, WordLearner.CLEAR_FILE, CandidateOrder.FILE)
    private const val LIGHT_PUSH_DELAY_MS = 1_500L
    private const val LIGHT_PULL_DELAY_MS = 2_000L
    @Volatile
    private var lightJob: Job? = null

    /**
     * 只同步个人补全词条、屏蔽和清除记录、候选偏好。上传后中转会通知其他在线设备「文件变了」，它们随即拉取。
     * @return null 表示没配置同步或还没有设备号
     */
    suspend fun syncLight(ctx: Context): SettingsSync.SyncOutcome? = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        if (!Features.syncEnabled) return@withContext null
        val id = installationId(app) ?: return@withContext null
        cloudMutex.withLock {
            val access = ClipSync.cloudAccess() ?: return@withLock null
            SettingsSync.syncAll(
                rimeDir = rimeDir(app), stateFile = File(app.filesDir, relayState(access)),
                store = CloudStore(access), baseDir = CLOUD_BASE, deviceId = id, only = LIGHT_FILES
            ).also { ClipSync.recordRelaySync(access) }
        }
    }

    private const val LIGHT_PULL_INTERVAL_MS = 10L * 60 * 1000L
    private val lastLightPullMs = AtomicLong(0L)

    /** 粗筛：哪种方式都没填过就不用往下看（只读内存里的设置，不解密、不联网） */
    private fun anyFilled(sp: android.content.SharedPreferences) =
        !sp.getString(ClipSync.PREF_RELAY_URL, null).isNullOrBlank() ||
            !sp.getString(ClipSync.PREF_SELF_HOSTED_URL, null).isNullOrBlank()

    /** 弹键盘时顺便拉一次（最多 10 分钟一次）：熄屏、断网时错过的「文件变了」通知靠这个补上 */
    private fun maybeLightPull(app: Context, sp: android.content.SharedPreferences) {
        val now = System.currentTimeMillis()
        val last = lastLightPullMs.get()
        if (now - last < LIGHT_PULL_INTERVAL_MS) return
        if (!anyFilled(sp)) return
        if (!lastLightPullMs.compareAndSet(last, now)) return
        if (lightJob?.isActive == true) return
        scheduleLight(app, LIGHT_PULL_DELAY_MS, "keyboard")
    }

    /** 本机改了补全词条 / 屏蔽表：稍等一下（合并连续几次保存）再推上去 */
    fun requestLightPush(ctx: Context) = scheduleLight(ctx, LIGHT_PUSH_DELAY_MS, "push")

    private fun scheduleLight(ctx: Context, delayMs: Long, why: String) {
        val app = ctx.applicationContext
        // 关了「自动同步」就只在手动同步时才动
        if (!Features.syncEnabled || !PreferenceManager.getDefaultSharedPreferences(app).getBoolean("ifb_auto_sync_daily", true)) return
        lightJob?.cancel()
        lightJob = FcitxApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (!networkOk(app)) return@launch
            runCatching { syncLight(app) }
                .onSuccess { o -> if (o != null) Timber.i("light sync (%s): up=%d down=%d", why, o.uploaded, o.downloaded) }
                .onFailure { Timber.w(it, "light sync (%s) failed", why) }
        }
    }

    /** 同步总开关关掉了：排着队的同步都不做了 */
    fun cancelPending() {
        lightJob?.cancel()
        notifyJob?.cancel()
    }

    /** 中转通知「别的设备写入了文件存储」：先马上拉一次补全词条 / 屏蔽表，再按原来的节奏做完整同步 */
    fun onCloudFilesChanged(ctx: Context) {
        val app = ctx.applicationContext
        if (!Features.syncEnabled || !configured()) return
        // 关了自动同步就只在手动时才动
        if (!PreferenceManager.getDefaultSharedPreferences(app).getBoolean(SyncPlan.PREF_AUTO, true)) return
        scheduleLight(app, LIGHT_PULL_DELAY_MS, "pull")
        if (notifyJob?.isActive == true) return
        // 上限：手机时间往回调过时不至于等上几天
        val wait = (lastNotifySyncMs.get() + NOTIFY_SYNC_COOLDOWN_MS - System.currentTimeMillis())
            .coerceIn(NOTIFY_SYNC_DELAY_MS, NOTIFY_SYNC_COOLDOWN_MS)
        notifyJob = FcitxApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
            delay(wait)
            if (!Features.syncEnabled || !networkOk(app)) return@launch
            if (!autoSyncRunning.compareAndSet(false, true)) return@launch
            lastNotifySyncMs.set(System.currentTimeMillis())
            try {
                syncNow(app, quiet = true)
                PreferenceManager.getDefaultSharedPreferences(app).edit()
                    .putLong("ifb_webdav_last", System.currentTimeMillis()).apply()
            } catch (e: Exception) {
                Timber.w(e, "cloud sync after notify failed")
            } finally {
                autoSyncRunning.set(false)
            }
        }
    }

    private fun writeAtomically(dir: File, name: String, bytes: ByteArray) {
        val target = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        tmp.writeBytes(bytes)
        if (target.exists() && !target.canWrite()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    /**
     * 词库快照、触摸习惯、个人设置的完整同步，中继同步与配对搬迁共用。调用前先 rimeSync() 导出本机快照。
     * 云端布局：<base>/<installation_id>/<name>.userdb.txt、<base>/_touch_model/、<base>/_settings/…
     */
    private suspend fun syncWith(
        ctx: Context,
        store: SettingsSync.RemoteStore,
        base: String,
        id: String,
        settingsState: File,
        touch: Boolean = true
    ): Result {
        val cloud = store as? CloudStore
        store.mkcol(base)
        store.mkcol("$base/$id")
        // download other devices (skip internal metadata folders like _pc_profile / _touch_model)
        var down = 0
        val devices = store.list(base)
            .filter { it.endsWith("/") }
            .map { it.trimEnd('/') }
            .filter { it != id && !it.startsWith("_") && !it.startsWith(".") }
        devices.forEach { dev ->
            store.list("$base/$dev").filter { it.endsWith(".userdb.txt") }.forEach { name ->
                val dirDev = File(rimeDir(ctx), "sync/$dev")
                val local = File(dirDev, name)
                val remoteSha = cloud?.entry("$base/$dev/$name")?.sha256
                if (remoteSha != null && local.isFile && CloudStore.sha256Hex(local.readBytes()) == remoteSha) return@forEach
                store.getWithMeta("$base/$dev/$name")?.bytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
                    dirDev.mkdirs()
                    writeAtomically(dirDev, name, bytes)
                    if (store is MoveSettings.MemStore || name == "ifb_learn.userdb.txt") {
                        MoveSettings.prepareDict(rimeDir(ctx), name)
                    }
                    down++
                }
            }
        }
        // merge what was downloaded
        if (down > 0) rimeSync()

        // upload this device's snapshot after merging, so others get the merged words this round（Cloudflare 上内容没变就不传）
        val mine = File(rimeDir(ctx), "sync/$id")
            .listFiles { f -> f.isFile && f.name.endsWith(".userdb.txt") && f.canRead() && f.length() > 0L }
            ?: emptyArray()
        var up = 0
        mine.forEach {
            val bytes = it.readBytes()
            val path = "$base/$id/${it.name}"
            if (cloud?.entry(path)?.sha256 == CloudStore.sha256Hex(bytes)) return@forEach
            store.put(path, bytes)
            up++
        }

        // sync TypoCorrector touch model (_touch_model/touch_model.json)
        var touchSynced = false
        if (touch) runCatching {
            store.mkcol("$base/$TOUCH_MODEL_DIR")
            val touchPath = "$base/$TOUCH_MODEL_DIR/$TOUCH_MODEL_FILE"
            val remoteBytes = store.getWithMeta(touchPath)?.bytes
            if (remoteBytes != null && remoteBytes.isNotEmpty()) {
                val remoteStr = remoteBytes.toString(Charsets.UTF_8)
                val (outcome, toPush) = TypoCorrector.mergeFromSyncJson(ctx, remoteStr)
                if (toPush != null) {
                    store.put(touchPath, toPush.toByteArray(Charsets.UTF_8))
                    TypoCorrector.parsePayload(toPush)?.updatedAt?.let {
                        TypoCorrector.markRemoteSynced(ctx, it)
                    }
                    touchSynced = true
                } else if (outcome == TypoCorrector.SyncMergeOutcome.UPDATED_LOCAL) {
                    touchSynced = true
                }
            } else if (TypoCorrector.snapshot(ctx).samples > 0) {
                val json = TypoCorrector.exportSyncJson(ctx)
                store.put(touchPath, json.toByteArray(Charsets.UTF_8))
                TypoCorrector.parsePayload(json)?.updatedAt?.let {
                    TypoCorrector.markRemoteSynced(ctx, it)
                }
                touchSynced = true
            }
        }.onFailure { Timber.w(it, "touch model sync failed") }

        val samplesNow = TypoCorrector.snapshot(ctx).samples

        // sync personal Rime settings & shared custom phrases (_settings/android/ & _settings/shared/)
        val settingsOutcome = SettingsSync.syncAll(
            rimeDir = rimeDir(ctx),
            stateFile = settingsState,
            store = store,
            baseDir = base,
            deviceId = id
        )
        // 别的设备同步来的方案补丁可能没挂自学习过滤器：补上再部署
        val learnPatched = RimeSchemas.autoPatch(ctx) && Bootstrap.ensureLearnFilter(rimeDir(ctx))
        if (settingsOutcome.downloaded > 0 || learnPatched) {
            rimeDeploy()
        }

        return Result(
            uploaded = up,
            downloaded = down,
            devices = devices,
            touchSynced = touchSynced,
            touchSamples = samplesNow,
            settingsUploaded = settingsOutcome.uploaded,
            settingsDownloaded = settingsOutcome.downloaded,
            completionsSynced = settingsOutcome.changedFiles.any { it in LIGHT_FILES }
        )
    }

    /** 到了自动同步的时间就在后台静默执行（弹键盘、打开设置、亮屏时检查） */
    fun maybeAutoSync(ctx: Context) {
        val app = ctx.applicationContext
        val sp = PreferenceManager.getDefaultSharedPreferences(app)
        if (!Features.syncEnabled || !sp.getBoolean("ifb_auto_sync_daily", true)) return
        maybeLightPull(app, sp)

        val now = System.currentTimeMillis()
        val lastOk = sp.getLong("ifb_webdav_last", 0L)
        if (!SyncPlan.autoDue(now, lastOk)) return
        if (now - lastAutoAttemptMs.get() < AUTO_SYNC_RETRY_COOLDOWN_MS) return
        // 先用纯内存 SharedPreferences 字段快速过滤，避免在主线程触发 Keystore 解密或网络查询
        if (!anyFilled(sp)) return
        if (!autoSyncRunning.compareAndSet(false, true)) return

        FcitxApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
            try {
                if (!configured()) return@launch
                if (!networkOk(app)) return@launch
                lastAutoAttemptMs.set(System.currentTimeMillis())
                syncNow(app)
                sp.edit().putLong("ifb_webdav_last", System.currentTimeMillis()).apply()
            } catch (e: Exception) {
                Timber.w(e, "auto sync failed")
            } finally {
                autoSyncRunning.set(false)
            }
        }
    }

    /** 自动同步能不能用现在的网络；选了「只在 Wi-Fi 下」时，按流量计费的网络不用 */
    private fun networkOk(ctx: Context): Boolean = hasNetworkConnection(ctx) && (!SyncPlan.wifiOnly() || runCatching {
        ctx.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false
    }.getOrDefault(true))

    private fun hasNetworkConnection(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching true
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    @Parcelize
    data class Release(
        val version: String,
        val notes: String,
        val url: String,
        val apkUrl: String,
        val size: Long,
        val sha256: String
    ) : Parcelable {
        val canDownload: Boolean
            get() = size > 0 && sha256.matches(Regex("[0-9a-f]{64}"))
    }

    /** 只选当前设备支持的正式安装包，同一版本优先使用设备首选的 ABI。 */
    internal fun parseLatestAndroidRelease(
        jsonArrayStr: String,
        currentVersion: String,
        supportedAbis: Array<String>
    ): Release? {
        val arr = Json.parseToJsonElement(jsonArrayStr) as JsonArray
        val curClean = currentVersion.removePrefix("v")
        val releases = "https://github.com/$REPO/releases/".toHttpUrl()
        var best: Release? = null

        for (el in arr) {
            val j = el as? JsonObject ?: continue
            val draft = (j["draft"] as? JsonPrimitive)?.booleanOrNull == true
            val pre = (j["prerelease"] as? JsonPrimitive)?.booleanOrNull == true
            if (draft || pre) continue

            val tag = (j["tag_name"] as? JsonPrimitive)?.contentOrNull ?: continue
            val version = tag.removePrefix("v").substringBefore('-').substringBefore('+')
            if (compare(version, best?.version ?: curClean) <= 0) continue

            val assets = (j["assets"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: continue
            val apk = supportedAbis.firstNotNullOfOrNull { abi ->
                assets.firstOrNull {
                    val name = (it["name"] as? JsonPrimitive)?.contentOrNull
                    name == "Ifboard-$version-$abi.apk" || name == "${BuildConfig.APPLICATION_ID}-$version-$abi-release.apk"
                }
            } ?: continue

            val name = (apk.getValue("name") as JsonPrimitive).content
            val digest = (apk["digest"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            best = Release(
                version = version,
                notes = (j["body"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(4096),
                url = releases.newBuilder().addPathSegment("tag").addPathSegment(tag).build().toString(),
                apkUrl = releases.newBuilder().addPathSegment("download").addPathSegment(tag).addPathSegment(name).build().toString(),
                size = (apk["size"] as? JsonPrimitive)?.longOrNull ?: 0,
                sha256 = if (digest.startsWith("sha256:")) digest.substringAfter(':').lowercase() else ""
            )
        }
        return best
    }

    /** newer Android release (.apk) on GitHub, or null when up to date */
    suspend fun checkUpdate(): Release? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases?per_page=10")
            .header("User-Agent", "Ifboard-Android/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/vnd.github+json")
            .build()
        executePatient(http, req).use { resp ->
            if (resp.code == 403 || resp.code == 429) error("GitHub API 访问受限（${resp.code}），请稍后再试")
            if (!resp.isSuccessful) error("GitHub 访问失败（${resp.code}）")
            parseLatestAndroidRelease(resp.body!!.string(), BuildConfig.VERSION_NAME, Build.SUPPORTED_ABIS)
        }
    }

    private fun compare(a: String, b: String): Int {
        val pa = a.split('.', '-').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.', '-').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}
