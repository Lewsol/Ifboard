package org.fcitx.fcitx5.android.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsBackupTest {
    private fun xml(vararg items: String) =
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n${items.joinToString("\n")}\n</map>".toByteArray()

    private val backup = xml(
        "<string name=\"ifb_sync_method\">cloudflare</string>",
        "<string name=\"ifb_clip_pair_v3\">OLD-PAIR</string>",
        "<string name=\"note\">一行&amp;两行&#10;中文</string>",
        "<boolean name=\"glide_typing\" value=\"false\" />"
    )

    @Test
    fun exported_settings_carry_no_keys() {
        val s = PrefsBackup.withoutPrivate(backup).decodeToString()
        assertFalse(s.contains("OLD-PAIR"))
        assertTrue(s.contains("cloudflare"))
        assertTrue(s.contains("glide_typing"))
    }

    @Test
    fun retired_accounts_are_not_exported_or_restored() {
        val old = xml(
            "<string name=\"ifb_webdav_url\">https://old.example</string>",
            "<string name=\"ifb_webdav_user\">old</string>",
            "<string name=\"ifb_od_refresh\">old-token</string>",
            "<string name=\"ifb_sync_backup\">onedrive</string>"
        )
        for (bytes in listOf(PrefsBackup.withoutPrivate(old), PrefsBackup.merge(old, null))) {
            assertFalse(bytes.decodeToString().contains("ifb_"))
        }
        assertFalse(BackupSecrets.Payload(prefs = mapOf("ifb_od_refresh" to "old-token")).hasSync)
    }

    @Test
    fun restoring_keeps_this_phones_own_keys() {
        val local = xml(
            "<string name=\"ifb_clip_pair_v3\">MY-PAIR</string>",
            "<string name=\"ifb_sync_method\">lan</string>",
            "<set name=\"other\"><string>x</string></set>"
        )
        val s = PrefsBackup.merge(backup, local).decodeToString()
        assertTrue(s.contains("MY-PAIR"))
        assertFalse(s.contains("OLD-PAIR"))
        // 本机设置过同步：方式、地址和账号整组留本机的，免得和本机的密码、配对对不上
        assertTrue(s.contains(">lan<"))
        assertFalse(s.contains("cloudflare"))
        assertTrue(s.contains("&amp;") && s.contains("中文"))
    }

    @Test
    fun sync_settings_come_from_the_backup_when_this_phone_has_none() {
        val local = xml(
            "<string name=\"ifb_relay_url\"></string>",
            "<string name=\"ifb_clip_pair_v3\">MY-PAIR</string>"
        )
        assertTrue(PrefsBackup.merge(backup, local).decodeToString().contains("cloudflare"))
    }

    @Test
    fun sync_settings_are_kept_as_a_whole_group() {
        val from = xml(
            "<string name=\"ifb_sync_method\">cloudflare</string>",
            "<string name=\"ifb_relay_url\">someone-else</string>"
        )
        val s = PrefsBackup.merge(from, xml("<string name=\"ifb_relay_url\">https://mine.example</string>")).decodeToString()
        assertTrue(s.contains("mine.example"))
        assertFalse(s.contains("someone-else"))
    }

    @Test
    fun restoring_on_a_fresh_phone_leaves_keys_empty() {
        assertFalse(PrefsBackup.merge(backup, null).decodeToString().contains("ifb_clip_pair_v3"))
    }

    private val oldPhone = xml(
        "<string name=\"ifb_clip_pair_v3\">MY-PAIR</string>",
        "<string name=\"ifb_clip_sync_id\">my-device</string>",
        "<string name=\"ifb_clip_sync_peers\">my-peers</string>",
        "<string name=\"ifb_sync_method\">lan</string>",
        "<string name=\"ifb_webdav_password_enc\">my-webdav</string>",
        "<string name=\"ifb_device_type\">phone</string>"
    )

    @Test
    fun with_the_password_pairing_and_sync_come_from_the_backup() {
        val s = PrefsBackup.merge(backup, oldPhone, mapOf("ifb_clip_pair_v3" to "NEW<&PAIR", "ifb_self_hosted_url" to "T")).decodeToString()
        assertTrue(s.contains("NEW&lt;&amp;PAIR") && s.contains("ifb_self_hosted_url") && s.contains("cloudflare"))
        // 设备号留自己的，不然两台会被当成一台；旧配对剩下的一样都不留
        assertTrue(s.contains("my-device") && s.contains(">phone<"))
        for (old in listOf("MY-PAIR", "OLD-PAIR", "my-peers", ">lan<", "my-webdav")) assertFalse(old, s.contains(old))
    }

    @Test
    fun api_keys_are_added_without_touching_the_others() {
        val s = PrefsBackup.withStrings(xml("<string name=\"a\">1</string>", "<string name=\"b\">2</string>"), mapOf("b" to "3", "c" to "4")).decodeToString()
        assertTrue(s.contains(">1<") && s.contains(">3<") && s.contains(">4<"))
        assertFalse(s.contains(">2<"))
        assertTrue(PrefsBackup.withStrings(null, emptyMap()).decodeToString().contains("map"))
    }

    @Test
    fun undo_drops_the_sync_method_that_came_with_the_backup() {
        // 恢复以后本机的设置里有了备份带来的同步方式；换回去的那份里没有
        val before = xml("<string name=\"ifb_device_type\">phone</string>")
        val now = PrefsBackup.merge(backup, xml("<string name=\"ifb_clip_pair_v3\">MY-PAIR</string>"))
        assertFalse(PrefsBackup.hasSync(before))
        assertTrue(PrefsBackup.hasSync(now))
        assertTrue(PrefsBackup.merge(before, now).decodeToString().contains("cloudflare"))
        val undone = PrefsBackup.merge(before, now, dropSync = true).decodeToString()
        assertFalse(undone.contains("cloudflare"))
        assertTrue(undone.contains("MY-PAIR"))
    }
}
