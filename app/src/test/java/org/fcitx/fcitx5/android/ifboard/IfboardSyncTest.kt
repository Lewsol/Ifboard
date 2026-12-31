/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 平台过滤版更新检查单测
 */
package org.fcitx.fcitx5.android.ifboard

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import kotlin.io.path.createTempDirectory

class IfboardSyncTest {

    @Test
    fun prefers_device_abi_and_requires_valid_digest_and_size() {
        val hash = "a".repeat(64)
        val json = """
            [
              {"tag_name":"v4.0.0","draft":true,"assets":[{"name":"Ifboard-4.0.0-arm64-v8a.apk"}]},
              {"tag_name":"v3.0.0","assets":[{"name":"plugin.apk"},{"name":"Ifboard-3.0.0-x86.apk"}]},
              {"tag_name":"v2.1.0","assets":[
                {"name":"Ifboard-2.1.0-armeabi-v7a.apk"},
                {"name":"Ifboard-2.1.0-arm64-v8a.apk","size":1234,"digest":"sha256:$hash"}
              ]},
              {"tag_name":"v2.0.1","assets":[{"name":"Ifboard-2.0.1-arm64-v8a.apk"}]}
            ]
        """.trimIndent()
        val rel = IfboardSync.parseLatestAndroidRelease(json, "2.0.0", arrayOf("arm64-v8a", "armeabi-v7a"))!!
        assertEquals("2.1.0", rel.version)
        assertTrue(rel.apkUrl.endsWith("/v2.1.0/Ifboard-2.1.0-arm64-v8a.apk"))
        assertEquals(1234L, rel.size)
        assertEquals(hash, rel.sha256)
        assertTrue(rel.canDownload)
        assertFalse(rel.copy(size = 0).canDownload)
        assertFalse(rel.copy(sha256 = "g".repeat(64)).canDownload)
        assertFalse(IfboardSync.parseLatestAndroidRelease(json, "2.0.0", arrayOf("armeabi-v7a"))!!.canDownload)
        assertNull(IfboardSync.parseLatestAndroidRelease(json, "2.0.0", arrayOf("x86_64")))
    }

    @Test
    fun update_requires_same_package_and_signers_and_strictly_higher_version_code() {
        val app = "io.github.wuxu.ifboard"
        val signers = setOf("cert")
        checkUpdateIdentity(app, 10, signers, app, 11, signers)
        assertThrows(IllegalStateException::class.java) { checkUpdateIdentity(app, 10, signers, "other", 11, signers) }
        assertThrows(IllegalStateException::class.java) { checkUpdateIdentity(app, 10, signers, app, 10, signers) }
        assertThrows(IllegalStateException::class.java) { checkUpdateIdentity(app, 10, signers, app, 9, signers) }
        assertThrows(IllegalStateException::class.java) { checkUpdateIdentity(app, 10, signers, app, 11, setOf("other")) }
        assertThrows(IllegalStateException::class.java) { checkUpdateIdentity(app, 10, emptySet(), app, 11, emptySet()) }
    }

    @Test
    fun download_reports_progress_and_rejects_corruption_before_install() {
        val data = ByteArray(700_000) { it.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            it.sendResponseHeaders(200, data.size.toLong())
            it.responseBody.use { out -> out.write(data) }
        }
        server.start()
        val dir = createTempDirectory().toFile()
        try {
            val apk = File(dir, "test.apk")
            val url = "http://127.0.0.1:${server.address.port}/test.apk"
            val size = data.size.toLong()
            val progress = mutableListOf<Long>()
            val hash = SettingsSync.sha256Hex(data)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { ModelDownload.fetch(url, apk, size, "0".repeat(64)) {} }
            }
            assertFalse(apk.exists())
            assertFalse(File(apk.path + ".part").exists())

            runBlocking { ModelDownload.fetch(url, apk, size, hash) { progress.add(it) } }
            assertTrue(progress.first() in 1 until size)
            assertEquals(size, progress.last())
            assertTrue(apk.readBytes().contentEquals(data))
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun skips_windows_only_release_and_picks_newest_apk_release() {
        val json = """
            [
              {
                "tag_name": "v1.2.8-win",
                "draft": false,
                "prerelease": false,
                "body": "Windows hotfix",
                "html_url": "https://github.com/Lewsol/Ifboard/releases/tag/v1.2.8-win",
                "assets": [
                  { "name": "Ifboard-Windows-Setup-1.2.8.exe", "browser_download_url": "https://example.com/win.exe" }
                ]
              },
              {
                "tag_name": "v1.2.7",
                "draft": false,
                "prerelease": false,
                "body": "Android + Windows sync release",
                "html_url": "https://github.com/Lewsol/Ifboard/releases/tag/v1.2.7",
                "assets": [
                  { "name": "Ifboard-1.2.7-arm64-v8a.apk", "browser_download_url": "https://example.com/app.apk" },
                  { "name": "Ifboard-Windows-Setup-1.2.7.exe", "browser_download_url": "https://example.com/win127.exe" }
                ]
              }
            ]
        """.trimIndent()

        val rel = IfboardSync.parseLatestAndroidRelease(json, "1.2.6", arrayOf("arm64-v8a"))
        assertEquals("1.2.7", rel?.version)
        assertEquals("https://github.com/Lewsol/Ifboard/releases/download/v1.2.7/Ifboard-1.2.7-arm64-v8a.apk", rel?.apkUrl)
    }

    @Test
    fun returns_null_when_already_latest_for_android() {
        val json = """
            [
              {
                "tag_name": "v1.2.8",
                "draft": false,
                "prerelease": true,
                "body": "beta",
                "html_url": "https://example.com/pre",
                "assets": [
                  { "name": "Ifboard-1.2.8.apk", "browser_download_url": "https://example.com/beta.apk" }
                ]
              },
              {
                "tag_name": "v1.2.7",
                "draft": false,
                "prerelease": false,
                "body": "stable",
                "html_url": "https://example.com/127",
                "assets": [
                  { "name": "Ifboard-1.2.7-arm64-v8a.apk", "browser_download_url": "https://example.com/app.apk" }
                ]
              }
            ]
        """.trimIndent()

        assertNull(IfboardSync.parseLatestAndroidRelease(json, "1.2.7", arrayOf("arm64-v8a")))
    }
}
