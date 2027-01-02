/** Extracts silhouettes, fits smooth closed cubic Bezier paths, and renders anti-aliased fills and strokes. */
package io.github.psd2live.core

import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.rig.model.Drawable
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Placement of the edge stroke relative to the smooth contour boundary. */
enum class MeshStrokePlacement { INSIDE, CENTER }

/** Parameters for filling a silhouette/selection with a solid color and/or stroking its smooth Bezier edges. */
data class MeshFillStrokeOptions(
    val fillEnabled: Boolean = true,
    val fillColor: Int = 0xFFFFE5D4.toInt(),
    val fillOpacity: Float = 1f,
    val strokeEnabled: Boolean = true,
    val strokeColor: Int = 0xFF5A3B32.toInt(),
    val strokeWidth: Float = 2f,
    val strokeOpacity: Float = 1f,
    val strokePlacement: MeshStrokePlacement = MeshStrokePlacement.INSIDE,
    val smoothness: Float = 0.5f,
)

/**
 * Extracts tight artwork/selection silhouettes, fits smooth closed cubic Bezier paths, and renders
 * anti-aliased solid fills and edge strokes without mesh-margin expansion or polygonal sharp edges.
 */
object MeshSolidFillStroke {
    const val MIN_STROKE_WIDTH = 0.5f
    const val MAX_STROKE_WIDTH = 64f
    private const val EPS = 1e-6

    fun render(
        model: RigPreviewModel,
        layer: SourceLayer,
        drawable: Drawable,
        options: MeshFillStrokeOptions,
        canvasWidth: Int,
        canvasHeight: Int,
        checkpoint: () -> Unit = {},
        space: PaintSpace = PaintSpace.of(layer, canvasWidth, canvasHeight),
    ): PaintedLayer {
        requireNotNull(drawable.mesh) { "Drawable ${drawable.id.raw} has no mesh" }
        val image = space.image(layer, checkpoint)
        var dirty: Rectangle? = null
        renderOnImage(
            image = image,
            space = space,
            options = options,
            selection = null,
            before = { dirty = dirty?.union(it) ?: Rectangle(it) },
            checkpoint = checkpoint,
        )
        val layerArea = space.layerArea()
        val cropRegion = when {
            dirty != null && !layerArea.isEmpty -> layerArea.union(dirty)
            dirty != null -> dirty
            else -> layerArea
        }
        return space.crop(image, cropRegion.takeUnless { it.isEmpty }, checkpoint)
    }

