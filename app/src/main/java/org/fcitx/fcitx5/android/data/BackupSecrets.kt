/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 备份里的密码、配对、登录和接口密钥。用备份密码加密，格式和电脑版的 BackupSecrets.cs 一样。
 */
package org.fcitx.fcitx5.android.data

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.ifboard.SecretStore
import org.fcitx.fcitx5.android.ifboard.WebDavSecret
import org.fcitx.fcitx5.android.ifboard.clipsync.PairingStore
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 文件是「IFBS1 + 迭代次数(4) + salt(16) + iv(12) + AES-256-GCM 密文」。
 * 手机里存的那几份是用硬件钥匙加密的，换一台就解不开，所以要先解成原文，再用用户的密码另外加密。
 */
object BackupSecrets {
    const val ENTRY = "secrets.bin"
    const val MIN_PASSWORD = 6

    private val MAGIC = "IFBS1".toByteArray()
    private const val HEAD = 9
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    private const val ITERATIONS = 600_000

    @Serializable
    data class Payload(
        val v: Int = 1,
        val platform: String = "android",
        /** 配对码，Base64 */
        val pair: String? = null,
        val webdav: String? = null,
        /** 设置文件里只属于本机的那几项：登录、自建中转的地址 */
        val prefs: Map<String, String> = emptyMap(),
        /** 自己填的接口密钥 */
        val keys: Map<String, String> = emptyMap()
    ) {
        val isEmpty get() = pair == null && webdav == null && prefs.isEmpty() && keys.isEmpty()
        /** 只填过接口密钥、没设置过同步时，恢复不该动对方的配对和同步 */
        val hasSync get() = pair != null || webdav != null || prefs.isNotEmpty()

        // 不让内容跑进日志
        override fun toString() = "BackupSecrets.Payload"
    }

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    fun collect(ctx: Context): Payload {
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        return Payload(
            pair = PairingStore.load(sp)?.let { Base64.getEncoder().encodeToString(it) },
            webdav = WebDavSecret.get(sp).ifEmpty { null },
            prefs = PrefsBackup.secretKeys.mapNotNull { k -> sp.getString(k, null)?.takeIf { it.isNotEmpty() }?.let { k to it } }.toMap(),
            keys = SecretStore.names(ctx).associateWith { SecretStore.get(ctx, it) }.filterValues { it.isNotEmpty() }
        )
    }

    /** 换成用这台手机的钥匙加密，可以直接放进设置文件的样子 */
    class Local(val sync: Map<String, String>?, val keys: Map<String, String>)

    fun forThisPhone(p: Payload): Local {
        val sync = if (!p.hasSync) null else buildMap<String, String> {
            putAll(p.prefs.filterKeys { it in PrefsBackup.secretKeys })
            p.pair?.let { put(PairingStore.PREF, PairingStore.wrap(Base64.getDecoder().decode(it))) }
            p.webdav?.let { put(WebDavSecret.ENC_KEY, WebDavSecret.wrap(it)) }
        }
        return Local(sync, p.keys.mapValues { SecretStore.wrap(it.value) })
    }

    fun seal(p: Payload, password: String): ByteArray {
        val plain = json.encodeToString(Payload.serializer(), p).toByteArray()
        val rnd = SecureRandom()
        return try {
            seal(plain, password, ByteArray(SALT).also(rnd::nextBytes), ByteArray(IV).also(rnd::nextBytes), ITERATIONS)
        } finally {
            plain.fill(0)
        }
    }

    /** 密码不对或内容被改过返回 null；不是这种文件就抛错 */
    fun open(blob: ByteArray, password: String): Payload? =
        openBytes(blob, password)?.let { plain ->
            try {
                json.decodeFromString(Payload.serializer(), plain.decodeToString())
            } finally {
                plain.fill(0)
            }
        }

    internal fun seal(plain: ByteArray, password: String, salt: ByteArray, iv: ByteArray, iterations: Int): ByteArray {
        val head = ByteBuffer.allocate(HEAD).put(MAGIC).putInt(iterations).array()
        return head + salt + iv + cipher(Cipher.ENCRYPT_MODE, password, salt, iv, iterations, head).doFinal(plain)
    }

    internal fun openBytes(blob: ByteArray, password: String): ByteArray? {
        require(blob.size >= HEAD + SALT + IV + TAG && blob.copyOf(MAGIC.size).contentEquals(MAGIC)) { "备份里加密的那部分已损坏" }
        val head = blob.copyOf(HEAD)
        val iterations = ByteBuffer.wrap(head, MAGIC.size, 4).int
        require(iterations in 1..5_000_000) { "备份里加密的那部分已损坏" }
        // 空的不能当密钥，会直接报错
        if (password.isEmpty()) return null
        val salt = blob.copyOfRange(HEAD, HEAD + SALT)
        val iv = blob.copyOfRange(HEAD + SALT, HEAD + SALT + IV)
        return try {
            cipher(Cipher.DECRYPT_MODE, password, salt, iv, iterations, head)
                .doFinal(blob, HEAD + SALT + IV, blob.size - HEAD - SALT - IV)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun cipher(mode: Int, password: String, salt: ByteArray, iv: ByteArray, iterations: Int, aad: ByteArray): Cipher {
        val key = pbkdf2(password.toByteArray(), salt, iterations)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, iv))
            updateAAD(aad)
        }
    }

    /** 自己算，不用系统的 PBKDF2WithHmacSHA256：安卓 8 以前没有，中文密码各家编码也不一样。只要 32 字节，正好一段 */
    internal fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
        mac.update(salt)
        var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }
}
