package eu.kanade.tachiyomi.util.system

import android.graphics.Bitmap
import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object SmartBorderCropper {

    private const val MIN_BORDER_LUMA = 185f
    private const val ENABLE_BLACK_BORDER = true
    private const val MAX_BLACK_LUMA = 55f
    private const val GUARD_MIXED_POLARITY = false
    private const val MAX_INTRA_ROW_STD_DEV = 14f
    private const val MAX_ADJACENT_DELTA = 10f
    private const val MAX_INK_PIXEL_RATIO = 1.0f // %
    private const val LOOK_AHEAD_PX = 5
    private const val MAX_CROP_PERCENT = 28
    private const val SAFETY_PADDING_PX = 2
    private const val INK_DELTA_THRESHOLD = 38f

    private enum class Edge { TOP, BOTTOM, LEFT, RIGHT }
    private enum class BorderPolarity { WHITE, BLACK, NONE }

    private data class EdgeResult(
        val stop: Int,
        val polarity: BorderPolarity,
    )

    private data class LineStat(
        val meanLuma: Float,
        val meanR: Float,
        val meanG: Float,
        val meanB: Float,
        val stdDev: Float,
        val inkRatio: Float,
    )

    fun cropBitmap(bitmap: Bitmap): Bitmap {
        val rect = findCropRect(bitmap) ?: return bitmap
        return Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height())
    }

    fun findCropRect(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 40 || h < 40) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return analyzeEdges(w, h) { x, y ->
            val c = pixels[y * w + x]
            Triple((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        }
    }

    fun findCropRect(rgbaBuffer: ByteBuffer, width: Int, height: Int): Rect? {
        if (width < 40 || height < 40) return null
        val buf = rgbaBuffer.duplicate()
        return analyzeEdges(width, height) { x, y ->
            val idx = (y * width + x) * 4
            Triple(
                buf.get(idx).toInt() and 0xFF,
                buf.get(idx + 1).toInt() and 0xFF,
                buf.get(idx + 2).toInt() and 0xFF,
            )
        }
    }

    private inline fun analyzeEdges(
        width: Int,
        height: Int,
        getRgb: (x: Int, y: Int) -> Triple<Int, Int, Int>,
    ): Rect? {
        val topRes = scanEdge(width, height, Edge.TOP, getRgb)
        val bottomRes = scanEdge(width, height, Edge.BOTTOM, getRgb)
        val leftRes = scanEdge(width, height, Edge.LEFT, getRgb)
        val rightRes = scanEdge(width, height, Edge.RIGHT, getRgb)

        var topStop = topRes.stop
        var bottomStop = bottomRes.stop
        var leftStop = leftRes.stop
        var rightStop = rightRes.stop

        if (GUARD_MIXED_POLARITY) {
            val hasWhiteBorder = listOf(topRes, bottomRes, leftRes, rightRes)
                .any { it.polarity == BorderPolarity.WHITE && it.stop > 6 }
            if (hasWhiteBorder) {
                if (topRes.polarity == BorderPolarity.BLACK) topStop = 0
                if (bottomRes.polarity == BorderPolarity.BLACK) bottomStop = 0
                if (leftRes.polarity == BorderPolarity.BLACK) leftStop = 0
                if (rightRes.polarity == BorderPolarity.BLACK) rightStop = 0
            }
        }

        val left = leftStop
        val top = topStop
        val right = width - rightStop
        val bottom = height - bottomStop

        if (left == 0 && top == 0 && right == width && bottom == height) return null

        val cropW = right - left
        val cropH = bottom - top
        if (cropW < 40 || cropH < 40) return null

        val origArea = width.toLong() * height.toLong()
        val cropArea = cropW.toLong() * cropH.toLong()
        val areaRatio = if (origArea > 0L) cropArea.toDouble() / origArea else 1.0
        val resultRect = Rect(left, top, right, bottom)

        if (
            origArea > 0L && (
                areaRatio < 0.15 ||
                    (areaRatio < 0.35 && estimateInteriorStdDev(resultRect, getRgb) < 12f)
                )
        ) {
            return null
        }

        return resultRect
    }

    private inline fun estimateInteriorStdDev(
        rect: Rect,
        getRgb: (x: Int, y: Int) -> Triple<Int, Int, Int>,
    ): Float {
        val rw = rect.width()
        val rh = rect.height()
        if (rw <= 4 || rh <= 4) return 0f

        val stepX = max(1, rw / 32)
        val stepY = max(1, rh / 32)
        var sum = 0f
        var sumSq = 0f
        var count = 0

        var y = rect.top
        while (y < rect.bottom) {
            var x = rect.left
            while (x < rect.right) {
                val (r, g, b) = getRgb(x, y)
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                sum += luma
                sumSq += luma * luma
                count++
                x += stepX
            }
            y += stepY
        }

        if (count == 0) return 0f
        val mean = sum / count
        return sqrt(max(0f, sumSq / count - mean * mean))
    }

    private inline fun scanEdge(
        width: Int,
        height: Int,
        edge: Edge,
        getRgb: (x: Int, y: Int) -> Triple<Int, Int, Int>,
    ): EdgeResult {
        val isHorizontal = edge == Edge.TOP || edge == Edge.BOTTOM
        val dim = if (isHorizontal) height else width
        val length = if (isHorizontal) width else height
        val maxCropPx = (dim * MAX_CROP_PERCENT) / 100
        if (maxCropPx <= 0) return EdgeResult(0, BorderPolarity.NONE)

        val step = if (length > 2400) 2 else 1
        val scanLimit = min(dim / 2, maxCropPx + LOOK_AHEAD_PX + 4)
        if (scanLimit <= 0) return EdgeResult(0, BorderPolarity.NONE)

        val stats = ArrayList<LineStat>(scanLimit)
        for (d in 0 until scanLimit) {
            stats.add(computeLineStat(width, height, edge, d, step, getRgb))
        }

        val (polarity, entryIndex) = findBorderEntry(stats, maxCropPx)
        if (polarity == BorderPolarity.NONE) return EdgeResult(0, BorderPolarity.NONE)

        var smartStop = 0
        var lastValid: LineStat? = null
        var d = entryIndex

        while (d < maxCropPx && d < stats.size) {
            val current = stats[d]
            if (isValidBorder(current, lastValid, polarity)) {
                lastValid = current
                d++
                smartStop = d
                continue
            }

            var bridged = false
            if (LOOK_AHEAD_PX > 0 && d > entryIndex && lastValid != null) {
                val maxBridge = min(LOOK_AHEAD_PX, maxCropPx - d - 3)
                for (jump in 1..maxBridge) {
                    val resumeIdx = d + jump
                    if (resumeIdx + 2 >= stats.size) break
                    val r0 = isValidBorder(stats[resumeIdx], lastValid, polarity)
                    val r1 = isValidBorder(stats[resumeIdx + 1], stats[resumeIdx], polarity)
                    val r2 = isValidBorder(stats[resumeIdx + 2], stats[resumeIdx + 1], polarity)
                    if (r0 && r1 && r2) {
                        d = resumeIdx + 1
                        smartStop = d
                        lastValid = stats[resumeIdx]
                        bridged = true
                        break
                    }
                }
            }

            if (!bridged) break
        }

        val paddedStop = if (smartStop > 0) max(0, smartStop - SAFETY_PADDING_PX) else 0
        return EdgeResult(paddedStop, polarity)
    }

    private fun findBorderEntry(
        stats: List<LineStat>,
        maxCropPx: Int,
    ): Pair<BorderPolarity, Int> {
        if (stats.isEmpty()) return BorderPolarity.NONE to 0

        val p0 = detectEdgePolarity(stats[0])
        if (p0 != BorderPolarity.NONE && isValidBorder(stats[0], null, p0)) {
            return p0 to 0
        }

        val maxEntrySkip = min(min(3, LOOK_AHEAD_PX), min(maxCropPx - 3, stats.size - 3))
        for (start in 1..maxEntrySkip) {
            val pol = detectEdgePolarity(stats[start])
            if (pol == BorderPolarity.NONE) continue
            if (
                isValidBorder(stats[start], null, pol) &&
                isValidBorder(stats[start + 1], stats[start], pol) &&
                isValidBorder(stats[start + 2], stats[start + 1], pol)
            ) {
                return pol to start
            }
        }

        return BorderPolarity.NONE to 0
    }

    private inline fun computeLineStat(
        width: Int,
        height: Int,
        edge: Edge,
        depth: Int,
        step: Int,
        getRgb: (x: Int, y: Int) -> Triple<Int, Int, Int>,
    ): LineStat {
        val isHorizontal = edge == Edge.TOP || edge == Edge.BOTTOM
        val length = if (isHorizontal) width else height
        val lumas = FloatArray((length + step - 1) / step)
        var sumLuma = 0f
        var sumLumaSq = 0f
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        var count = 0

        if (isHorizontal) {
            val y = if (edge == Edge.TOP) depth else height - 1 - depth
            var x = 0
            while (x < width) {
                val (r, g, b) = getRgb(x, y)
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                lumas[count] = luma
                sumLuma += luma
                sumLumaSq += luma * luma
                sumR += r
                sumG += g
                sumB += b
                count++
                x += step
            }
        } else {
            val x = if (edge == Edge.LEFT) depth else width - 1 - depth
            var y = 0
            while (y < height) {
                val (r, g, b) = getRgb(x, y)
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                lumas[count] = luma
                sumLuma += luma
                sumLumaSq += luma * luma
                sumR += r
                sumG += g
                sumB += b
                count++
                y += step
            }
        }

        if (count == 0) return LineStat(255f, 255f, 255f, 255f, 0f, 0f)

        val meanLuma = sumLuma / count
        val variance = max(0f, sumLumaSq / count - meanLuma * meanLuma)
        val stdDev = sqrt(variance)

        var inkPixels = 0
        for (i in 0 until count) {
            if (abs(lumas[i] - meanLuma) > INK_DELTA_THRESHOLD) {
                inkPixels++
            }
        }
        val inkRatio = (inkPixels.toFloat() / count) * 100f

        return LineStat(
            meanLuma = meanLuma,
            meanR = sumR / count,
            meanG = sumG / count,
            meanB = sumB / count,
            stdDev = stdDev,
            inkRatio = inkRatio,
        )
    }

    private fun detectEdgePolarity(stat: LineStat): BorderPolarity {
        return when {
            stat.meanLuma >= MIN_BORDER_LUMA -> BorderPolarity.WHITE
            ENABLE_BLACK_BORDER && stat.meanLuma <= MAX_BLACK_LUMA -> BorderPolarity.BLACK
            else -> BorderPolarity.NONE
        }
    }

    private fun isValidBorder(stat: LineStat, prev: LineStat?, polarity: BorderPolarity): Boolean {
        when (polarity) {
            BorderPolarity.WHITE -> if (stat.meanLuma < MIN_BORDER_LUMA) return false
            BorderPolarity.BLACK -> if (stat.meanLuma > MAX_BLACK_LUMA) return false
            BorderPolarity.NONE -> return false
        }
        if (stat.stdDev > MAX_INTRA_ROW_STD_DEV) return false
        if (stat.inkRatio > MAX_INK_PIXEL_RATIO) return false
        if (prev != null) {
            val lumaDiff = abs(stat.meanLuma - prev.meanLuma)
            val colorDiff = (
                abs(stat.meanR - prev.meanR) +
                    abs(stat.meanG - prev.meanG) +
                    abs(stat.meanB - prev.meanB)
                ) / 3f
            if (lumaDiff > MAX_ADJACENT_DELTA || colorDiff > MAX_ADJACENT_DELTA * 1.25f) {
                return false
            }
        }
        return true
    }
}
