/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 没有条纹的半透明渐变。
 */
package org.fcitx.fcitx5.android.input

/**
 * 深色面板上的高光只有十几级深浅，铺在几百像素高的键盘上，每级宽二三十像素，看上去是一道道横纹。
 * 这里按 8×8 的格子把相邻两级掺着画，每一小块的平均值就是想要的深浅，横纹就没了。
 * 系统的 GradientDrawable 不掺；Paint.isDither 只掺颜色不掺透明度，半透明的白只好一半，所以自己算。
 */
object SmoothRamp {
    const val TILE = 8

    /** 8×8 Bayer 矩阵，每个数正好出现一次 */
    private val bayer = IntArray(TILE * TILE).also { m ->
        for (y in 0 until TILE) for (x in 0 until TILE) {
            var v = 0
            for (bit in 0 until 3) {
                val bx = x shr bit and 1
                val by = y shr bit and 1
                v = v or ((bx xor by) shl 1 or by shl (2 * (2 - bit)))
            }
            m[y * TILE + x] = v
        }
    }

    /** 这个格子里，小数部分超过多少就进一级 */
    fun threshold(x: Int, y: Int) = (bayer[(y and 7) * TILE + (x and 7)] + 0.5f) / (TILE * TILE)

    /**
     * 算一条渐变。沿渐变方向 [length] 个像素，另一个方向 [TILE] 个（平铺着用）。
     * @param rgb 颜色，整条都是它，变的只是透明度
     * @param alphas 等间距的几个透明度（0..255）
     * @return 预乘过的像素，按 RGBA 一个字节一个字节排，可以直接灌进 ARGB_8888 的 Bitmap
     */
    fun pixels(rgb: Int, alphas: IntArray, length: Int, horizontal: Boolean): ByteArray {
        val width = if (horizontal) length else TILE
        val out = ByteArray(length * TILE * 4)
        val r = rgb shr 16 and 0xff
        val g = rgb shr 8 and 0xff
        val b = rgb and 0xff
        for (i in 0 until length) {
            val at = (i + 0.5f) / length * (alphas.size - 1)
            val k = at.toInt().coerceAtMost(alphas.size - 2)
            val alpha = alphas[k] + (alphas[k + 1] - alphas[k]) * (at - k)
            for (j in 0 until TILE) {
                val x = if (horizontal) i else j
                val y = if (horizontal) j else i
                val t = threshold(x, y)
                val p = (y * width + x) * 4
                // 透明度和颜色用同一个阈值，颜色不会比透明度大（预乘的规矩）
                out[p] = (alpha * r / 255f + t).toInt().toByte()
                out[p + 1] = (alpha * g / 255f + t).toInt().toByte()
                out[p + 2] = (alpha * b / 255f + t).toInt().toByte()
                out[p + 3] = (alpha + t).toInt().toByte()
            }
        }
        return out
    }
}
