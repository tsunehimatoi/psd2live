package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.i18n.tr
import kotlinx.serialization.json.JsonObject
import io.github.psd2live.rig.model.Parameter
import kotlin.math.abs

object ModelExpressions {
	const val MAX_EXPRESSIONS = 128

	/** Below this a parameter is at its default: a pose captured into an expression leaves it out. */
	private const val EPSILON = 1e-4f

	private fun both(name: String, blend: ExpressionBlend, value: Float) =
		listOf(ExpressionEntry(name.replace("*", "L"), blend, value), ExpressionEntry(name.replace("*", "R"), blend, value))

	/**
	 * What every generated rig gets: the standard face moved into its moods, each where the rig has its parameters, the
	 * rig modules' parameters (eye forms, brow angles, the cheek) carrying each further where the rig has them.
	 * Named in the interface language, as the runtime export has always named them; the first edit keeps those names.
	 */
	val standard: List<ModelExpression> get() = listOf(
		ModelExpression("smile", tr("model.expression.smile"), entries = listOf(
			ExpressionEntry(StandardParameters.MOUTH_FORM.raw, ExpressionBlend.OVERWRITE, 1f),
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.MULTIPLY, 0.75f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.MULTIPLY, 0.75f),
			ExpressionEntry(StandardParameters.BROW_L_Y.raw, ExpressionBlend.ADD, 0.3f),
			ExpressionEntry(StandardParameters.BROW_R_Y.raw, ExpressionBlend.ADD, 0.3f),
		) + both("ParamEye*Smile", ExpressionBlend.OVERWRITE, 1f) + both("ParamBrow*Angle", ExpressionBlend.ADD, 0.2f) +
			ExpressionEntry("ParamCheek", ExpressionBlend.ADD, 0.4f)),
		ModelExpression("sad", tr("model.expression.sad"), entries = listOf(
			ExpressionEntry(StandardParameters.MOUTH_FORM.raw, ExpressionBlend.OVERWRITE, -0.8f),
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.MULTIPLY, 0.85f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.MULTIPLY, 0.85f),
			ExpressionEntry(StandardParameters.BROW_L_Y.raw, ExpressionBlend.ADD, -0.5f),
			ExpressionEntry(StandardParameters.BROW_R_Y.raw, ExpressionBlend.ADD, -0.5f),
		) + both("ParamEye*Form", ExpressionBlend.OVERWRITE, -0.8f) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, 0.9f) +
			both("ParamBrow*Form", ExpressionBlend.OVERWRITE, 0.4f)),
		ModelExpression("angry", tr("model.expression.angry"), entries = listOf(
			ExpressionEntry(StandardParameters.MOUTH_FORM.raw, ExpressionBlend.OVERWRITE, -0.5f),
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.MULTIPLY, 0.9f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.MULTIPLY, 0.9f),
			ExpressionEntry(StandardParameters.BROW_L_Y.raw, ExpressionBlend.ADD, -0.8f),
			ExpressionEntry(StandardParameters.BROW_R_Y.raw, ExpressionBlend.ADD, -0.8f),
		) + both("ParamEye*Form", ExpressionBlend.OVERWRITE, 0.6f) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, -0.8f) +
			both("ParamEye*Squint", ExpressionBlend.OVERWRITE, 0.1f)),
		ModelExpression("surprised", tr("model.expression.surprised"), entries = listOf(
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.OVERWRITE, 1f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.OVERWRITE, 1f),
			ExpressionEntry(StandardParameters.BROW_L_Y.raw, ExpressionBlend.ADD, 0.8f),
			ExpressionEntry(StandardParameters.BROW_R_Y.raw, ExpressionBlend.ADD, 0.8f),
			ExpressionEntry(StandardParameters.MOUTH_OPEN.raw, ExpressionBlend.OVERWRITE, 0.6f),
		) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, 0.3f) + ExpressionEntry("ParamO", ExpressionBlend.OVERWRITE, 0.5f)),
		// The moods only the rig modules can show: shy needs the cheek, sleepy the fitted eyes' squint, gloom its shade.
		ModelExpression("shy", tr("model.expression.shy"), entries = listOf(
			ExpressionEntry("ParamCheek", ExpressionBlend.OVERWRITE, 1f),
			ExpressionEntry(StandardParameters.MOUTH_FORM.raw, ExpressionBlend.OVERWRITE, 0.4f),
			ExpressionEntry(StandardParameters.EYE_BALL_Y.raw, ExpressionBlend.OVERWRITE, -0.4f),
		) + both("ParamEye*Squint", ExpressionBlend.OVERWRITE, 0.35f) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, 0.5f)),
		ModelExpression("sleepy", tr("model.expression.sleepy"), entries = listOf(
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.MULTIPLY, 0.3f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.MULTIPLY, 0.3f),
			ExpressionEntry(StandardParameters.BROW_L_Y.raw, ExpressionBlend.ADD, -0.3f),
			ExpressionEntry(StandardParameters.BROW_R_Y.raw, ExpressionBlend.ADD, -0.3f),
		) + both("ParamEye*Squint", ExpressionBlend.OVERWRITE, 0.2f) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, 0.3f)),
		ModelExpression("gloom", tr("model.expression.gloom"), entries = listOf(
			ExpressionEntry("ParamGloom", ExpressionBlend.OVERWRITE, 1f),
			ExpressionEntry(StandardParameters.MOUTH_FORM.raw, ExpressionBlend.OVERWRITE, -0.5f),
			ExpressionEntry(StandardParameters.EYE_L_OPEN.raw, ExpressionBlend.MULTIPLY, 0.8f),
			ExpressionEntry(StandardParameters.EYE_R_OPEN.raw, ExpressionBlend.MULTIPLY, 0.8f),
		) + both("ParamBrow*Angle", ExpressionBlend.OVERWRITE, 0.6f)),
	)

	/** The parameter a standard expression shows only with: without it the mood is not the rig's to show. */
	private val requires = mapOf("shy" to "ParamCheek", "sleepy" to "ParamEyeLSquint", "gloom" to "ParamGloom")

	/**
	 * The standard expressions on the parameters [parameterIds] holds; one with none of them is left out. [renames] are
	 * the journal's ID conversions of parameters ([RigEditOverlay.idRenames]): a standard parameter is found under its new ID.
	 */
	fun standardFor(parameterIds: Set<String>, renames: Map<String, String> = emptyMap()): List<ModelExpression> = standard.mapNotNull { expression ->
		requires[expression.id]?.let { required -> if ((renames[required] ?: required) !in parameterIds) return@mapNotNull null }
		expression.entries.map { entry -> renames[entry.parameterId]?.let { entry.copy(parameterId = it) } ?: entry }
			.filter { it.parameterId in parameterIds }.takeIf { it.isNotEmpty() }?.let { expression.copy(entries = it) }
	}

	/**
	 * The expressions of [overlay] on a rig with [parameterIds]: the document's once edited; before that the standard
	 * ones on a generated rig, and none on an imported model, whose rigger made its face without them.
	 */
	fun effective(overlay: RigEditOverlay, parameterIds: Set<String>): List<ModelExpression> =
		overlay.expressions ?: if (overlay.importedCmo3 != null) emptyList() else standardFor(parameterIds, overlay.idRenames.parameters)

	/**
	 * What an export writes: [effective], each without the parameters the rig no longer has. An authored expression
	 * left with none still exports, as the neutral expression a host resets to.
	 */
	fun exported(overlay: RigEditOverlay, parameterIds: Set<String>): List<ModelExpression> =
		effective(overlay, parameterIds).map { expression -> expression.copy(entries = expression.entries.filter { it.parameterId in parameterIds }) }

	/** The parameters [expression] names that [parameterIds] lacks: left by an earlier edit, skipped at export. */
	fun missing(expression: ModelExpression, parameterIds: Set<String>): List<String> =
		expression.entries.map { it.parameterId }.filter { it !in parameterIds }

	/**
	 * An expression of the pose [values]: every parameter away from its default, added on as its offset from the
	 * default, as an expression made in Cubism's animation view starts.
	 */
	fun entriesOfPose(values: Map<String, Float>, parameters: List<Parameter>): List<ExpressionEntry> = parameters.mapNotNull { parameter ->
		val value = values[parameter.id.raw]?.takeIf(Float::isFinite)?.coerceIn(parameter.min, parameter.max) ?: return@mapNotNull null
		val offset = value - parameter.default
		if (abs(offset) < EPSILON) null else ExpressionEntry(parameter.id.raw, ExpressionBlend.ADD, offset)
	}

	/** [entry] blended as [blend] instead, its value converted so the parameter at its default ends where it did. */
	fun withBlend(entry: ExpressionEntry, blend: ExpressionBlend, default: Float): ExpressionEntry {
		if (blend == entry.blend) return entry
		val result = result(entry, default)
		val value = when (blend) {
			ExpressionBlend.ADD -> result - default
			ExpressionBlend.OVERWRITE -> result
			ExpressionBlend.MULTIPLY -> if (abs(default) < EPSILON) 1f else result / default
		}
		return entry.copy(blend = blend, value = value)
	}

	/** What [entry] makes of a parameter at [base]. */
	fun result(entry: ExpressionEntry, base: Float): Float = when (entry.blend) {
		ExpressionBlend.ADD -> base + entry.value
		ExpressionBlend.MULTIPLY -> base * entry.value
		ExpressionBlend.OVERWRITE -> entry.value
	}

	/** [values] with [expression] applied at full weight, each parameter held in its range; the preview of an expression. */
	fun applied(expression: ModelExpression, values: Map<String, Float>, parameters: List<Parameter>): Map<String, Float> {
		val byId = parameters.associateBy { it.id.raw }
		return expression.entries.mapNotNull { entry ->
			val parameter = byId[entry.parameterId] ?: return@mapNotNull null
			entry.parameterId to result(entry, values[entry.parameterId] ?: parameter.default).coerceIn(parameter.min, parameter.max)
		}.toMap()
	}

	/** An expression ID unused by [expressions]. */
	fun newId(expressions: List<ModelExpression>): String {
		var index = expressions.size + 1
		while (expressions.any { it.id == "exp_$index" }) index++
		return "exp_$index"
	}

	/** [base], or [base] with the first free number, unused as a name in [expressions]. */
	fun uniqueName(expressions: List<ModelExpression>, base: String): String {
		val taken = expressions.mapTo(HashSet()) { it.name.lowercase() }
		if (base.lowercase() !in taken) return base
		var index = 2
		while ("$base $index".lowercase() in taken) index++
		return "$base $index"
	}

	/** [expressions] once known to be a valid list, every entry on one of [parameterIds] when given. */
	fun validated(expressions: List<ModelExpression>, parameterIds: Set<String>? = null): List<ModelExpression> = ModelSidecarSpecs.validated(expressions, parameterIds)
	fun toJson(expression: ModelExpression): JsonObject = ModelSidecarSpecs.toJson(expression)
	fun fromJson(o: JsonObject): ModelExpression = ModelSidecarSpecs.fromJson(o)
}

