package org.fcitx.fcitx5.android.ifboard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object SyncDevices {
    const val CARDS = "Ifboard/_devices"
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")
    private fun aliasPath(id: String) = "Ifboard/_device_names/$id.txt"

    data class Device(val id: String, val name: String, val platform: String, val syncedMs: Long, val self: Boolean) {
        val title get() = if (self) "$name（本机）" else name
        val kind get() = when (platform) {
            "windows" -> "Windows"
            "android" -> "Android"
            "ios" -> "iOS"
            else -> platform
        }

        val lastSync get() = if (syncedMs in 1..253402300799999L)
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(syncedMs)) else "暂无记录"
    }

    fun summary(devices: List<Device>): String {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        return "已知 ${devices.size} 台（含本机） · 近 7 天同步过 ${devices.count { it.syncedMs >= cutoff }} 台"
    }

    fun record(store: SettingsSync.RemoteStore, id: String, name: String) {
        val card = buildJsonObject {
            put("id", id)
            put("name", name)
            put("plat", "android")
            put("hub", false)
            put("synced", true)
        }
        store.put("$CARDS/$id.json", card.toString().toByteArray(), "application/json")
    }

    fun list(store: SettingsSync.RemoteStore, self: String, name: String): List<Device> {
        val devices = mutableMapOf(self to Device(self, name, "android", 0, true))
        for (file in store.list(CARDS)) {
            if (!file.endsWith(".json")) continue
            val id = file.removeSuffix(".json")
            if (!idPattern.matches(id)) continue

            val blob = store.getWithMeta("$CARDS/$file") ?: continue
            val card = runCatching { Json.parseToJsonElement(blob.bytes.decodeToString()) as? JsonObject }.getOrNull() ?: continue
            fun text(key: String) = (card[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (text("id") != id) continue

            // 旧版名片只定期更新，文件时间不能代表同步成功时间。
            val synced = if (card["synced"] == JsonPrimitive(true)) blob.lastModifiedMs else 0
            devices[id] = Device(id, text("name") ?: id, text("plat") ?: "设备", synced, self == id)
        }

        return devices.values.map { device ->
            val alias = store.getWithMeta(aliasPath(device.id))?.bytes?.decodeToString()?.trim()
            if (alias != null && alias.length in 1..40) device.copy(name = alias) else device
        }.sortedWith(compareByDescending<Device> { it.self }.thenByDescending { it.syncedMs }.thenBy { it.id })
    }

    // 别名单独保存，改名不影响时间，设备上报也不会覆盖别名。
    fun rename(store: SettingsSync.RemoteStore, id: String, name: String) {
        val text = name.trim()
        if (text.isEmpty()) store.delete(aliasPath(id))
        else store.put(aliasPath(id), text.toByteArray(), "text/plain")
    }

    fun remove(store: SettingsSync.RemoteStore, device: Device) {
        require(!device.self) { "不能清理本机" }

        store.delete(aliasPath(device.id))
        store.delete("$CARDS/${device.id}.json")
    }
}
