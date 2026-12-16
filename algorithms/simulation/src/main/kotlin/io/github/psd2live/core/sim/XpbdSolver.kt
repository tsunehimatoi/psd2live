package io.github.psd2live.core.sim

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * A 2D XPBD solver ("small steps": many substeps, one constraint pass each, Macklin et al. 2019).
 *
 * Space is the evaluator's world space: canvas px with y negated, so y points up and gravity is -y. Everything is a flat
 * FloatArray / IntArray and every loop runs in a fixed order: two runs from the same state are bit-identical,
 * which the bake relies on to replay. Each substep sweeps the coupled constraints the other way round from
 * the one before, so Gauss-Seidel's order does not pull the body to one side.
 *
 * The rig moves the scene through two per-frame targets the caller writes before [XpbdSolver.step]:
 * - [SimState.anchorX]/[SimState.anchorY]: where each pinned particle's anchor is now (the pin follows it);
 * - [SimState.goalX]/[SimState.goalY]: the rest shape carried by the rig to this pose. The goal spring pulls
 *   toward it, and it is the rest shape of every edge, triangle and bend: what the rig reshapes on purpose
 *   the material takes on, instead of fighting it with the default pose's lengths.
 * Both are interpolated across the substeps from the previous frame's values, so a fast rig motion does not
 * arrive as one jump. So are the [SimState.colliders] the particles keep out of.
 */

/**
 * A circle at [ax], [ay] of [radiusA], or a capsule from there to [bx], [by] whose radius runs to [radiusB], placed
 * in world space for one frame. [friction] 0..1 is the share of a touching particle's slide it takes away.
 * [mode]: `0` = solid 2D exclusion (swept CCD), `1` = 2.5D side-envelope (layered cloth over body),
 * `2` = directional one-way barrier along [normalAngle], `3` = interior containment, `4` = soft cushion force field.
 */
class PlacedCollider(
    val ax: Float,
    val ay: Float,
    val bx: Float,
    val by: Float,
    val radiusA: Float,
    val radiusB: Float,
    val friction: Float,
    val mode: Int = MODE_EXCLUDE,
    val stiffness: Float = 1f,
    val restitution: Float = 0f,
    val normalAngle: Float = 90f,
    val openArcStart: Float = 0f,
    val openArcSweep: Float = 0f,
    val inside: Boolean = false,
) {
    fun lerp(to: PlacedCollider, t: Float): PlacedCollider {
        fun mix(a: Float, b: Float) = a + (b - a) * t
        return PlacedCollider(
            mix(ax, to.ax), mix(ay, to.ay), mix(bx, to.bx), mix(by, to.by),
            to.radiusA, to.radiusB, to.friction, to.mode, to.stiffness, to.restitution, to.normalAngle,
            to.openArcStart, to.openArcSweep, to.inside,
        )
    }

    companion object {
        const val MODE_EXCLUDE = 0
        const val MODE_SIDE_ENVELOPE = 1
        const val MODE_ONE_WAY_FLOOR = 2
        const val MODE_CONTAIN = 3
        const val MODE_FORCE_FIELD = 4
    }
}

/** A freehand polyline barrier wall placed in world space (Y-up) for one frame/substep. */
class PlacedWall(
    val points: FloatArray,
    val openSegments: BooleanArray,
    val twoSided: Boolean = false,
    val flipNormal: Boolean = false,
    val friction: Float = 0.2f,
    val stiffness: Float = 1f,
    val restitution: Float = 0f,
) {
    val segmentCount: Int get() = (points.size / 2 - 1).coerceAtLeast(0)

    fun lerp(to: PlacedWall, t: Float): PlacedWall {
        if (points.size != to.points.size) return to
        val out = FloatArray(points.size) { k -> points[k] + (to.points[k] - points[k]) * t }
        return PlacedWall(out, to.openSegments, to.twoSided, to.flipNormal, to.friction, to.stiffness, to.restitution)
    }
}

/** Particle state. Positions are world px (y up); [invMass] 0 is kinematic. */
class SimState(val count: Int) {
    class Snapshot(val arrays: List<FloatArray>, val angle: Float, val lastAngle: Float,
                            val colliders: List<PlacedCollider>, val lastColliders: List<PlacedCollider>)
    private fun arrays() = listOf(x, y, vx, vy, invMass, damping, windFactor, anchorX, anchorY, goalX, goalY,
        goalOffsetX, goalOffsetY, px, py, lastAnchorX, lastAnchorY, lastGoalX, lastGoalY, stepAnchorX, stepAnchorY, stepGoalX, stepGoalY)
    internal fun snapshot() = Snapshot(arrays().map { it.copyOf() }, frameAngle, lastFrameAngle, colliders, lastColliders)
    internal fun restore(snapshot: Snapshot) {
        arrays().zip(snapshot.arrays).forEach { (target, saved) -> saved.copyInto(target) }
        frameAngle = snapshot.angle; lastFrameAngle = snapshot.lastAngle
        colliders = snapshot.colliders; lastColliders = snapshot.lastColliders
    }
    val x = FloatArray(count)
    val y = FloatArray(count)
    val vx = FloatArray(count)
    val vy = FloatArray(count)
    val invMass = FloatArray(count) { 1f }
    /** Per-particle damping rate (1/s) and force-field factor. */
    val damping = FloatArray(count)
    val windFactor = FloatArray(count) { 1f }
    val anchorX = FloatArray(count)
    val anchorY = FloatArray(count)
    val goalX = FloatArray(count)
    val goalY = FloatArray(count)
    /**
     * Rest-frame offset added to each goal, turned with the body: the pre-stress that makes the drawn shape
     * the equilibrium under gravity (see SimScene.calibrate). Zero for a shape gravity already holds.
     */
    val goalOffsetX = FloatArray(count)
    val goalOffsetY = FloatArray(count)
    /** How far the body's frame has turned from rest this frame, radians; goal offsets turn with it. */
    var frameAngle = 0f
    internal var lastFrameAngle = 0f
    internal val px = FloatArray(count)
    internal val py = FloatArray(count)
    internal val lastAnchorX = FloatArray(count)
    internal val lastAnchorY = FloatArray(count)
    internal val lastGoalX = FloatArray(count)
    internal val lastGoalY = FloatArray(count)
    internal val stepAnchorX = FloatArray(count)
    internal val stepAnchorY = FloatArray(count)
    internal val stepGoalX = FloatArray(count)
    internal val stepGoalY = FloatArray(count)
    /** Where the colliders are this frame; the caller writes them with the goals. */
    var colliders: List<PlacedCollider> = emptyList()
    internal var lastColliders: List<PlacedCollider> = emptyList()
    internal var stepColliders: List<PlacedCollider> = emptyList()
    var walls: List<PlacedWall> = emptyList()
    internal var lastWalls: List<PlacedWall> = emptyList()
    internal var stepWalls: List<PlacedWall> = emptyList()
    /**
     * Per-particle topological silhouette classification for 2.5D [PlacedCollider.MODE_SIDE_ENVELOPE]:
     * `-1` = left outer cloth silhouette edge, `+1` = right outer cloth silhouette edge, `0` = interior cloth.
     */
    val sideEdge = IntArray(count)
    /**
     * Optional artist-painted per-particle collision role:
     * `0 = AUTO` (legacy), `1 = NONE` (free overlap/opening), `2 = SOLID`, `3 = DIRECTED (collDirX, collDirY)`.
     */
    val collKind = IntArray(count)
    val collWeight = FloatArray(count) { 1f }
    val collDirX = FloatArray(count)
    val collDirY = FloatArray(count)
    var hasPaintedCollision: Boolean = false

