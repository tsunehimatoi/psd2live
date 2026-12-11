package io.github.psd2live.document.interior

import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.hypot
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Rgb
import kotlinx.serialization.json.*

/** What a structure line most likely is; only the author decides that a line folds the material. */
internal enum class StructureKind {
	/** A crease: a dark stroke with free or tapered ends or shading on one side, or the axis of a shadow wedge. */
	FOLD,
	/** The boundary of a shading tone. */
	SHADE,
	/** A printed or drawn line: colour boundaries, closed rings, evenly repeated strokes, trims along the outline. */
	PATTERN,
}

/** Source-raster coordinates. Neither atlas UVs, document placement nor canvas zoom belong here. */
internal data class InteriorPoint(val x: Float, val y: Float) {
	init {
		require(x.isFinite() && y.isFinite()) { "Interior points must be finite" }
	}
}

/** Image edges suggest topology only. A user must explicitly mark a guide as a fold. */
internal enum class InteriorGuidePurpose {
	TOPOLOGY,
	FOLD,
}

internal data class InteriorGuide(
	val id: String,
	val points: List<InteriorPoint>,
	val purpose: InteriorGuidePurpose = InteriorGuidePurpose.TOPOLOGY,
	/** Fold support radius in source pixels, not screen pixels. */
	val radius: Float = 16f,
	val amount: Float = 1f,
	/** A longitudinal-only crease, as in the reference material binding. */
	val pitchOnly: Boolean = false,
	/**
	 * What the texture analysis took the line for, when it came from one ([TextureStructure]); null for a guide the
	 * author drew. A detected line stays [InteriorGuidePurpose.TOPOLOGY] until the author marks it a fold.
	 */
	val detected: StructureKind? = null,
) {
	init {
		require(id.isNotBlank() && id.none(Char::isISOControl)) { "Interior guide needs an ID" }
		require(points.size in 2..256 && points.zipWithNext().all { (a, b) -> a != b }) {
			"Interior guide needs distinct consecutive points"
		}
		require(radius.isFinite() && radius > 0 && amount.isFinite() && amount in 0f..2f) {
			"Invalid fold settings"
		}
	}
}

/** Independent absolute gains, in units of 100%. Contour is 0 = free, 1 = retained. */
internal data class InteriorSurfaceSettings(
	val horizontal: Float = 1f,
	val vertical: Float = 1f,
	val bulge: Float = .85f,
	val press: Float = 1f,
	val folds: Float = .85f,
	val contour: Float = 1f,
) {
	init {
		require(
			listOf(horizontal, vertical, bulge, press, folds).all { it.isFinite() && it in 0f..2f }
		) {
			"Invalid interior surface amounts"
		}
		require(contour.isFinite() && contour in 0f..1f) { "Invalid interior contour retention" }
	}
}


