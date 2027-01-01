/** Portable motion template capture, range-remapped instantiation, and JSON serialization. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Parameter

/** Portable parameter curves and their source ranges. The model's IDs, ranges, and neutral values can differ. */
class MotionTemplate private constructor(private val clip: MotionClip, private val axes: Map<String, Axis>) {
    private data class Axis(val min: Float, val neutral: Float, val max: Float, val repeat: Boolean) {
        init {
            require(min.isFinite() && max.isFinite() && min < max && neutral in min..max) { "Invalid motion template axis" }
        }

        constructor(parameter: Parameter) : this(parameter.min, parameter.default, parameter.max, parameter.repeat)

        fun remap(value: Float, target: Axis): Float {
            if (this == target) return value
            if (repeat && target.repeat) {
                val phase = (value.toDouble() - min) / (max.toDouble() - min)
                return (target.min + phase * (target.max.toDouble() - target.min)).toFloat()
            }
            val local = value.toDouble().coerceIn(min.toDouble(), max.toDouble())
            val (from, to) = if (local < neutral) min to target.min else max to target.max
            val fraction = if (from == neutral) 0.0 else (local - neutral) / (from.toDouble() - neutral)
            return (target.neutral + fraction * (to.toDouble() - target.neutral)).toFloat()
        }
    }

    val name: String get() = clip.name
    val parameterIds: Set<String> get() = axes.keys.toSet()

    fun instantiate(id: String, name: String, parameters: List<Parameter>, targets: Map<String, String> = emptyMap()): MotionClip {
        require(targets.keys.all { it in axes }) { "Retargeting contains an unknown template parameter" }
        val definitions = parameters.associateBy { it.id.raw }
        val curves = clip.curves.map { curve ->
            val source = axes.getValue(curve.parameterId)
            val targetId = targets[curve.parameterId] ?: curve.parameterId
            val parameter = requireNotNull(definitions[targetId]) { "Missing template target: $targetId (source ${curve.parameterId})" }
            val target = Axis(parameter)
            val limits = MotionLoops.keyLimits(parameter)
            if (source.repeat && !target.repeat) require(curve.keys.all { it.value in source.min..source.max }) {
                "A template track with multiple turns needs a repeating target: $targetId"
            }
            fun value(at: Float) = source.remap(at, target).coerceIn(limits.start, limits.endInclusive)
            curve.copy(parameterId = targetId, keys = curve.keys.map { key ->
                if (source == target) key else {
                    val mapped = value(key.value)
                    key.copy(value = mapped, inHandle = key.inHandle.copy(y = value(key.value + key.inHandle.y) - mapped),
                        outHandle = key.outHandle.copy(y = value(key.value + key.outHandle.y) - mapped))
                }
            })
        }
        return clip.copy(id = id, name = name, curves = curves)
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("version", 1)
        put("clip", MotionClips.toJson(clip))
        putJsonObject("parameters") {
            axes.forEach { (id, axis) -> putJsonObject(id) {
                put("min", axis.min); put("default", axis.neutral); put("max", axis.max); put("repeat", axis.repeat)
            } }
        }
    }

    companion object {
        fun capture(clip: MotionClip, parameters: List<Parameter>): MotionTemplate {
            val definitions = parameters.associateBy { it.id.raw }
            return fromParts(clip, clip.curves.associate { curve ->
                val parameter = requireNotNull(definitions[curve.parameterId]) { "Missing template source: ${curve.parameterId}" }
                curve.parameterId to Axis(parameter)
            })
        }

        fun fromJson(json: JsonObject): MotionTemplate {
            require(json["version"]?.jsonPrimitive?.intOrNull == 1) { "Unsupported motion template version" }
            val clip = MotionClips.fromJson(json.getValue("clip").jsonObject)
            val axes = json.getValue("parameters").jsonObject.mapValues { (_, raw) ->
                val axis = raw.jsonObject
                Axis(axis.getValue("min").jsonPrimitive.float, axis.getValue("default").jsonPrimitive.float,
                    axis.getValue("max").jsonPrimitive.float, axis.getValue("repeat").jsonPrimitive.boolean)
            }
            return fromParts(clip, axes)
        }

        private fun fromParts(clip: MotionClip, axes: Map<String, Axis>): MotionTemplate {
            require(clip.curves.size in 1..256 && clip.curves.map { it.parameterId }.toSet() == axes.keys) {
                "Template ranges must match its 1..256 parameter curves"
            }
            clip.curves.forEach { curve ->
                val axis = axes.getValue(curve.parameterId)
                val limits = MotionLoops.keyLimits(axis.min, axis.max, axis.repeat)
                require(curve.keys.size <= 4096 && curve.keys.all { it.time in 0f..clip.duration && it.value in limits }) {
                    "Template keys are outside the clip or parameter range: ${curve.parameterId}"
                }
            }
            require(clip.events.all { it.time <= clip.duration }) { "Template events must lie within the clip" }
            return MotionTemplate(clip.copy(id = "template", builtin = null, enabled = true, fileStem = null,
                exportGroup = null, parameterRoles = emptyMap(), capturedRanges = emptyMap()), axes)
        }
    }
}
