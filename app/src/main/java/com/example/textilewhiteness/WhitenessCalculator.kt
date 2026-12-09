package com.example.textilewhiteness

import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.Image

object WhitenessCalculator {

    /**
     * Белизна по JPEG / Bitmap (sRGB -> линейный RGB -> CIE XYZ -> W_CIE).
     * Берётся центральная область размером roiFraction от кадра.
     */
    fun calculateFromBitmap(
        bitmap: Bitmap,
        roiFraction: Float = 0.2f,
        calibrationFactor: Double = 1.0
    ): WhitenessResult {
        val width = bitmap.width
        val height = bitmap.height

        val roiW = (width * roiFraction).toInt().coerceIn(1, width)
        val roiH = (height * roiFraction).toInt().coerceIn(1, height)
        val startX = (width - roiW) / 2
        val startY = (height - roiH) / 2

        val pixels = IntArray(roiW * roiH)
        bitmap.getPixels(pixels, 0, roiW, startX, startY, roiW, roiH)

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        for (pixel in pixels) {
            sumR += Color.red(pixel)
            sumG += Color.green(pixel)
            sumB += Color.blue(pixel)
        }
        val n = pixels.size.toDouble()

        // Линеаризация sRGB (обратная гамма-коррекция) по усреднённым каналам
        val linR = CieMath.linearizeSrgb(sumR / n / 255.0)
        val linG = CieMath.linearizeSrgb(sumG / n / 255.0)
        val linB = CieMath.linearizeSrgb(sumB / n / 255.0)

        return CieMath.computeFromLinearRgb("JPG", linR, linG, linB, calibrationFactor)
    }

    /**
     * Белизна напрямую из RAW_SENSOR (16-битный массив Байера без ISP-обработки).
     */
    fun calculateFromRawImage(
        image: Image,
        characteristics: CameraCharacteristics,
        roiFraction: Float = 0.2f,
        calibrationFactor: Double = 1.0
    ): WhitenessResult {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride // обычно 2 байта (16 бит)

        val width = image.width
        val height = image.height

        // ROI выравниваем по чётным координатам, чтобы не сбить паттерн Байера 2x2
        val roiW = ((width * roiFraction).toInt() / 2) * 2
        val roiH = ((height * roiFraction).toInt() / 2) * 2
        val startX = ((width - roiW) / 4) * 2
        val startY = ((height - roiH) / 4) * 2

        val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        val whiteLevel = (characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toDouble()
        val blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevel = if (blackPattern != null) {
            (blackPattern.getOffsetForIndex(0, 0) + blackPattern.getOffsetForIndex(1, 0) +
                blackPattern.getOffsetForIndex(0, 1) + blackPattern.getOffsetForIndex(1, 1)) / 4.0
        } else 0.0

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var count = 0

        var y = startY
        while (y + 1 < startY + roiH) {
            var x = startX
            while (x + 1 < startX + roiW) {
                val p00 = readUInt16(buffer, y * rowStride + x * pixelStride)
                val p01 = readUInt16(buffer, y * rowStride + (x + 1) * pixelStride)
                val p10 = readUInt16(buffer, (y + 1) * rowStride + x * pixelStride)
                val p11 = readUInt16(buffer, (y + 1) * rowStride + (x + 1) * pixelStride)

                when (cfa) {
                    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                        sumR += p01; sumG += (p00 + p11) / 2.0; sumB += p10
                    }
                    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> {
                        sumR += p10; sumG += (p00 + p11) / 2.0; sumB += p01
                    }
                    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> {
                        sumR += p11; sumG += (p01 + p10) / 2.0; sumB += p00
                    }
                    else -> { // RGGB
                        sumR += p00; sumG += (p01 + p10) / 2.0; sumB += p11
                    }
                }
                count++
                x += 2
            }
            y += 2
        }

        if (count == 0) return WhitenessResult("RAW", 0.0, 0.0, 0.0, 0.0)

        val range = (whiteLevel - blackLevel).coerceAtLeast(1.0)
        // RAW линеен по свету, гамма-коррекция не нужна
        val linR = ((sumR / count - blackLevel) / range).coerceIn(0.0, 1.0)
        val linG = ((sumG / count - blackLevel) / range).coerceIn(0.0, 1.0)
        val linB = ((sumB / count - blackLevel) / range).coerceIn(0.0, 1.0)

        return CieMath.computeFromLinearRgb("RAW", linR, linG, linB, calibrationFactor)
    }

    private fun readUInt16(buffer: java.nio.ByteBuffer, offset: Int): Double {
        val low = buffer.get(offset).toInt() and 0xFF
        val high = buffer.get(offset + 1).toInt() and 0xFF
        return ((high shl 8) or low).toDouble()
    }
}