    companion object {
        const val COLL_AUTO = 0
        const val COLL_NONE = 1
        const val COLL_SOLID = 2
        const val COLL_DIRECTED = 3
    }

    /** Places every particle at [positions] at rest, with anchors and goals there too. */
    fun reset(positions: FloatArray) {
        require(positions.size == count * 2) { "Expected ${count * 2} coordinates" }
        for (i in 0 until count) {
            x[i] = positions[i * 2]; y[i] = positions[i * 2 + 1]
            vx[i] = 0f; vy[i] = 0f
            anchorX[i] = x[i]; anchorY[i] = y[i]; goalX[i] = x[i]; goalY[i] = y[i]
            lastAnchorX[i] = x[i]; lastAnchorY[i] = y[i]; lastGoalX[i] = x[i]; lastGoalY[i] = y[i]
            stepGoalX[i] = x[i]; stepGoalY[i] = y[i]
        }
        frameAngle = 0f; lastFrameAngle = 0f
    }

    /**
     * Takes the current anchors and goals as the last frame's, and puts fully pinned particles on their
     * anchors, so the next step starts from rest instead of sweeping in from where [reset] left them.
     */
    fun settle() {
        for (i in 0 until count) {
            lastAnchorX[i] = anchorX[i]; lastAnchorY[i] = anchorY[i]
            lastGoalX[i] = goalX[i]; lastGoalY[i] = goalY[i]
        }
        lastFrameAngle = frameAngle
        lastColliders = colliders
        lastWalls = walls
    }

    fun positions(): FloatArray = FloatArray(count * 2) { if (it % 2 == 0) x[it / 2] else y[it / 2] }
}

/**
 * Distance constraints `|a - b| = rest`, with one compliance when stretched and another when compressed
 * (XPBD compliance; 0 is rigid). [rest] is the length at the default pose; the solver measures the live
 * rest length on the goals.
 *
 * The split is what lets a 2D mesh fold at all: seen from the front, cloth and hair fold and foreshorten in
 * depth but never grow longer, so edges resist stretching hard and compression only softly. How far a
 * triangle may shrink and how sharply the sheet may turn are [TriangleConstraints] and [BendConstraints].
 */
class DistanceConstraints(
    val a: IntArray,
    val b: IntArray,
    val rest: FloatArray,
    val compliance: FloatArray,
    val compressionCompliance: FloatArray = compliance,
) {
    init { require(a.size == b.size && b.size == rest.size && rest.size == compliance.size && compliance.size == compressionCompliance.size) }
    val size: Int get() = a.size

    companion object {
        val Empty = DistanceConstraints(IntArray(0), IntArray(0), FloatArray(0), FloatArray(0))
    }
}

/**
 * Triangles of the mesh, wound as the mesh winds them. Each keeps its signed area from collapsing below
 * [MIN_AREA] of the rest area, so it never turns over - always and nearly rigidly - and holds its area
 * with [areaCompliance] ([Float.POSITIVE_INFINITY] is none): a heavy part keeps its shape, a light cloth
 * may bunch up.
 */
class TriangleConstraints(val a: IntArray, val b: IntArray, val c: IntArray, val areaCompliance: FloatArray) {
    init { require(a.size == b.size && b.size == c.size && c.size == areaCompliance.size) }
    val size: Int get() = a.size

    companion object {
        /** Below this share of its rest area a triangle is pushed back out. */
        const val MIN_AREA = 0.2f
        val Empty = TriangleConstraints(IntArray(0), IntArray(0), IntArray(0), FloatArray(0))
    }
}

/**
 * Bending between two triangles [t1] and [t2] (indices into the solver's [TriangleConstraints]) that share
 * an edge: how far each has turned from its rest shape, as the rotation of its deformation gradient, is
 * kept alike. Shrinking or shearing turns neither, so this holds the sheet's curve without resisting the
 * fold that [DistanceConstraints] lets it make.
 */
class BendConstraints(val t1: IntArray, val t2: IntArray, val compliance: FloatArray) {
    init { require(t1.size == t2.size && t2.size == compliance.size) }
    val size: Int get() = t1.size

    companion object {
        val Empty = BendConstraints(IntArray(0), IntArray(0), FloatArray(0))
    }
}

/**
 * Two particles held on one point (a simulated glue pair, or two welded strips). [weightA] / [weightB]
 * are the share of the correction each side takes, as Cubism's glue pulls each side by its own weight.
 */
class WeldConstraints(val a: IntArray, val b: IntArray, val weightA: FloatArray, val weightB: FloatArray, val compliance: FloatArray) {
    init { require(a.size == b.size && b.size == weightA.size && weightA.size == weightB.size && weightB.size == compliance.size) }
    val size: Int get() = a.size

    companion object {
        val Empty = WeldConstraints(IntArray(0), IntArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
    }
}

/**
 * Long-range attachments (Kim et al. 2012): particle [particle] stays within [maxDistance] of the anchor
 * of pinned particle [root]. It keeps hair and hems from stretching under a hard jerk, which is most of
 * what makes cloth read as cloth.
 */
class LongRangeConstraints(val particle: IntArray, val root: IntArray, val maxDistance: FloatArray) {
    init { require(particle.size == root.size && root.size == maxDistance.size) }
    val size: Int get() = particle.size

