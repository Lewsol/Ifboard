/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ui.setup

import com.google.zxing.RGBLuminanceSource
import org.fcitx.fcitx5.android.ifboard.clipsync.JoinTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

class QrCodeTest {
    /** 相机给的一帧：亮度、每行末尾有补齐、转了方向、边上有别的东西 */
    private fun frame(img: BufferedImage, stride: Int = img.width + 32): String? {
        val y = ByteArray(stride * img.height)
        for (j in 0 until img.height) for (i in 0 until img.width) {
            val c = Color(img.getRGB(i, j))
            y[j * stride + i] = ((c.red * 299 + c.green * 587 + c.blue * 114) / 1000).toByte()
        }
        return QrCode.decode(y, stride, img.width, img.height)
    }

    private fun onDesk(qr: BufferedImage, size: Double, angle: Double, w: Int = 1280, h: Int = 720): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.color = Color(120, 110, 100)
        g.fillRect(0, 0, w, h)
        g.color = Color(60, 60, 70)
        g.fillRect(0, h - 90, w, 90)
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.translate(w / 2.0, h / 2.0)
        g.rotate(Math.toRadians(angle))
        g.scale(size / qr.width, size / qr.width)
        g.drawImage(qr, -qr.width / 2, -qr.height / 2, null)
        g.dispose()
        return out
    }

    private fun draw(text: String, cell: Int = 6): BufferedImage {
        val m = QrCode.encode(text)
        val img = BufferedImage((m.width + 8) * cell, (m.height + 8) * cell, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val mx = x / cell - 4
            val my = y / cell - 4
            img.setRGB(x, y, if (mx in 0 until m.width && my in 0 until m.height && m[mx, my]) 0 else 0xffffff)
        }
        return img
    }

    @Test
    fun ownCodeIsReadFromACameraFrame() {
        val qr = draw(JoinTest.SAMPLE)
        listOf(0.0, 90.0, 180.0, 12.0, -30.0).forEach { assertEquals("$it", JoinTest.SAMPLE, frame(onDesk(qr, 420.0, it))) }
    }

    /** 电脑窗口里真正显示的那张图，由 JoinTests.QrOnScreenIsDrawn 存下来 */
    @Test
    fun codeShownByTheComputerIsRead() {
        val qr = ImageIO.read(javaClass.getResourceAsStream("/qr_from_windows.png"))
        assertEquals(JoinTest.SAMPLE, QrCode.decode(RGBLuminanceSource(qr.width, qr.height, IntArray(qr.width * qr.height) { qr.getRGB(it % qr.width, it / qr.width) })))
        listOf(0.0, 90.0, 20.0).forEach { assertEquals("$it", JoinTest.SAMPLE, frame(onDesk(qr, 380.0, it))) }
    }

    @Test
    fun emptyFrameGivesNothing() {
        assertNull(frame(BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)))
    }
}
