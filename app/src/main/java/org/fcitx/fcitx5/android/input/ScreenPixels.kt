/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import androidx.annotation.RequiresApi

/** 把截屏拷成能逐个像素读的图，不占用画界面的线程（见 cpp/screen/pixels.cpp） */
@RequiresApi(Build.VERSION_CODES.R)
object ScreenPixels {

    private val loaded by lazy { runCatching { System.loadLibrary("ifbhw") }.isSuccess }

    /** @return 这台机器的截屏不让 CPU 直接读时，改用系统的办法；都不行为 null */
    fun read(buffer: HardwareBuffer, colorSpace: ColorSpace?): Bitmap? = direct(buffer, colorSpace) ?: run {
        val hw = Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: return null
        hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
    }

    private fun direct(buffer: HardwareBuffer, colorSpace: ColorSpace?): Bitmap? {
        val readable = buffer.usage and HardwareBuffer.USAGE_CPU_READ_OFTEN == HardwareBuffer.USAGE_CPU_READ_OFTEN
        if (!readable || buffer.format != HardwareBuffer.RGBA_8888 || !loaded) return null
        return runCatching {
            val out = Bitmap.createBitmap(
                buffer.width, buffer.height, Bitmap.Config.ARGB_8888, true, colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            )
            if (nativeCopy(buffer, out)) out else null.also { out.recycle() }
        }.getOrNull()
    }

    @JvmStatic
    private external fun nativeCopy(buffer: HardwareBuffer, out: Bitmap): Boolean
}
