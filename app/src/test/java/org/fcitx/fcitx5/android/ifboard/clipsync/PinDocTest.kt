/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard.clipsync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PinDocTest {
    /** 和 Windows、iOS 测试里的向量一样 */
    @Test
    fun sameFormatOnEveryPlatform() {
        assertEquals("670d9743542cae3ea7ebe36af56bd536", PinDoc.key("你好"))
        val doc = PinDoc(
            mapOf(
                PinDoc.key("你好") to PinDoc.Record("你好", pinned = true, deleted = false, ts = 1000),
                PinDoc.key("abc") to PinDoc.Record(null, pinned = false, deleted = true, ts = 2000)
            )
        )
        assertEquals(doc.items, PinDoc.decode(doc.encode())!!.items)
        val bytes = javaClass.getResourceAsStream("/pins/v1.json")!!.use { it.readBytes() }
        assertEquals(doc.items, PinDoc.decode(bytes)!!.items)
    }

    @Test
    fun failedDigestKeepsOtherHelloFields() = runBlocking {
        val pins = PinSync.LanPins("peer")
        val digest = pins.compute<String> { throw UnsatisfiedLinkError() }
        val hello = ClipMessage.of("hello", "pins" to digest, "hist" to 1, "xfer" to 1)
        val received = ClipMessage.decode(hello.encode())!!

        assertNull(received.str("pins"))
        assertEquals(1L, received.long("hist"))
        assertEquals(1L, received.long("xfer"))
        assertFalse(pins.canSend)
        assertNull(pins.compute<PinDoc> { throw AssertionError("本次连接不应再合并") })
    }

    @Test
    fun failedMergeOnlyStopsPinsUntilReconnect() = runBlocking {
        val pins = PinSync.LanPins("peer")
        assertEquals("local", pins.compute { "local" })
        assertTrue(pins.canSend)

        assertNull(pins.compute<PinDoc> { error("无法合并固定条目") })
        assertFalse(pins.canSend)
        assertTrue(PinSync.LanPins("peer").canSend)
        assertFalse(PinSync.LanPins(null).canSend)
    }

    @Test
    fun cancelledPinCalculationPropagates() {
        val pins = PinSync.LanPins("peer")
        assertThrows(CancellationException::class.java) {
            runBlocking { pins.compute<String> { throw CancellationException() } }
        }
        assertTrue(pins.canSend)
    }

    @Test
    fun localLimitsAndClockRollback() {
        val text = "🙂".repeat(PinDoc.MAX_TEXT_BYTES / 4)
        assertTrue(PinDoc.syncable(text))
        assertFalse(PinDoc.syncable(text + "a"))

        val old = PinDoc().pin("x", 100).unpin("x", deleted = true, nowMs = 1)
        assertEquals(102L, old.pin("x", 1).live.single().ts)
        val items = (1 until PinDoc.MAX_LIVE).associate { it.toString() to PinDoc.Record("x", true, false, 5) }
        val full = PinDoc(items).pin("第 500 条", 10)
        assertEquals(500, full.live.size)
        assertTrue(full === full.pin("第 501 条", 11))
    }

    @Test
    fun oldPinsDoNotReviveDeletedOnes() {
        val gone = PinDoc().pin("x", 100).unpin("x", deleted = false, nowMs = 200)
        assertTrue(gone.adopt("x", 50).live.isEmpty())
        assertTrue(PinDoc().unpin("y", deleted = true, nowMs = 5).items.isEmpty())
        assertTrue(gone.adopt("x", 201).live.isEmpty())
    }

    @Test
    fun badDataIsRefused() {
        assertNull(PinDoc.decode("oops".toByteArray()))
        assertTrue(PinDoc.decode("""{"v":1,"items":{"k":{"p":true,"ts":1}}}""".toByteArray())!!.items.isEmpty())
        assertFalse(PinDoc.syncable("a".repeat(PinDoc.MAX_TEXT_BYTES + 1)))
    }
}
