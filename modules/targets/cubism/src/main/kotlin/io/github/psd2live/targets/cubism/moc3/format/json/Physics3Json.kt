/** Serializable data models for Cubism `*.physics3.json` physics rig sidecars. */
package io.github.psd2live.targets.cubism.moc3.format.json

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/**
 * `*.physics3.json` - the physics rig definition (input/output bindings, particle chains).
 *
 * EN: Physical quantities (weights, scales, positions, forces, normalization bounds) are kept as
 *     [JsonPrimitive] so the editor's exact numeric tokens round-trip (it prints integral floats
 *     without a trailing `.0`). The physics math is out of scope here; this only models the file.
 * JA: 物理演算リグ定義。数値はトークン保持。
 *
 * Decoding reads what the Cubism Framework reads: a key it finds missing reads as zero, false or empty
 * (so a document without settings is a rig without physics), and [EffectiveForces] defaults to the
 * editor's standard gravity and wind. Encoding always writes every field.
 *
 * @see <a href="https://docs.umamo.org/format/MOC3.md">MOC3.md §physics3.json</a>
 */
@Serializable
public data class Physics3Json(
	@SerialName("Version") val version: Int = 3,
	@SerialName("Meta") val meta: PhysicsMeta = PhysicsMeta(),
	@SerialName("PhysicsSettings") val physicsSettings: List<PhysicsSetting> = emptyList(),
)

/** Counts, effective forces, optional fps, and the names dictionary for a [Physics3Json]. */
@Serializable
public data class PhysicsMeta(
	@SerialName("PhysicsSettingCount") val physicsSettingCount: Int = 0,
	@SerialName("TotalInputCount") val totalInputCount: Int = 0,
	@SerialName("TotalOutputCount") val totalOutputCount: Int = 0,
	@SerialName("VertexCount") val vertexCount: Int = 0,
	@SerialName("Fps") val fps: JsonPrimitive? = null,
	@SerialName("EffectiveForces") val effectiveForces: EffectiveForces = EffectiveForces(),
	@SerialName("PhysicsDictionary") val physicsDictionary: List<PhysicsDictionaryEntry> = emptyList(),
)

/** The constant gravity and wind vectors. */
@Serializable
public data class EffectiveForces(
	@SerialName("Gravity") val gravity: PhysicsVector2 = PhysicsVector2(y = JsonPrimitive(-1)),
	@SerialName("Wind") val wind: PhysicsVector2 = PhysicsVector2(),
)

/** A 2D vector with token-preserving components. */
@Serializable
public data class PhysicsVector2(
	@SerialName("X") val x: JsonPrimitive = JsonPrimitive(0),
	@SerialName("Y") val y: JsonPrimitive = JsonPrimitive(0),
)

/** A `(Id, Name)` pair naming a physics setting (parallel to [Physics3Json.physicsSettings] by index). */
@Serializable
public data class PhysicsDictionaryEntry(
	@SerialName("Id") val id: String = "",
	@SerialName("Name") val name: String = "",
)

/** One physics setting: its inputs, outputs, particle chain, and normalization. */
@Serializable
public data class PhysicsSetting(
	@SerialName("Id") val id: String = "",
	@SerialName("Input") val input: List<PhysicsInput> = emptyList(),
	@SerialName("Output") val output: List<PhysicsOutput> = emptyList(),
	@SerialName("Vertices") val vertices: List<PhysicsVertex> = emptyList(),
	@SerialName("Normalization") val normalization: PhysicsNormalization = PhysicsNormalization(),
)

/** A parameter-driven input to the rig. */
@Serializable
public data class PhysicsInput(
	@SerialName("Source") val source: PhysicsTarget = PhysicsTarget(),
	@SerialName("Weight") val weight: JsonPrimitive = JsonPrimitive(0),
	@SerialName("Type") val type: String = "X",
	@SerialName("Reflect") val reflect: Boolean = false,
)

/** A particle-driven output to a parameter. */
@Serializable
public data class PhysicsOutput(
	@SerialName("Destination") val destination: PhysicsTarget = PhysicsTarget(),
	@SerialName("VertexIndex") val vertexIndex: Int = 1,
	@SerialName("Scale") val scale: JsonPrimitive = JsonPrimitive(1),
	@SerialName("Weight") val weight: JsonPrimitive = JsonPrimitive(0),
	@SerialName("Type") val type: String = "Angle",
	@SerialName("Reflect") val reflect: Boolean = false,
)

/** A target reference (`Target` kind + `Id`). */
@Serializable
public data class PhysicsTarget(
	@SerialName("Target") val target: String = "Parameter",
	@SerialName("Id") val id: String = "",
)

/** A particle in the chain (`[0]` is the anchor). */
@Serializable
public data class PhysicsVertex(
	@SerialName("Position") val position: PhysicsVector2 = PhysicsVector2(),
	@SerialName("Mobility") val mobility: JsonPrimitive = JsonPrimitive(1),
	@SerialName("Delay") val delay: JsonPrimitive = JsonPrimitive(1),
	@SerialName("Acceleration") val acceleration: JsonPrimitive = JsonPrimitive(1),
	@SerialName("Radius") val radius: JsonPrimitive = JsonPrimitive(0),
)

/** Input normalization ranges for position and angle. */
@Serializable
public data class PhysicsNormalization(
	@SerialName("Position") val position: PhysicsNormalizationRange = PhysicsNormalizationRange(),
	@SerialName("Angle") val angle: PhysicsNormalizationRange = PhysicsNormalizationRange(),
)

/** A `(Minimum, Default, Maximum)` normalization range. */
@Serializable
public data class PhysicsNormalizationRange(
	@SerialName("Minimum") val minimum: JsonPrimitive = JsonPrimitive(0),
	@SerialName("Default") val default: JsonPrimitive = JsonPrimitive(0),
	@SerialName("Maximum") val maximum: JsonPrimitive = JsonPrimitive(0),
)