/** Optional parameter-time layer. The approved static surface and its bake never change. */
internal data class InteriorMotionSettings(
	val enabled: Boolean = true,
	val sensitivityX: Float = .65f,
	val sensitivityY: Float = .65f,
	val responseSeconds: Float = .10f,
	val transmissionSeconds: Float = .16f,
	val transmissionStrength: Float = .55f,
	val from: InteriorPoint = InteriorPoint(.5f, .05f),
	val to: InteriorPoint = InteriorPoint(.5f, .95f),
) {
	init {
		require(
			sensitivityX.isFinite() &&
				sensitivityX in .1f..1f &&
				sensitivityY.isFinite() &&
				sensitivityY in .1f..1f
		)
		require(responseSeconds.isFinite() && responseSeconds in 0f..0.6f)
		require(transmissionSeconds.isFinite() && transmissionSeconds in 0f..0.5f)
		require(transmissionStrength.isFinite() && transmissionStrength in 0f..1f)
		require(listOf(from.x, from.y, to.x, to.y).all { it in 0f..1f })
		require(hypot((to.x - from.x).toDouble(), (to.y - from.y).toDouble()) >= .05)
	}

	/**
	 * Mouse preview gain only. Explicit poses bypass this; the saved maximum shape is unchanged.
	 */
	fun pointer(x: Float, y: Float): Pair<Float, Float> {
		require(x.isFinite() && y.isFinite())
		fun map(v: Float, s: Float) = v.coerceIn(-1f, 1f) * s
		return map(x, sensitivityX) to map(y, sensitivityY)
	}

	fun toJson() = buildJsonObject {
		put("schema", 1)
		put("enabled", enabled)
		put("sensitivityX", sensitivityX)
		put("sensitivityY", sensitivityY)
		put("responseSeconds", responseSeconds)
		put("transmissionSeconds", transmissionSeconds)
		put("transmissionStrength", transmissionStrength)
		put("from", JsonArray(listOf(JsonPrimitive(from.x), JsonPrimitive(from.y))))
		put("to", JsonArray(listOf(JsonPrimitive(to.x), JsonPrimitive(to.y))))
	}

	companion object {
		fun fromJson(o: JsonObject): InteriorMotionSettings {
			require(o.getValue("schema").jsonPrimitive.int == 1)
			fun point(name: String): InteriorPoint {
				val a = o.getValue(name).jsonArray
				require(a.size == 2)
				return InteriorPoint(a[0].jsonPrimitive.float, a[1].jsonPrimitive.float)
			}
			return InteriorMotionSettings(
				o.getValue("enabled").jsonPrimitive.boolean,
				o.getValue("sensitivityX").jsonPrimitive.float,
				o.getValue("sensitivityY").jsonPrimitive.float,
				o.getValue("responseSeconds").jsonPrimitive.float,
				o.getValue("transmissionSeconds").jsonPrimitive.float,
				o.getValue("transmissionStrength").jsonPrimitive.float,
				point("from"),
				point("to"),
			)
		}
	}
}

internal object NativeInteriorSettingsCodec {
	fun settingsJson(s: InteriorSurfaceSettings) = buildJsonObject {
		put("horizontal", s.horizontal)
		put("vertical", s.vertical)
		put("bulge", s.bulge)
		put("press", s.press)
		put("folds", s.folds)
		put("contour", s.contour)
	}

	fun settings(o: JsonObject) =
		InteriorSurfaceSettings(
			o.getValue("horizontal").jsonPrimitive.float,
			o.getValue("vertical").jsonPrimitive.float,
			o.getValue("bulge").jsonPrimitive.float,
			o.getValue("press").jsonPrimitive.float,
			o.getValue("folds").jsonPrimitive.float,
			o.getValue("contour").jsonPrimitive.float,
		)

	fun guideJson(g: InteriorGuide) = buildJsonObject {
		put("id", g.id)
		put("purpose", g.purpose.name)
		put("radius", g.radius)
		put("amount", g.amount)
		put("pitchOnly", g.pitchOnly)
		g.detected?.let { put("detected", it.name) }
		put("points", JsonArray(g.points.map { JsonArray(listOf(JsonPrimitive(it.x), JsonPrimitive(it.y))) }))
	}

	/** The `guides` of an `interior_put` request; omitted fields take the documented defaults. */
	fun guides(array: JsonArray): List<InteriorGuide> =
		array.mapIndexed { i, e ->
			val g = e.jsonObject
			InteriorGuide(
				g["id"]?.jsonPrimitive?.content ?: "fold$i",
				g.getValue("points").jsonArray.map { p ->
					p.jsonArray.let { InteriorPoint(it[0].jsonPrimitive.float, it[1].jsonPrimitive.float) }
				},
				InteriorGuidePurpose.valueOf(g["purpose"]?.jsonPrimitive?.content ?: "FOLD"),
				g["radius"]?.jsonPrimitive?.float ?: 16f,
				g["amount"]?.jsonPrimitive?.float ?: 1f,
				g["pitchOnly"]?.jsonPrimitive?.boolean ?: false,
				g["detected"]?.jsonPrimitive?.content?.let(StructureKind::valueOf),
			)
		}
}

