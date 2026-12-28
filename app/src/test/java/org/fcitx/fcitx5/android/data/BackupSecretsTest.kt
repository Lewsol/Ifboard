package org.fcitx.fcitx5.android.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSecretsTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val payload = BackupSecrets.Payload(
        pair = "UEFJUi1TRUNSRVQ=", webdav = "应用密码", prefs = mapOf("ifb_od_refresh" to "TOKEN"), keys = mapOf("ai_key" to "sk-测试")
    )

    @Test
    fun key_derivation_matches_published_vectors() {
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            hex(BackupSecrets.pbkdf2("password".toByteArray(), "salt".toByteArray(), 1))
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            hex(BackupSecrets.pbkdf2("password".toByteArray(), "salt".toByteArray(), 4096))
        )
    }

    /** 电脑版的测试里是同一份样例 */
    @Test
    fun format_is_the_same_as_on_windows() {
        val salt = ByteArray(16) { it.toByte() }
        val iv = ByteArray(12) { (100 + it).toByte() }
        val want = "4946425331000003e8000102030405060708090a0b0c0d0e0f6465666768696a6b6c6d6e6f9a6089d1e0902504d9680c5c0eb86e4134b255d0c62162"
        assertEquals(want, hex(BackupSecrets.seal("{\"v\":1}".toByteArray(), "备份密码1", salt, iv, 1000)))
        assertArrayEquals("{\"v\":1}".toByteArray(), BackupSecrets.openBytes(unhex(want), "备份密码1"))
    }

    @Test
    fun opens_only_with_the_right_password() {
        val blob = BackupSecrets.seal(payload, "对的密码123")
        assertEquals(payload, BackupSecrets.open(blob, "对的密码123"))
        assertNull(BackupSecrets.open(blob, "对的密码124"))
        assertNull(BackupSecrets.open(blob, ""))
        val text = blob.toString(Charsets.ISO_8859_1)
        assertFalse(text.contains("TOKEN") || text.contains("UEFJUi"))
        // 同样的内容每次加密出来都不一样
        assertFalse(blob.contentEquals(BackupSecrets.seal(payload, "对的密码123")))
    }

    @Test
    fun changed_or_broken_files_do_not_open() {
        val blob = BackupSecrets.seal("x".toByteArray(), "123456", ByteArray(16), ByteArray(12), 10)
        for (i in listOf(8, 9, 30, blob.size - 1)) assertNull(BackupSecrets.openBytes(blob.copyOf().also { it[i] = (it[i] + 1).toByte() }, "123456"))
        assertThrows(IllegalArgumentException::class.java) { BackupSecrets.openBytes(ByteArray(10), "123456") }
        assertThrows(IllegalArgumentException::class.java) { BackupSecrets.openBytes(ByteArray(80), "123456") }
        // 迭代次数大得离谱：不能算到天荒地老
        assertThrows(IllegalArgumentException::class.java) { BackupSecrets.openBytes(blob.copyOf().also { it[5] = 0x7f }, "123456") }
    }

    @Test
    fun knows_whether_sync_was_set_up() {
        assertTrue(BackupSecrets.Payload().isEmpty)
        val onlyKeys = BackupSecrets.Payload(keys = mapOf("ai_key" to "k"))
        assertFalse(onlyKeys.isEmpty)
        assertFalse(onlyKeys.hasSync)
        assertTrue(payload.hasSync)
        assertFalse(payload.toString().contains("TOKEN"))
    }
}
