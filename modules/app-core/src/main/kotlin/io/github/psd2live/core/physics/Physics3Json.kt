/** Serialization and deserialization between physics3.json, IR physics groups, and editable settings. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.targets.cubism.Cubism3Json
import io.github.psd2live.format.model.PhysicsGroup as IrPhysicsGroup


/** physics3.json, written the way Cubism Editor exports it and read the way the Cubism runtime does. */
object Physics3Json {
	/** The settings of a file, in file order, and its `Fps` if it declares one. */
	data class Physics3(val settings: List<RigPhysicsEdit>, val fps: Float?)

	/** physics3.json for [settings] stepping at [fps] (no `Fps` when unlimited), or null when there are none. */
	fun write(settings: List<RigPhysicsEdit>, fps: Int): String? = Cubism3Json.physics3(settings.map(::group), fps)

	/** A pendulum setting as its neutral IR group. */
	fun group(setting: RigPhysicsEdit): IrPhysicsGroup = io.github.psd2live.algorithms.physics.PhysicsGroups.fromSetting(setting)

    /** Exact inverse for materializing generated groups as ordinary editable physics. */
    fun setting(group: IrPhysicsGroup): RigPhysicsEdit {
        fun type(source: PhysicsSource): PhysicsSourceType = when (source) {
            PhysicsSource.X -> PhysicsSourceType.X
            PhysicsSource.Y -> PhysicsSourceType.Y
            PhysicsSource.ANGLE -> PhysicsSourceType.ANGLE
        }
        return RigPhysicsEdit(group.id, group.name,
            group.inputs.map { PhysicsInput(it.parameter, it.weight, type(it.source), it.reflect) },
            group.outputs.map { PhysicsOutput(it.parameter, it.vertex, it.scale, it.weight, type(it.source), it.reflect) },
            group.segments.map { PhysicsSegment(it.length, it.mobility, it.delay, it.acceleration) },
            group.normalization.let { PhysicsNormalization(it.positionMin, it.positionDefault, it.positionMax, it.angleMin, it.angleDefault, it.angleMax) })
    }

	/** Reads vertex radii as segment lengths, as Cubism does; positions are ignored. */
	fun read(text: String): Physics3 {
		val file = io.github.psd2live.targets.cubism.moc3.format.Moc3.readPhysics3(text)
		val names = file.meta.physicsDictionary.associate { it.id to it.name }
		fun type(t: String) = when (t) {
			"Angle" -> PhysicsSourceType.ANGLE
			"Y" -> PhysicsSourceType.Y
			else -> PhysicsSourceType.X
		}
		return Physics3(file.physicsSettings.mapIndexed { index, s ->
			val id = s.id.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: "PhysicsSetting${index + 1}"
			val n = s.normalization
			RigPhysicsEdit(
				id = id,
				name = names[id]?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: id,
				inputs = s.input.mapNotNull { input ->
					val parameter = input.source.id.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: return@mapNotNull null
					PhysicsInput(parameter, input.weight.content.toFloat(), type(input.type), input.reflect)
				},
				outputs = s.output.mapNotNull { output ->
					val parameter = output.destination.id.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: return@mapNotNull null
					if (output.vertexIndex < 1) return@mapNotNull null
					PhysicsOutput(parameter, output.vertexIndex, output.scale.content.toFloat(), output.weight.content.toFloat(), type(output.type), output.reflect)
				},
				segments = s.vertices.drop(1).map { v ->
					PhysicsSegment(v.radius.content.toFloat(), v.mobility.content.toFloat(), v.delay.content.toFloat(), v.acceleration.content.toFloat())
				},
				normalization = PhysicsNormalization(n.position.minimum.content.toFloat(), n.position.default.content.toFloat(), n.position.maximum.content.toFloat(),
					n.angle.minimum.content.toFloat(), n.angle.default.content.toFloat(), n.angle.maximum.content.toFloat()),
			)
		}, file.meta.fps?.content?.toFloatOrNull())
	}

	/** Particle positions down the strand, root first; Cubism reads only the radii, but writes both. */
	fun vertexY(setting: RigPhysicsEdit): List<Float> = Cubism3Json.vertexY(group(setting))
}
