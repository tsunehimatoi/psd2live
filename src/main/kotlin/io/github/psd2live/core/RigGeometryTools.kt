package io.github.psd2live.core

import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.meshBlendStateRig
import io.github.psd2live.rig.model.rotationBlendDeltasRig
import io.github.psd2live.rig.model.warpBlendDeltasRig
import io.github.psd2live.rig.model.cellsByLinearIndex
import io.github.psd2live.rig.model.gridCorners
import io.github.psd2live.rig.model.*
import io.github.psd2live.util.IdentityWeakCache
import kotlin.math.*

/** Geometry stays in parent-local units; selectors use a stable normalized rest domain. */
internal object RigGeometryTools {
    internal class ParamIndex(parameters: List<Parameter>) {
        val paramsByRawId: Map<String, Parameter> = HashMap<String, Parameter>(parameters.size * 2).apply {
            for (p in parameters) put(p.id.raw, p)
        }
        val defaultsById: Map<ParameterId, Float> = HashMap<ParameterId, Float>(parameters.size * 2).apply {
            for (p in parameters) put(p.id, p.default)
        }
        val defaultsByRawId: Map<String, Float> = HashMap<String, Float>(parameters.size * 2).apply {
            for (p in parameters) put(p.id.raw, p.default)
        }
    }

    private val paramIndexCache = IdentityWeakCache<List<Parameter>, ParamIndex>()
    private val deformerIndexCache = IdentityWeakCache<List<Deformer>, Map<String, Deformer>>()
    private val domainCache = IdentityWeakCache<FloatArray, FloatArray>()

    internal fun paramIndex(model: PuppetModel): ParamIndex =
        paramIndexCache.getOrPut(model.parameters) { ParamIndex(model.parameters) }

    private fun deformerById(model: PuppetModel, id: String): Deformer? {
        val map = deformerIndexCache.getOrPut(model.deformers) {
            HashMap<String, Deformer>(model.deformers.size * 2).apply {
                for (d in model.deformers) put(d.id.raw, d)
            }
        }
        return map[id]
    }

    private fun drawableById(model: PuppetModel, id: String): Drawable? {
        val drawables = model.drawables
        for (i in drawables.indices) {
            val d = drawables[i]
            if (d.id.raw == id) return d
        }
        return null
    }

    private fun normalizedDomain(base: FloatArray): FloatArray =
        domainCache.getOrPut(base) {
            val b = bounds(base)
            val minX = b[0]; val minY = b[1]; val invW = 1f / b[2]; val invH = 1f / b[3]
            val domain = FloatArray(base.size)
            var i = 0
            while (i + 1 < base.size) {
                domain[i] = (base[i] - minX) * invW
                domain[i + 1] = (base[i + 1] - minY) * invH
                i += 2
            }
            domain
        }

    fun rotationHandleLength(model: PuppetModel, rotation: Deformer.Rotation): Float =
        rotation.handleLength ?: 100f

    data class Geometry(val points: FloatArray, val base: FloatArray, val domain: FloatArray,
        val rows: Int?, val columns: Int?, val axes: List<KeyformAxis>, val keyCount: Int,
        val name: String, val parent: String?, val rotationAngle: Float? = null)

    /**
     * [pose] reduced to what [kind] [id]'s [geometry] reads, as Cubism keeps an edit to the object's own keyform: its
     * keyform axes, its blend shapes' parameters and limits, and [key]'s parameters, each away from its default (left
     * out, a parameter reads its default). The geometry at the result is the geometry at [pose]; a parameter that only
     * moves the target through its parents - a swing or simulation the generators add after the journal - is not
     * recorded. [pose] itself when the target is not in [model].
     */
    fun referencePose(model: PuppetModel, kind: String, id: String, key: Map<String, Float>, pose: Map<String, Float>): Map<String, Float> {
        val pIndex = paramIndex(model)
        fun BlendShapeBinding<*>.reads() = listOf(parameterId.raw) + limits.map { it.parameterId.raw }
        val reads: List<String> = when (kind) {
            "warp" -> (deformerById(model, id) as? Deformer.Warp)?.let { warp ->
                warp.geometryGrid?.axes.orEmpty().map { it.parameterId.raw } + warp.blendShapes.flatMap { it.reads() } }
            "rotation" -> (deformerById(model, id) as? Deformer.Rotation)?.let { rotation ->
                rotation.geometryGrid?.axes.orEmpty().map { it.parameterId.raw } + rotation.blendShapes.flatMap { it.reads() } }
            "mesh" -> drawableById(model, id)?.let { drawable ->
                drawable.geometryGrid?.axes.orEmpty().map { it.parameterId.raw } + drawable.blendShapes.flatMap { it.reads() } }
            else -> null
        } ?: return pose
        val kept = reads.toHashSet() + key.keys
        val defaults = pIndex.defaultsByRawId
        return pose.filter { (parameterId, value) ->
            parameterId in kept && defaults[parameterId]?.let { abs(value - it) <= io.github.psd2live.rig.model.EPS_KEY } != true
        }
    }

