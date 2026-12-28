/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 二维码的生成和识别（ZXing，全在本机算，不用谷歌服务）。
 */
package org.fcitx.fcitx5.android.ui.setup

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object QrCode {
    /** 一格一个点，不带白边；放大画出来就行 */
    fun encode(text: String): BitMatrix = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0)
    )

    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    /** 画面里没有二维码时返回 null */
    fun decode(source: LuminanceSource): String? = try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    } catch (_: ReaderException) {
        null
    }

    /** 相机画面的亮度部分；二维码转了方向也认得 */
    fun decode(y: ByteArray, stride: Int, width: Int, height: Int): String? =
        decode(PlanarYUVLuminanceSource(y, stride, height, 0, 0, width, height, false))
}
