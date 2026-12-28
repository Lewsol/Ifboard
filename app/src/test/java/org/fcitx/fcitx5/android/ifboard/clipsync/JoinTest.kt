/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard.clipsync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** 扫码配对。和电脑端 JoinTests.cs 用同样的例子，两边算出来的要一致 */
class JoinTest {
    private val secret = ByteArray(15) { (it + 1).toByte() }

    private fun make(gives: Boolean = true) = JoinTicket(
        secret, gives, 29500000, listOf("192.168.1.20" to 50123, "10.0.0.5" to 50123), "https://ifboard.example.workers.dev"
    )

    private fun me(name: String, plat: String = "android") = ClipMessage.of("hello", "v" to 1, "name" to name, "plat" to plat)

    private fun ok(text: String) = (JoinTicket.parse(text) as JoinTicket.Parsed.Ok).ticket

    @Test
    fun ticketTextIsTheSameOnBothPlatforms() {
        assertEquals(SAMPLE, make().text())
        val t = ok(SAMPLE)
        assertArrayEquals(secret, t.secret)
        assertTrue(t.gives)
        assertEquals(listOf("192.168.1.20" to 50123, "10.0.0.5" to 50123), t.lan)
        assertEquals("https://ifboard.example.workers.dev", t.relay)
        assertNotNull(ok(" " + SAMPLE.take(40) + "\r\n" + SAMPLE.drop(40) + "\u200B"))
        assertFalse(ok(make(gives = false).text()).gives)
    }

    @Test
    fun badTicketsAreExplained() {
        val k = "k=041061050R3GG28A1C60T3GF"
        assertTrue(JoinTicket.parse("ifboard://join?v=2&zz=1") === JoinTicket.Parsed.TooNew)
        listOf(
            "ifboard://join?v=1&$k&r=g&t=29500000",
            "ifboard://join?v=1&$k&r=x&t=29500000&a=192.168.1.20:5",
            "ifboard://join?v=1&k=0410&r=g&t=29500000&a=192.168.1.20:5",
            "ifboard://join?v=1&$k&r=g&t=29500000&a=8.8.8.8:53,127.0.0.1:80,example.com:80",
            "ifboard://join?v=1&$k&r=g&t=29500000&w=my.server/ifboard/${"a".repeat(64)}",
            "0410-6105-0R3G-G28A-1C60-T3GF", "https://example.com", ""
        ).forEach { assertTrue(it, JoinTicket.parse(it) === JoinTicket.Parsed.Broken) }
    }

    @Test
    fun ticketExpires() {
        assertFalse(make().expired(29500000L * 60_000 - 1))
        assertTrue(make().expired(29500000L * 60_000))
    }

    // ---------------------------------------------------------------- 连接

    private suspend fun lanPair(platS: String = "android", platC: String = "android") = coroutineScope {
        val host = JoinLink.Host(secret, true, me("甲", platS), null, listOf("127.0.0.1"))
        val s = async { host.await(20_000) }
        val c = JoinLink.connect(host.ticket(), me("乙", platC))
        s.await()!! to c!!
    }

    @Test
    fun lanHandshakeShowsTheSameNumberOnBothSides() = runBlocking {
        val (s, c) = lanPair()
        assertEquals(s.code, c.code)
        assertTrue(Regex("\\d{4}").matches(s.code))
        assertEquals("乙", s.peerName)
        assertEquals("甲", c.peerName)
        c.send(ClipMessage.of("x", "n" to 5, body = ByteArray(JoinFlow.PART)))
        val m = s.recv(5000)!!
        assertEquals(5L, m.long("n"))
        assertEquals(JoinFlow.PART, m.body.size)
        c.close()
        assertNull(s.recv(5000))
        s.close()
    }

    @Test
    fun wrongKeyCannotGetInAndTheRightOneStillCan() = runBlocking {
        val host = JoinLink.Host(secret, true, me("甲"), null, listOf("127.0.0.1"))
        val s = async { host.await(20_000) }
        val t = host.ticket()
        assertNull(JoinLink.connect(JoinTicket(ByteArray(15), true, t.expiresMin, t.lan, null), me("坏人")))
        assertFalse(s.isCompleted)
        assertNotNull(JoinLink.connect(t, me("乙")))
        assertEquals("乙", s.await()!!.peerName)
        host.close()
    }