    fun geometry(model: PuppetModel, kind: String, id: String, pose: Map<String, Float>): Geometry {
        val pIndex = paramIndex(model)
        val params = pIndex.paramsByRawId
        val defaults = pIndex.defaultsById
        val paramValue: (ParameterId) -> Float = { pid -> pose[pid.raw] ?: defaults[pid] ?: 0f }
        val defaultValue: (ParameterId) -> Float = { pid -> defaults[pid] ?: 0f }
        if (pose.isNotEmpty()) {
            for ((pid, v) in pose) {
                val p = params[pid]
                if (p == null || !v.isFinite() || v !in p.min..p.max) {
                    val range = p?.let { " (range ${it.min}..${it.max})" } ?: " (not in this model)"
                    throw IllegalArgumentException("Unknown or out-of-range parameter: $pid = $v$range")
                }
            }
        }
        fun <T> sample(grid: KeyformGrid<T>?, base: FloatArray, values: (T) -> FloatArray): FloatArray {
            if (grid == null) return base.copyOf()
            val result = base.copyOf()
            val cells = cellsByLinearIndex(grid)
            val corners = requireNotNull(gridCorners(grid) { params[it.raw]?.let { p -> pose[it.raw] ?: p.default } ?: 0f }) { "No geometry at pose" }
            for (corner in corners) {
                val form = values(requireNotNull(cells[corner.linearIndex]).form)
                require(form.size == result.size) { "Malformed geometry" }
                val w = corner.weight
                for (i in result.indices) result[i] += w * form[i]
            }
            return result
        }
        return when (kind) {
            "rotation" -> {
                val rotation = deformerById(model, id) as? Deformer.Rotation ?: error("Rotation not found: $id")
                val grid = rotation.geometryGrid
                val cells = grid?.let(::cellsByLinearIndex)
                val corners = grid?.let { gridCorners(it) { p -> pose[p.raw] ?: params[p.raw]?.default ?: 0f } }
                var x=0f; var y=0f; var angle=0f; var scale=if(grid==null)1f else 0f
                corners?.forEach { corner -> cells?.get(corner.linearIndex)?.form?.let { form ->
                    x+=corner.weight*form.originX; y+=corner.weight*form.originY
                    angle+=corner.weight*form.angle; scale+=corner.weight*form.scale
                } }
                val length = rotationHandleLength(model, rotation)
                if (rotation.blendShapes.isNotEmpty()) {
                    rotationBlendDeltasRig(rotation, paramValue, defaultValue)?.let { delta ->
                        x += delta.originX; y += delta.originY; angle += delta.angle; scale += delta.scale
                    }
                }
                val shownRadians=(angle+rotation.baseAngle)*PI.toFloat()/180f
                val points=floatArrayOf(x,y,x+cos(shownRadians)*length*scale,y+sin(shownRadians)*length*scale)
                Geometry(points,points.copyOf(),floatArrayOf(0f,0f,1f,1f),null,null,grid?.axes.orEmpty(),grid?.cells?.size ?: 0,rotation.name,rotation.parent?.raw,angle)
            }
            "warp" -> {
                val w = deformerById(model, id) as? Deformer.Warp ?: error("Warp not found: $id")
                val domain = FloatArray((w.rows + 1) * (w.columns + 1) * 2)
                for (r in 0..w.rows) for (c in 0..w.columns) {
                    val i = (r * (w.columns + 1) + c) * 2
                    domain[i] = c.toFloat() / w.columns; domain[i + 1] = r.toFloat() / w.rows
                }
                val points = if (w.geometryGrid == null) domain.copyOf() else sample(w.geometryGrid, FloatArray(domain.size)) { it.controlPoints }
                if (w.blendShapes.isNotEmpty()) {
                    warpBlendDeltasRig(w, paramValue, defaultValue)?.let { delta ->
                        for (i in points.indices) if (i < delta.size) points[i] += delta[i]
                    }
                }
                Geometry(points, domain, domain, w.rows, w.columns, w.geometryGrid?.axes.orEmpty(), w.geometryGrid?.cells?.size ?: 0, w.name, w.parent?.raw)
            }
            "mesh" -> {
                val d = drawableById(model, id) ?: error("Mesh not found: $id")
                val base = requireNotNull(d.mesh).positions
                val domain = normalizedDomain(base)
                val points = sample(d.geometryGrid, base) { it.positionDeltas }
                if (d.blendShapes.isNotEmpty()) {
                    val blend = meshBlendStateRig(d, paramValue, defaultValue)
                    if (blend != null) {
                        val refDeltas = blend.referenceDeltas
                        for (contribution in blend.contributions) {
                            val deltas = contribution.form.positionDeltas
                            val w = contribution.weight
                            for (i in points.indices) {
                                val reference = if (refDeltas != null && i < refDeltas.size) refDeltas[i] else 0f
                                val component = if (i < deltas.size) deltas[i] else 0f
                                points[i] += w * (component - reference)
                            }
                        }
                    }
                }
                Geometry(points, base, domain, null, null,
                    d.geometryGrid?.axes.orEmpty(), d.geometryGrid?.cells?.size ?: 0, d.name, d.parentDeformerId?.raw)
            }
            else -> error("Expected warp or mesh")
        }
    }

