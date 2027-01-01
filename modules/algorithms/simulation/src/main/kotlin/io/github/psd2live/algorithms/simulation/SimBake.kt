/** Serialized simulation bake results, baked axes/modes, input checks, and setup fingerprinting. */
package io.github.psd2live.algorithms.simulation

import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimVisualCheck
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.*
import java.security.MessageDigest

/**
 * Keys on one parameter axis, with what each target mesh adds at each key: local mesh deltas, the same
 * space the mesh's keyforms are stored in. Between keys the offsets blend as keyforms do.
 */
class SimBakedAxis @JvmOverloads constructor(
    val parameter: String,
    val keys: FloatArray,
    val offsets: Map<String, List<FloatArray>>,
    /** Weight caps against other baked parameter IDs, in their base parameter ranges. */
    val limits: List<BlendLimit> = emptyList(),
    /** Constant limit when the target only supports ordinary keyform grids. */
    val normalWeight: Float = 1f,
) {
    init {
        require(parameter.isNotBlank()) { "Baked axis needs a parameter" }
        require(keys.size >= 2 && keys.toList() == keys.sorted() && keys.distinct().size == keys.size) { "Baked axis needs sorted distinct keys" }
        require(offsets.values.all { per -> per.size == keys.size && per.map { it.size }.distinct().size <= 1 }) { "Baked offsets need one array per key" }
    }

    /** The offsets of [mesh] at parameter [value]: linear between keys, held past the ends. */
    fun at(mesh: String, value: Float): FloatArray? {
        val per = offsets[mesh] ?: return null
        if (value <= keys.first()) return per.first()
        if (value >= keys.last()) return per.last()
        val upper = keys.indexOfFirst { it >= value }
        val lower = upper - 1
        val t = (value - keys[lower]) / (keys[upper] - keys[lower])
        val a = per[lower]; val b = per[upper]
        return FloatArray(a.size) { a[it] + (b[it] - a[it]) * t }
    }

    fun withMeshOffsets(offsets: Map<String, List<FloatArray>>) = SimBakedAxis(parameter, keys, offsets, limits, normalWeight)

    fun toJson() = buildJsonObject {
        put("parameter", parameter)
        putJsonArray("keys") { keys.forEach { add(it) } }
        putJsonObject("offsets") {
            for ((mesh, per) in offsets) putJsonArray(mesh) { per.forEach { form -> addJsonArray { form.forEach { add(round(it)) } } } }
        }
        if (normalWeight != 1f) put("normal_weight", normalWeight)
        if (limits.isNotEmpty()) putJsonObject("limits") {
            for (limit in limits) putJsonArray(limit.parameter) {
                for (point in limit.points) addJsonArray { add(point.value); add(point.weight) }
            }
        }
    }

    companion object {
        fun fromJson(o: JsonObject) = SimBakedAxis(
            o.getValue("parameter").jsonPrimitive.content,
            o.getValue("keys").jsonArray.map { it.jsonPrimitive.float }.toFloatArray(),
            o.getValue("offsets").jsonObject.mapValues { (_, per) -> per.jsonArray.map { form -> form.jsonArray.map { it.jsonPrimitive.float }.toFloatArray() } },
            o["limits"]?.jsonObject?.map { (id, curve) ->
                BlendLimit(id, curve.jsonArray.map { point ->
                    val (value, weight) = point.jsonArray
                    BlendLimitPoint(value.jsonPrimitive.float, weight.jsonPrimitive.float)
                })
            }.orEmpty(),
            o["normal_weight"]?.jsonPrimitive?.floatOrNull ?: 1f,
        )

        /** Six significant digits: a lattice-local delta is a fraction of the lattice, so plain decimals would lose it. */
        private const val MIN_DECIMAL_POWER = -50
        private val powersOfTen = DoubleArray(101) { "1e${it + MIN_DECIMAL_POWER}".toDouble() }

        private fun round(value: Float): Float {
            if (value == 0f || !value.isFinite()) return value
            val magnitude = kotlin.math.abs(value.toDouble())
            val exponent = kotlin.math.floor(kotlin.math.log10(magnitude)).toInt() - 5
            val shifted = magnitude * powersOfTen[-exponent - MIN_DECIMAL_POWER]
            val whole = kotlin.math.floor(shifted)
            val rounded = kotlin.math.floor(shifted + 0.5) * powersOfTen[exponent - MIN_DECIMAL_POWER]
            val result = rounded.toFloat()
            val neighbor = if (result.toDouble() < rounded) Math.nextUp(result) else Math.nextDown(result)
            val boundary = (neighbor.toDouble() + result.toDouble()) * 0.5
            // Decimal ties and exact Float midpoints use the formatter's rounding rules.
            if (kotlin.math.abs(shifted - whole - 0.5) <= 1e-8 ||
                kotlin.math.abs(rounded - boundary) <= 2 * Math.ulp(rounded)) {
                return "%.6g".format(java.util.Locale.ROOT, value).toFloat()
            }
            return Math.copySign(result, value)
        }
    }
}

