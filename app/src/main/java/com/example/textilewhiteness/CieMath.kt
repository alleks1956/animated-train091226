package com.example.textilewhiteness

import kotlin.math.pow

data class WhitenessResult(
    val format: String,       // "JPG" или "RAW"
    val cieWhiteness: Double,
    val yLuminance: Double,
    val xCoord: Double,
    val yCoord: Double
)

/**
 * Чистая математика (без Android-классов): линейный RGB -> CIE XYZ -> белизна МКО.
 * Вынесена отдельно, чтобы её можно было проверять на обычной JVM.
 */
object CieMath {

    // Координаты белой точки стандартного источника D65 (наблюдатель 2°)
    const val X0_D65 = 0.3127
    const val Y0_D65 = 0.3290

    fun linearizeSrgb(channel: Double): Double =
        if (channel <= 0.04045) channel / 12.92
        else ((channel + 0.055) / 1.055).pow(2.4)

    fun computeFromLinearRgb(
        format: String,
        linR: Double,
        linG: Double,
        linB: Double,
        calibrationFactor: Double
    ): WhitenessResult {
        val x3 = linR * 0.4124564 + linG * 0.3575761 + linB * 0.1804375
        val y3 = linR * 0.2126729 + linG * 0.7151522 + linB * 0.0721750
        val z3 = linR * 0.0193339 + linG * 0.1191920 + linB * 0.9503041

        val sum = x3 + y3 + z3
        if (sum <= 0.0) return WhitenessResult(format, 0.0, 0.0, 0.0, 0.0)

        val x = x3 / sum
        val y = y3 / sum
        val yPercent = y3 * 100.0 * calibrationFactor

        // Формула белизны МКО: W = Y + 800 (x0 - x) + 1700 (y0 - y)
        val whiteness = yPercent + 800.0 * (X0_D65 - x) + 1700.0 * (Y0_D65 - y)
        return WhitenessResult(format, whiteness, yPercent, x, y)
    }

    /**
     * Коэффициент калибровки по эталону. Масштабируется только яркость Y, поэтому
     * цветностную часть формулы нужно вычесть до деления: тогда для самого эталона
     * получится ровно referenceWhiteness. [base] должен быть рассчитан с коэффициентом 1.0.
     * Возвращает null, если кадр слишком тёмный или результат нефизичен.
     */
    fun calibrationFactor(referenceWhiteness: Double, base: WhitenessResult): Double? {
        if (base.yLuminance <= 0.0) return null
        val chromaTerm = base.cieWhiteness - base.yLuminance
        val factor = (referenceWhiteness - chromaTerm) / base.yLuminance
        return if (factor.isFinite() && factor > 0.0) factor else null
    }
}