    companion object {
        val Empty = LongRangeConstraints(IntArray(0), IntArray(0), FloatArray(0))
    }
}

/** Global settings of one solve. */
data class SimSettings(
    /** Gravity in px/s², world space (y up). */
    val gravityX: Float = 0f,
    val gravityY: Float = -980f,
    /** Uniform wind acceleration in px/s², scaled per particle by [SimState.windFactor]. */
    val windX: Float = 0f,
    val windY: Float = 0f,
    val substeps: Int = 16,
    /** Compliance of a pin with weight 1 is 0 (rigid); a softer pin scales this by (1 - w) / w per unit mass. */
    val pinCompliance: Float = 1e-4f,
) {
    init {
        require(substeps in 1..128) { "Substeps must be within 1..128" }
        require(listOf(gravityX, gravityY, windX, windY, pinCompliance).all(Float::isFinite))
        require(pinCompliance >= 0f)
    }
}

/**
 * The solver. [pinWeight] and [goalCompliance] are per particle (0 / [Float.POSITIVE_INFINITY] = none). A
 * pin weight of 1 makes the particle kinematic on its anchor; below that the pin is a spring.
 */
class XpbdSolver(
    val state: SimState,
    val stretch: DistanceConstraints = DistanceConstraints.Empty,
    val triangles: TriangleConstraints = TriangleConstraints.Empty,
    val bends: BendConstraints = BendConstraints.Empty,
    val welds: WeldConstraints = WeldConstraints.Empty,
    val longRange: LongRangeConstraints = LongRangeConstraints.Empty,
    val pinWeight: FloatArray = FloatArray(state.count),
    /** Compliance toward the goal shape per particle; [Float.POSITIVE_INFINITY] or no entry is none. */
    val goalCompliance: FloatArray = FloatArray(state.count) { Float.POSITIVE_INFINITY },
    var settings: SimSettings = SimSettings(),
) {
    private val n = state.count
    private val effectiveMass = FloatArray(n)
    private val dampingDecay = FloatArray(n)
    private val activeBends = BooleanArray(bends.size)
    private val bendAlpha = FloatArray(bends.size)
    private val stretchAlpha = FloatArray(stretch.size)
    private val compressionAlpha = FloatArray(stretch.size)
    private val stretchLambda = FloatArray(stretch.size)
    private val areaLambda = FloatArray(triangles.size)
    private val flipLambda = FloatArray(triangles.size)
    private val weldLambda = FloatArray(welds.size * 2)
    private val pinLambda = FloatArray(n * 2)
    private val goalLambda = FloatArray(n * 2)
    /** The live rest shape, measured on the goals each substep. */
    private val restLength = stretch.rest.copyOf()
    private val restArea = FloatArray(triangles.size)
    /** Per triangle, the inverse of its rest edge matrix, row-major (p, q, r, t). */
    private val restInverse = FloatArray(triangles.size * 4)
    /** Rest measurements stay valid across substeps and frames at the same held pose. */
    internal var fixedRestTopology = false
    private val measuredGoalX = FloatArray(n)
    private val measuredGoalY = FloatArray(n)
    private val measuredStretch = FloatArray(stretch.size)
    private var hasHeldRest = false
    /** Scratch for one bend: up to six corners, merged where the triangles share one. */
    private val bendGx = FloatArray(6)
    private val bendGy = FloatArray(6)
    private val bendCorners = IntArray(bends.size * 6)
    private val bendSlots = IntArray(bends.size * 6)
    private val bendFirst = BooleanArray(bends.size * 6)
    private val bendCounts = IntArray(bends.size)
    private val turnGrad = FloatArray(6)
    /** The last [turn]'s rotation as an unnormalized (cos, sin): a bend takes one angle between two of them. */
    private var turnCos = 0f
    private var turnSin = 0f

    init {
        require(pinWeight.size == n && goalCompliance.size == n) { "Per-particle arrays must match the particle count" }
        // Triangle connectivity is immutable; merge their shared corners once, not at every substep.
        for (k in 0 until bends.size) {
            val t1 = bends.t1[k]; val t2 = bends.t2[k]
            val corners = intArrayOf(triangles.a[t1], triangles.b[t1], triangles.c[t1], triangles.a[t2], triangles.b[t2], triangles.c[t2])
            val unique = corners.distinct()
            bendCounts[k] = unique.size
            unique.forEachIndexed { j, vertex -> bendCorners[k * 6 + j] = vertex }
            corners.forEachIndexed { j, vertex ->
                bendSlots[k * 6 + j] = unique.indexOf(vertex)
                bendFirst[k * 6 + j] = corners.indexOf(vertex) == j
            }
        }
    }

    /** Pinned particles are those with a full pin; they move only with their anchor. */
    private fun kinematic(i: Int) = effectiveMass[i] == 0f

    private fun mobility(i: Int) = effectiveMass[i]

    /** Advances one frame of [dt] seconds. */
    fun step(dt: Float, checkpoint: () -> Unit = {}) {
        require(dt.isFinite() && dt > 0f) { "Frame time must be positive" }
        val s = state
        val substeps = settings.substeps
        val h = dt / substeps
        // Pin weights and masses stay fixed during a solve. Refresh for every frame so interactive
        // weight edits and restored training snapshots are observed without per-constraint branches.
        for (i in 0 until n) {
            effectiveMass[i] = if (pinWeight[i] >= 0.999f) 0f else s.invMass[i]
            dampingDecay[i] = exp(-s.damping[i] * h)
        }
        // These coefficients read only frame settings, not positions changed by constraint sweeps.
        val h2 = h * h
        for (k in 0 until stretch.size) {
            stretchAlpha[k] = stretch.compliance[k] / h2
            compressionAlpha[k] = stretch.compressionCompliance[k] / h2
        }
        for (k in 0 until bends.size) {
            activeBends[k] = (0 until bendCounts[k]).any { effectiveMass[bendCorners[k * 6 + it]] != 0f }
            bendAlpha[k] = bends.compliance[k] / h2
        }
        val held = fixedRestTopology && s.lastGoalX.contentEquals(s.goalX) && s.lastGoalY.contentEquals(s.goalY)
        hasHeldRest = held && hasHeldRest && measuredGoalX.contentEquals(s.goalX) &&
            measuredGoalY.contentEquals(s.goalY) && measuredStretch.contentEquals(stretch.rest)
        for (sub in 1..substeps) {
            checkpoint()
            val t = sub.toFloat() / substeps
            for (i in 0 until n) {
                s.stepAnchorX[i] = s.lastAnchorX[i] + (s.anchorX[i] - s.lastAnchorX[i]) * t
                s.stepAnchorY[i] = s.lastAnchorY[i] + (s.anchorY[i] - s.lastAnchorY[i]) * t
                s.stepGoalX[i] = s.lastGoalX[i] + (s.goalX[i] - s.lastGoalX[i]) * t
                s.stepGoalY[i] = s.lastGoalY[i] + (s.goalY[i] - s.lastGoalY[i]) * t
            }
            s.stepColliders = s.colliders.mapIndexed { k, c -> s.lastColliders.getOrNull(k)?.lerp(c, t) ?: c }
            s.stepWalls = s.walls.mapIndexed { k, w -> s.lastWalls.getOrNull(k)?.lerp(w, t) ?: w }
            val angle = s.lastFrameAngle + (s.frameAngle - s.lastFrameAngle) * t
            val reverse = sub % 2 == 0
            if (!hasHeldRest) {
                measureRest()
                if (held) {
                    s.goalX.copyInto(measuredGoalX)
                    s.goalY.copyInto(measuredGoalY)
                    stretch.rest.copyInto(measuredStretch)
                    hasHeldRest = true
                }
            }
            integrate(h)
            stretchLambda.fill(0f); areaLambda.fill(0f); flipLambda.fill(0f)
            weldLambda.fill(0f); pinLambda.fill(0f); goalLambda.fill(0f)
            solvePins(h)
            solveDistances(h, reverse)
            checkpoint()
            solveTriangles(h, reverse)
            solveBends(reverse)
            solveWelds(h, reverse)
            checkpoint()
            solveGoals(h, angle)
            solveCollisions(angle)
            solveLongRange(reverse)
            // Goals and long-range limits pull particles after the edges are done: one more sweep the
            // other way puts the length back, which is what keeps hair from stretching under a hard drag.
            stretchLambda.fill(0f)
            solveDistances(h, !reverse)
            updateVelocities(h)
        }
        s.settle()
        checkpoint()
    }

    /** The rest shape this substep: lengths, areas and edge matrices of the goals. */
    private fun measureRest() {
        val s = state
        for (k in 0 until stretch.size) {
            val dx = s.stepGoalX[stretch.a[k]] - s.stepGoalX[stretch.b[k]]
            val dy = s.stepGoalY[stretch.a[k]] - s.stepGoalY[stretch.b[k]]
            // What the rig lengthens the material takes on; what it shortens is the part turning away in
            // depth, which the soft compression already gives. Taken as a new rest length instead, it would
            // be pulled in at once by the stiff stretch and ring.
            restLength[k] = maxOf(stretch.rest[k], sqrt(dx * dx + dy * dy))
        }
        for (k in 0 until triangles.size) {
            val a = triangles.a[k]; val b = triangles.b[k]; val c = triangles.c[k]
            val m00 = s.stepGoalX[b] - s.stepGoalX[a]; val m01 = s.stepGoalX[c] - s.stepGoalX[a]
            val m10 = s.stepGoalY[b] - s.stepGoalY[a]; val m11 = s.stepGoalY[c] - s.stepGoalY[a]
            val det = m00 * m11 - m01 * m10
            restArea[k] = det / 2f
            val o = k * 4
            if (det * det < 1e-12f) { restInverse[o] = 0f; restInverse[o + 1] = 0f; restInverse[o + 2] = 0f; restInverse[o + 3] = 0f; continue }
            restInverse[o] = m11 / det; restInverse[o + 1] = -m01 / det
            restInverse[o + 2] = -m10 / det; restInverse[o + 3] = m00 / det
        }
    }

    private fun integrate(h: Float) {
        val s = state
        val g = settings
        for (i in 0 until n) {
            s.px[i] = s.x[i]; s.py[i] = s.y[i]
            if (kinematic(i)) {
                s.x[i] = s.stepAnchorX[i]; s.y[i] = s.stepAnchorY[i]
                continue
            }
            val decay = dampingDecay[i]
            s.vx[i] = (s.vx[i] + (g.gravityX + g.windX * s.windFactor[i]) * h) * decay
            s.vy[i] = (s.vy[i] + (g.gravityY + g.windY * s.windFactor[i]) * h) * decay
            s.x[i] += s.vx[i] * h
            s.y[i] += s.vy[i] * h
        }
    }

    private fun solveDistances(h: Float, reverse: Boolean) {
        val s = state
        val c = stretch
        val h2 = h * h
        for (step in 0 until c.size) {
            val k = if (reverse) c.size - 1 - step else step
            val a = c.a[k]
            val b = c.b[k]
            val wa = mobility(a)
            val wb = mobility(b)
            val w = wa + wb
            if (w == 0f) continue
            val dx = s.x[a] - s.x[b]
            val dy = s.y[a] - s.y[b]
            val length = sqrt(dx * dx + dy * dy)
            if (length < 1e-9f) continue
            val constraint = length - restLength[k]
            val alpha = if (constraint < 0f) compressionAlpha[k] else stretchAlpha[k]
            val delta = (-constraint - alpha * stretchLambda[k]) / (w + alpha)
            stretchLambda[k] += delta
            val nx = dx / length
            val ny = dy / length
            s.x[a] += wa * delta * nx; s.y[a] += wa * delta * ny
            s.x[b] -= wb * delta * nx; s.y[b] -= wb * delta * ny
        }
    }

    private fun solveTriangles(h: Float, reverse: Boolean) {
        val s = state
        val h2 = h * h
        for (step in 0 until triangles.size) {
            val k = if (reverse) triangles.size - 1 - step else step
            val rest = restArea[k]
            if (rest * rest < 1e-8f) continue
            val sign = if (rest > 0f) 1f else -1f
            val a = triangles.a[k]; val b = triangles.b[k]; val c = triangles.c[k]
            val wa = mobility(a); val wb = mobility(b); val wc = mobility(c)
            if (wa + wb + wc == 0f) continue
            val compliance = triangles.areaCompliance[k]
            if (compliance.isFinite()) {
                area(k, a, b, c, wa, wb, wc, sign, abs(rest), compliance / h2, areaLambda, unilateral = false)
            }
            area(k, a, b, c, wa, wb, wc, sign, abs(rest) * TriangleConstraints.MIN_AREA, 0f, flipLambda, unilateral = true)
        }
    }

    /** Pulls triangle [k]'s area (signed by [sign]) toward [target]; [unilateral] only pushes it up to it. */
    private fun area(k: Int, a: Int, b: Int, c: Int, wa: Float, wb: Float, wc: Float, sign: Float, target: Float, alpha: Float,
                     lambda: FloatArray, unilateral: Boolean) {
        val s = state
        val xa = s.x[a]; val ya = s.y[a]; val xb = s.x[b]; val yb = s.y[b]; val xc = s.x[c]; val yc = s.y[c]
        val value = sign * ((xb - xa) * (yc - ya) - (xc - xa) * (yb - ya)) / 2f
        val constraint = value - target
        if (unilateral && constraint >= 0f) return
        // d(area)/d corner: half the opposite edge turned a quarter.
        val gax = sign * (yb - yc) / 2f; val gay = sign * (xc - xb) / 2f
        val gbx = sign * (yc - ya) / 2f; val gby = sign * (xa - xc) / 2f
        val gcx = sign * (ya - yb) / 2f; val gcy = sign * (xb - xa) / 2f
        val w = wa * (gax * gax + gay * gay) + wb * (gbx * gbx + gby * gby) + wc * (gcx * gcx + gcy * gcy)
        if (w < 1e-12f) return
        val delta = (-constraint - alpha * lambda[k]) / (w + alpha)
        lambda[k] += delta
        s.x[a] += wa * delta * gax; s.y[a] += wa * delta * gay
        s.x[b] += wb * delta * gbx; s.y[b] += wb * delta * gby
        s.x[c] += wc * delta * gcx; s.y[c] += wc * delta * gcy
    }

    /**
     * How far triangle [k] has turned from its rest shape, as [turnCos] and [turnSin], with the gradient of
     * its angle over its corners a, b, c in [turnGrad] (x, y each); false when it has no rest shape.
     */
    private fun turn(k: Int): Boolean {
        val s = state
        val o = k * 4
        val p = restInverse[o]; val q = restInverse[o + 1]; val r = restInverse[o + 2]; val t = restInverse[o + 3]
        if (p == 0f && q == 0f && r == 0f && t == 0f) return false
        val a = triangles.a[k]; val b = triangles.b[k]; val c = triangles.c[k]
        val e1x = s.x[b] - s.x[a]; val e1y = s.y[b] - s.y[a]
        val e2x = s.x[c] - s.x[a]; val e2y = s.y[c] - s.y[a]
        // F = [e1 e2]·Dm⁻¹; its rotation is atan2(F10 - F01, F00 + F11).
        val cs = e1x * p + e2x * r + e1y * q + e2y * t
        val sn = e1y * p + e2y * r - e1x * q - e2x * t
        val norm = cs * cs + sn * sn
        if (norm < 1e-12f) return false
        // dθ = (cs·d sn - sn·d cs) / (cs² + sn²), both linear in the corners.
        val bx = (cs * -q - sn * p) / norm; val by = (cs * p - sn * q) / norm
        val cx = (cs * -t - sn * r) / norm; val cy = (cs * r - sn * t) / norm
        turnGrad[0] = -(bx + cx); turnGrad[1] = -(by + cy)
        turnGrad[2] = bx; turnGrad[3] = by
        turnGrad[4] = cx; turnGrad[5] = cy
        turnCos = cs; turnSin = sn
        return true
    }

    private fun solveBends(reverse: Boolean) {
        val s = state
        for (step in 0 until bends.size) {
            val k = if (reverse) bends.size - 1 - step else step
            if (!activeBends[k]) continue
            val t1 = bends.t1[k]; val t2 = bends.t2[k]
            val count = bendCounts[k]
            val offset = k * 6
            if (!turn(t1)) continue
            accumulateBend(k, 0, 1f)
            val c1 = turnCos; val s1 = turnSin
            if (!turn(t2)) continue
            accumulateBend(k, 3, -1f)
            // The first rotation less the second, within ±π: one atan2 of the two (cos, sin) pairs' product
            // instead of one per triangle; the library's atan2 was most of a step's time.
            val constraint = atan2(s1 * turnCos - c1 * turnSin, c1 * turnCos + s1 * turnSin)
            var w = 0f
            for (j in 0 until count) w += mobility(bendCorners[offset + j]) * (bendGx[j] * bendGx[j] + bendGy[j] * bendGy[j])
            if (w < 1e-12f) continue
            val alpha = bendAlpha[k]
            // A bend is visited once per substep, so its multiplier is still at its initial zero.
            val delta = (-constraint - alpha * 0f) / (w + alpha)
            for (j in 0 until count) {
                val i = bendCorners[offset + j]
                val wi = mobility(i)
                s.x[i] += wi * delta * bendGx[j]; s.y[i] += wi * delta * bendGy[j]
            }
        }
    }

    private fun accumulateBend(k: Int, offset: Int, sign: Float) {
        for (j in 0..2) {
            val at = k * 6 + offset + j
            val slot = bendSlots[at]
            val gx = turnGrad[j * 2] * sign; val gy = turnGrad[j * 2 + 1] * sign
            if (bendFirst[at]) { bendGx[slot] = gx; bendGy[slot] = gy }
            else { bendGx[slot] += gx; bendGy[slot] += gy }
        }
    }

    private fun solveWelds(h: Float, reverse: Boolean) {
        val s = state
        val h2 = h * h
        for (step in 0 until welds.size) {
            val k = if (reverse) welds.size - 1 - step else step
            val a = welds.a[k]
            val b = welds.b[k]
            // Each side's share of the pull, as Cubism weights it, limited by whether it can move at all.
            val wa = mobility(a) * welds.weightA[k]
            val wb = mobility(b) * welds.weightB[k]
            val w = wa + wb
            if (w == 0f) continue
            val alpha = welds.compliance[k] / h2
            for (axis in 0..1) {
                val offset = if (axis == 0) s.x[a] - s.x[b] else s.y[a] - s.y[b]
                val slot = k * 2 + axis
                val delta = (-offset - alpha * weldLambda[slot]) / (w + alpha)
                weldLambda[slot] += delta
                if (axis == 0) { s.x[a] += wa * delta; s.x[b] -= wb * delta } else { s.y[a] += wa * delta; s.y[b] -= wb * delta }
            }
        }
    }

    private fun solvePins(h: Float) {
        val s = state
        val h2 = h * h
        for (i in 0 until n) {
            val weight = pinWeight[i]
            if (weight <= 0f || kinematic(i)) continue
            // Per unit mass, so a soft pin springs back alike however finely the mesh is cut.
            val compliance = settings.pinCompliance * (1f - weight) / weight * s.invMass[i]
            attach(i, s.stepAnchorX[i], s.stepAnchorY[i], compliance / h2, pinLambda)
        }
    }

    private fun solveGoals(h: Float, angle: Float) {
        val s = state
        val h2 = h * h
        val cosA = cos(angle)
        val sinA = sin(angle)
        for (i in 0 until n) {
            val compliance = goalCompliance[i]
            if (!compliance.isFinite() || kinematic(i)) continue
            val ox = s.goalOffsetX[i] * cosA - s.goalOffsetY[i] * sinA
            val oy = s.goalOffsetX[i] * sinA + s.goalOffsetY[i] * cosA
            attach(i, s.stepGoalX[i] + ox, s.stepGoalY[i] + oy, compliance / h2, goalLambda)
        }
    }

    /** A zero-length spring from particle [i] to a moving point, one XPBD update per axis. */
    private fun attach(i: Int, tx: Float, ty: Float, alpha: Float, lambda: FloatArray) {
        val s = state
        val w = s.invMass[i]
        if (w == 0f) return
        val dxDelta = (-(s.x[i] - tx) - alpha * lambda[i * 2]) / (w + alpha)
        lambda[i * 2] += dxDelta
        s.x[i] += w * dxDelta
        val dyDelta = (-(s.y[i] - ty) - alpha * lambda[i * 2 + 1]) / (w + alpha)
        lambda[i * 2 + 1] += dyDelta
        s.y[i] += w * dyDelta
    }

    /**
     * Resolves all active colliders cleanly across all three collision modes:
     * - [PlacedCollider.MODE_EXCLUDE]: full 2D solid exterior exclusion with swept segment CCD (zero tunneling).
     * - [PlacedCollider.MODE_SIDE_ENVELOPE]: 2.5D layered cloth-over-body (e.g. skirt over extended legs/hips);
     *   interior particles (`sideEdge == 0`) hang naturally in front, while left/right silhouette edges stay outside
     *   the combined horizontal envelope `[minLeft(y), maxRight(y)]` of all active side-envelope colliders.
     * - [PlacedCollider.MODE_ONE_WAY_FLOOR]: top-contour support shelf for particles descending from above.
     */
    private fun inOpenArc(nx: Float, ny: Float, startDeg: Float, sweepDeg: Float): Boolean {
        if (sweepDeg <= 0f) return false
        if (sweepDeg >= 359.5f) return true
        val deg = ((atan2(ny, nx) * (180.0 / kotlin.math.PI)).toFloat() % 360f + 360f) % 360f
        val rel = ((deg - startDeg) % 360f + 360f) % 360f
        return rel <= sweepDeg
    }

    private fun solveCollisions(frameAngle: Float) {
        val s = state
        if (s.stepColliders.isEmpty() && s.stepWalls.isEmpty()) return
        val cosF = cos(frameAngle)
        val sinF = sin(frameAngle)
        var hasSideEnvelope = false
        for (c in s.stepColliders) {
            if (c.mode == PlacedCollider.MODE_SIDE_ENVELOPE) {
                hasSideEnvelope = true
                break
            }
        }
        for (i in 0 until n) {
            if (kinematic(i)) continue
            val kind = s.collKind[i]
            val pWeight = if (kind == SimState.COLL_AUTO) 1f else s.collWeight[i].coerceIn(0f, 1f)
            if (kind == SimState.COLL_NONE || pWeight <= 1e-4f) continue
            val px0 = s.px[i]
            val py0 = s.py[i]

            // ── Artist-painted DIRECTED keep-out edge (e.g. left/right skirt edge, slit edge, drape) ──
            if (kind == SimState.COLL_DIRECTED) {
                val rdx = s.collDirX[i]; val rdy = s.collDirY[i]
                val nx = rdx * cosF - rdy * sinF
                val ny = rdx * sinF + rdy * cosF
                val nLen = sqrt(nx * nx + ny * ny)
                if (nLen > 1e-5f) {
                    val ux = nx / nLen; val uy = ny / nLen
                    val tx = uy; val ty = -ux
                    val u1 = s.x[i] * tx + s.y[i] * ty
                    val v1 = s.x[i] * ux + s.y[i] * uy
                    val u0 = px0 * tx + py0 * ty
                    val v0 = px0 * ux + py0 * uy
                    var maxV = Float.NEGATIVE_INFINITY
                    var minV = Float.POSITIVE_INFINITY
                    var maxFriction = 0f
                    var maxStiff = 0f
                    var maxRest = 0f
                    var hitAny = false
                    for (c in s.stepColliders) {
                        if (inOpenArc(ux, uy, c.openArcStart, c.openArcSweep)) continue
                        val rot = PlacedCollider(
                            c.ax * tx + c.ay * ty, c.ax * ux + c.ay * uy,
                            c.bx * tx + c.by * ty, c.bx * ux + c.by * uy,
                            c.radiusA, c.radiusB, c.friction, c.mode, c.stiffness, c.restitution, 90f,
                        )
                        val topV = capsuleTopY(rot, u1) ?: continue
                        val botV = capsuleBottomY(rot, u1) ?: topV
                        if (topV > maxV) maxV = topV
                        if (botV < minV) minV = botV
                        if (c.friction > maxFriction) maxFriction = c.friction
                        if (c.stiffness > maxStiff) maxStiff = c.stiffness
                        if (c.restitution > maxRest) maxRest = c.restitution
                        hitAny = true
                    }
                    for (w in s.stepWalls) {
                        val segs = w.segmentCount
                        for (k in 0 until segs) {
                            if (k < w.openSegments.size && w.openSegments[k]) continue
                            val ax = w.points[k * 2]; val ay = w.points[k * 2 + 1]
                            val bx = w.points[(k + 1) * 2]; val by = w.points[(k + 1) * 2 + 1]
                            val au = ax * tx + ay * ty; val av = ax * ux + ay * uy
                            val bu = bx * tx + by * ty; val bv = bx * ux + by * uy
                            if ((au <= u1 && bu >= u1) || (bu <= u1 && au >= u1)) {
                                val du = bu - au
                                val iv = if (abs(du) > 1e-6f) av + (u1 - au) * (bv - av) / du else maxOf(av, bv)
                                if (iv > maxV) maxV = iv
                                if (iv < minV) minV = iv
                                if (w.friction > maxFriction) maxFriction = w.friction
                                if (w.stiffness > maxStiff) maxStiff = w.stiffness
                                if (w.restitution > maxRest) maxRest = w.restitution
                                hitAny = true
                            }
                        }
                    }
                    if (hitAny && v1 < maxV) {
                        val stiff = (maxStiff.coerceIn(0.05f, 1f) * pWeight).coerceIn(0.05f, 1f)
                        val vn = v1 - v0
                        val vNew = v1 + (maxV - v1) * stiff
                        val uNew = if (maxFriction > 0f) u0 + (u1 - u0) * (1f - maxFriction) else u1
                        s.x[i] = uNew * tx + vNew * ux
                        s.y[i] = uNew * ty + vNew * uy
                        if (maxRest > 0f && vn < 0f) {
                            s.px[i] += ux * vn * maxRest
                            s.py[i] += uy * vn * maxRest
                        }
                    }
                }
                continue
            }

            // 1. Legacy automatic 2.5D SideEnvelope pass (when particle has COLL_AUTO).
            if (kind == SimState.COLL_AUTO && hasSideEnvelope && s.sideEdge[i] != 0) {
                val py = s.y[i]
                var envLeft = Float.POSITIVE_INFINITY
                var envRight = Float.NEGATIVE_INFINITY
                var maxFriction = 0f
                var maxStiffness = 0f
                var hitAny = false
                for (c in s.stepColliders) {
                    if (c.mode != PlacedCollider.MODE_SIDE_ENVELOPE) continue
                    val span = capsuleHorizontalSpan(c, py) ?: continue
                    if (span.first < envLeft) envLeft = span.first
                    if (span.second > envRight) envRight = span.second
                    if (c.friction > maxFriction) maxFriction = c.friction
                    if (c.stiffness > maxStiffness) maxStiffness = c.stiffness
                    hitAny = true
                }
                if (hitAny) {
                    val stiff = maxStiffness.coerceIn(0.05f, 1f)
                    if (s.sideEdge[i] < 0) {
                        if (s.x[i] > envLeft) {
                            s.x[i] = s.x[i] + (envLeft - s.x[i]) * stiff
                            if (maxFriction > 0f) s.y[i] = py0 + (s.y[i] - py0) * (1f - maxFriction)
                        }
                    } else {
                        if (s.x[i] < envRight) {
                            s.x[i] = s.x[i] + (envRight - s.x[i]) * stiff
                            if (maxFriction > 0f) s.y[i] = py0 + (s.y[i] - py0) * (1f - maxFriction)
                        }
                    }
                }
            }

            // 2. Per-collider Exclude / OneWay / Contain / ForceField passes (with painted weight & openArc/inside support).
            for (c in s.stepColliders) {
                val stiff = (c.stiffness.coerceIn(0.05f, 1f) * pWeight).coerceIn(0.05f, 1f)
                val effectiveMode = when {
                    c.inside -> PlacedCollider.MODE_CONTAIN
                    kind == SimState.COLL_SOLID -> PlacedCollider.MODE_EXCLUDE
                    else -> c.mode
                }
                when (effectiveMode) {
                    PlacedCollider.MODE_SIDE_ENVELOPE -> continue
                    PlacedCollider.MODE_ONE_WAY_FLOOR -> {
                        val rad = c.normalAngle * (kotlin.math.PI / 180.0)
                        val nx = cos(rad).toFloat()
                        val ny = sin(rad).toFloat()
                        val tx = ny
                        val ty = -nx
                        val rot = if (abs(c.normalAngle - 90f) < 1e-3f) c else PlacedCollider(
                            c.ax * tx + c.ay * ty, c.ax * nx + c.ay * ny,
                            c.bx * tx + c.by * ty, c.bx * nx + c.by * ny,
                            c.radiusA, c.radiusB, c.friction, c.mode, c.stiffness, c.restitution, 90f,
                        )
                        val u0 = px0 * tx + py0 * ty
                        val v0 = px0 * nx + py0 * ny
                        val u1 = s.x[i] * tx + s.y[i] * ty
                        val v1 = s.x[i] * nx + s.y[i] * ny
                        val topV = capsuleTopY(rot, u1) ?: continue
                        if (v0 >= topV - 8f && v1 < topV) {
                            val vn = v1 - v0
                            val vNew = v1 + (topV - v1) * stiff
                            val uNew = if (c.friction > 0f) u0 + (u1 - u0) * (1f - c.friction) else u1
                            s.x[i] = uNew * tx + vNew * nx
                            s.y[i] = uNew * ty + vNew * ny
                            if (c.restitution > 0f && vn < 0f) {
                                s.px[i] += nx * vn * c.restitution
                                s.py[i] += ny * vn * c.restitution
                            }
                        }
                    }
                    PlacedCollider.MODE_CONTAIN -> {
                        val ex = c.bx - c.ax; val ey = c.by - c.ay
                        val length2 = ex * ex + ey * ey
                        val tCap = if (length2 > 1e-12f) (((s.x[i] - c.ax) * ex + (s.y[i] - c.ay) * ey) / length2).coerceIn(0f, 1f) else 0f
                        val cx = c.ax + ex * tCap; val cy = c.ay + ey * tCap
                        val radius = c.radiusA + (c.radiusB - c.radiusA) * tCap
                        val dx = s.x[i] - cx; val dy = s.y[i] - cy
                        val distance = sqrt(dx * dx + dy * dy)
                        if (distance <= radius || distance <= 1e-6f) continue
                        val outNx = dx / distance; val outNy = dy / distance
                        if (inOpenArc(outNx, outNy, c.openArcStart, c.openArcSweep)) continue
                        val nx = -outNx; val ny = -outNy
                        val vn = (s.x[i] - px0) * nx + (s.y[i] - py0) * ny
                        val targetX = cx + outNx * radius
                        val targetY = cy + outNy * radius
                        s.x[i] = s.x[i] + (targetX - s.x[i]) * stiff
                        s.y[i] = s.y[i] + (targetY - s.y[i]) * stiff
                        if (c.friction > 0f) {
                            val mx = s.x[i] - px0; val my = s.y[i] - py0
                            val along = mx * -ny + my * nx
                            s.x[i] -= -ny * along * c.friction; s.y[i] -= nx * along * c.friction
                        }
                        if (c.restitution > 0f && vn < 0f) {
                            s.px[i] += nx * vn * c.restitution
                            s.py[i] += ny * vn * c.restitution
                        }
                    }
                    PlacedCollider.MODE_FORCE_FIELD -> {
                        val ex = c.bx - c.ax; val ey = c.by - c.ay
                        val length2 = ex * ex + ey * ey
                        val tCap = if (length2 > 1e-12f) (((s.x[i] - c.ax) * ex + (s.y[i] - c.ay) * ey) / length2).coerceIn(0f, 1f) else 0f
                        val cx = c.ax + ex * tCap; val cy = c.ay + ey * tCap
                        val radius = c.radiusA + (c.radiusB - c.radiusA) * tCap
                        val outerR = radius * 1.45f
                        val dx = s.x[i] - cx; val dy = s.y[i] - cy
                        val distance = sqrt(dx * dx + dy * dy)
                        if (distance >= outerR) continue
                        val nx = if (distance > 1e-6f) dx / distance else 0f
                        val ny = if (distance > 1e-6f) dy / distance else 1f
                        if (inOpenArc(nx, ny, c.openArcStart, c.openArcSweep)) continue
                        val falloff = (1f - distance / outerR).coerceIn(0f, 1f)
                        val push = (outerR - distance) * falloff * stiff * 0.45f
                        s.x[i] += nx * push
                        s.y[i] += ny * push
                        if (c.friction > 0f) {
                            val damp = c.friction * falloff * 0.5f
                            val mx = s.x[i] - px0; val my = s.y[i] - py0
                            val along = mx * -ny + my * nx
                            s.x[i] -= -ny * along * damp; s.y[i] -= nx * along * damp
                        }
                    }
                    else -> {
                        // Swept segment-vs-capsule CCD: prevents high-speed tunneling at any FPS.
                        val ex = c.bx - c.ax; val ey = c.by - c.ay
                        val length2 = ex * ex + ey * ey
                        val vx = s.x[i] - px0; val vy = s.y[i] - py0
                        val v2 = vx * vx + vy * vy
                        var tCap = if (length2 > 1e-12f) (((s.x[i] - c.ax) * ex + (s.y[i] - c.ay) * ey) / length2).coerceIn(0f, 1f) else 0f
                        var cx = c.ax + ex * tCap; var cy = c.ay + ey * tCap
                        var radius = c.radiusA + (c.radiusB - c.radiusA) * tCap
                        var dx = s.x[i] - cx; var dy = s.y[i] - cy
                        var distance = sqrt(dx * dx + dy * dy)
                        var tunneled = false
                        if (distance >= radius && v2 > 1e-6f) {
                            val sMid = if (length2 > 1e-12f) {
                                val wx = px0 - c.ax; val wy = py0 - c.ay
                                val a = v2; val b = vx * ex + vy * ey; val e = length2
                                val d = vx * wx + vy * wy; val f = ex * wx + ey * wy
                                val denom = a * e - b * b
                                if (denom > 1e-9f) ((b * f - d * e) / denom).coerceIn(0f, 1f) else 0.5f
                            } else {
                                (((c.ax - px0) * vx + (c.ay - py0) * vy) / v2).coerceIn(0f, 1f)
                            }
                            val mx = px0 + vx * sMid; val my = py0 + vy * sMid
                            val tc = if (length2 > 1e-12f) (((mx - c.ax) * ex + (my - c.ay) * ey) / length2).coerceIn(0f, 1f) else 0f
                            val qx = c.ax + ex * tc; val qy = c.ay + ey * tc
                            val rc = c.radiusA + (c.radiusB - c.radiusA) * tc
                            val dmx = mx - qx; val dmy = my - qy
                            if (dmx * dmx + dmy * dmy < rc * rc) {
                                tunneled = true
                                tCap = tc; cx = qx; cy = qy; radius = rc
                                dx = px0 - cx; dy = py0 - cy
                                distance = sqrt(dx * dx + dy * dy)
                            }
                        }
                        if (distance >= radius && !tunneled) continue
                        val nx = if (distance > 1e-6f) dx / distance else 0f
                        val ny = if (distance > 1e-6f) dy / distance else 1f
                        if (inOpenArc(nx, ny, c.openArcStart, c.openArcSweep)) continue
                        val vn = vx * nx + vy * ny
                        val targetX = cx + nx * radius
                        val targetY = cy + ny * radius
                        s.x[i] = s.x[i] + (targetX - s.x[i]) * stiff
                        s.y[i] = s.y[i] + (targetY - s.y[i]) * stiff
                        if (c.friction > 0f) {
                            val mx = s.x[i] - px0; val my = s.y[i] - py0
                            val along = mx * -ny + my * nx
                            s.x[i] -= -ny * along * c.friction; s.y[i] -= nx * along * c.friction
                        }
                        if (c.restitution > 0f && vn < 0f) {
                            s.px[i] += nx * vn * c.restitution
                            s.py[i] += ny * vn * c.restitution
                        }
                    }
                }
            }

            // 3. Freehand polyline barrier walls (active segments with one-sided or two-sided CCD).
            for (w in s.stepWalls) {
                val segs = w.segmentCount
                val stiff = (w.stiffness.coerceIn(0.05f, 1f) * pWeight).coerceIn(0.05f, 1f)
                val wallMargin = 1.5f
                for (k in 0 until segs) {
                    if (k < w.openSegments.size && w.openSegments[k]) continue
                    val ax = w.points[k * 2]; val ay = w.points[k * 2 + 1]
                    val bx = w.points[(k + 1) * 2]; val by = w.points[(k + 1) * 2 + 1]
                    val ex = bx - ax; val ey = by - ay
                    val len2 = ex * ex + ey * ey
                    if (len2 <= 1e-8f) continue
                    val invLen = 1f / sqrt(len2)
                    // Left-hand normal (-ey, ex) in world Y-up; flipped when flipNormal is true
                    var nx = -ey * invLen
                    var ny = ex * invLen
                    if (w.flipNormal) { nx = -nx; ny = -ny }

                    val tProj = (((s.x[i] - ax) * ex + (s.y[i] - ay) * ey) / len2).coerceIn(0f, 1f)
                    val cx = ax + ex * tProj; val cy = ay + ey * tProj
                    val side0 = (px0 - ax) * nx + (py0 - ay) * ny
                    val side1 = (s.x[i] - ax) * nx + (s.y[i] - ay) * ny
                    val dx = s.x[i] - cx; val dy = s.y[i] - cy
                    val dist = sqrt(dx * dx + dy * dy)
                    val crossed = segmentsIntersect2d(px0, py0, s.x[i], s.y[i], ax, ay, bx, by)

                    if (w.twoSided) {
                        if (!crossed && dist >= wallMargin) continue
                        val sign = if (side0 >= 0f) 1f else -1f
                        val pushNx = nx * sign; val pushNy = ny * sign
                        val vn = (s.x[i] - px0) * pushNx + (s.y[i] - py0) * pushNy
                        val targetX = cx + pushNx * wallMargin
                        val targetY = cy + pushNy * wallMargin
                        s.x[i] = s.x[i] + (targetX - s.x[i]) * stiff
                        s.y[i] = s.y[i] + (targetY - s.y[i]) * stiff
                        if (w.friction > 0f) {
                            val mx = s.x[i] - px0; val my = s.y[i] - py0
                            val along = mx * -pushNy + my * pushNx
                            s.x[i] -= -pushNy * along * w.friction; s.y[i] -= pushNx * along * w.friction
                        }
                        if (w.restitution > 0f && vn < 0f) {
                            s.px[i] += pushNx * vn * w.restitution
                            s.py[i] += pushNy * vn * w.restitution
                        }
                    } else {
                        // One-sided wall: only catches particles approaching from the +normal side
                        if (side0 < -6f || side1 >= wallMargin) continue
                        if (!crossed && (tProj <= 0f || tProj >= 1f) && dist >= wallMargin) continue
                        val vn = side1 - side0
                        val targetX = cx + nx * wallMargin
                        val targetY = cy + ny * wallMargin
                        s.x[i] = s.x[i] + (targetX - s.x[i]) * stiff
                        s.y[i] = s.y[i] + (targetY - s.y[i]) * stiff
                        if (w.friction > 0f) {
                            val mx = s.x[i] - px0; val my = s.y[i] - py0
                            val along = mx * -ny + my * nx
                            s.x[i] -= -ny * along * w.friction; s.y[i] -= nx * along * w.friction
                        }
                        if (w.restitution > 0f && vn < 0f) {
                            s.px[i] += nx * vn * w.restitution
                            s.py[i] += ny * vn * w.restitution
                        }
                    }
                }
            }
        }
    }

    private fun segmentsIntersect2d(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float): Boolean {
        fun orient(px: Float, py: Float, qx: Float, qy: Float, rx: Float, ry: Float) =
            (qx - px) * (ry - py) - (qy - py) * (rx - px)
        val o1 = orient(ax, ay, bx, by, cx, cy)
        val o2 = orient(ax, ay, bx, by, dx, dy)
        val o3 = orient(cx, cy, dx, dy, ax, ay)
        val o4 = orient(cx, cy, dx, dy, bx, by)
        return (o1 * o2 < 0f) && (o3 * o4 < 0f)
    }

    private fun capsuleBottomY(c: PlacedCollider, px: Float): Float? {
        val flipped = PlacedCollider(c.ax, -c.ay, c.bx, -c.by, c.radiusA, c.radiusB, c.friction, c.mode)
        return capsuleTopY(flipped, px)?.let { -it }
    }

    /** Exact horizontal extent `(minX, maxX)` of tapered capsule [c] at scanline height [py], or null if disjoint. */
    private fun capsuleHorizontalSpan(c: PlacedCollider, py: Float): Pair<Float, Float>? {
        val minY = minOf(c.ay - c.radiusA, c.by - c.radiusB)
        val maxY = maxOf(c.ay + c.radiusA, c.by + c.radiusB)
        if (py < minY || py > maxY) return null
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        val dya = py - c.ay
        if (abs(dya) <= c.radiusA) {
            val hw = sqrt((c.radiusA * c.radiusA - dya * dya).coerceAtLeast(0f))
            left = minOf(left, c.ax - hw); right = maxOf(right, c.ax + hw)
        }
        val dyb = py - c.by
        if (abs(dyb) <= c.radiusB) {
            val hw = sqrt((c.radiusB * c.radiusB - dyb * dyb).coerceAtLeast(0f))
            left = minOf(left, c.bx - hw); right = maxOf(right, c.bx + hw)
        }
        val ex = c.bx - c.ax; val ey = c.by - c.ay
        val dist = sqrt(ex * ex + ey * ey)
        if (dist > abs(c.radiusA - c.radiusB) + 1e-3f) {
            val baseAngle = atan2(ey, ex)
            val beta = kotlin.math.acos(((c.radiusA - c.radiusB) / dist).coerceIn(-1f, 1f))
            for (angle in floatArrayOf(baseAngle - beta, baseAngle + beta)) {
                val ux = cos(angle); val uy = sin(angle)
                val x0 = c.ax + ux * c.radiusA; val y0 = c.ay + uy * c.radiusA
                val x1 = c.bx + ux * c.radiusB; val y1 = c.by + uy * c.radiusB
                if ((y0 <= py && y1 >= py) || (y1 <= py && y0 >= py)) {
                    val segDy = y1 - y0
                    val ix = if (abs(segDy) > 1e-5f) x0 + (py - y0) * (x1 - x0) / segDy else (x0 + x1) * 0.5f
                    left = minOf(left, ix); right = maxOf(right, ix)
                }
            }
        }
        return if (left <= right && left.isFinite()) left to right else null
    }

    /** Exact top-surface Y of tapered capsule [c] at horizontal coordinate [px], or null if disjoint. */
    private fun capsuleTopY(c: PlacedCollider, px: Float): Float? {
        val minX = minOf(c.ax - c.radiusA, c.bx - c.radiusB)
        val maxX = maxOf(c.ax + c.radiusA, c.bx + c.radiusB)
        if (px < minX || px > maxX) return null
        var top = Float.NEGATIVE_INFINITY
        val dxa = px - c.ax
        if (abs(dxa) <= c.radiusA) top = maxOf(top, c.ay + sqrt((c.radiusA * c.radiusA - dxa * dxa).coerceAtLeast(0f)))
        val dxb = px - c.bx
        if (abs(dxb) <= c.radiusB) top = maxOf(top, c.by + sqrt((c.radiusB * c.radiusB - dxb * dxb).coerceAtLeast(0f)))
        val ex = c.bx - c.ax; val ey = c.by - c.ay
        val dist = sqrt(ex * ex + ey * ey)
        if (dist > abs(c.radiusA - c.radiusB) + 1e-3f) {
            val baseAngle = atan2(ey, ex)
            val beta = kotlin.math.acos(((c.radiusA - c.radiusB) / dist).coerceIn(-1f, 1f))
            for (angle in floatArrayOf(baseAngle - beta, baseAngle + beta)) {
                val ux = cos(angle); val uy = sin(angle)
                val x0 = c.ax + ux * c.radiusA; val y0 = c.ay + uy * c.radiusA
                val x1 = c.bx + ux * c.radiusB; val y1 = c.by + uy * c.radiusB
                if ((x0 <= px && x1 >= px) || (x1 <= px && x0 >= px)) {
                    val segDx = x1 - x0
                    val iy = if (abs(segDx) > 1e-5f) y0 + (px - x0) * (y1 - y0) / segDx else maxOf(y0, y1)
                    top = maxOf(top, iy)
                }
            }
        }
        return if (top.isFinite()) top else null
    }

    private fun solveLongRange(reverse: Boolean) {
        val s = state
        for (step in 0 until longRange.size) {
            val k = if (reverse) longRange.size - 1 - step else step
            val i = longRange.particle[k]
            if (kinematic(i)) continue
            val r = longRange.root[k]
            val dx = s.x[i] - s.x[r]
            val dy = s.y[i] - s.y[r]
            val length = sqrt(dx * dx + dy * dy)
            val limit = longRange.maxDistance[k]
            if (length <= limit || length < 1e-9f) continue
            val k2 = limit / length
            s.x[i] = s.x[r] + dx * k2
            s.y[i] = s.y[r] + dy * k2
        }
    }

    private fun updateVelocities(h: Float) {
        val s = state
        for (i in 0 until n) {
            s.vx[i] = (s.x[i] - s.px[i]) / h
            s.vy[i] = (s.y[i] - s.py[i]) / h
        }
    }

    /** Largest relative stretch over [stretch] constraints against their live rest length, for tests and the bake report. */
    fun maxStretch(): Float {
        var worst = 0f
        for (k in 0 until stretch.size) {
            val dx = state.x[stretch.a[k]] - state.x[stretch.b[k]]
            val dy = state.y[stretch.a[k]] - state.y[stretch.b[k]]
            val rest = restLength[k]
            if (rest > 1e-6f) worst = max(worst, sqrt(dx * dx + dy * dy) / rest - 1f)
        }
        return worst
    }

    /** The smallest signed area over [triangles] as a share of its rest area (below 0 is turned over), for tests. */
    fun minAreaRatio(): Float {
        var least = Float.MAX_VALUE
        val s = state
        for (k in 0 until triangles.size) {
            val rest = restArea[k]
            if (rest * rest < 1e-8f) continue
            val a = triangles.a[k]; val b = triangles.b[k]; val c = triangles.c[k]
            val value = ((s.x[b] - s.x[a]) * (s.y[c] - s.y[a]) - (s.x[c] - s.x[a]) * (s.y[b] - s.y[a])) / 2f
            least = minOf(least, value / rest)
        }
        return if (least == Float.MAX_VALUE) 1f else least
    }

    /** Triangle [k]'s turn from rest and its gradient over corners a, b, c; for tests. */
    internal fun turnOf(k: Int): Pair<Float, FloatArray> {
        hasHeldRest = false
        measureRest()
        val angle = if (turn(k)) atan2(turnSin, turnCos) else Float.NaN
        return angle to turnGrad.copyOf()
    }
}
