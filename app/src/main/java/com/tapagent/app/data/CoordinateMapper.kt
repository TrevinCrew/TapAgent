package com.tapagent.app.data

import kotlin.math.roundToInt

/**
 * Maps between physical screen pixels and normalized 0..1000 coordinates.
 */
object CoordinateMapper {
    const val SCALE = 1000

    fun toNormalized(px: Float, dimension: Int): Int {
        if (dimension <= 0) return 0
        return ((px / dimension.toFloat()) * SCALE).roundToInt().coerceIn(0, SCALE)
    }

    fun toPixel(norm: Int, dimension: Int): Float {
        if (dimension <= 0) return 0f
        val clamped = norm.coerceIn(0, SCALE)
        return (clamped / SCALE.toFloat()) * dimension.toFloat()
    }
}