/** Stored authoring result: playback/replay uses ordinary native blend fields and physics3. */
class NativeInteriorEffect
internal constructor(
	val id: String,
	val target: String,
	val name: String,
	val enabled: Boolean,
	internal val settings: InteriorSurfaceSettings,
	internal val motion: InteriorMotionSettings,
	val sources: List<Parameter>,
	val created: Set<String>,
	internal val generated: List<Parameter>,
	internal val bindings: List<BlendBinding<MeshShape>>,
	val groups: List<RigPhysicsEdit>,
	val meshStamp: String,
	internal val guides: List<InteriorGuide>,
	val errorPixels: Double,
	val tolerancePixels: Double,
	val sourceHash: String? = null,
) {
	init {
		require(listOf(id, target, name).all { it.isNotBlank() && it.none(Char::isISOControl) })
		require(sources.size == 2 && sources.map { it.id }.distinct().size == 2)
		require(sources.all { !it.repeat && it.min < it.default && it.default < it.max })
		require(
			(sources + generated).map { it.id }.distinct().size == sources.size + generated.size
		)
		val known = (sources + generated).map { it.id }.toSet()
		require(
			bindings.all {
				it.parameter in known &&
					it.limits.all { l ->
						l.parameter in known &&
							l.points.all { p -> p.value.isFinite() && p.weight in 0f..1f }
					}
			}
		)
		require(
			groups.flatMap { it.outputParameters }.distinct().size ==
				groups.sumOf { it.outputParameters.size }
		)
		require(
			groups.all { g -> g.outputParameters.all { id -> generated.any { it.id == id } } }
		)

		require(
			bindings.isNotEmpty() &&
				bindings.sumOf { b ->
					b.shapes.sumOf { it?.deltas?.size?.toLong() ?: 0L }
				} <= 16_000_000L
		)
		require(
			bindings.all { b ->
				b.keys.size == b.shapes.size &&
					b.neutralIndex in 0 until b.keys.size &&
					b.keys[b.neutralIndex] == 0f &&
					(0 until b.keys.size).all { b.keys[it].isFinite() } &&
					(0 until b.keys.size - 1).all { b.keys[it] < b.keys[it + 1] }
			}
		)
	}

	val parameterIds
		get() = (sources.filter { it.id in created } + generated).map { it.id }

	internal val definitions
		get() = sources.filter { it.id in created } + generated

	val axes
		get() = bindings.map { it.parameter }.distinct()

	internal fun enabled(value: Boolean) =
		NativeInteriorEffect(
			id,
			target,
			name,
			value,
			settings,
			motion,
			sources,
			created,
			generated,
			bindings,
			groups,
			meshStamp,
			guides,
			errorPixels,
			tolerancePixels,
			sourceHash,
		)

	/**
	 * This recipe with other guides, retaining the old bake until the remesh candidate bakes it on the new mesh.
	 */
	internal fun withGuides(value: List<InteriorGuide>) =
		NativeInteriorEffect(id, target, name, enabled, settings, motion, sources, created, generated, bindings, groups,
			meshStamp, value, errorPixels, tolerancePixels, sourceHash)

	private val json by lazy {
		buildJsonObject {
			put("schema", 1)
			put("id", id)
			put("target", target)
			put("name", name)
			put("enabled", enabled)
			put("meshStamp", meshStamp)
			put("errorPixels", errorPixels)
			put("tolerancePixels", tolerancePixels)
			sourceHash?.let { put("sourceHash", it) }
			put("settings", NativeInteriorSettingsCodec.settingsJson(settings))
			put("motion", motion.toJson())
			put("sources", JsonArray(sources.map(::parameterJson)))
			put("generated", JsonArray(generated.map(::parameterJson)))
			put("created", JsonArray(created.map(::JsonPrimitive)))
			put("groups", JsonArray(groups.map { it.toJson() }))
			put(
				"guides",
				JsonArray(
					guides.map { g ->
						buildJsonObject {
							put("id", g.id)
							put("purpose", g.purpose.name)
							put("radius", g.radius)
							put("amount", g.amount)
							put("pitchOnly", g.pitchOnly)
							g.detected?.let { put("detected", it.name) }
							put(
								"points",
								JsonArray(
									g.points.map {
										JsonArray(listOf(JsonPrimitive(it.x), JsonPrimitive(it.y)))
									}
								),
							)
						}
					}
				),
			)
			put(
				"bindings",
				JsonArray(
					bindings.map { b ->
						buildJsonObject {
							put("parameter", b.parameter)
							put("keys", floats(b.keys.shared()))
							put("neutral", b.neutralIndex)
							put(
								"limits",
								JsonArray(
									b.limits.map { l ->
										buildJsonObject {
											put("parameter", l.parameter)
											put(
												"points",
												JsonArray(
													l.points.map {
														JsonArray(
															listOf(
																JsonPrimitive(it.value),
																JsonPrimitive(it.weight),
															)
														)
													}
												),
											)
										}
									}
								),
							)
							put(
								"forms",
								JsonArray(
									b.shapes.map { f ->
										f?.let {
											buildJsonObject {
												put("positions", packed(f.deltas.shared()))
												put("count", f.deltas.size)
												put("order", f.drawOrder)
												put("opacity", f.opacity)
												put(
													"multiply",
													floats(
														floatArrayOf(
															f.multiply.red,
															f.multiply.green,
															f.multiply.blue,
														)
													),
												)
												put(
													"screen",
													floats(
														floatArrayOf(
															f.screen.red,
															f.screen.green,
															f.screen.blue,
														)
													),
												)
											}
										} ?: JsonNull
									}
								),
							)
						}
					}
				),
			)
		}
	}

	fun configuration(): JsonObject = buildJsonObject {
		put("id", id)
		put("target", target)
		put("name", name)
		put("enabled", enabled)
		put("settings", NativeInteriorSettingsCodec.settingsJson(settings))
		put("motion", motion.toJson())
		put("parameters", JsonArray(sources.map { JsonPrimitive(it.id) }))
		put("created", JsonArray(created.map(::JsonPrimitive)))
		put("outputs", JsonArray(generated.map { JsonPrimitive(it.id) }))
		put("errorPixels", errorPixels)
		put("tolerancePixels", tolerancePixels)
		put(
			"guides",
			JsonArray(
				guides.map { g ->
					buildJsonObject {
						put("id", g.id)
						put("purpose", g.purpose.name)
						put("radius", g.radius)
						put("amount", g.amount)
						put("pitchOnly", g.pitchOnly)
						g.detected?.let { put("detected", it.name) }
						put(
							"points",
							JsonArray(
								g.points.map {
									JsonArray(listOf(JsonPrimitive(it.x), JsonPrimitive(it.y)))
								}
							),
						)
					}
				}
			),
		)
	}

	fun toJson(): JsonObject = json

	private val fingerprint by lazy {
		java.security.MessageDigest.getInstance("SHA-256")
			.digest(json.toString().encodeToByteArray())
			.joinToString("") { "%02x".format(it.toInt() and 255) }
	}

	override fun toString(): String = "NativeInteriorEffect($fingerprint)"

	override fun equals(other: Any?): Boolean =
		other is NativeInteriorEffect && fingerprint == other.fingerprint

	override fun hashCode(): Int = fingerprint.hashCode()

	companion object {
		private fun floats(a: FloatArray) = JsonArray(a.map(::JsonPrimitive))

		private fun parameterJson(p: Parameter) = buildJsonObject {
			put("id", p.id)
			put("name", p.name)
			put("min", p.min)
			put("max", p.max)
			put("default", p.default)
			put("kind", if (p.blend) ParameterKind.BLEND_SHAPE.name else ParameterKind.NORMAL.name)
		}

		private fun parameter(o: JsonObject) =
			Parameter(
				id = o.text("id"),
				name = o.text("name"),
				min = o.number("min"),
				max = o.number("max"),
				default = o.number("default"),
				blend = ParameterKind.valueOf(o.text("kind")) == ParameterKind.BLEND_SHAPE,
			)

		private fun packed(a: FloatArray): String =
			ByteArrayOutputStream()
				.also { out ->
					DataOutputStream(GZIPOutputStream(out)).use { s -> a.forEach(s::writeFloat) }
				}
				.toByteArray()
				.let { Base64.getEncoder().encodeToString(it) }

		private fun unpacked(o: JsonObject): FloatArray {
			val count = o.getValue("count").jsonPrimitive.int
			require(count in 2..2_000_000 && count % 2 == 0)
			return DataInputStream(
					GZIPInputStream(
						ByteArrayInputStream(Base64.getDecoder().decode(o.text("positions")))
					)
				)
				.use { s ->
					FloatArray(count) { s.readFloat().also { require(it.isFinite()) } }
						.also { require(s.read() == -1) }
				}
		}

		fun fromJson(o: JsonObject): NativeInteriorEffect {
			require(o.getValue("schema").jsonPrimitive.int == 1)
			fun color(a: JsonElement) =
				a.jsonArray.map { it.jsonPrimitive.float }.let { Rgb(it[0], it[1], it[2]) }
			val raw = o.getValue("bindings").jsonArray
			require(raw.size in 1..16384)
			require(
				raw.sumOf { b ->
					b.jsonObject.getValue("forms").jsonArray.sumOf { f ->
						if (f == JsonNull) 0L else f.jsonObject.getValue("count").jsonPrimitive.long
					}
				} <= 16_000_000L
			)
			val bindings = raw.map { e ->
				val b = e.jsonObject
				BlendBinding(
					parameter = b.text("parameter"),
					keys = Floats.wrap(b.getValue("keys").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()),
					neutralIndex = b.getValue("neutral").jsonPrimitive.int,
					shapes = b.getValue("forms").jsonArray.map { f ->
						if (f == JsonNull) null
						else
							f.jsonObject.let {
								MeshShape(
									Floats.wrap(unpacked(it)),
									it.number("order"),
									it.number("opacity"),
									color(it.getValue("multiply")),
									color(it.getValue("screen")),
								)
							}
					},
					limits = b.getValue("limits").jsonArray.map { l ->
						l.jsonObject.let { v ->
							BlendLimit(
								parameter = v.text("parameter"),
								points = v.getValue("points").jsonArray.map { p ->
									p.jsonArray.let {
										BlendLimitPoint(
											it[0].jsonPrimitive.float,
											it[1].jsonPrimitive.float,
										)
									}
								},
							)
						}
					},
				)
			}
			val guides =
				o.getValue("guides").jsonArray.map {
					it.jsonObject.let { g ->
						InteriorGuide(
							g.text("id"),
							g.getValue("points").jsonArray.map { p ->
								p.jsonArray.let {
									InteriorPoint(
										it[0].jsonPrimitive.float,
										it[1].jsonPrimitive.float,
									)
								}
							},
							InteriorGuidePurpose.valueOf(g.text("purpose")),
							g.number("radius"),
							g.number("amount"),
							g.getValue("pitchOnly").jsonPrimitive.boolean,
							g["detected"]?.jsonPrimitive?.content?.let(StructureKind::valueOf),
						)
					}
				}
			return NativeInteriorEffect(
				o.text("id"),
				o.text("target"),
				o.text("name"),
				o.getValue("enabled").jsonPrimitive.boolean,
				NativeInteriorSettingsCodec.settings(o.getValue("settings").jsonObject),
				InteriorMotionSettings.fromJson(o.getValue("motion").jsonObject),
				o.getValue("sources").jsonArray.map { parameter(it.jsonObject) },
				o.getValue("created").jsonArray.map { it.jsonPrimitive.content }.toSet(),
				o.getValue("generated").jsonArray.map { parameter(it.jsonObject) },
				bindings,
				o.getValue("groups").jsonArray.map { RigPhysicsEdit.fromJson(it.jsonObject) },
				o.text("meshStamp"),
				guides,
				o.getValue("errorPixels").jsonPrimitive.double,
				o.getValue("tolerancePixels").jsonPrimitive.double,
				o["sourceHash"]?.jsonPrimitive?.contentOrNull,
			)
		}

		private fun JsonObject.text(k: String) = getValue(k).jsonPrimitive.content

		private fun JsonObject.number(k: String) = getValue(k).jsonPrimitive.float
	}
}
