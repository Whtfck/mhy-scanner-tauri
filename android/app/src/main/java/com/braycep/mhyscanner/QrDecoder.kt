package com.braycep.mhyscanner

import android.graphics.Bitmap
import android.media.Image
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.EnumMap
import java.util.EnumSet

object QrDecoder {
    private val fastHints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(BarcodeFormat.QR_CODE))
    }
    private val hardHints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(BarcodeFormat.QR_CODE))
        put(DecodeHintType.TRY_HARDER, true)
    }

    fun decodeBitmap(bitmap: Bitmap): GameQr? {
        val scaled = scaleBitmap(bitmap, 1440)
        val pixels = IntArray(scaled.width * scaled.height)
        scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
        val source = RGBLuminanceSource(scaled.width, scaled.height, pixels)
        if (scaled !== bitmap) scaled.recycle()
        return decodeSource(source)
    }

    /** MediaProjection 的 RGBA_8888 Image。 */
    fun decodeRgbaImage(image: Image): GameQr? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val step = maxOf(1, maxOf(width, height) / 1440)
        val outWidth = width / step
        val outHeight = height / step
        val luma = ByteArray(outWidth * outHeight)
        var out = 0
        for (y in 0 until outHeight) {
            val rowOffset = y * step * rowStride
            for (x in 0 until outWidth) {
                val offset = rowOffset + x * step * pixelStride
                if (offset + 2 >= buffer.limit()) {
                    luma[out++] = 0
                } else {
                    val r = buffer.get(offset).toInt() and 0xff
                    val g = buffer.get(offset + 1).toInt() and 0xff
                    val b = buffer.get(offset + 2).toInt() and 0xff
                    luma[out++] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
                }
            }
        }
        return decodeSource(
            PlanarYUVLuminanceSource(luma, outWidth, outHeight, 0, 0, outWidth, outHeight, false)
        )
    }

    /** MediaCodec 输出的 YUV_420_888 Image，直接使用 Y 平面。 */
    fun decodeYuvImage(image: Image): GameQr? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val step = maxOf(1, maxOf(width, height) / 1440)
        val outWidth = width / step
        val outHeight = height / step
        val luma = ByteArray(outWidth * outHeight)
        var out = 0
        for (y in 0 until outHeight) {
            val rowOffset = y * step * rowStride
            for (x in 0 until outWidth) {
                val offset = rowOffset + x * step * pixelStride
                luma[out++] = if (offset < buffer.limit()) buffer.get(offset) else 0
            }
        }
        return decodeSource(
            PlanarYUVLuminanceSource(luma, outWidth, outHeight, 0, 0, outWidth, outHeight, false)
        )
    }

    private fun decodeSource(source: LuminanceSource): GameQr? {
        decodeOnce(source, fastHints)?.let { return it }
        // 中心 75% 裁剪 + TryHarder 兜底小二维码；再全图 TryHarder。
        val cropWidth = source.width * 3 / 4
        val cropHeight = source.height * 3 / 4
        if (cropWidth > 0 && cropHeight > 0) {
            val cropped = source.crop(
                (source.width - cropWidth) / 2,
                (source.height - cropHeight) / 2,
                cropWidth,
                cropHeight
            )
            decodeOnce(cropped, hardHints)?.let { return it }
        }
        return null
    }

    private fun decodeOnce(
        source: LuminanceSource,
        hints: Map<DecodeHintType, Any>
    ): GameQr? {
        return runCatching {
            val result = MultiFormatReader().decode(
                BinaryBitmap(HybridBinarizer(source)),
                hints
            )
            val parsed = QrParser.parse(result.text)
            if (parsed == null) {
                AppLogger.log(
                    "识别到二维码但不是支持的游戏二维码 len=${result.text.length} " +
                        "prefix=${result.text.take(24)}"
                )
            }
            parsed
        }.getOrNull()
    }

    private fun scaleBitmap(bitmap: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxSide) return bitmap
        val scale = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }
}
