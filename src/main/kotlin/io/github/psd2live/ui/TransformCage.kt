/** Unified transform-warp Bezier cage model, hit-testing, and drag deformation math. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.BezierAnchor
import io.github.psd2live.core.BezierDeformerState
import io.github.psd2live.core.BezierHandle
import io.github.psd2live.core.BezierHandleDir
import io.github.psd2live.document.CanvasViewport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** The four outer boundary sides of a [TransformCage]. */
internal enum class CageEdge { TOP, BOTTOM, LEFT, RIGHT }

/**
 * Interactive hit targets of the unified Transform-Warp Cage, ordered by hit priority:
 * Pivot Anchor > Top Rotate Grip > Revealed Bezier Tangent > Bezier Anchor > Outer Edge > Outer Corner Turn Zone > Body.
 */
internal sealed interface CageHandle {
    data object None : CageHandle
    data object Body : CageHandle
    data object Anchor : CageHandle
    data object Rotate : CageHandle
    data class Edge(val edge: CageEdge) : CageHandle
    data class BezierAnchor(val row: Int, val col: Int) : CageHandle
    data class BezierTangent(val row: Int, val col: Int, val dir: BezierHandleDir) : CageHandle
}

internal fun BezierDeformerState.deepCopy(): BezierDeformerState = BezierDeformerState(bezierRows, bezierCols).also { copy ->
    anchors.forEach { (k, a) -> copy.anchors[k] = BezierAnchor(a.row, a.col, a.x, a.y) }
    handles.forEach { (k, h) -> copy.handles[k] = BezierHandle(h.row, h.col, h.dir, h.x, h.y) }
}

/**
 * Screen-space projection of a [TransformCage], shared by hit-testing, overlay drawing, and cursors.
 */
internal data class CageScreenGeometry(
    val anchors: Map<Pair<Int, Int>, Offset>,
    val handles: Map<Triple<Int, Int, BezierHandleDir>, Offset>,
    val topCurve: List<Offset>,
    val bottomCurve: List<Offset>,
    val leftCurve: List<Offset>,
    val rightCurve: List<Offset>,
    val innerHorizontalCurves: List<List<Offset>>,
    val innerVerticalCurves: List<List<Offset>>,
    val boundaryPolygon: List<Offset>,
    val rotateStemFrom: Offset,
    val rotateGrip: Offset,
    val pivot: Offset,
    val anchor: Offset,
    val widthPx: Float,
    val heightPx: Float,
) {
    fun edgeCurve(edge: CageEdge): List<Offset> = when (edge) {
        CageEdge.TOP -> topCurve
        CageEdge.BOTTOM -> bottomCurve
        CageEdge.LEFT -> leftCurve
        CageEdge.RIGHT -> rightCurve
    }

    fun edgeMidpoint(edge: CageEdge): Offset {
        val curve = edgeCurve(edge)
        return curve[curve.size / 2]
    }
}

/** Result of one live drag step on a [TransformCage]. */
internal data class CageDragOutcome(
    val cage: TransformCage,
    val readout: String?,
    val rigidScreenDelta: Offset? = null,
    val rigidRotateWorldAnchor: Pair<Float, Float>? = null,
    val rigidRotateWorldDeg: Float? = null,
)

/**
 * Modeless, immediate-mode Unified Transform-Warp Cage.
 *
 * Combines whole-box Translate, whole-box Rotate, single-edge Translate/Scale/Shear, and live bicubic
 * Bezier control points & tangent handles in a single world-space value with zero modal "Finish" lock.
 *
 * World coordinates follow the canvas convention (+X right, +Y up); `row = 0` is the top side on screen
 * and `col = 0` is the left side on screen.
 */
