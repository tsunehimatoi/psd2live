/** Modifier plugin that bends a target rest mesh along its vertical axis in parent space. */
package io.github.psd2live.algorithms.geometry

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.Floats
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.sin

/** Bends the rest mesh in its parent's coordinate space. Existing pose deltas remain additive. */
class BendAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance,
                         checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.config.keys.all { it == "angleDegrees" }) { "Unsupported Bend setting" }
        val value = instance.config["angleDegrees"]
        val degrees = if (value == null) 15.0 else {
            requireNotNull((value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull) {
                "Bend angleDegrees must be a number"
            }
        }
        require(degrees in -90.0..90.0) { "Bend angleDegrees must be between -90 and 90" }
        require(instance.targets.isNotEmpty() && instance.targets.all { it.kind == "mesh" } &&
            instance.targets.distinct().size == instance.targets.size) { "Bend requires distinct mesh targets" }

        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val mesh = requireNotNull(input.mesh(target.id)) { "Missing Bend target: ${target.id}" }
            val geometry = requireNotNull(mesh.geometry) { "Bend target has no geometry: ${target.id}" }
            if (degrees == 0.0) return@mapNotNull null
            val bent = bend(geometry.positions, Math.toRadians(degrees), target.id, checkpoint)
            if (bent == geometry.positions) null
            else ModifierObjectUpdate(mesh, mesh.copy(geometry = geometry.copy(positions = bent)))
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates))
    }

    private fun bend(positions: Floats, angle: Double, id: String, checkpoint: () -> Unit): Floats {
        require(positions.size >= 2 && positions.size % 2 == 0) { "Invalid Bend target positions: $id" }
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (i in 0 until positions.size step 2) {
            checkpoint()
            val x = positions[i].toDouble()
            val y = positions[i + 1].toDouble()
            require(x.isFinite() && y.isFinite()) { "Non-finite Bend target positions: $id" }
            minX = minOf(minX, x)
            minY = minOf(minY, y)
            maxX = maxOf(maxX, x)
            maxY = maxOf(maxY, y)
        }
        val height = maxY - minY
        require(height > 0.0) { "Bend requires a mesh with nonzero height: $id" }
        val centerX = (minX + maxX) / 2.0
        val curvature = angle / height
        require((maxX - centerX) * abs(curvature) < 1.0) { "Bend angle folds the mesh across its center of curvature: $id" }

        val output = positions.toArray()
        for (i in output.indices step 2) {
            checkpoint()
            val x = positions[i] - centerX
            val y = positions[i + 1] - minY
            if (y == 0.0) continue
            val theta = angle * (y / height)
            val halfSine = sin(theta / 2.0)
            // Use limits near zero so a very small angle still leaves the mesh in place.
            val radialOffset = 2.0 * y * halfSine * (if (theta == 0.0) 0.0 else halfSine / theta)
            val arcHeight = y * (if (theta == 0.0) 1.0 else sin(theta) / theta)
            output[i] = (positions[i] - 2.0 * x * halfSine * halfSine + radialOffset).toFloat()
            output[i + 1] = (positions[i + 1] + (arcHeight - y) - x * sin(theta)).toFloat()
            require(output[i].isFinite() && output[i + 1].isFinite()) { "Bend position out of range: $id" }
        }
        return Floats.wrap(output)
    }
}
