package com.jcclash

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter

/**
 * 二维码解码（ZXing core 3.5.3，见 libs/zxing-core-3.5.3.jar，
 * Maven Central 校验 SHA1 ca1349214a356cd7958651b2d5a0e1f3811a9c4b）。
 * 只认 QR_CODE；扫不到返回 null，不抛异常。
 */
class QrScan private constructor() {
    companion object {
        /** 解码一帧灰度图（Y 平面紧凑排列，width x height）；扫不到返回 null。 */
        @JvmStatic
        fun decode(yuv: ByteArray, width: Int, height: Int): String? {
            if (width <= 0 || height <= 0) return null
            if (yuv.size < width * height) return null
            return try {
                val source = PlanarYUVLuminanceSource(
                    yuv, width, height, 0, 0, width, height, false
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val hints = mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
                )
                MultiFormatReader().decode(bitmap, hints).text
            } catch (e: Exception) {
                null
            }
        }

        /** 测试用：把文字编成二维码再解回来，验证编解码通路。
         * 注意：编码必须带 CHARACTER_SET=UTF-8，否则 ZXing 默认按
         * ISO-8859-1 编，中文节点名会变成 ??（小火箭生成的二维码
         * 是 UTF-8 + ECI，生产环境的解码不受影响，只修测试编码）。 */
        @JvmStatic
        fun roundTrip(text: String): String? {
            return try {
                val size = 200
                val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")
                val matrix = QRCodeWriter().encode(
                    text, BarcodeFormat.QR_CODE, size, size, hints
                )
                val yuv = ByteArray(size * size) { i ->
                    if (matrix.get(i % size, i / size)) 0.toByte() else 0xFF.toByte()
                }
                decode(yuv, size, size)
            } catch (e: Exception) {
                null
            }
        }

        /**
         * v2.3.4：把文字编成二维码矩阵（行主序布尔数组，true = 黑块），
         * 供界面画 Bitmap（订阅分享成二维码用）。内容太长、编不下
         * 返回 null（调用方报“链接太长，二维码放不下”）。
         * 纯函数，可在 JVM 上单测（roundTrip 就是编完再解回来）。
         */
        @JvmStatic
        fun encode(text: String, size: Int): BooleanArray? {
            if (text.isEmpty() || size <= 0) return null
            return try {
                val hints = mapOf(
                    EncodeHintType.CHARACTER_SET to "UTF-8",
                    EncodeHintType.ERROR_CORRECTION to
                        com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M
                )
                val matrix = QRCodeWriter().encode(
                    text, BarcodeFormat.QR_CODE, size, size, hints
                )
                BooleanArray(size * size) { i ->
                    matrix.get(i % size, i / size)
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}