    /**
     * The affine map from a drawable's parent-local positions to its atlas UVs, recovered from the mesh
     * itself, as `(a, b, e, c, d, f)` for `u = a·x + b·y + e` and `v = c·x + d·y + f`.
     *
     * Recovered rather than stored because every mesh the rig generator produces already satisfies it:
     * a vertex's UV is that vertex's own layer pixel placed in the atlas, so position and UV are two
     * affines of the same layer-local point and are therefore affine in each other. Recovering the map
     * from the mesh lets the canvas re-derive a UV from wherever the vertex has been dragged to without
     * the map ever being written down, and without a schema for it.
     *
     * Null when the mesh cannot determine one - fewer than three vertices, or all of them collinear.
     *
     * @param FloatArray positions The mesh's interleaved parent-local positions.
     * @param FloatArray uvs The mesh's interleaved atlas coordinates.
     * @return FloatArray? The six affine coefficients, or null when the mesh does not pin one down.
     */
    fun uvAffine(positions: FloatArray, uvs: FloatArray): FloatArray? {
        require(positions.size == uvs.size && positions.size % 2 == 0) { "Positions and UVs must match" }
        val count = positions.size / 2
        if (count < 3) return null
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0; var su = 0.0; var sv = 0.0; var sxu = 0.0; var syu = 0.0; var sxv = 0.0; var syv = 0.0
        for (i in 0 until count) {
            val x = positions[i * 2].toDouble(); val y = positions[i * 2 + 1].toDouble()
            val u = uvs[i * 2].toDouble(); val v = uvs[i * 2 + 1].toDouble()
            sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y
            su += u; sv += v; sxu += x * u; syu += y * u; sxv += x * v; syv += y * v
        }
        val n = count.toDouble()
        val m = doubleArrayOf(sxx, sxy, sx, sxy, syy, sy, sx, sy, n)
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        // A collinear (or single-point) vertex set spans no area, so it cannot pin a 2-D affine down.
        if (abs(det) < 1e-12) return null
        fun solve(r0: Double, r1: Double, r2: Double): DoubleArray {
            val d0 = r0 * (m[4] * m[8] - m[5] * m[7]) - m[1] * (r1 * m[8] - m[5] * r2) + m[2] * (r1 * m[7] - m[4] * r2)
            val d1 = m[0] * (r1 * m[8] - m[5] * r2) - r0 * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * r2 - r1 * m[6])
            val d2 = m[0] * (m[4] * r2 - r1 * m[7]) - m[1] * (m[3] * r2 - r1 * m[6]) + r0 * (m[3] * m[7] - m[4] * m[6])
            return doubleArrayOf(d0 / det, d1 / det, d2 / det)
        }
        val u = solve(sxu, syu, su)
        val v = solve(sxv, syv, sv)
        val out = floatArrayOf(u[0].toFloat(), u[1].toFloat(), v[0].toFloat(), v[1].toFloat(), u[2].toFloat(), v[2].toFloat())
        return if (out.all(Float::isFinite)) out else null
    }

    /**
     * [uvs] once the vertices at [positions] have moved by [shift]: each takes the texel of its new place. Only the shift
     * goes through [uvAffine], so a vertex that stays keeps its texel also in a mesh that no single affine lays on its
     * texture, such as an imported one that rests in a pose.
     */
    fun uvsMovedBy(positions: FloatArray, uvs: FloatArray, shift: FloatArray): FloatArray {
        val phi = uvAffine(positions, uvs) ?: return uvs
        return FloatArray(uvs.size) { i ->
            val x = shift[i / 2 * 2]; val y = shift[i / 2 * 2 + 1]
            uvs[i] + if (i % 2 == 0) phi[0] * x + phi[1] * y else phi[2] * x + phi[3] * y
        }
    }

    /** Additive blend currently shown on top of the grid. Subtract it before writing a normal keyform. */
    fun blendOffset(model: PuppetModel, kind: String, id: String, pose: Map<String, Float>): FloatArray {
        val defaults = paramIndex(model).defaultsById
        val paramValue: (ParameterId) -> Float = { parameterId -> pose[parameterId.raw] ?: defaults[parameterId] ?: 0f }
        val defaultValue: (ParameterId) -> Float = { parameterId -> defaults[parameterId] ?: 0f }
        return when (kind) {
            "warp" -> {
                val warp = deformerById(model, id) as Deformer.Warp
                if (warp.blendShapes.isEmpty()) FloatArray(0)
                else warpBlendDeltasRig(warp, paramValue, defaultValue) ?: FloatArray(0)
            }
            "mesh" -> {
                val drawable = drawableById(model, id) ?: error("Mesh not found: $id")
                val count = drawable.mesh?.positions?.size ?: 0
                val offset = FloatArray(count)
                if (drawable.blendShapes.isEmpty()) return offset
                val blend = meshBlendStateRig(drawable, paramValue, defaultValue) ?: return offset
                val refDeltas = blend.referenceDeltas
                for (contribution in blend.contributions) {
                    val deltas = contribution.form.positionDeltas
                    val w = contribution.weight
                    for (i in offset.indices) {
                        val reference = if (refDeltas != null && i < refDeltas.size) refDeltas[i] else 0f
                        val component = if (i < deltas.size) deltas[i] else 0f
                        offset[i] += w * (component - reference)
                    }
                }
                offset
            }
            else -> FloatArray(0)
        }
    }

    /** Rotation blend added on top of the grid pivot, or null when the deformer has none. */
    fun rotationBlendOffset(model: PuppetModel, id: String, pose: Map<String, Float>): RotationPivotForm? {
        val rotation = deformerById(model, id) as Deformer.Rotation
        if (rotation.blendShapes.isEmpty()) return null
        val defaults = paramIndex(model).defaultsById
        val paramValue: (ParameterId) -> Float = { parameterId -> pose[parameterId.raw] ?: defaults[parameterId] ?: 0f }
        val defaultValue: (ParameterId) -> Float = { parameterId -> defaults[parameterId] ?: 0f }
        val delta = rotationBlendDeltasRig(rotation, paramValue, defaultValue) ?: return null
        return RotationPivotForm(delta.originX, delta.originY, delta.angle, delta.scale)
    }

    fun bounds(p: FloatArray): FloatArray {
        require(p.size >= 2 && p.size % 2 == 0)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < p.size) {
            val x = p[i]
            val y = p[i + 1]
            require(x.isFinite() && y.isFinite())
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            i += 2
        }
        return floatArrayOf(minX, minY, (maxX - minX).coerceAtLeast(1e-6f), (maxY - minY).coerceAtLeast(1e-6f))
    }

    fun transform(g: Geometry, operations: JsonArray, selection: JsonObject = JsonObject(emptyMap()),
        range: JsonObject = JsonObject(emptyMap())): FloatArray {
        require((range.keys - setOf("radius", "feather")).isEmpty()) { "Unexpected range field" }
        val sharedSelection = JsonObject(selection + range)
        require(operations.size in 1..32) { "Use 1..32 ordered operations" }
        val result = g.points.copyOf()
        val b = bounds(g.points) // One immutable editing frame for this entire operation sequence.
        for (element in operations) {
            val op = element.jsonObject
            val type = op.text("type")
            require(type in setOf("translate", "scale", "rotate", "bend", "curve", "smooth", "sway", "arc", "landmarks")) { "Unknown operation: $type" }
            val fields = when(type) {
                "translate" -> setOf("delta")
                "scale" -> setOf("factors","pivot")
                "rotate" -> setOf("degrees","pivot")
                "bend" -> setOf("axis","amount")
                "curve" -> setOf("axis","controls")
                "sway", "arc" -> setOf("root","tip","degrees","softness","root_pin")
                "landmarks" -> setOf("from","to")
                else -> setOf("strength")
            }
            require((op.keys - fields - setOf("type","selection")).isEmpty()) { "Unexpected field for $type" }
            val required = when(type) {
                "translate" -> "delta"; "scale" -> "factors"; "rotate" -> "degrees"
                "bend" -> "amount"; "curve" -> "controls"; "sway", "arc" -> "degrees"; "landmarks" -> "from"
                else -> null
            }
            require(required == null || required in op) { "Missing $required for $type" }
            val pivot = op.vector("pivot", listOf(0.5f, 0.5f), 2)
            val selection = op["selection"]?.jsonObject ?: sharedSelection
            require((selection.keys - setOf("indices","rect","center","line","radius","feather","hardness","soft_radius","falloff")).isEmpty()) { "Unexpected selection field" }
            require(!("center" in selection && "line" in selection)) { "Choose point or line falloff" }
            require("radius" !in selection || "center" in selection || "line" in selection) { "radius requires center or line" }
            require(("soft_radius" !in selection && "falloff" !in selection) || "indices" in selection) { "soft_radius and falloff carry the points around indices" }
            val weights = soft(selection, g.domain) ?: FloatArray(result.size / 2) { i -> weight(selection, g.domain[i*2], g.domain[i*2+1], i, result.size/2) }
            val delta = op.vector("delta", listOf(0f, 0f), 2)
            val factors = op.vector("factors", listOf(1f, 1f), 2)
            if (type == "scale") require(factors.all { it > 0f }) { "Scale factors must be positive" }
            val axis = op["axis"]?.jsonPrimitive?.content ?: "x"
            require(axis in setOf("x", "y"))
            val amount = op.number("amount", 0f)
            val degrees = op.number("degrees", 0f)
            val curve = op.vector("controls", listOf(0f, 0f, 0f, 0f), 4)
            val root = op.vector("root", listOf(0.5f, 0f), 2)
            val tip = op.vector("tip", listOf(0.5f, 1f), 2)
            val softness = op.number("softness", 1f)
            val pin = op.number("root_pin", 0f)
            if(type == "sway" || type == "arc") {
                require("root" in op && "tip" in op) { "Sway needs explicit root and tip in normalized input bounds" }
                require(softness in 0f..8f && pin in 0f..0.95f)
                require(hypot((tip[0]-root[0])*b[2], (tip[1]-root[1])*b[3]) > 1e-6f) { "Root and tip must differ" }
            }
            val from = if(type=="landmarks") op.getValue("from").jsonArray.map { it.jsonArray.map { n -> n.jsonPrimitive.float } } else emptyList()
            val to = if(type=="landmarks") op.getValue("to").jsonArray.map { it.jsonArray.map { n -> n.jsonPrimitive.float } } else emptyList()
            if(type=="landmarks") {
                require(from.size in 1..64 && from.size==to.size && (from+to).all { it.size==2 && it.all(Float::isFinite) }) { "from/to need matching lists of 1..64 finite point pairs" }
                require(from.distinct().size==from.size) { "Source landmarks must be distinct" }
            }
            val before = result.copyOf()
            for (i in weights.indices) {
                val j = i*2; val x = before[j]; val y = before[j+1]
                val u = g.domain[j]; val v = g.domain[j+1]
                var nx = x; var ny = y
                when (type) {
                    "translate" -> { nx += delta[0]*b[2]; ny += delta[1]*b[3] }
                    "scale" -> { val px=b[0]+pivot[0]*b[2]; val py=b[1]+pivot[1]*b[3]; nx=px+(x-px)*factors[0]; ny=py+(y-py)*factors[1] }
                    "rotate" -> { val a=degrees*PI.toFloat()/180f; val dx=x-b[0]-pivot[0]*b[2]; val dy=y-b[1]-pivot[1]*b[3]; nx=x+dx*(cos(a)-1)-dy*sin(a); ny=y+dx*sin(a)+dy*(cos(a)-1) }
                    "bend", "curve" -> {
                        val t = if (axis == "x") v else u
                        val d = if (type == "bend") BezierWarp.cubic(0f, amount*4/3, amount*4/3, 0f, t)
                            else BezierWarp.cubic(curve[0],curve[1],curve[2],curve[3],t)
                        if (axis == "x") nx += d*b[2] else ny += d*b[3]
                    }
                    "landmarks" -> {
                        var sum=0.0; var dx=0.0; var dy=0.0
                        for(k in from.indices) {
                            val fx=b[0]+from[k][0]*b[2]; val fy=b[1]+from[k][1]*b[3]
                            val distance=(x.toDouble()-fx).pow(2)+(y.toDouble()-fy).pow(2)
                            val ox=(to[k][0]-from[k][0])*b[2]; val oy=(to[k][1]-from[k][1])*b[3]
                            if(distance<1e-14) { dx=ox.toDouble();dy=oy.toDouble();sum=1.0;break }
                            val w=1.0/distance;sum+=w;dx+=ox*w;dy+=oy*w
                        }
                        nx=x+(dx/sum).toFloat();ny=y+(dy/sum).toFloat()
                    }
                    "sway" -> {
                        val rx=b[0]+root[0]*b[2]; val ry=b[1]+root[1]*b[3]
                        val tx=(tip[0]-root[0])*b[2]; val ty=(tip[1]-root[1])*b[3]
                        val along=((x-rx)*tx+(y-ry)*ty)/(tx*tx+ty*ty)
                        val t=((along-pin)/(1-pin)).coerceIn(0f,1f)
                        val a=degrees*PI.toFloat()/180f * if(t == 0f) 0f else t.pow(softness)
                        val dx=x-rx; val dy=y-ry
                        nx=rx+dx*cos(a)-dy*sin(a); ny=ry+dx*sin(a)+dy*cos(a)
                    }
                    "arc" -> {
                        val rx = b[0] + root[0] * b[2]; val ry = b[1] + root[1] * b[3]
                        val tx = (tip[0] - root[0]) * b[2]; val ty = (tip[1] - root[1]) * b[3]
                        val length = hypot(tx, ty); val ex = tx / length; val ey = ty / length
                        val along = (x - rx) * ex + (y - ry) * ey
                        val across = -(x - rx) * ey + (y - ry) * ex
                        val fixed = length * pin
                        val angle = degrees * PI.toFloat() / 180f
                        if (along > fixed && abs(angle) > 1e-6f) {
                            val radius = (length - fixed) / angle
                            val theta = (along - fixed) / radius
                            val cx = radius * sin(theta); val cy = radius * (1 - cos(theta))
                            nx = rx + ex * (fixed + cx - across * sin(theta)) - ey * (cy + across * cos(theta))
                            ny = ry + ey * (fixed + cx - across * sin(theta)) + ex * (cy + across * cos(theta))
                        }
                    }
                    "smooth" -> {
                        require(g.columns != null && g.rows != null) { "Smooth requires a warp grid" }
                        val c=i%(g.columns+1); val r=i/(g.columns+1)
                        val neighbors = listOfNotNull(if(c>0)i-1 else null, if(c<g.columns)i+1 else null,
                            if(r>0)i-g.columns-1 else null, if(r<g.rows)i+g.columns+1 else null)
                        val strength=op.number("strength",0.25f); require(strength in 0f..1f)
                        if (c>0 && c<g.columns && r>0 && r<g.rows) {
                            nx += (neighbors.map { before[it*2] }.average().toFloat()-x)*strength
                            ny += (neighbors.map { before[it*2+1] }.average().toFloat()-y)*strength
                        }
                    }
                }
                result[j] = x+(nx-x)*weights[i]; result[j+1] = y+(ny-y)*weights[i]
            }
            require(result.all(Float::isFinite)) { "Non-finite transform" }
        }
        return result
    }

    /**
     * The editor's soft selection: the points [s] picks by indices move fully and the others by the falloff's share
     * of their distance to the nearest picked point, out to soft_radius in the same normalized frame as radius.
     * Null without soft_radius.
     */
    private fun soft(s: JsonObject, domain: FloatArray): FloatArray? {
        val reach = s["soft_radius"]?.jsonPrimitive?.float ?: return null
        require(reach.isFinite() && reach > 0f) { "soft_radius must be positive" }
        val count = domain.size / 2
        val picked = s.getValue("indices").jsonArray.map { it.jsonPrimitive.int }.toSet()
        require(picked.size <= 4096 && picked.all { it in 0 until count }) { "indices must name 1..4096 of the target's points" }
        val falloff = s["falloff"]?.jsonPrimitive?.content?.let { name -> BrushFalloff.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown falloff: $name") } ?: BrushFalloff.SMOOTH
        return FloatArray(count) { i ->
            if (i in picked) 1f else {
                val d = picked.minOfOrNull { hypot(domain[i * 2] - domain[it * 2], domain[i * 2 + 1] - domain[it * 2 + 1]) } ?: Float.MAX_VALUE
                if (d >= reach) 0f else falloff.weight(1f - d / reach, i)
            }
        }
    }

    private fun weight(s: JsonObject, u: Float, v: Float, index: Int, count: Int): Float {
        val ids=s["indices"]?.jsonArray?.map { it.jsonPrimitive.int }
        if(ids != null) { require(ids.size <= 4096 && ids.all { it in 0 until count }); if(index !in ids) return 0f }
        val rect=s.vector("rect", listOf(0f,0f,1f,1f),4)
        require(rect[0] < rect[2] && rect[1] < rect[3])
        if(u<rect[0] || u>rect[2] || v<rect[1] || v>rect[3]) return 0f
        val radius=s.number("radius",1f); require(radius>0)
        val center=s["center"]?.let { s.vector("center",emptyList(),2) }
        val line=s["line"]?.let { s.vector("line",emptyList(),4) }
        val d= when {
            line != null -> { val dx=line[2]-line[0]; val dy=line[3]-line[1]; val length=dx*dx+dy*dy; require(length>0)
                val t=(((u-line[0])*dx+(v-line[1])*dy)/length).coerceIn(0f,1f); hypot(u-line[0]-t*dx,v-line[1]-t*dy) / radius }
            center != null -> hypot(u-center[0],v-center[1])/radius
            else -> 0f
        }
        if(d>=1f)return 0f
        val edge=s.number("feather",0f); require(edge in 0f..0.5f)
        val fade=if(edge>0) (minOf(u-rect[0],rect[2]-u,v-rect[1],rect[3]-v)/edge).coerceIn(0f,1f) else 1f
        val hardness = s.number("hardness", 0f); require(hardness in 0f..0.95f)
        val falloff = ((d - hardness) / (1 - hardness)).coerceIn(0f, 1f)
        return BezierWarp.cubic(1f,1f,0f,0f,falloff)*BezierWarp.cubic(0f,0f,1f,1f,fade)
    }
}

private fun JsonObject.text(key: String): String = requireNotNull(this[key]?.jsonPrimitive?.contentOrNull) { "Missing $key" }
private fun JsonObject.number(key: String, default: Float): Float = (this[key]?.jsonPrimitive?.float ?: default).also { require(it.isFinite()) { "$key must be finite" } }
private fun JsonObject.vector(key: String, default: List<Float>, size: Int): List<Float> =
    (this[key]?.jsonArray?.map { it.jsonPrimitive.float } ?: default).also { require(it.size == size && it.all(Float::isFinite)) { "$key needs $size finite numbers" } }
