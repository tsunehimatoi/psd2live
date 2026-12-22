package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput
import io.github.psd2live.format.model.PhysicsSegment
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsInput
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsOutput
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsSettingsSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsSettingsSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsSourceType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsVertex
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import java.util.UUID

/** Writes editable Cubism physics settings into a fresh CMO3 graph. */
public object Cmo3Physics {
	public fun inject(root: CModelSource, rules: List<PhysicsGroup>, fps: Int): Int {
		val physicsSet = root.physicsSettingsSourceSet as? CPhysicsSettingsSourceSet
			?: error("The CMO3 model has no physics settings set")
		// The pipeline only injects into its own fresh graph, so replace the known empty collection
		// with the exact carray_list type expected by the editor instead of using an unsafe cast.
		val sources = CArrayList<Any?>().also { physicsSet._sourceCubismPhysics = it }
		val parameterSet = root.parameterSourceSet as? CParameterSourceSet
			?: error("The CMO3 model has no parameter set")
		val parameters = elements(parameterSet._sources).filterIsInstance<CParameterSource>()
		val parameterById = parameters.mapNotNull { param ->
			val id = (param.id as? Id)?.idstr?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
			id to param
		}.toMap()
		if (rules.isEmpty()) return 0
		for (rule in rules) {
			val setting = CPhysicsSettingsSource().apply {
				name = rule.name
				guid = guid("CPhysicsSettingsGuid", rule.name)
				id = Id("CPhysicsSettingId").apply { idstr = rule.id }
				inputs = CArrayList<Any?>(
					rule.inputs.mapNotNull { inputRule -> input(rule, parameterById, inputRule) },
				)
				outputs = CArrayList<Any?>(
					rule.outputs.mapNotNull { outputRule ->
						val output = parameterById[outputRule.parameter] ?: return@mapNotNull null
						CPhysicsOutput().apply {
							guid = guid("CPhysicsDataGuid", "out_${rule.id}_${outputRule.parameter}")
							destination = output.guid
							vertexIndex = outputRule.vertex
							translationScale = when (outputRule.source) {
								PhysicsSource.X -> vector(outputRule.scale, 0f)
								PhysicsSource.Y -> vector(0f, outputRule.scale)
								PhysicsSource.ANGLE -> vector(0f, 0f)
							}
							angleScale = if (outputRule.source == PhysicsSource.ANGLE) outputRule.scale else 0f
							weight = outputRule.weight
							type = sourceType(outputRule.source)
							isReverse = outputRule.reflect
						}
					},
				)
				val ys = Cubism3Json.vertexY(rule)
				vertices = CArrayList<Any?>(
					(listOf(null) + rule.segments).mapIndexed { index, segment -> vertex(rule, index, ys[index], segment) },
				)
				val n = rule.normalization
				normalizedPositionValueMax = n.positionMax
				normalizedPositionValueMin = n.positionMin
				normalizedPositionDefaultValue = n.positionDefault
				normalizedAngleValueMax = n.angleMax
				normalizedAngleValueMin = n.angleMin
				normalizedAngleDefaultValue = n.angleDefault
			}
			sources.add(setting)
		}
		physicsSet.selectedCubismPhysics = (sources.firstOrNull() as? CPhysicsSettingsSource)?.guid
		physicsSet.settingFPS = fps.takeIf { it > 0 }
		return rules.size
	}

	private fun input(
		rule: PhysicsGroup,
		parameterById: Map<String, CParameterSource>,
		input: PhysicsInput,
	): CPhysicsInput? {
		val parameter = parameterById[input.parameter] ?: return null
		return CPhysicsInput().apply {
			guid = guid("CPhysicsDataGuid", "in_${rule.id}_${input.parameter}")
			source = parameter.guid
			angleScale = 0f
			translationScale = vector(0f, 0f)
			weight = input.weight
			type = sourceType(input.source)
			isReverse = input.reflect
		}
	}

	private fun sourceType(source: PhysicsSource): CPhysicsSourceType = when (source) {
		PhysicsSource.X -> CPhysicsSourceType.SRC_TO_X
		PhysicsSource.Y -> CPhysicsSourceType.SRC_TO_Y
		PhysicsSource.ANGLE -> CPhysicsSourceType.SRC_TO_G_ANGLE
	}

	/** [segment] is null for the root particle. */
	private fun vertex(rule: PhysicsGroup, index: Int, y: Float, segment: PhysicsSegment?): CPhysicsVertex =
		CPhysicsVertex().apply {
			guid = guid("CPhysicsDataGuid", "v${index}_${rule.id}")
			position = vector(0f, y)
			mobility = segment?.mobility ?: 1f
			delay = segment?.delay ?: 1f
			acceleration = segment?.acceleration ?: 1f
			radius = segment?.length ?: 0f
		}

	private fun vector(x: Float, y: Float): GVector2 = GVector2().apply {
		this.x = x
		this.y = y
	}

	private fun guid(kind: String, note: String): Guid = Guid(kind).apply {
		uuid = UUID.randomUUID().toString()
		this.note = note
	}

	private fun elements(value: Any?): List<Any?> = when (value) {
		is Iterable<*> -> value.toList()
		is Array<*> -> value.toList()
		else -> emptyList()
	}
}
