/** Expression and pose sidecar data models, validation, and JSON serialization. */
package io.github.psd2live.document

import kotlinx.serialization.json.*

enum class ExpressionBlend(val exp3: String) { ADD("Add"), MULTIPLY("Multiply"), OVERWRITE("Overwrite") }

/** One parameter an expression sets: [value] is added to, multiplied into or written over the motion's value. */
data class ExpressionEntry(val parameterId: String, val blend: ExpressionBlend, val value: Float) {
	init {
		require(parameterId.isNotBlank()) { "An expression entry needs a parameter" }
		require(value.isFinite()) { "Expression values must be finite" }
	}
}

/**
 * A facial expression a host switches to over whatever motion plays (Cubism's exp3): a few parameters, each with its
 * blend, faded in and out over [fadeIn] and [fadeOut] seconds. [id] names its exported file, [name] is what the
 * model's settings list it as.
 */
data class ModelExpression(
	val id: String,
	val name: String,
	val fadeIn: Float = DEFAULT_FADE,
	val fadeOut: Float = DEFAULT_FADE,
	val entries: List<ExpressionEntry> = emptyList(),
) {
	init {
		require(ID.matches(id)) { "Expression ID must be 1-64 ASCII letters, digits, underscores or hyphens" }
		require(name.isNotBlank() && name.length <= MAX_NAME && name.none(Char::isISOControl)) { "Invalid expression name" }
		require(fadeIn.isFinite() && fadeIn in 0f..MAX_FADE && fadeOut.isFinite() && fadeOut in 0f..MAX_FADE) {
			"Expression fades must be within 0..$MAX_FADE seconds"
		}
		require(entries.size <= MAX_ENTRIES) { "An expression sets at most $MAX_ENTRIES parameters" }
		require(entries.map { it.parameterId }.distinct().size == entries.size) { "An expression sets each parameter once" }
	}

	fun entry(parameterId: String): ExpressionEntry? = entries.firstOrNull { it.parameterId == parameterId }

	companion object {
		/** Half a second each way, as Cubism Editor's expression settings start. */
		const val DEFAULT_FADE = 0.5f
		const val MAX_FADE = 10f
		const val MAX_NAME = 64
		const val MAX_ENTRIES = 256
		val ID = Regex("[A-Za-z0-9_-]{1,64}")
	}
}

/** A part of a pose group, and the parts that show and hide with it (Cubism's pose3 `Link`). */
data class PosePart(val partId: String, val links: List<String> = emptyList()) {
	init {
		require(partId.isNotBlank() && links.none { it.isBlank() }) { "Pose parts need IDs" }
	}

	val ids: List<String> get() = listOf(partId) + links
}

/** Parts of which one shows at a time, as arm A and arm B; at load the first shows. */
data class PoseGroup(val parts: List<PosePart>) {
	init {
		require(parts.isNotEmpty()) { "A pose group needs a part" }
	}
}

/** The model's pose (Cubism's pose3): its groups, and the seconds a switch inside a group fades over. */
data class ModelPose(val fadeIn: Float = DEFAULT_FADE, val groups: List<PoseGroup> = emptyList()) {
	init {
		require(fadeIn.isFinite() && fadeIn in 0f..ModelExpression.MAX_FADE) { "Pose fade must be within 0..${ModelExpression.MAX_FADE} seconds" }
		require(groups.size <= MAX_GROUPS && groups.all { it.parts.size <= MAX_GROUPS }) { "A pose has at most $MAX_GROUPS groups of $MAX_GROUPS parts" }
		val ids = groups.flatMap { group -> group.parts.flatMap { it.ids } }
		require(ids.distinct().size == ids.size) { "A part is in one pose group once" }
	}

	companion object {
		/** Cubism's default pose fade. */
		const val DEFAULT_FADE = 0.5f
		const val MAX_GROUPS = 64
	}
}

object ModelSidecarSpecs {
	const val MAX_EXPRESSIONS = 128
	fun validated(expressions: List<ModelExpression>, parameterIds: Set<String>? = null): List<ModelExpression> {
		require(expressions.size <= MAX_EXPRESSIONS) { "A model has at most $MAX_EXPRESSIONS expressions" }
		require(expressions.map { it.id.lowercase() }.distinct().size == expressions.size) { "Duplicate expression IDs" }
		require(expressions.map { it.name.lowercase() }.distinct().size == expressions.size) { "Duplicate expression names" }
		if (parameterIds != null) expressions.forEach { expression ->
			expression.entries.firstOrNull { it.parameterId !in parameterIds }?.let { throw IllegalArgumentException("Unknown expression parameter: ${it.parameterId}") }
		}
		return expressions
	}

	fun toJson(expression: ModelExpression): JsonObject = buildJsonObject {
		put("id", expression.id); put("name", expression.name)
		put("fade_in", expression.fadeIn); put("fade_out", expression.fadeOut)
		putJsonArray("entries") {
			for (entry in expression.entries) add(buildJsonObject {
				put("parameter", entry.parameterId); put("blend", entry.blend.name); put("value", entry.value)
			})
		}
	}

	fun fromJson(o: JsonObject): ModelExpression = ModelExpression(
		id = o.getValue("id").jsonPrimitive.content,
		name = o.getValue("name").jsonPrimitive.content,
		fadeIn = o["fade_in"]?.jsonPrimitive?.float ?: ModelExpression.DEFAULT_FADE,
		fadeOut = o["fade_out"]?.jsonPrimitive?.float ?: ModelExpression.DEFAULT_FADE,
		entries = o["entries"]?.jsonArray.orEmpty().map { element ->
			val entry = element.jsonObject
			ExpressionEntry(entry.getValue("parameter").jsonPrimitive.content,
				ExpressionBlend.valueOf(entry.getValue("blend").jsonPrimitive.content.uppercase()), entry.getValue("value").jsonPrimitive.float)
		},
	)

	fun partIds(pose: ModelPose): List<String> = pose.groups.flatMap { group -> group.parts.flatMap { it.ids } }

	/** [pose] once known to name only parts of [partIds], when given. */
	fun validated(pose: ModelPose, partIds: Set<String>? = null): ModelPose {
		if (partIds != null) partIds(pose).firstOrNull { it !in partIds }?.let {
			throw IllegalArgumentException("Part not found: $it")
		}
		return pose
	}

	fun toJson(pose: ModelPose): JsonObject = buildJsonObject {
		put("fade_in", pose.fadeIn)
		putJsonArray("groups") {
			for (group in pose.groups) addJsonArray {
				for (part in group.parts) add(buildJsonObject {
					put("part", part.partId)
					if (part.links.isNotEmpty()) putJsonArray("links") { part.links.forEach { add(JsonPrimitive(it)) } }
				})
			}
		}
	}

	fun fromPoseJson(o: JsonObject): ModelPose = ModelPose(
		fadeIn = o["fade_in"]?.jsonPrimitive?.float ?: ModelPose.DEFAULT_FADE,
		groups = o["groups"]?.jsonArray.orEmpty().map { group ->
			PoseGroup(group.jsonArray.map { element ->
				val part = element.jsonObject
				PosePart(part.getValue("part").jsonPrimitive.content, part["links"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content })
			})
		},
	)
}