/** One dynamic mode: the axis of its parameter, how far it swings (px) and its share of the motion. */
class SimBakedMode @JvmOverloads constructor(val axis: SimBakedAxis, val amplitude: Float, val energy: Float, val motion: String? = null) {
    fun withAxis(axis: SimBakedAxis) = SimBakedMode(axis, amplitude, energy, motion)
    fun toJson() = buildJsonObject {
        put("axis", axis.toJson()); put("amplitude_px", amplitude); put("energy", energy)
        motion?.let { put("motion", it) }
    }

    companion object {
        fun fromJson(o: JsonObject) = SimBakedMode(SimBakedAxis.fromJson(o.getValue("axis").jsonObject),
            o["amplitude_px"]?.jsonPrimitive?.floatOrNull ?: 0f, o["energy"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["motion"]?.jsonPrimitive?.contentOrNull)
    }
}

/**
 * What the bake read off the rig about one of a simulation's inputs: how far it moves the body ([motionPx], the
 * farthest any vertex goes over its span), whether it only carries and turns it ([rigid]) or reshapes it too, and
 * which group it baked in - [SIDEWAYS] or [VERTICAL] - or null when it was left out for moving the body too little.
 * [forced] marks one kept in because the user asked.
 */
class SimInputCheck(val parameter: String, val motionPx: Float, val rigid: Boolean, val group: String?, val forced: Boolean = false) {
    val dropped: Boolean get() = group == null

    fun toJson() = buildJsonObject {
        put("parameter", parameter); put("motion_px", Math.round(motionPx * 10.0) / 10.0); put("rigid", rigid)
        if (group != null) put("group", group) else put("dropped", true)
        if (forced) put("forced", true)
    }

    companion object {
        const val SIDEWAYS = "sideways"
        const val VERTICAL = "vertical"

        fun fromJson(o: JsonObject) = SimInputCheck(o.getValue("parameter").jsonPrimitive.content, o["motion_px"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["rigid"]?.jsonPrimitive?.booleanOrNull ?: true, o["group"]?.jsonPrimitive?.contentOrNull, o["forced"]?.jsonPrimitive?.booleanOrNull ?: false)
    }
}

/** How the baked model follows the simulation over one motion ([SimVisualCheck]), by the motion's name. */
class SimMotionCheck(val motion: String, val check: SimVisualCheck) {
    fun toJson() = buildJsonObject { put("motion", motion); put("metrics", check.toJson()) }