object ModelPoses {
	fun partIds(pose: ModelPose): List<String> = ModelSidecarSpecs.partIds(pose)
	fun validated(pose: ModelPose, partIds: Set<String>? = null): ModelPose = ModelSidecarSpecs.validated(pose, partIds)
	fun exported(pose: ModelPose?, partIds: Set<String>): ModelPose? {
		val groups = pose?.groups.orEmpty().mapNotNull { group ->
			group.parts.filter { it.partId in partIds }.map { it.copy(links = it.links.filter(partIds::contains)) }
				.takeIf { it.isNotEmpty() }?.let(::PoseGroup)
		}
		return if (pose == null || groups.isEmpty()) null else pose.copy(groups = groups)
	}

	fun toJson(pose: ModelPose): JsonObject = ModelSidecarSpecs.toJson(pose)
	fun fromJson(o: JsonObject): ModelPose = ModelSidecarSpecs.fromPoseJson(o)
}

/**
 * What the model's sidecar data - motions, expressions and the pose - keeps when the rig's objects change: they name
 * parameters and parts by ID, so a deleted parameter or an ID changed in the rig updates them in the same edit.
 */
object ModelSidecars {
	/**
	 * [overlay] with every reference to the [kind] (`parameter` or `part`) [from] renamed [to]: motion curves and
	 * expression entries for a parameter, pose parts and links for a part. Expressions not taken into the document yet
	 * are the standard ones, which follow the rig by themselves.
	 */
	fun withIdRenamed(overlay: RigEditOverlay, kind: String, from: String, to: String): RigEditOverlay {
		if (from == to) return overlay
		return when (kind) {
			"parameter" -> overlay.copy(
                motionSources = overlay.motionSources.mapValues { AppliedMotionRecords.renameReference(it.value, kind, from, to) },
				motionClips = overlay.motionClips.map { clip ->
					if (clip.curves.none { it.parameterId == from } && clip.parameterRoles.values.none { from in it } && from !in clip.capturedRanges) clip
					else clip.copy(curves = clip.curves.filterNot { it.parameterId == to }.map { if (it.parameterId == from) it.copy(parameterId = to) else it },
                        parameterRoles = clip.parameterRoles.mapValues { (_, ids) -> ids.map { if (it == from) to else it }.distinct() },
                        capturedRanges = if (from in clip.capturedRanges) (clip.capturedRanges - from - to) + (to to clip.capturedRanges.getValue(from)) else clip.capturedRanges)
				},
				expressions = overlay.expressions?.map { expression ->
					if (expression.entries.none { it.parameterId == from }) expression
					else expression.copy(entries = expression.entries.filterNot { it.parameterId == to }.map { if (it.parameterId == from) it.copy(parameterId = to) else it })
				},
			)
			"part" -> overlay.copy(
                motionSources = overlay.motionSources.mapValues { AppliedMotionRecords.renameReference(it.value, kind, from, to) },
                pose = overlay.pose?.let { pose ->
				fun id(value: String) = if (value == from) to else value
				pose.copy(groups = pose.groups.map { group -> PoseGroup(group.parts.map { PosePart(id(it.partId), it.links.map(::id)) }) })
			})
			else -> overlay
		}
	}

	/** [overlay] without the expression entries on parameter [parameterId], once it is deleted. */
	fun withoutParameter(overlay: RigEditOverlay, parameterId: String): RigEditOverlay {
		val expressions = overlay.expressions ?: return overlay
		val next = expressions.map { expression -> expression.copy(entries = expression.entries.filterNot { it.parameterId == parameterId }) }
		return if (next == expressions) overlay else overlay.copy(expressions = next)
	}

	/** [overlay] with the values its expressions write over parameter [parameterId] held within [min]..[max]. */
	fun withParameterRange(overlay: RigEditOverlay, parameterId: String, min: Float, max: Float): RigEditOverlay {
		val expressions = overlay.expressions ?: return overlay
		val next = expressions.map { expression ->
			expression.copy(entries = expression.entries.map {
				if (it.parameterId == parameterId && it.blend == ExpressionBlend.OVERWRITE) it.copy(value = it.value.coerceIn(min, max)) else it
			})
		}
		return if (next == expressions) overlay else overlay.copy(expressions = next)
	}
}