    @Test
    fun ticketWorksOnlyOnceAndDiesWhenTimeIsUp() = runBlocking {
        val host = JoinLink.Host(secret, true, me("甲"), null, listOf("127.0.0.1"))
        val t = host.ticket()
        val s = async { host.await(20_000) }
        assertNotNull(JoinLink.connect(t, me("乙")))
        assertNotNull(s.await())
        assertNull(JoinLink.connect(t, me("丙")))
        host.close()

        val late = JoinLink.Host(secret, true, me("甲"), null, listOf("127.0.0.1"))
        val t2 = late.ticket()
        assertNull(late.await(200))
        assertNull(JoinLink.connect(t2, me("乙")))
    }

    private fun Socket.flood(frames: Int, size: Int) = DataOutputStream(getOutputStream().buffered()).run {
        repeat(frames) {
            writeInt(size)
            write(ByteArray(size))
        }
        flush()
    }

    /** 以前这里会抛出没人接的错误，整个应用跟着退出 */
    @Test
    fun closingWhileTheOtherSideKeepsSendingIsQuiet() = runBlocking {
        val errors = CopyOnWriteArrayList<Throwable>()
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            repeat(30) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> errors += e })
                Socket(server.inetAddress, server.localPort).use { other ->
                    val pipe = SocketPipe(server.accept(), scope)
                    other.flood(200, 8)
                    assertEquals(8, withTimeout(5000) { pipe.recv() }!!.size)
                    pipe.close()
                    assertNull(withTimeout(5000) { pipe.recv() })
                    // 读取的协程要真的结束，不能停在那里
                    withTimeout(5000) { scope.coroutineContext.job.children.forEach { it.join() } }
                }
            }
        }
        assertEquals(emptyList<Throwable>(), errors)
    }

    @Test
    fun framesSentJustBeforeDisconnectingStillArrive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val other = Socket(server.inetAddress, server.localPort)
            val pipe = SocketPipe(server.accept(), scope)
            other.flood(3, 8)
            other.close()
            withTimeout(5000) { scope.coroutineContext.job.children.forEach { it.join() } }
            repeat(3) { assertNotNull(pipe.recv()) }
            assertNull(pipe.recv())
        }
    }

    @Test
    fun strangersSendingRubbishDoNotStopTheRealDevice() = runBlocking {
        val host = JoinLink.Host(secret, true, me("甲"), null, listOf("127.0.0.1"))
        // 下面发数据会占住这条线程，等人的要放到别的线程，不然没人接、两边一直等
        val s = async(Dispatchers.IO) { host.await(20_000) }
        val t = host.ticket()
        val port = t.lan.single().second
        val rubbish = listOf<(Socket) -> Unit>(
            { },
            { it.flood(300, 8) },
            { it.flood(20, 64 * 1024) },
            { it.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray()) },
            { it.getOutputStream().write(ByteArray(64) { -1 }) }
        )
        repeat(3) {
            for (send in rubbish) Socket("127.0.0.1", port).use { x ->
                try { send(x) } catch (_: IOException) { } // 那边已经不理它了
            }
        }
        assertFalse(s.isCompleted)
        // 乱连的那几个可能还占着位置，等它们散掉
        var c: JoinSession? = null
        for (i in 1..10) {
            c = JoinLink.connect(t, me("乙"))
            if (c != null) break
        }
        assertEquals("甲", c!!.peerName)
        assertEquals("乙", s.await()!!.peerName)
        host.close()
    }

    /** 假的中转：一个房间，发给别人；新来的先收到每台设备的最后一条，和 cloudflare/relay 一样 */
    private class FakeRelay {
        private val lines = ArrayList<Line>()
        private val last = LinkedHashMap<Line, ByteArray>()

        inner class Line : RelayLine {
            val incoming = Channel<ByteArray>(Channel.UNLIMITED)
            override suspend fun recv() = incoming.receiveCatching().getOrNull()
            override fun send(frame: ByteArray): Boolean = synchronized(lines) {
                last[this] = frame
                lines.forEach { if (it !== this) it.incoming.trySend(frame) }
                true
            }

            override fun close() {
                incoming.close()
                synchronized(lines) { lines -= this }
            }
        }

        fun open(room: String): RelayLine = synchronized(lines) {
            assertTrue(Regex("[0-9a-f]{64}").matches(room))
            Line().also { l ->
                last.values.forEach { l.incoming.trySend(it) }
                lines += l
            }
        }
    }

    @Test
    fun relayWorksWhenLanDoesNotAndOldFramesDoNotConfuseIt() = runBlocking {
        val relay = FakeRelay()
        val host = JoinLink.Host(secret, false, me("甲"), "https://r.example.com", emptyList()) { _, room -> relay.open(room) }
        val waiting = async { host.await(20_000) }
        relay.open("a".repeat(64)).apply { send(byteArrayOf(1, 9, 9, 9, 9, 9, 9, 9, 9, 1, 2, 3)); close() }
        val c = JoinLink.connect(host.ticket(), me("乙")) { _, room -> relay.open(room) }!!
        val s = waiting.await()!!
        assertTrue(s.viaRelay && c.viaRelay)
        assertEquals(s.code, c.code)
        s.send(ClipMessage.of("hi"))
        assertEquals("hi", c.recv(5000)!!.op)
        s.close()
        c.close()
    }

    // ---------------------------------------------------------------- 流程

    private fun temp(bytes: ByteArray? = null) = File.createTempFile("ifb-join", ".bin").apply { deleteOnExit(); bytes?.let { writeBytes(it) } }

    @Test
    fun inviteAndSettingsArriveWhole() = runBlocking {
        val (s, c) = lanPair()
        val code = PairingCode.format(ByteArray(15))
        val data = Random(1).nextBytes(JoinFlow.PART * 2 + 77)
        val give = async {
            assertTrue(JoinFlow.allow(s, JoinFlow.Invite(code, "https://r.example.com", "cloudflare")))
            var last = 0
            val moved = JoinFlow.serve(s, { kind, _ -> assertEquals(JoinFlow.FULL, kind); temp(data) }) { last = it }
            assertEquals(100, last)
            moved
        }
        val i = JoinFlow.awaitInvite(c)!!
        assertEquals(listOf(code, "https://r.example.com", "cloudflare"), listOf(i.code, i.relay, i.method))
        JoinFlow.joined(c, true)
        val got = temp()
        JoinFlow.fetch(c, JoinFlow.FULL, got) {}
        JoinFlow.bye(c)
        assertTrue(give.await())
        assertArrayEquals(data, got.readBytes())
    }

    @Test
    fun computerNeverGetsAWholePhoneBackup() = runBlocking {
        val (s, c) = lanPair(platC = "windows")
        val asked = CompletableDeferred<String>()
        val give = async { JoinFlow.serve(s, { kind, _ -> asked.complete(kind); temp(byteArrayOf(1)) }) {} }
        JoinFlow.fetch(c, JoinFlow.FULL, temp()) {}
        JoinFlow.bye(c)
        assertTrue(give.await())
        assertEquals(JoinFlow.SHARED, asked.await())
    }

    @Test
    fun refusalAndPackingErrorsAreReported() = runBlocking {
        val (s, c) = lanPair()
        JoinFlow.deny(s)
        assertNull(JoinFlow.awaitInvite(c))
        c.close()

        val (s2, c2) = lanPair()
        val give = async { JoinFlow.serve(s2, { _, _ -> throw IOException("词库没有导出成功") }) {} }
        val why = try {
            JoinFlow.fetch(c2, JoinFlow.FULL, temp()) {}
            null
        } catch (e: IOException) {
            e.message
        }
        assertEquals("词库没有导出成功", why)
        JoinFlow.bye(c2)
        assertFalse(give.await())
    }

    companion object {
        /** 电脑端的测试里是同一串，二维码图片里也是它 */
        const val SAMPLE = "ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=g&t=29500000&a=192.168.1.20:50123,10.0.0.5:50123&w=ifboard.example.workers.dev"
    }
}