    companion object {
        fun fromJson(o: JsonObject) = SimMotionCheck(o.getValue("motion").jsonPrimitive.content, SimVisualCheck.fromJson(o.getValue("metrics").jsonObject))
    }
}

/**
 * A simulation reduced to what Cubism can play: static corrections on the parameters that push the body
 * ([statics]; a leg lifting the skirt), and dynamic [modes], each a parameter of keyforms driven by one
 * vertex of the fitted [physics] pendulum. Materialized when baked and only written back on rebuild, never
 * simulated again.
 *
 * [fingerprint] is [SimBake.fingerprint] of what it was baked from; when the setup drifts from it the
 * bake is stale but still exports. Compared by content, so equal bakes are equal edits.
 */
class SimBakeResult(
    val fingerprint: String,
    val vertexCounts: Map<String, Int>,
    val statics: List<SimBakedAxis>,
    val modes: List<SimBakedMode>,
    /** The pendulum driving [modes]; null when there are none. */
    val physics: RigPhysicsEdit? = null,
    /** Share of the simulated motion the pendulum and keys reproduce (R²), on held-out motion the fit never saw. */
    val fit: Float = 0f,
    /** How far, in px, the baked result strays from the simulation on that motion (95th percentile of frames). */
    val maxErrorPx: Float = 0f,
    /** How much of its range the busiest mode parameter uses on that motion, 0..1 (1 = it reaches ±1). */
    val peak: Float = 0f,
    /** Share of frames where a mode parameter sits at ±1 on that motion; the body stalls there. */
    val clipped: Float = 0f,
    /** How jerky the baked motion is against the simulation's (third differences, 1 = as smooth). */
    val jerk: Float = 0f,
    /** Pendulums of their own for later modes that react apart from the swing; [physics] drives the rest. */
    val extraPhysics: List<RigPhysicsEdit> = emptyList(),
    /** What the bake read of each input; empty for a bake from before it did. */
    val inputs: List<SimInputCheck> = emptyList(),
    /** How the baked model follows the simulation over the held-out motion, per group: what a viewer would see. */
    val visual: List<SimMotionCheck> = emptyList(),
    /** How the motion was made ([SimBaker.Method]), lower case. */
    val method: String = "legacy",
) {
    /** Every pendulum the bake writes. */
    val pendulums: List<RigPhysicsEdit> get() = listOfNotNull(physics) + extraPhysics

    val parameters: List<String> get() = modes.map { it.axis.parameter }

    /** This bake with its geometry remapped onto changed meshes, everything else kept. */
    fun withGeometry(vertexCounts: Map<String, Int>, statics: List<SimBakedAxis>, modes: List<SimBakedMode>) =
        SimBakeResult(fingerprint, vertexCounts, statics, modes, physics, fit, maxErrorPx, peak, clipped, jerk, extraPhysics, inputs, visual, method)

    fun toJson() = buildJsonObject {
        put("fingerprint", fingerprint)
        putJsonObject("vertex_counts") { vertexCounts.forEach { (k, v) -> put(k, v) } }
        if (statics.isNotEmpty()) putJsonArray("statics") { statics.forEach { add(it.toJson()) } }
        putJsonArray("modes") { modes.forEach { add(it.toJson()) } }
        physics?.let { put("physics", it.toJson()) }
        if (extraPhysics.isNotEmpty()) putJsonArray("extra_physics") { extraPhysics.forEach { add(it.toJson()) } }
        put("fit", fit); put("max_error_px", maxErrorPx)
        put("peak", peak); put("clipped", clipped); put("jerk", jerk)
        if (inputs.isNotEmpty()) putJsonArray("inputs") { inputs.forEach { add(it.toJson()) } }
        if (visual.isNotEmpty()) putJsonArray("visual") { visual.forEach { add(it.toJson()) } }
        if (method != "legacy") put("method", method)
    }

    /** What the panel and MCP show: no arrays. */
    fun summary() = buildJsonObject {
        putJsonArray("modes") {
            for (mode in modes) addJsonObject {
                put("parameter", mode.axis.parameter); put("amplitude_px", mode.amplitude); put("energy", mode.energy)
                mode.motion?.let { put("motion", it) }
            }
        }
        modes.firstOrNull()?.let { put("keys", it.axis.keys.size) }
        physics?.let { put("pendulum", it.id); put("segments", it.segments.size) }
        if (extraPhysics.isNotEmpty()) putJsonArray("own_pendulums") { extraPhysics.forEach { add(it.id) } }
        if (statics.isNotEmpty()) putJsonArray("static_inputs") { statics.forEach { add(it.parameter) } }
        // All measured on held-out motion the fit never saw.
        put("fit_r2", fit); put("error_p95_px", maxErrorPx)
        put("parameter_peak", peak); put("clipped_frames", clipped); put("jerk_ratio", jerk)
        if (inputs.isNotEmpty()) putJsonArray("inputs") { inputs.forEach { add(it.toJson()) } }
        if (visual.isNotEmpty()) putJsonArray("visual") { visual.forEach { add(it.toJson()) } }
        put("method", method)
    }

    private val canonical: String by lazy { toJson().toString() }
    private val digest: String by lazy { SimBake.sha1(canonical) }

    override fun equals(other: Any?) = other is SimBakeResult && other.canonical == canonical
    override fun hashCode() = canonical.hashCode()
    override fun toString() = "SimBakeResult($digest)"

    companion object {
        fun fromJson(o: JsonObject) = SimBakeResult(
            o.getValue("fingerprint").jsonPrimitive.content,
            o["vertex_counts"]?.jsonObject?.mapValues { it.value.jsonPrimitive.int } ?: emptyMap(),
            o["statics"]?.jsonArray?.map { SimBakedAxis.fromJson(it.jsonObject) } ?: emptyList(),
            o["modes"]?.jsonArray?.map { SimBakedMode.fromJson(it.jsonObject) } ?: emptyList(),
            o["physics"]?.jsonObject?.let(RigPhysicsEdit::fromJson),
            o["fit"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["max_error_px"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["peak"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["clipped"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["jerk"]?.jsonPrimitive?.floatOrNull ?: 0f,
            o["extra_physics"]?.jsonArray?.map { RigPhysicsEdit.fromJson(it.jsonObject) } ?: emptyList(),
            o["inputs"]?.jsonArray?.map { SimInputCheck.fromJson(it.jsonObject) } ?: emptyList(),
            o["visual"]?.jsonArray?.map { SimMotionCheck.fromJson(it.jsonObject) } ?: emptyList(),
            o["method"]?.jsonPrimitive?.contentOrNull ?: "legacy",
        )
    }
}

object SimBake {
    /**
     * Changes whenever the simulation itself moves differently for the same setup, so bakes made by an
     * earlier solver read as stale and are made again.
     */
    private const val SOLVER_VERSION = "6"

    /**
     * What a bake of [edit] depends on in [model]: the settings, the targets' rest meshes, their vertex
     * groups and the glues touching them. A bake's own keys change none of these,
     * so the model with or without them gives the same answer.
     */
    fun fingerprint(model: RigIR, edit: RigSimEdit): String {
        val text = StringBuilder("solver:").append(SOLVER_VERSION).append('|')
        // The default inputs hash as no inputs did when that meant them, so a bake from then stays current.
        val available = model.parameters.mapTo(HashSet()) { it.id }
        val defaults = edit.inputs.filter { it.parameter in available } == RigSimEdit.defaultInputs(available)
        val settings = JsonObject(edit.copy(bake = null).toJson() - "name" - "enabled" - "bake" - "blend_shapes" - "auto_bake" - "exaggeration" - "output_names" - "outputs" -
            listOfNotNull("inputs".takeIf { defaults }))
        text.append(settings.toString())
        val painted = edit.textureDirections.filter { it.triangles.isNotEmpty() }.mapTo(HashSet()) { it.mesh }
        for (raw in edit.targets) {
            val mesh = model.meshes.firstOrNull { it.id == raw }?.geometry
            val vertexCount = mesh?.positions?.size?.div(2) ?: -1
            text.append("|mesh:").append(raw).append(':').append(vertexCount)
            mesh?.positions?.shared()?.forEach { text.append(',').append(Math.round(it * 100f)) }
            if (raw in painted) text.append("|texture-direction-topology:").append(mesh?.let(SimTextureDirections::topology))
            for (group in model.authoring.vertexGroups.filter { it.mesh == raw }.sortedBy { it.name }) {
                text.append("|group:").append(group.name).append(':').append(group.kind)
                group.weights.shared().forEach { text.append(',').append(Math.round(it * 1000f)) }
            }
        }
        for (glue in model.glues.filter { it.meshA in edit.targets || it.meshB in edit.targets }) {
            text.append("|glue:").append(glueKey(glue)).append(':').append(glue.intensity)
            glue.pairs.forEach { text.append(',').append(it.a).append('/').append(it.b).append('/').append(it.weightA).append('/').append(it.weightB) }
        }
        return sha1(text.toString())
    }

    /** Whether [edit]'s bake no longer matches its setup in [model]. */
    fun stale(model: RigIR, edit: RigSimEdit): Boolean = edit.bake != null && edit.bake.fingerprint != fingerprint(model, edit)

    fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
}