internal data class TransformCage(
    val targetIds: Set<String>,
    val carriedByTarget: Map<String, Set<Int>>,
    val keys: Map<String, Map<String, Float>>,
    val workspaceState: String?,
    val rows: Int,
    val cols: Int,
    val bezier: BezierDeformerState,
    val frameAngleDeg: Float,
    /** Oriented local frame bounds in world coordinates (axis-aligned in the `frameAngleDeg` frame). */
    val localBounds: BoundingBox,
    val pivotWorld: Pair<Float, Float>,
    val anchorWorld: Pair<Float, Float>,
    /** Normalized `(u, v)` in `[0, 1] x [0, 1]` for every carried vertex of each target. */
    val uvByTarget: Map<String, Map<Int, Pair<Float, Float>>>,
    /** True once a non-rigid Bezier anchor/tangent/shear deformation has bent the cage away from a pure rectangle. */
    val warped: Boolean = false,
) {
    val isModified: Boolean get() = warped || abs(frameAngleDeg % 360f) > 0.05f

    fun isCorner(row: Int, col: Int): Boolean =
        (row == 0 || row == rows) && (col == 0 || col == cols)

    /** Evaluates normalized cage coordinates `(u, v)` in `[0, 1]` to canvas world `(x, y)`. */
    fun evaluateWorld(u: Float, v: Float): Pair<Float, Float> {
        val clampedU = u.coerceIn(0f, 1f)
        val clampedV = v.coerceIn(0f, 1f)
        val scaledC = clampedU * cols
        val scaledR = clampedV * rows
        val patchC = scaledC.toInt().coerceIn(0, cols - 1)
        val patchR = scaledR.toInt().coerceIn(0, rows - 1)
        val s = (scaledC - patchC).coerceIn(0f, 1f)
        val t = (scaledR - patchR).coerceIn(0f, 1f)
        return bezier.evaluatePatch(patchR, patchC, s, t)
    }

    /** Screen positions of all anchors in row-major order. */
    fun anchorScreenList(viewport: CanvasViewport): List<Offset> = buildList((rows + 1) * (cols + 1)) {
        for (r in 0..rows) {
            for (c in 0..cols) {
                val a = bezier.anchors[r to c] ?: continue
                add(worldToScreen(a.x, a.y, viewport))
            }
        }
    }

    /** Computes screen-space curves, handles, rotate grip, and boundary polygon for rendering and hit-testing. */
    fun screenGeometry(viewport: CanvasViewport, unit: Float = 1f): CageScreenGeometry {
        val anchorMap = LinkedHashMap<Pair<Int, Int>, Offset>((rows + 1) * (cols + 1))
        bezier.anchors.forEach { (k, a) -> anchorMap[k] = worldToScreen(a.x, a.y, viewport) }
        val handleMap = LinkedHashMap<Triple<Int, Int, BezierHandleDir>, Offset>(bezier.handles.size)
        bezier.handles.forEach { (k, h) -> handleMap[k] = worldToScreen(h.x, h.y, viewport) }

        fun sampleHorizontal(r: Int): List<Offset> {
            val out = ArrayList<Offset>(cols * CURVE_SAMPLES + 1)
            for (c in 0 until cols) {
                val p0 = bezier.anchors[r to c]!!
                val p3 = bezier.anchors[r to (c + 1)]!!
                val p1 = bezier.handles[Triple(r, c, BezierHandleDir.RIGHT)]
                val p2 = bezier.handles[Triple(r, c + 1, BezierHandleDir.LEFT)]
                val c1x = p1?.x ?: (p0.x + (p3.x - p0.x) / 3f)
                val c1y = p1?.y ?: (p0.y + (p3.y - p0.y) / 3f)
                val c2x = p2?.x ?: (p3.x - (p3.x - p0.x) / 3f)
                val c2y = p2?.y ?: (p3.y - (p3.y - p0.y) / 3f)
                val startStep = if (c == 0) 0 else 1
                for (step in startStep..CURVE_SAMPLES) {
                    val t = step.toFloat() / CURVE_SAMPLES
                    val wx = cubic(p0.x, c1x, c2x, p3.x, t)
                    val wy = cubic(p0.y, c1y, c2y, p3.y, t)
                    out += worldToScreen(wx, wy, viewport)
                }
            }
            return out
        }

        fun sampleVertical(c: Int): List<Offset> {
            val out = ArrayList<Offset>(rows * CURVE_SAMPLES + 1)
            for (r in 0 until rows) {
                val p0 = bezier.anchors[r to c]!!
                val p3 = bezier.anchors[(r + 1) to c]!!
                val p1 = bezier.handles[Triple(r, c, BezierHandleDir.BOTTOM)]
                val p2 = bezier.handles[Triple(r + 1, c, BezierHandleDir.TOP)]
                val c1x = p1?.x ?: (p0.x + (p3.x - p0.x) / 3f)
                val c1y = p1?.y ?: (p0.y + (p3.y - p0.y) / 3f)
                val c2x = p2?.x ?: (p3.x - (p3.x - p0.x) / 3f)
                val c2y = p2?.y ?: (p3.y - (p3.y - p0.y) / 3f)
                val startStep = if (r == 0) 0 else 1
                for (step in startStep..CURVE_SAMPLES) {
                    val t = step.toFloat() / CURVE_SAMPLES
                    val wx = cubic(p0.x, c1x, c2x, p3.x, t)
                    val wy = cubic(p0.y, c1y, c2y, p3.y, t)
                    out += worldToScreen(wx, wy, viewport)
                }
            }
            return out
        }

        val topCurve = sampleHorizontal(0)
        val bottomCurve = sampleHorizontal(rows)
        val leftCurve = sampleVertical(0)
        val rightCurve = sampleVertical(cols)
        val innerH = (1 until rows).map { sampleHorizontal(it) }
        val innerV = (1 until cols).map { sampleVertical(it) }

        val boundary = ArrayList<Offset>(topCurve.size + rightCurve.size + bottomCurve.size + leftCurve.size)
        boundary.addAll(topCurve)
        for (i in 1 until rightCurve.size) boundary.add(rightCurve[i])
        for (i in bottomCurve.size - 2 downTo 0) boundary.add(bottomCurve[i])
        for (i in leftCurve.size - 2 downTo 1) boundary.add(leftCurve[i])

        val pivotScreen = worldToScreen(pivotWorld.first, pivotWorld.second, viewport)
        val anchorScreen = worldToScreen(anchorWorld.first, anchorWorld.second, viewport)

        // Top rotate stem rises perpendicular to the top edge's tangent at its midpoint (outward from box).
        val topMid = topCurve[topCurve.size / 2]
        val topPrev = topCurve[(topCurve.size / 2 - 1).coerceAtLeast(0)]
        val topNext = topCurve[(topCurve.size / 2 + 1).coerceAtMost(topCurve.lastIndex)]
        val tang = topNext - topPrev
        val tangLen = tang.getDistance()
        val rawNormal = if (tangLen > 1e-3f) Offset(tang.y / tangLen, -tang.x / tangLen) else Offset(0f, -1f)
        // Ensure outward normal points away from bottom edge midpoint.
        val botMid = bottomCurve[bottomCurve.size / 2]
        val outward = if ((topMid - botMid).let { it.x * rawNormal.x + it.y * rawNormal.y } >= 0f) rawNormal else -rawNormal
        val rotateGrip = topMid + outward * (24f * unit)

        val widthPx = (localBounds.width * viewport.scale).toFloat()
        val heightPx = (localBounds.height * viewport.scale).toFloat()

        return CageScreenGeometry(
            anchors = anchorMap,
            handles = handleMap,
            topCurve = topCurve,
            bottomCurve = bottomCurve,
            leftCurve = leftCurve,
            rightCurve = rightCurve,
            innerHorizontalCurves = innerH,
            innerVerticalCurves = innerV,
            boundaryPolygon = boundary,
            rotateStemFrom = topMid,
            rotateGrip = rotateGrip,
            pivot = pivotScreen,
            anchor = anchorScreen,
            widthPx = widthPx,
            heightPx = heightPx,
        )
    }

    /**
     * Strict 7-tier hit-test in screen coordinates:
     * 1. Pivot Anchor (when cage >= 40px or anchor was moved off pivot)
     * 2. Top Rotate Grip
     * 3. Revealed Bezier Tangent Diamonds
     * 4. Bezier Control Anchors (corners + subdivided grid points)
     * 5. Outer Boundary Edges (anywhere along the outer curve outside anchors)
     * 6. Outer Corner Turn Zones (outside boundary, within 24px of a corner)
     * 7. Interior Body (inside curved boundary polygon)
     */
    fun hitTest(
        pos: Offset,
        viewport: CanvasViewport,
        revealedAnchors: Set<Pair<Int, Int>>,
        includeBody: Boolean = true,
        unit: Float = 1f,
    ): CageHandle {
        val geom = screenGeometry(viewport, unit)
        val anchorOffPivot = (geom.anchor - geom.pivot).getDistance() >= 0.5f
        val pivotOverlapsBezierAnchor = !anchorOffPivot && geom.anchors.values.any { (it - geom.anchor).getDistance() <= 4f * unit }
        val reachesAnchor = !pivotOverlapsBezierAnchor &&
            ((geom.widthPx >= 40f * unit && geom.heightPx >= 40f * unit) || anchorOffPivot)

        // 1. Pivot anchor (skipped when an even grid's center Bezier anchor occupies the default centroid)
        if (reachesAnchor && (pos - geom.anchor).getDistance() <= 9f * unit) {
            return CageHandle.Anchor
        }

        // 2. Top rotate grip
        if ((pos - geom.rotateGrip).getDistance() <= 9f * unit) {
            return CageHandle.Rotate
        }

        // 3. Revealed Bezier tangent diamonds (WYSIWYG: only hit what is visible)
        if (revealedAnchors.isNotEmpty()) {
            var bestHandle: CageHandle.BezierTangent? = null
            var bestDist = 10.5f * unit
            for ((key, pt) in geom.handles) {
                if ((key.first to key.second) !in revealedAnchors) continue
                val d = (pos - pt).getDistance()
                if (d <= bestDist) {
                    bestDist = d
                    bestHandle = CageHandle.BezierTangent(key.first, key.second, key.third)
                }
            }
            if (bestHandle != null) return bestHandle
        }

        // 4. Bezier control anchors (corners + subdivided grid points)
        run {
            var bestAnchor: CageHandle.BezierAnchor? = null
            var bestDist = 9.5f * unit
            for ((key, pt) in geom.anchors) {
                val d = (pos - pt).getDistance()
                if (d <= bestDist) {
                    bestDist = d
                    bestAnchor = CageHandle.BezierAnchor(key.first, key.second)
                }
            }
            if (bestAnchor != null) return bestAnchor
        }

        // 5. Outer boundary edges (anywhere along the outer curve outside anchors)
        run {
            var bestEdge: CageEdge? = null
            var bestDist = 7.5f * unit
            for (edge in CageEdge.entries) {
                val curve = geom.edgeCurve(edge)
                val d = distanceToPolyline(pos, curve)
                if (d <= bestDist) {
                    bestDist = d
                    bestEdge = edge
                }
            }
            if (bestEdge != null) return CageHandle.Edge(bestEdge)
        }

        val inside = pointInPolygon(pos, geom.boundaryPolygon)

        // 6. Outer corner turn zones (outside boundary only, never steals interior clicks)
        if (!inside && turnCornerScreen(pos, geom, unit) != null) {
            return CageHandle.Rotate
        }

        // 7. Interior body
        if (includeBody && inside) {
            return CageHandle.Body
        }

        return CageHandle.None
    }

    /** Corner position in screen space whose outer turn zone [pos] sits inside, or null. */
    fun turnCornerScreen(pos: Offset, geom: CageScreenGeometry, unit: Float = 1f): Offset? {
        if (pointInPolygon(pos, geom.boundaryPolygon)) return null
        val corners = listOfNotNull(
            geom.anchors[0 to 0],
            geom.anchors[0 to cols],
            geom.anchors[rows to 0],
            geom.anchors[rows to cols],
        )
        return corners.minByOrNull { (pos - it).getDistance() }?.takeIf { (pos - it).getDistance() <= 24f * unit }
    }

    /**
     * Stem hover corridor keeping an anchor's revealed Bezier tangent handles alive while the pointer
     * slides off [anchor] toward any of its tangent diamonds.
     */
    fun isInTangentCorridor(pos: Offset, anchor: Pair<Int, Int>, viewport: CanvasViewport, unit: Float = 1f): Boolean {
        val a = bezier.anchors[anchor] ?: return false
        val ap = worldToScreen(a.x, a.y, viewport)
        val reach = 24f * unit
        if ((pos - ap).getDistance() <= reach) return true
        for ((key, h) in bezier.handles) {
            if (key.first != anchor.first || key.second != anchor.second) continue
            val hp = worldToScreen(h.x, h.y, viewport)
            if (distanceToSegment(pos, ap, hp) <= reach) return true
        }
        return false
    }

    /** Repositions only the pivot anchor in world coordinates, snapping to centroid, corners, or edge midpoints. */
    fun withAnchorDraggedTo(pointer: Offset, viewport: CanvasViewport, unit: Float = 1f): TransformCage {
        val geom = screenGeometry(viewport, unit)
        val reach = 8f * unit
        if ((pointer - geom.pivot).getDistance() <= reach) {
            return copy(anchorWorld = pivotWorld)
        }
        val snaps = buildList {
            add(geom.pivot to pivotWorld)
            for (edge in CageEdge.entries) {
                val mid = geom.edgeMidpoint(edge)
                add(mid to screenToWorld(mid, viewport))
            }
            for ((_, a) in bezier.anchors) {
                add(worldToScreen(a.x, a.y, viewport) to (a.x to a.y))
            }
        }
        val near = snaps.minByOrNull { (sp, _) -> (sp - pointer).getDistance() }
        val nextAnchor = if (near != null && (near.first - pointer).getDistance() <= reach) {
            near.second
        } else {
            screenToWorld(pointer, viewport)
        }
        return copy(anchorWorld = nextAnchor)
    }

    /**
     * Applies one drag step from this frozen press-time cage to [pointer], returning the updated cage,
     * live HUD readout, and optional exact rigid-motion shortcuts for Body/Rotate.
     */
    fun applyDrag(
        handle: CageHandle,
        pressScreen: Offset,
        pointer: Offset,
        viewport: CanvasViewport,
        axis: String?,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
    ): CageDragOutcome {
        val rawScreenDelta = Offset(
            if (axis == "y") 0f else pointer.x - pressScreen.x,
            if (axis == "x") 0f else pointer.y - pressScreen.y,
        )
        val scale = viewport.scale.toFloat().coerceAtLeast(1e-4f)
        val worldDelta = (rawScreenDelta.x / scale) to (-rawScreenDelta.y / scale)

        return when (handle) {
            CageHandle.Body -> {
                val nextBezier = bezier.deepCopy()
                translateBezier(nextBezier, worldDelta.first, worldDelta.second)
                val nextPivot = (pivotWorld.first + worldDelta.first) to (pivotWorld.second + worldDelta.second)
                val nextAnchor = (anchorWorld.first + worldDelta.first) to (anchorWorld.second + worldDelta.second)
                val nextBounds = BoundingBox(
                    minX = localBounds.minX + worldDelta.first,
                    minY = localBounds.minY + worldDelta.second,
                    maxX = localBounds.maxX + worldDelta.first,
                    maxY = localBounds.maxY + worldDelta.second,
                )
                val nextCage = copy(
                    bezier = nextBezier,
                    localBounds = nextBounds,
                    pivotWorld = nextPivot,
                    anchorWorld = nextAnchor,
                )
                val dxStr = formatSigned(worldDelta.first)
                val dyStr = formatSigned(worldDelta.second)
                CageDragOutcome(nextCage, "$dxStr, $dyStr", rigidScreenDelta = rawScreenDelta)
            }

            CageHandle.Rotate -> {
                val anchorScreen = worldToScreen(anchorWorld.first, anchorWorld.second, viewport)
                val deltaScreenDeg = turnDegrees(anchorScreen, pressScreen, pointer, snap = shift)
                // Screen clockwise (+deg) equals world counter-clockwise (-deg).
                val worldDeg = -deltaScreenDeg
                val nextBezier = bezier.deepCopy()
                rotateBezier(nextBezier, anchorWorld, worldDeg)
                val nextPivot = rotateWorldPoint(pivotWorld, anchorWorld, worldDeg)
                val shiftX = nextPivot.first - pivotWorld.first
                val shiftY = nextPivot.second - pivotWorld.second
                val nextBounds = BoundingBox(
                    minX = localBounds.minX + shiftX,
                    minY = localBounds.minY + shiftY,
                    maxX = localBounds.maxX + shiftX,
                    maxY = localBounds.maxY + shiftY,
                )
                val nextCage = copy(
                    bezier = nextBezier,
                    frameAngleDeg = frameAngleDeg + deltaScreenDeg,
                    localBounds = nextBounds,
                    pivotWorld = nextPivot,
                )
                CageDragOutcome(
                    cage = nextCage,
                    readout = "${formatSigned(deltaScreenDeg)}°",
                    rigidRotateWorldAnchor = anchorWorld,
                    rigidRotateWorldDeg = worldDeg,
                )
            }

            is CageHandle.Edge -> applyEdgeDrag(handle.edge, worldDelta, shift, alt, ctrl)

            is CageHandle.BezierAnchor -> {
                if (shift && isCorner(handle.row, handle.col)) {
                    applyCornerProportionalScale(handle.row, handle.col, worldDelta, alt)
                } else {
                    val nextBezier = bezier.deepCopy()
                    nextBezier.moveAnchor(handle.row, handle.col, worldDelta.first, worldDelta.second)
                    val nextCage = copy(bezier = nextBezier, warped = true)
                    CageDragOutcome(nextCage, "${formatSigned(worldDelta.first)}, ${formatSigned(worldDelta.second)}")
                }
            }

            is CageHandle.BezierTangent -> {
                val targetWorld = screenToWorld(pointer, viewport)
                val nextBezier = bezier.deepCopy()
                nextBezier.moveHandle(handle.row, handle.col, handle.dir, targetWorld.first, targetWorld.second, smooth = !alt)
                val nextCage = copy(bezier = nextBezier, warped = true)
                CageDragOutcome(nextCage, null)
            }

            CageHandle.Anchor -> CageDragOutcome(withAnchorDraggedTo(pointer, viewport), null)
            CageHandle.None -> CageDragOutcome(this, null)
        }
    }

    private fun applyEdgeDrag(
        edge: CageEdge,
        worldDelta: Pair<Float, Float>,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
    ): CageDragOutcome {
        // Rotate worldDelta into the cage's oriented local frame (where +X is right, +Y is up).
        val (dx, dy) = rotateWorldVec(worldDelta, frameAngleDeg)
        val b = localBounds

        // Ctrl + Edge drag -> Shear / Skew along the dragged edge's tangent direction!
        if (ctrl) {
            val nextBezier = bezier.deepCopy()
            val w = b.width.coerceAtLeast(1e-3f)
            val h = b.height.coerceAtLeast(1e-3f)
            transformBezierInLocalFrame(nextBezier) { lx, ly ->
                when (edge) {
                    CageEdge.TOP -> {
                        val t = ((ly - b.minY) / h).coerceIn(0f, 1f)
                        (lx + dx * t) to ly
                    }
                    CageEdge.BOTTOM -> {
                        val t = ((b.maxY - ly) / h).coerceIn(0f, 1f)
                        (lx + dx * t) to ly
                    }
                    CageEdge.RIGHT -> {
                        val t = ((lx - b.minX) / w).coerceIn(0f, 1f)
                        lx to (ly + dy * t)
                    }
                    CageEdge.LEFT -> {
                        val t = ((b.maxX - lx) / w).coerceIn(0f, 1f)
                        lx to (ly + dy * t)
                    }
                }
            }
            val nextCage = copy(bezier = nextBezier, warped = true)
            val shearAmt = if (edge == CageEdge.TOP || edge == CageEdge.BOTTOM) dx else dy
            return CageDragOutcome(nextCage, "∠ ${formatSigned(shearAmt)}")
        }

        val sideX = when (edge) {
            CageEdge.LEFT -> -1
            CageEdge.RIGHT -> 1
            else -> 0
        }
        val sideY = when (edge) {
            CageEdge.BOTTOM -> -1
            CageEdge.TOP -> 1
            else -> 0
        }
        val localAnchor = worldToLocal(anchorWorld)
        val fixX = if (alt) localAnchor.first else if (sideX > 0) b.minX else b.maxX
        val fixY = if (alt) localAnchor.second else if (sideY > 0) b.minY else b.maxY

        fun factor(edgeCoord: Float, delta: Float, fix: Float): Float =
            if (abs(edgeCoord - fix) < 1e-3f) 1f else (edgeCoord + delta - fix) / (edgeCoord - fix)

        val minFactorX = MIN_WORLD_SIZE / b.width.coerceAtLeast(1e-3f)
        val minFactorY = MIN_WORLD_SIZE / b.height.coerceAtLeast(1e-3f)
        var sx = if (sideX == 0) 1f else factor(if (sideX > 0) b.maxX else b.minX, dx, fixX).coerceAtLeast(minFactorX)
        var sy = if (sideY == 0) 1f else factor(if (sideY > 0) b.maxY else b.minY, dy, fixY).coerceAtLeast(minFactorY)
        if (shift) {
            // Shift + Edge drag -> proportional uniform scale of the entire cage.
            val uniform = if (sideX != 0) sx else sy
            sx = uniform.coerceAtLeast(minFactorX)
            sy = uniform.coerceAtLeast(minFactorY)
        }
        val effectiveFixX = if (sideX == 0 && shift) localAnchor.first else fixX
        val effectiveFixY = if (sideY == 0 && shift) localAnchor.second else fixY
        return scaleCageInLocalFrame(sx, sy, effectiveFixX, effectiveFixY)
    }

    private fun applyCornerProportionalScale(
        row: Int,
        col: Int,
        worldDelta: Pair<Float, Float>,
        alt: Boolean,
    ): CageDragOutcome {
        val (dx, dy) = rotateWorldVec(worldDelta, frameAngleDeg)
        val b = localBounds
        val sideX = if (col == 0) -1 else 1
        val sideY = if (row == 0) 1 else -1
        val localAnchor = worldToLocal(anchorWorld)
        val fixX = if (alt) localAnchor.first else if (sideX > 0) b.minX else b.maxX
        val fixY = if (alt) localAnchor.second else if (sideY > 0) b.minY else b.maxY
        fun factor(edgeCoord: Float, delta: Float, fix: Float): Float =
            if (abs(edgeCoord - fix) < 1e-3f) 1f else (edgeCoord + delta - fix) / (edgeCoord - fix)
        val minFactorX = MIN_WORLD_SIZE / b.width.coerceAtLeast(1e-3f)
        val minFactorY = MIN_WORLD_SIZE / b.height.coerceAtLeast(1e-3f)
        val rawSx = factor(if (sideX > 0) b.maxX else b.minX, dx, fixX)
        val rawSy = factor(if (sideY > 0) b.maxY else b.minY, dy, fixY)
        val uniform = max(rawSx, rawSy)
        val sx = uniform.coerceAtLeast(minFactorX)
        val sy = uniform.coerceAtLeast(minFactorY)
        return scaleCageInLocalFrame(sx, sy, fixX, fixY)
    }

    private fun scaleCageInLocalFrame(sx: Float, sy: Float, fixX: Float, fixY: Float): CageDragOutcome {
        val b = localBounds
        val nextBezier = bezier.deepCopy()
        transformBezierInLocalFrame(nextBezier) { lx, ly ->
            (fixX + (lx - fixX) * sx) to (fixY + (ly - fixY) * sy)
        }
        val nextPivotLocal = (fixX + (pivotWorld.first - fixX) * sx) to (fixY + (pivotWorld.second - fixY) * sy)
        val nextPivotWorld = localToWorld(nextPivotLocal)
        val shiftX = nextPivotWorld.first - nextPivotLocal.first
        val shiftY = nextPivotWorld.second - nextPivotLocal.second
        val nextBounds = BoundingBox(
            minX = fixX + (b.minX - fixX) * sx + shiftX,
            minY = fixY + (b.minY - fixY) * sy + shiftY,
            maxX = fixX + (b.maxX - fixX) * sx + shiftX,
            maxY = fixY + (b.maxY - fixY) * sy + shiftY,
        )
        val localAnchor = worldToLocal(anchorWorld)
        val nextAnchorLocal = (fixX + (localAnchor.first - fixX) * sx) to (fixY + (localAnchor.second - fixY) * sy)
        val nextAnchorWorld = localToWorld(nextAnchorLocal)
        val nextCage = copy(
            bezier = nextBezier,
            localBounds = nextBounds,
            pivotWorld = nextPivotWorld,
            anchorWorld = nextAnchorWorld,
        )
        val pctX = (sx * 100f).toInt()
        val pctY = (sy * 100f).toInt()
        val readout = if (pctX == pctY) "$pctX%" else "$pctX% × $pctY%"
        return CageDragOutcome(nextCage, readout)
    }

    /** Computes the full-weight world destination of an unselected soft-selection neighbor at `(wx, wy)`. */
    fun deformSoftWorldPoint(
        wx: Float,
        wy: Float,
        outcome: CageDragOutcome,
        viewport: CanvasViewport,
    ): Pair<Float, Float> {
        val rigidDelta = outcome.rigidScreenDelta
        if (rigidDelta != null) {
            val scale = viewport.scale.toFloat().coerceAtLeast(1e-4f)
            return (wx + rigidDelta.x / scale) to (wy - rigidDelta.y / scale)
        }
        val rotAnchor = outcome.rigidRotateWorldAnchor
        val rotDeg = outcome.rigidRotateWorldDeg
        if (rotAnchor != null && rotDeg != null) {
            return rotateWorldPoint(wx to wy, rotAnchor, rotDeg)
        }
        val (lx, ly) = worldToLocal(wx to wy)
        val u = ((lx - localBounds.minX) / localBounds.width.coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
        val v = ((localBounds.maxY - ly) / localBounds.height.coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
        val before = evaluateWorld(u, v)
        val after = outcome.cage.evaluateWorld(u, v)
        return (wx + (after.first - before.first)) to (wy + (after.second - before.second))
    }

    /** Applies [this] drag outcome relative to [pressCage] onto a target's press-time world array. */
    fun deformWorldPoints(
        pressCage: TransformCage,
        targetId: String,
        pressWorld: FloatArray,
        outcome: CageDragOutcome,
        viewport: CanvasViewport,
    ): FloatArray {
        val uvMap = uvByTarget[targetId] ?: return pressWorld
        val out = pressWorld.copyOf()
        val rigidDelta = outcome.rigidScreenDelta
        if (rigidDelta != null) {
            val scale = viewport.scale.toFloat().coerceAtLeast(1e-4f)
            val wx = rigidDelta.x / scale
            val wy = -rigidDelta.y / scale
            for (i in uvMap.keys) {
                out[i * 2] += wx
                out[i * 2 + 1] += wy
            }
            return out
        }
        val rotAnchor = outcome.rigidRotateWorldAnchor
        val rotDeg = outcome.rigidRotateWorldDeg
        if (rotAnchor != null && rotDeg != null) {
            val rad = rotDeg * PI.toFloat() / 180f
            val c = cos(rad)
            val s = sin(rad)
            for (i in uvMap.keys) {
                val dx = out[i * 2] - rotAnchor.first
                val dy = out[i * 2 + 1] - rotAnchor.second
                out[i * 2] = rotAnchor.first + dx * c - dy * s
                out[i * 2 + 1] = rotAnchor.second + dx * s + dy * c
            }
            return out
        }
        val nextCage = outcome.cage
        for ((i, uv) in uvMap) {
            val (nx, ny) = nextCage.evaluateWorld(uv.first, uv.second)
            val (px, py) = pressCage.evaluateWorld(uv.first, uv.second)
            out[i * 2] += nx - px
            out[i * 2 + 1] += ny - py
        }
        return out
    }

    private fun worldToLocal(p: Pair<Float, Float>): Pair<Float, Float> {
        val dx = p.first - pivotWorld.first
        val dy = p.second - pivotWorld.second
        val (rx, ry) = rotateWorldVec(dx to dy, frameAngleDeg)
        return (pivotWorld.first + rx) to (pivotWorld.second + ry)
    }

    private fun localToWorld(p: Pair<Float, Float>): Pair<Float, Float> {
        val dx = p.first - pivotWorld.first
        val dy = p.second - pivotWorld.second
        val (rx, ry) = rotateWorldVec(dx to dy, -frameAngleDeg)
        return (pivotWorld.first + rx) to (pivotWorld.second + ry)
    }

    private fun transformBezierInLocalFrame(
        state: BezierDeformerState,
        fn: (Float, Float) -> Pair<Float, Float>,
    ) {
        state.anchors.values.forEach { a ->
            val (lx, ly) = worldToLocal(a.x to a.y)
            val (nlx, nly) = fn(lx, ly)
            val (wx, wy) = localToWorld(nlx to nly)
            a.x = wx; a.y = wy
        }
        state.handles.values.forEach { h ->
            val (lx, ly) = worldToLocal(h.x to h.y)
            val (nlx, nly) = fn(lx, ly)
            val (wx, wy) = localToWorld(nlx to nly)
            h.x = wx; h.y = wy
        }
    }

    companion object {
        private const val CURVE_SAMPLES = 16
        private const val MIN_WORLD_SIZE = 1e-2f

        /**
         * Fits a fresh [divisions] × [divisions] bicubic Bezier cage tightly around the carried world vertices
         * of [targets], aligned to [frameAngleDeg]. Returns null when the selection has zero extent.
         */
        fun fit(
            targetIds: Set<String>,
            worldsByTarget: Map<String, FloatArray>,
            carriedByTarget: Map<String, Set<Int>>,
            keys: Map<String, Map<String, Float>>,
            workspaceState: String?,
            divisions: Int = 2,
            frameAngleDeg: Float = 0f,
            anchorUv: Offset? = null,
        ): TransformCage? {
            var sumX = 0.0
            var sumY = 0.0
            var count = 0
            for ((tid, indices) in carriedByTarget) {
                val world = worldsByTarget[tid] ?: continue
                for (i in indices) {
                    if (i * 2 + 1 >= world.size) continue
                    sumX += world[i * 2]
                    sumY += world[i * 2 + 1]
                    count++
                }
            }
            if (count == 0) return null
            val pivotWorld = (sumX / count).toFloat() to (sumY / count).toFloat()

            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for ((tid, indices) in carriedByTarget) {
                val world = worldsByTarget[tid] ?: continue
                for (i in indices) {
                    if (i * 2 + 1 >= world.size) continue
                    val (rx, ry) = rotateWorldVec((world[i * 2] - pivotWorld.first) to (world[i * 2 + 1] - pivotWorld.second), frameAngleDeg)
                    val lx = pivotWorld.first + rx
                    val ly = pivotWorld.second + ry
                    if (lx < minX) minX = lx; if (lx > maxX) maxX = lx
                    if (ly < minY) minY = ly; if (ly > maxY) maxY = ly
                }
            }
            if (maxX - minX <= 1e-4f && maxY - minY <= 1e-4f) return null
            // Keep tight fit along non-degenerate axes; only expand a 0-thickness collinear axis slightly so Bezier UV stays valid.
            if (maxX - minX < 1e-2f) { minX -= 0.5f; maxX += 0.5f }
            if (maxY - minY < 1e-2f) { minY -= 0.5f; maxY += 0.5f }
            val localBounds = BoundingBox(minX, minY, maxX, maxY)
            val width = localBounds.width
            val height = localBounds.height

            val n = divisions.coerceIn(1, 4)
            val bezier = BezierDeformerState(bezierRows = n, bezierCols = n)
            // Build anchors in row = 0 (top, maxY) .. row = n (bottom, minY), col = 0 (left, minX) .. col = n (right, maxX).
            for (r in 0..n) {
                val v = r.toFloat() / n
                val ly = maxY - v * height
                for (c in 0..n) {
                    val u = c.toFloat() / n
                    val lx = minX + u * width
                    val (rx, ry) = rotateWorldVec((lx - pivotWorld.first) to (ly - pivotWorld.second), -frameAngleDeg)
                    bezier.anchors[r to c] = BezierAnchor(r, c, pivotWorld.first + rx, pivotWorld.second + ry)
                }
            }
            // Initialize tangent handles at 1/3 along each patch edge.
            for (r in 0..n) {
                for (c in 0..n) {
                    val a = bezier.anchors[r to c]!!
                    if (c > 0) {
                        val prev = bezier.anchors[r to (c - 1)]!!
                        bezier.handles[Triple(r, c, BezierHandleDir.LEFT)] = BezierHandle(
                            r, c, BezierHandleDir.LEFT,
                            a.x - (a.x - prev.x) / 3f, a.y - (a.y - prev.y) / 3f,
                        )
                    }
                    if (c < n) {
                        val next = bezier.anchors[r to (c + 1)]!!
                        bezier.handles[Triple(r, c, BezierHandleDir.RIGHT)] = BezierHandle(
                            r, c, BezierHandleDir.RIGHT,
                            a.x + (next.x - a.x) / 3f, a.y + (next.y - a.y) / 3f,
                        )
                    }
                    if (r > 0) {
                        val prev = bezier.anchors[(r - 1) to c]!!
                        bezier.handles[Triple(r, c, BezierHandleDir.TOP)] = BezierHandle(
                            r, c, BezierHandleDir.TOP,
                            a.x - (a.x - prev.x) / 3f, a.y - (a.y - prev.y) / 3f,
                        )
                    }
                    if (r < n) {
                        val next = bezier.anchors[(r + 1) to c]!!
                        bezier.handles[Triple(r, c, BezierHandleDir.BOTTOM)] = BezierHandle(
                            r, c, BezierHandleDir.BOTTOM,
                            a.x + (next.x - a.x) / 3f, a.y + (next.y - a.y) / 3f,
                        )
                    }
                }
            }

            val uvByTarget = LinkedHashMap<String, Map<Int, Pair<Float, Float>>>(carriedByTarget.size)
            for ((tid, indices) in carriedByTarget) {
                val world = worldsByTarget[tid] ?: continue
                val map = LinkedHashMap<Int, Pair<Float, Float>>(indices.size)
                for (i in indices) {
                    if (i * 2 + 1 >= world.size) continue
                    val (rx, ry) = rotateWorldVec((world[i * 2] - pivotWorld.first) to (world[i * 2 + 1] - pivotWorld.second), frameAngleDeg)
                    val lx = pivotWorld.first + rx
                    val ly = pivotWorld.second + ry
                    val u = ((lx - minX) / width).coerceIn(0f, 1f)
                    val v = ((maxY - ly) / height).coerceIn(0f, 1f)
                    map[i] = u to v
                }
                uvByTarget[tid] = map
            }

            val anchorWorld = if (anchorUv == null) {
                pivotWorld
            } else {
                val lx = minX + anchorUv.x * width
                val ly = maxY - anchorUv.y * height
                val (rx, ry) = rotateWorldVec((lx - pivotWorld.first) to (ly - pivotWorld.second), -frameAngleDeg)
                (pivotWorld.first + rx) to (pivotWorld.second + ry)
            }

            return TransformCage(
                targetIds = targetIds,
                carriedByTarget = carriedByTarget,
                keys = keys,
                workspaceState = workspaceState,
                rows = n,
                cols = n,
                bezier = bezier,
                frameAngleDeg = frameAngleDeg,
                localBounds = localBounds,
                pivotWorld = pivotWorld,
                anchorWorld = anchorWorld,
                uvByTarget = uvByTarget,
                warped = false,
            )
        }

        internal fun worldToScreen(wx: Float, wy: Float, viewport: CanvasViewport): Offset =
            Offset((viewport.offsetX + wx * viewport.scale).toFloat(), (viewport.offsetY - wy * viewport.scale).toFloat())

        internal fun screenToWorld(pos: Offset, viewport: CanvasViewport): Pair<Float, Float> {
            val scale = viewport.scale.toFloat().coerceAtLeast(1e-4f)
            return ((pos.x - viewport.offsetX.toFloat()) / scale) to (-((pos.y - viewport.offsetY.toFloat()) / scale))
        }

        private fun cubic(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
            val s = 1f - t
            return s * s * s * p0 + 3f * s * s * t * p1 + 3f * s * t * t * p2 + t * t * t * p3
        }

        private fun rotateWorldVec(v: Pair<Float, Float>, deg: Float): Pair<Float, Float> {
            if (deg == 0f) return v
            val rad = deg * PI.toFloat() / 180f
            val c = cos(rad)
            val s = sin(rad)
            return (v.first * c - v.second * s) to (v.first * s + v.second * c)
        }

        private fun rotateWorldPoint(p: Pair<Float, Float>, pivot: Pair<Float, Float>, deg: Float): Pair<Float, Float> {
            if (deg == 0f) return p
            val (rx, ry) = rotateWorldVec((p.first - pivot.first) to (p.second - pivot.second), deg)
            return (pivot.first + rx) to (pivot.second + ry)
        }

        private fun translateBezier(state: BezierDeformerState, dx: Float, dy: Float) {
            state.anchors.values.forEach { a -> a.x += dx; a.y += dy }
            state.handles.values.forEach { h -> h.x += dx; h.y += dy }
        }

        private fun rotateBezier(state: BezierDeformerState, pivot: Pair<Float, Float>, worldDeg: Float) {
            state.anchors.values.forEach { a ->
                val (nx, ny) = rotateWorldPoint(a.x to a.y, pivot, worldDeg)
                a.x = nx; a.y = ny
            }
            state.handles.values.forEach { h ->
                val (nx, ny) = rotateWorldPoint(h.x to h.y, pivot, worldDeg)
                h.x = nx; h.y = ny
            }
        }

        private fun distanceToSegment(p: Offset, a: Offset, b: Offset): Float {
            val ab = b - a
            val lenSq = ab.x * ab.x + ab.y * ab.y
            if (lenSq < 1e-6f) return (p - a).getDistance()
            val t = (((p.x - a.x) * ab.x + (p.y - a.y) * ab.y) / lenSq).coerceIn(0f, 1f)
            return hypot(p.x - (a.x + ab.x * t), p.y - (a.y + ab.y * t))
        }

        private fun distanceToPolyline(p: Offset, pts: List<Offset>): Float {
            if (pts.size < 2) return Float.POSITIVE_INFINITY
            var best = Float.POSITIVE_INFINITY
            for (i in 0 until pts.size - 1) {
                val d = distanceToSegment(p, pts[i], pts[i + 1])
                if (d < best) best = d
            }
            return best
        }

        internal fun pointInPolygon(p: Offset, poly: List<Offset>): Boolean {
            if (poly.size < 3) return false
            var inside = false
            var j = poly.lastIndex
            for (i in poly.indices) {
                val a = poly[i]
                val b = poly[j]
                val crosses = (a.y > p.y) != (b.y > p.y)
                if (crosses) {
                    val xAtY = a.x + (p.y - a.y) * (b.x - a.x) / (b.y - a.y)
                    if (p.x < xAtY) inside = !inside
                }
                j = i
            }
            return inside
        }

        private fun formatSigned(value: Float): String {
            val rounded = kotlin.math.round(value * 10f) / 10f
            val absStr = if (abs(rounded - rounded.toInt()) < 0.05f) abs(rounded.toInt()).toString() else "%.1f".format(abs(rounded))
            return when {
                rounded > 0.05f -> "+$absStr"
                rounded < -0.05f -> "-$absStr"
                else -> "0"
            }
        }
    }
}