    /**
     * Renders smooth Bezier solid fill and/or edge stroke directly onto [image] (in [space]).
     * When [selection] is provided, traces the selection's contour; otherwise traces the tight artwork alpha mask.
     */
    fun renderOnImage(
        image: BufferedImage,
        space: PaintSpace,
        options: MeshFillStrokeOptions,
        selection: PaintSelection? = null,
        before: (Rectangle) -> Unit = {},
        checkpoint: () -> Unit = {},
    ) {
        require(options.fillEnabled || options.strokeEnabled) { "Enable solid fill, edge stroke, or both" }
        require(options.strokeWidth.isFinite() && options.strokeWidth in MIN_STROKE_WIDTH..MAX_STROKE_WIDTH) {
            "stroke_width must be in $MIN_STROKE_WIDTH..$MAX_STROKE_WIDTH"
        }
        require(options.fillOpacity.isFinite() && options.fillOpacity in 0f..1f) { "fill_opacity must be in 0..1" }
        require(options.strokeOpacity.isFinite() && options.strokeOpacity in 0f..1f) { "stroke_opacity must be in 0..1" }
        require(options.smoothness.isFinite() && options.smoothness in 0f..1f) { "smoothness must be in 0..1" }

        val width = image.width
        val height = image.height
        val (mask, maskBounds) = extractMask(image, selection, checkpoint)
        if (maskBounds.isEmpty) return

        val loops = traceContours(mask, width, height, maskBounds, checkpoint)
        if (loops.isEmpty()) return

        val bezierPath = buildBezierPath(loops, options.smoothness)
        val pathBounds = bezierPath.bounds2D
        if (pathBounds.isEmpty) return

        val strokePx = if (options.strokeEnabled) space.imageLength(options.strokeWidth) else 0f
        val pad = ceil(strokePx + 4.0).toInt()
        val pathRect = Rectangle(
            floor(pathBounds.minX).toInt() - pad,
            floor(pathBounds.minY).toInt() - pad,
            ceil(pathBounds.maxX).toInt() - floor(pathBounds.minX).toInt() + pad * 2,
            ceil(pathBounds.maxY).toInt() - floor(pathBounds.minY).toInt() + pad * 2,
        )
        val replaceExisting = options.fillEnabled &&
            options.fillOpacity >= 1f &&
            ((options.fillColor ushr 24) and 0xFF) == 0xFF &&
            selection == null
        val unionRect = if (replaceExisting) pathRect.union(maskBounds) else pathRect
        val dirty = unionRect.intersection(Rectangle(0, 0, width, height))
        if (dirty.isEmpty) return

        before(dirty)
        checkpoint()

        val maskImg = BufferedImage(dirty.width, dirty.height, BufferedImage.TYPE_INT_ARGB)
        run {
            val g = maskImg.createGraphics()
            try {
                configureQuality(g)
                g.translate(-dirty.x.toDouble(), -dirty.y.toDouble())
                g.color = Color.WHITE
                g.fill(bezierPath)
            } finally {
                g.dispose()
            }
        }

        val dstPixels = image.getRGB(dirty.x, dirty.y, dirty.width, dirty.height, null, 0, dirty.width)
        val maskPixels = maskImg.getRGB(0, 0, dirty.width, dirty.height, null, 0, dirty.width)

        if (options.fillEnabled) {
            val fillRgb = options.fillColor and 0x00FFFFFF
            if (replaceExisting) {
                for (i in dstPixels.indices) {
                    val ma = (maskPixels[i] ushr 24) and 0xFF
                    dstPixels[i] = if (ma == 0) 0 else (ma shl 24) or fillRgb
                }
            } else {
                val fillA = ((options.fillColor ushr 24) and 0xFF) / 255f * options.fillOpacity
                for (i in dstPixels.indices) {
                    val ma = ((maskPixels[i] ushr 24) and 0xFF) / 255f
                    if (ma <= 0f) continue
                    dstPixels[i] = blendSrcOver(dstPixels[i], (0xFF shl 24) or fillRgb, ma * fillA)
                }
            }
        }

        if (options.strokeEnabled) {
            checkpoint()
            val strokeImg = BufferedImage(dirty.width, dirty.height, BufferedImage.TYPE_INT_ARGB)
            val g = strokeImg.createGraphics()
            try {
                configureQuality(g)
                g.translate(-dirty.x.toDouble(), -dirty.y.toDouble())
                val drawWidth = if (options.strokePlacement == MeshStrokePlacement.INSIDE) strokePx * 2f else strokePx
                g.stroke = BasicStroke(drawWidth.coerceAtLeast(0.5f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g.color = Color(options.strokeColor and 0x00FFFFFF)
                g.draw(bezierPath)
                if (options.strokePlacement == MeshStrokePlacement.INSIDE) {
                    g.setTransform(java.awt.geom.AffineTransform())
                    g.composite = AlphaComposite.DstIn
                    g.drawImage(maskImg, 0, 0, null)
                }
            } finally {
                g.dispose()
            }
            val strokePixels = strokeImg.getRGB(0, 0, dirty.width, dirty.height, null, 0, dirty.width)
            val strokeAlphaScale = ((options.strokeColor ushr 24) and 0xFF) / 255f * options.strokeOpacity
            for (i in dstPixels.indices) {
                val sa = ((strokePixels[i] ushr 24) and 0xFF) / 255f * strokeAlphaScale
                if (sa <= 0f) continue
                dstPixels[i] = blendSrcOver(dstPixels[i], (0xFF shl 24) or (strokePixels[i] and 0x00FFFFFF), sa)
            }
        }

        image.setRGB(dirty.x, dirty.y, dirty.width, dirty.height, dstPixels, 0, dirty.width)
    }

    /**
     * Samples the dominant opaque color from [image] (optionally restricted to [selection]).
     * Returns `0xFFRRGGBB`, or `null` if no opaque pixels are found.
     */
    fun sampleDominantColor(image: BufferedImage, selection: PaintSelection? = null): Int? {
        val width = image.width
        val height = image.height
        val area = selection?.bounds?.intersection(Rectangle(0, 0, width, height)) ?: Rectangle(0, 0, width, height)
        if (area.isEmpty) return null

        val step = max(1, sqrt((area.width.toLong() * area.height) / 16384.0).toInt())
        val counts = HashMap<Int, Int>()
        val sumR = HashMap<Int, Long>()
        val sumG = HashMap<Int, Long>()
        val sumB = HashMap<Int, Long>()

        for (y in area.y until area.y + area.height step step) {
            for (x in area.x until area.x + area.width step step) {
                if (selection != null && selection.at(x, y) < 128) continue
                val argb = image.getRGB(x, y)
                if (((argb ushr 24) and 0xFF) < 128) continue
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val bucket = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
                counts[bucket] = (counts[bucket] ?: 0) + 1
                sumR[bucket] = (sumR[bucket] ?: 0L) + r
                sumG[bucket] = (sumG[bucket] ?: 0L) + g
                sumB[bucket] = (sumB[bucket] ?: 0L) + b
            }
        }
        val best = counts.maxByOrNull { it.value }?.key ?: return null
        val n = counts.getValue(best).toDouble()
        val r = (sumR.getValue(best) / n).roundToInt().coerceIn(0, 255)
        val g = (sumG.getValue(best) / n).roundToInt().coerceIn(0, 255)
        val b = (sumB.getValue(best) / n).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** Convenience overload for sampling from a committed [SourceLayer]. */
    fun sampleDominantColor(model: RigPreviewModel, layer: SourceLayer, drawable: Drawable): Int? {
        drawable.mesh ?: return null
        val space = PaintSpace.of(layer, model.analysis.source.widthPx, model.analysis.source.heightPx)
        return sampleDominantColor(space.image(layer))
    }

    /** Suggests a darker, slightly warmer outline color derived from [fillColor]. */
    fun suggestedStrokeColor(fillColor: Int): Int {
        val r = (fillColor ushr 16) and 0xFF
        val g = (fillColor ushr 8) and 0xFF
        val b = fillColor and 0xFF
        val sr = (r * 0.48f).roundToInt().coerceIn(0, 255)
        val sg = (g * 0.42f).roundToInt().coerceIn(0, 255)
        val sb = (b * 0.40f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
    }

    private fun configureQuality(g: Graphics2D) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    }

    private fun extractMask(
        image: BufferedImage,
        selection: PaintSelection?,
        checkpoint: () -> Unit,
    ): Pair<BooleanArray, Rectangle> {
        val width = image.width
        val height = image.height
        val mask = BooleanArray(width * height)
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1

        if (selection != null) {
            val area = (selection.bounds ?: return mask to Rectangle()).intersection(Rectangle(0, 0, width, height))
            for (y in area.y until area.y + area.height) {
                checkpoint()
                val row = y * width
                for (x in area.x until area.x + area.width) {
                    if (selection.at(x, y) >= 128) {
                        mask[row + x] = true
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
        } else {
            val argb = image.getRGB(0, 0, width, height, null, 0, width)
            val pixelCount = width * height
            val horizontal = IntArray(pixelCount)
            for (y in 0 until height) {
                checkpoint()
                val row = y * width
                var center = (argb[row] ushr 24) and 0xFF
                var left = center
                for (x in 0 until width) {
                    val right = (argb[row + min(x + 1, width - 1)] ushr 24) and 0xFF
                    horizontal[row + x] = (left + center * 2 + right + 2) / 4
                    left = center
                    center = right
                }
            }
            val blurred = IntArray(pixelCount)
            val histogram = IntArray(256)
            for (y in 0 until height) {
                checkpoint()
                val row = y * width
                val top = max(0, y - 1) * width
                val bottom = min(y + 1, height - 1) * width
                for (x in 0 until width) {
                    val idx = row + x
                    val v = (horizontal[top + x] + horizontal[idx] * 2 + horizontal[bottom + x] + 2) / 4
                    blurred[idx] = v
                    histogram[v]++
                }
            }
            val nonzero = pixelCount - histogram[0]
            val rank = ceil(nonzero * 0.95).toInt()
            var cumulative = 0
            var percentile95 = 1
            while (percentile95 < 255) {
                cumulative += histogram[percentile95]
                if (cumulative >= rank) break
                percentile95++
            }
            val threshold = 16
            val hardThreshold = max(threshold, (percentile95 * 0.45 + 0.5).toInt())
            for (y in 0 until height) {
                checkpoint()
                val row = y * width
                for (x in 0 until width) {
                    val idx = row + x
                    val alpha = (argb[idx] ushr 24) and 0xFF
                    if (alpha >= threshold && (alpha >= hardThreshold || blurred[idx] >= hardThreshold)) {
                        mask[idx] = true
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
        }
        val bounds = if (maxX < minX || maxY < minY) Rectangle() else Rectangle(minX, minY, maxX - minX + 1, maxY - minY + 1)
        return mask to bounds
    }

    /**
     * Exact Marching Squares on pixel-center grid `(x + 0.5, y + 0.5)` with out-of-bounds = false,
     * chaining edge midpoints into closed loops (no outward expansion).
     */
    private fun traceContours(
        mask: BooleanArray,
        width: Int,
        height: Int,
        bounds: Rectangle,
        checkpoint: () -> Unit,
    ): List<List<Pair<Double, Double>>> {
        fun sample(x: Int, y: Int): Boolean =
            x in 0 until width && y in 0 until height && mask[y * width + x]

        // Key edge endpoints in doubled integer grid coordinates: `(2 * (cx + 0.5)).toInt() = 2*cx + 1`,
        // so edge midpoints on `(cx + 0.5, cy + 0.5)` have exact integer keys in `[0..2*width] x [0..2*height]`.
        fun key(gx: Int, gy: Int): Long = (gx.toLong() shl 32) or (gy.toLong() and 0xFFFFFFFFL)
        val nextMap = HashMap<Long, MutableList<Long>>()
        fun addSeg(ax: Int, ay: Int, bx: Int, by: Int) {
            nextMap.getOrPut(key(ax, ay)) { ArrayList(2) }.add(key(bx, by))
        }

        val xStart = bounds.x - 1
        val xEnd = bounds.x + bounds.width
        val yStart = bounds.y - 1
        val yEnd = bounds.y + bounds.height

        for (y in yStart..yEnd) {
            checkpoint()
            for (x in xStart..xEnd) {
                val tl = sample(x, y)
                val tr = sample(x + 1, y)
                val br = sample(x + 1, y + 1)
                val bl = sample(x, y + 1)
                val code = (if (tl) 8 else 0) or (if (tr) 4 else 0) or (if (br) 2 else 0) or (if (bl) 1 else 0)
                if (code == 0 || code == 15) continue

                // Cell corners are (2x+1, 2y+1)..(2x+3, 2y+3); edge midpoints are:
                val topX = 2 * x + 2; val topY = 2 * y + 1
                val rightX = 2 * x + 3; val rightY = 2 * y + 2
                val botX = 2 * x + 2; val botY = 2 * y + 3
                val leftX = 2 * x + 1; val leftY = 2 * y + 2

                when (code) {
                    1 -> addSeg(leftX, leftY, botX, botY)
                    2 -> addSeg(botX, botY, rightX, rightY)
                    3 -> addSeg(leftX, leftY, rightX, rightY)
                    4 -> addSeg(rightX, rightY, topX, topY)
                    5 -> {
                        addSeg(leftX, leftY, topX, topY)
                        addSeg(rightX, rightY, botX, botY)
                    }
                    6 -> addSeg(botX, botY, topX, topY)
                    7 -> addSeg(leftX, leftY, topX, topY)
                    8 -> addSeg(topX, topY, leftX, leftY)
                    9 -> addSeg(topX, topY, botX, botY)
                    10 -> {
                        addSeg(topX, topY, rightX, rightY)
                        addSeg(botX, botY, leftX, leftY)
                    }
                    11 -> addSeg(topX, topY, rightX, rightY)
                    12 -> addSeg(rightX, rightY, leftX, leftY)
                    13 -> addSeg(rightX, rightY, botX, botY)
                    14 -> addSeg(botX, botY, leftX, leftY)
                }
            }
        }

        val loops = ArrayList<List<Pair<Double, Double>>>()
        while (nextMap.isNotEmpty()) {
            val start = nextMap.keys.first()
            val startTargets = nextMap[start] ?: break
            var cur = startTargets.removeAt(startTargets.lastIndex)
            if (startTargets.isEmpty()) nextMap.remove(start)

            val loop = ArrayList<Pair<Double, Double>>()
            loop += ((start ushr 32).toInt() * 0.5) to ((start and 0xFFFFFFFFL).toInt() * 0.5)
            while (cur != start) {
                loop += ((cur ushr 32).toInt() * 0.5) to ((cur and 0xFFFFFFFFL).toInt() * 0.5)
                val list = nextMap[cur] ?: break
                val next = list.removeAt(list.lastIndex)
                if (list.isEmpty()) nextMap.remove(cur)
                cur = next
            }
            if (loop.size >= 4) loops += loop
        }
        return loops
    }

    private fun buildBezierPath(loops: List<List<Pair<Double, Double>>>, smoothness: Float): Path2D.Double {
        val path = Path2D.Double(Path2D.WIND_EVEN_ODD)
        val filterPasses = 1 + (smoothness * 4f).roundToInt()
        val simplifyEps = 0.4 + smoothness * 1.6

        for (rawLoop in loops) {
            var perim = 0.0
            for (i in rawLoop.indices) {
                val a = rawLoop[i]
                val b = rawLoop[(i + 1) % rawLoop.size]
                perim += hypot(b.first - a.first, b.second - a.second)
            }
            if (perim < 4.0) continue

            var pts = rawLoop
            repeat(filterPasses) { pts = smoothClosedLoop(pts) }
            pts = simplifyClosedLoop(pts, simplifyEps)
            if (pts.size < 3) continue

            appendCubicClosedLoop(path, pts)
        }
        return path
    }

    /** Bounded corner-preserving low-pass filter on a closed loop. */
    private fun smoothClosedLoop(pts: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val n = pts.size
        if (n < 3) return pts
        return List(n) { i ->
            val prev = pts[(i - 1 + n) % n]
            val cur = pts[i]
            val next = pts[(i + 1) % n]
            val ix = cur.first - prev.first
            val iy = cur.second - prev.second
            val ox = next.first - cur.first
            val oy = next.second - cur.second
            val il = hypot(ix, iy).coerceAtLeast(EPS)
            val ol = hypot(ox, oy).coerceAtLeast(EPS)
            val cos = ((ix * ox + iy * oy) / (il * ol)).coerceIn(-1.0, 1.0)
            val turn = acos(cos) / PI
            val tx = (prev.first + cur.first * 2.0 + next.first) * 0.25
            val ty = (prev.second + cur.second * 2.0 + next.second) * 0.25
            val dx = tx - cur.first
            val dy = ty - cur.second
            val dLen = hypot(dx, dy)
            val maxMove = 0.45 * (1.0 - turn * 0.65)
            val scale = if (dLen > maxMove && dLen > EPS) maxMove / dLen else 1.0
            (cur.first + dx * scale) to (cur.second + dy * scale)
        }
    }

    /** Closed-loop Ramer-Douglas-Peucker simplification. */
    private fun simplifyClosedLoop(pts: List<Pair<Double, Double>>, epsilon: Double): List<Pair<Double, Double>> {
        val n = pts.size
        if (n <= 4) return pts
        val a = pts[0]
        var farIdx = 0
        var farDist = -1.0
        for (i in 1 until n) {
            val d = hypot(pts[i].first - a.first, pts[i].second - a.second)
            if (d > farDist) {
                farDist = d
                farIdx = i
            }
        }
        if (farIdx == 0) return pts
        val firstHalf = rdpOpen(pts.subList(0, farIdx + 1), epsilon)
        val secondList = ArrayList<Pair<Double, Double>>(n - farIdx + 1)
        for (i in farIdx until n) secondList += pts[i]
        secondList += pts[0]
        val secondHalf = rdpOpen(secondList, epsilon)
        return firstHalf.dropLast(1) + secondHalf.dropLast(1)
    }

    private fun rdpOpen(pts: List<Pair<Double, Double>>, epsilon: Double): List<Pair<Double, Double>> {
        if (pts.size <= 2) return pts
        val a = pts.first()
        val b = pts.last()
        val dx = b.first - a.first
        val dy = b.second - a.second
        val len = hypot(dx, dy)
        var maxDist = -1.0
        var maxIdx = 0
        for (i in 1 until pts.size - 1) {
            val p = pts[i]
            val d = if (len <= EPS) hypot(p.first - a.first, p.second - a.second)
            else abs((p.first - a.first) * dy - (p.second - a.second) * dx) / len
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        return if (maxDist > epsilon) {
            val left = rdpOpen(pts.subList(0, maxIdx + 1), epsilon)
            val right = rdpOpen(pts.subList(maxIdx, pts.size), epsilon)
            left.dropLast(1) + right
        } else {
            listOf(a, b)
        }
    }

    /** Fits a smooth periodic cubic Bezier loop while preserving intentional sharp corners. */
    private fun appendCubicClosedLoop(path: Path2D.Double, pts: List<Pair<Double, Double>>) {
        val n = pts.size
        val tangents = Array(n) { i ->
            val prev = pts[(i - 1 + n) % n]
            val next = pts[(i + 1) % n]
            val tx = next.first - prev.first
            val ty = next.second - prev.second
            val len = hypot(tx, ty).coerceAtLeast(EPS)
            (tx / len) to (ty / len)
        }
        val cornerScale = DoubleArray(n) { i ->
            val prev = pts[(i - 1 + n) % n]
            val cur = pts[i]
            val next = pts[(i + 1) % n]
            val ix = cur.first - prev.first
            val iy = cur.second - prev.second
            val ox = next.first - cur.first
            val oy = next.second - cur.second
            val il = hypot(ix, iy).coerceAtLeast(EPS)
            val ol = hypot(ox, oy).coerceAtLeast(EPS)
            val cos = ((ix * ox + iy * oy) / (il * ol)).coerceIn(-1.0, 1.0)
            // Keep sharp corners (< ~70 deg turn) crisp; smooth gentle curves.
            if (cos < 0.34) 0.0 else (0.33 * (0.5 + 0.5 * cos))
        }

        path.moveTo(pts[0].first, pts[0].second)
        for (i in 0 until n) {
            val j = (i + 1) % n
            val p0 = pts[i]
            val p1 = pts[j]
            val segLen = hypot(p1.first - p0.first, p1.second - p0.second)
            val h0 = segLen * cornerScale[i]
            val h1 = segLen * cornerScale[j]
            val t0 = tangents[i]
            val t1 = tangents[j]
            path.curveTo(
                p0.first + t0.first * h0,
                p0.second + t0.second * h0,
                p1.first - t1.first * h1,
                p1.second - t1.second * h1,
                p1.first,
                p1.second,
            )
        }
        path.closePath()
    }

    private fun blendSrcOver(dstArgb: Int, srcArgb: Int, opacity: Float): Int {
        val srcA = (((srcArgb ushr 24) and 0xFF) / 255f) * opacity.coerceIn(0f, 1f)
        if (srcA <= 0f) return dstArgb
        val dstA = ((dstArgb ushr 24) and 0xFF) / 255f
        val outA = srcA + dstA * (1f - srcA)
        if (outA <= 0f) return 0
        val back = dstA * (1f - srcA)
        val sr = (srcArgb ushr 16) and 0xFF
        val sg = (srcArgb ushr 8) and 0xFF
        val sb = srcArgb and 0xFF
        val dr = (dstArgb ushr 16) and 0xFF
        val dg = (dstArgb ushr 8) and 0xFF
        val db = dstArgb and 0xFF
        val r = ((sr * srcA + dr * back) / outA).roundToInt().coerceIn(0, 255)
        val g = ((sg * srcA + dg * back) / outA).roundToInt().coerceIn(0, 255)
        val b = ((sb * srcA + db * back) / outA).roundToInt().coerceIn(0, 255)
        val a = (outA * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
