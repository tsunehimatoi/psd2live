/** Vertex group kinds and per-vertex weight container (pin, stiffness, mass, damping, wind, goal, bone). */
package io.github.psd2live.rig.model

enum class VertexGroupKind(val jsonName: String) {
	PIN("pin"),
	STIFFNESS("stiffness"),
	MASS("mass"),
	DAMPING("damping"),
	WIND("wind"),
	GOAL("goal"),
	BONE("bone");

	companion object {
		val RETIRED = setOf("collide", "collider")

		fun parse(text: String): VertexGroupKind = entries.firstOrNull { it.jsonName.equals(text, ignoreCase = true) || it.name.equals(text, ignoreCase = true) }
			?: throw IllegalArgumentException("Unknown vertex group kind: $text (${entries.joinToString { it.jsonName }})")
	}
}

class VertexGroup(
	val name: String,
	val drawableId: DrawableId,
	val kind: VertexGroupKind,
	val weights: FloatArray,
) {
	init {
		require(name.isNotBlank() && name.none(Char::isISOControl)) { "Vertex group name is required" }
		require(weights.all { it.isFinite() && it in 0f..1f }) { "Vertex group weights must be within 0..1" }
	}

	fun copy(
		name: String = this.name,
		drawableId: DrawableId = this.drawableId,
		kind: VertexGroupKind = this.kind,
		weights: FloatArray = this.weights,
	): VertexGroup = VertexGroup(name, drawableId, kind, weights)

	override fun equals(other: Any?): Boolean = other is VertexGroup && name == other.name &&
		drawableId == other.drawableId && kind == other.kind && weights.contentEquals(other.weights)

	override fun hashCode(): Int = ((name.hashCode() * 31 + drawableId.hashCode()) * 31 + kind.hashCode()) * 31 + weights.contentHashCode()

	override fun toString(): String = "VertexGroup($name, ${drawableId.raw}, $kind, ${weights.size} vertices)"
}
