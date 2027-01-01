/** Validates, applies, and authors native blend-shape interior effects onto puppet models. */
package io.github.psd2live.core.interior

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.core.*
import io.github.psd2live.document.interior.*
import io.github.psd2live.rig.model.*
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.*
import kotlinx.serialization.json.*

val NativeInteriorEffect.rigSources: List<Parameter>
	get() = sources.map(RigIrMapper::parameterFromIr)

val NativeInteriorEffect.rigDefinitions: List<Parameter>
	get() = definitions.map(RigIrMapper::parameterFromIr)

val NativeInteriorEffect.rigBindings: List<BlendShapeBinding<MeshForm>>
	get() = bindings.map(RigIrMapper::meshBindingFromIr)

private val checkedModels = Collections.synchronizedMap(WeakHashMap<NativeInteriorEffect, Pair<WeakReference<PuppetModel>, String?>>())

fun NativeInteriorEffect.issue(model: PuppetModel): String? {
	checkedModels[this]?.let { if (it.first.get() === model) return it.second }
	return checkIssue(model).also { checkedModels[this] = WeakReference(model) to it }
}

private fun NativeInteriorEffect.checkIssue(model: PuppetModel): String? {
		val d =
			model.drawables.singleOrNull { it.id.raw == target } ?: return "interior.issue.target"
		val mesh = d.mesh ?: return "interior.issue.target"
		if (InteriorMeshStamp.of(mesh) != meshStamp) return "interior.issue.mesh"
		if (
			sourceHash != null &&
				runCatching { LayerTexture.of(model, d).layer.contentHash.orEmpty() }.getOrNull() !=
					sourceHash
		)
			return "interior.issue.source"
		if (
			rigSources.any { p ->
				val actual = model.parameters.singleOrNull { it.id == p.id }
				if (actual == null) p.id.raw !in created
				else
					actual.min != p.min ||
						actual.max != p.max ||
						actual.default != p.default ||
						actual.repeat
			}
		)
			return "interior.issue.binding"
		return null
	}

fun NativeInteriorEffect.apply(model: PuppetModel): PuppetModel {
		val problem = issue(model)
		if (problem != null) return model
		val d = model.drawables.single { it.id.raw == target }
		val definitions = this.rigDefinitions.filter { p -> model.parameters.none { it.id == p.id } }
		val defaults = model.parameters.associate { it.id to it.default }
		val defaultValue: (ParameterId) -> Float = { defaults[it] ?: 0f }
		val reference = meshGridDefaultDeltas(d, defaultValue)
		val order = d.channelGrids.scalarAt(FormChannel.DRAW_ORDER, d.drawOrder, defaultValue)
		val opacity = d.channelGrids.scalarAt(FormChannel.OPACITY, d.opacity, defaultValue)
		val multiply =
			d.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, d.multiplyColor, defaultValue)
		val screen = d.channelGrids.colorAt(FormChannel.SCREEN_COLOR, d.screenColor, defaultValue)
		val native = rigBindings.map { b ->
			b.copy(
				forms =
					b.forms.map { f ->
						f?.let {
							MeshForm(
								FloatArray(it.positionDeltas.size) { i ->
									it.positionDeltas[i] + (reference?.get(i) ?: 0f)
								},
								order,
								opacity,
								multiply,
								screen,
							)
						}
					}
			)
		}
		return model.copy(
			parameters = model.parameters + definitions,
			drawables =
				if (!enabled) model.drawables
				else
					model.drawables.map {
						if (it.id.raw == target) it.copy(blendShapes = it.blendShapes + native)
						else it
					},
		)
	}

object NativeInteriorAuthoring {
	fun settingsJson(s: InteriorSurfaceSettings) = NativeInteriorSettingsCodec.settingsJson(s)
	fun settings(o: JsonObject) = NativeInteriorSettingsCodec.settings(o)
	fun guideJson(g: InteriorGuide) = NativeInteriorSettingsCodec.guideJson(g)
	fun guides(array: JsonArray): List<InteriorGuide> = NativeInteriorSettingsCodec.guides(array)
	/**
	 * The full `interior_put` request for one effect's values: what the panel and the canvas handles commit, and what a
	 * drag previews before it is committed. Every field is written, so the result does not depend on the saved recipe.
	 */
	fun request(
		target: String,
		enabled: Boolean,
		settings: InteriorSurfaceSettings,
		motion: InteriorMotionSettings,
		sources: List<String>,
		guides: List<InteriorGuide>,
	) = buildJsonObject {
		put("target", target)
		put("enabled", enabled)
		put("settings", settingsJson(settings))
		put("motion", motion.toJson())
		put("parameters", JsonArray(sources.map(::JsonPrimitive)))
		put("guides", JsonArray(guides.map(::guideJson)))
	}

	/**
	 * UI and MCP share this authoring command; no runtime or image-space formulas live in the UI.
	 * [authoredModel] supplies a candidate's updated topology when it has not been published as a preview yet.
	 */
	fun put(preview: RigPreviewModel, overlay: RigEditOverlay, o: JsonObject,
	        authoredModel: PuppetModel? = null): RigEditOverlay {
		val target = o.getValue("target").jsonPrimitive.content.removePrefix("mesh:")
		val old = overlay.interiorEffects.singleOrNull { it.target == target }
		val id =
			old?.id
				?: "Interior" +
					java.security.MessageDigest.getInstance("SHA-256")
						.digest(target.toByteArray())
						.take(6)
						.joinToString("") { "%02x".format(it.toInt() and 255) }
		if (
			"enabled" in o &&
				o.keys.all {
					it in setOf("target", "enabled", "state", "project_id", "request_id", "task_id")
				} &&
				old != null
		)
			return overlay.copy(
				interiorEffects =
					overlay.interiorEffects.map {
						if (it.id == id) it.enabled(o.getValue("enabled").jsonPrimitive.boolean)
						else it
					}
			)
		val authored = authoredModel ?: preview.authored.rig.puppet
		val d =
			requireNotNull(authored.drawables.singleOrNull { it.id.raw == target }) {
				"Select a generated mesh"
			}
		val mesh = requireNotNull(d.mesh)
		val layerId = preview.rig.layerIdByDrawableId[target] ?: target
		val layer =
			requireNotNull(preview.analysis.layers.singleOrNull { it.source.id.raw == layerId }) {
				"Source pixels unavailable"
			}
		val resolved = LayerTexture.of(authored, d)
		val texture = resolved.texture
		val pixels = layer.source.textureLayer.raster
		val raster = InteriorRaster(pixels.width, pixels.height, pixels.rgba)
		val xy = FloatArray(mesh.positions.size)
		for (i in 0 until mesh.vertexCount) {
			val p = texture.rasterOfUv(mesh.uvs[i * 2], mesh.uvs[i * 2 + 1])
			xy[i * 2] = p[0]
			xy[i * 2 + 1] = p[1]
		}
		val source = InteriorMesh(xy, mesh.indices)
		val s =
			o["settings"]?.jsonObject?.let {
				settings(JsonObject(settingsJson(old?.settings ?: InteriorSurfaceSettings()) + it))
			} ?: old?.settings ?: InteriorSurfaceSettings()
		val motion =
			o["motion"]?.jsonObject?.let {
				InteriorMotionSettings.fromJson(
					JsonObject((old?.motion ?: InteriorMotionSettings()).toJson() + it)
				)
			} ?: old?.motion ?: InteriorMotionSettings()
		val bindings =
			o["parameters"]?.jsonArray?.mapIndexed { axis, e ->
				val p = e.jsonPrimitive.content
				if (p.isBlank())
					Parameter(
						ParameterId("Param${id}${if(axis==0)"X" else "Y"}"),
						"${d.name} ${if(axis==0)"X" else "Y"}",
						-30f,
						30f,
						0f,
					)
				else
					authored.parameters.singleOrNull { it.id.raw == p }
						?: old?.rigSources?.singleOrNull { it.id.raw == p }
						?: error("Unknown source parameter: $p")
			}
				?: old?.rigSources?.map { p ->
					authored.parameters.singleOrNull { it.id == p.id } ?: p
				}
				?: listOf("X", "Y").mapIndexed { axis, label ->
					val standard =
						if (axis == 0) StandardParameters.BODY_X else StandardParameters.BODY_Y
					authored.parameters.singleOrNull {
						it.id == standard &&
							!it.repeat &&
							it.min < it.default &&
							it.default < it.max
					}
						?: Parameter(
							ParameterId("Param${id}$label"),
							"${d.name} $label",
							-30f,
							30f,
							0f,
						)
				}
		require(
			bindings.size == 2 &&
				bindings.map { it.id }.distinct().size == 2 &&
				bindings.all { !it.repeat && it.min < it.default && it.default < it.max }
		) {
			"Choose two distinct parameters with an interior neutral value"
		}
		val created =
			bindings
				.filter { authored.parameters.none { p -> p.id == it.id } }
				.mapTo(linkedSetOf()) { it.id.raw }
		val guides = o["guides"]?.jsonArray?.let(::guides) ?: old?.guides.orEmpty()
		val bake =
			InteriorBasisKeyforms.bake(
				source,
				raster,
				s,
				guides,
				tolerancePixels = old?.tolerancePixels ?: 4.0,
			)
		require(bake.safetyFailures == 0) { "The selected settings exceed the mesh area limits" }
		val canonical =
			listOf("X", "Y").map { axis ->
				Parameter(
					ParameterId("${id}Source$axis"),
					axis,
					-30f,
					30f,
					0f,
					ParameterKind.BLEND_SHAPE,
				)
			}
		val isolated =
			authored.copy(
				parameters = canonical,
				parts = emptyList(),
				deformers = emptyList(),
				drawables =
					listOf(
						d.copy(
							parentDeformerId = null,
							mesh = DrawableMesh(xy, mesh.uvs, mesh.indices),
							geometryGrid = null,
							blendShapes = emptyList(),
						)
					),
				rootChildren = listOf(OrgChild.Drawable(d.id)),
			)
		val static = InteriorBasisKeyforms.apply(isolated, d.id, canonical, bake)
		val plan =
			InteriorMotionGenerator.prepare(
				static,
				d.id,
				canonical,
				motion,
				owner = id,
				physicsFps =
					overlay.physicsFps.takeIf { it > 0 } ?: RigEditOverlay.DEFAULT_PHYSICS_FPS,
			)
		if (motion.enabled) {
			val controller = plan.controller()
			controller.sample(0f, 0f, 0f)
			val evaluator = RigDeformationEvaluator()
			for (frame in 1..600) {
				if (Thread.currentThread().isInterrupted)
					throw java.util.concurrent.CancellationException(
						"Interior generation cancelled"
					)
				val time = frame / 60.0
				val x =
					if (time < 4) if (frame % 48 < 24) 1f else -1f else sin(time * 3.7).toFloat()
				val y =
					if (time < 4) if (frame % 36 < 18) -1f else 1f else cos(time * 4.3).toFloat()
				val pose = controller.sample(x, y, 1f / 60)
				val world = evaluator.evaluate(plan.model, pose).worldPositions.getValue(d.id)
				val delta =
					FloatArray(xy.size) { (if (it % 2 == 0) world[it] else -world[it]) - xy[it] }
				require(InteriorBasisKeyforms.safe(source, xy, delta)) {
					"Dynamic propagation folds this mesh; reduce propagation time or strength"
				}
			}
		}
		// Each local displacement is the material-space differential of the original mesh's UV map.
		// Existing geometry, UVs, skin weights and deformer hierarchy are never rewritten.
		val jac = Array(mesh.vertexCount) { DoubleArray(5) }
		for (t in mesh.indices.indices step 3) {
			val a = mesh.indices[t]
			val b = mesh.indices[t + 1]
			val c = mesh.indices[t + 2]
			val ux = (xy[b * 2] - xy[a * 2]).toDouble()
			val uy = (xy[b * 2 + 1] - xy[a * 2 + 1]).toDouble()
			val vx = (xy[c * 2] - xy[a * 2]).toDouble()
			val vy = (xy[c * 2 + 1] - xy[a * 2 + 1]).toDouble()
			val det = ux * vy - uy * vx
			require(abs(det) > 1e-12) { "Texture topology is degenerate" }
			val lx = (mesh.positions[b * 2] - mesh.positions[a * 2]).toDouble()
			val ly = (mesh.positions[b * 2 + 1] - mesh.positions[a * 2 + 1]).toDouble()
			val mx = (mesh.positions[c * 2] - mesh.positions[a * 2]).toDouble()
			val my = (mesh.positions[c * 2 + 1] - mesh.positions[a * 2 + 1]).toDouble()
			for (i in listOf(a, b, c)) {
				val j = jac[i]
				j[0] += (lx * vy - mx * uy) / det
				j[1] += (mx * ux - lx * vx) / det
				j[2] += (ly * vy - my * uy) / det
				j[3] += (my * ux - ly * vx) / det
				j[4]++
			}
		}
		fun range(axis: Int): Pair<Float, Float> {
			val p = bindings[axis]
			val k = 60f / (p.max - p.min)
			return k * (p.min - p.default) to k * (p.max - p.default)
		}
		val stages = plan.stageParameters
		val generated =
			plan.model.parameters
				.filter { p -> canonical.none { it.id == p.id } }
				.map { p ->
					val axis =
						stages
							.indexOfFirst { p.id in it }
							.let { stage -> stages[stage].indexOf(p.id) }
					val r = range(axis)
					p.copy(min = r.first, max = r.second)
				}
		fun axis(id: ParameterId) =
			canonical.indexOfFirst { it.id == id }.takeIf { it >= 0 }
				?: stages.first { id in it }.indexOf(id)
		fun remap(id: ParameterId) =
			canonical.indexOfFirst { it.id == id }.let { if (it < 0) id else bindings[it].id }
		fun key(id: ParameterId, value: Float): Float {
			val a = axis(id)
			val q = value / 30f
			return if (id in canonical.map { it.id })
				bindings[a].let {
					it.default + q * (if (q < 0) it.default - it.min else it.max - it.default)
				}
			else range(a).let { if (q < 0) -q * it.first else q * it.second }
		}
		val rawForms =
			plan.model.drawables.single().blendShapes.map { b ->
				b.copy(
					parameterId = remap(b.parameterId),
					keys = b.keys.map { key(b.parameterId, it) }.toFloatArray(),
					limits =
						b.limits.map { l ->
							l.copy(
								parameterId = remap(l.parameterId),
								points =
									l.points.map { it.copy(value = key(l.parameterId, it.value)) },
							)
						},
					forms =
						b.forms.map { f ->
							f?.let { value ->
								MeshForm(
									FloatArray(value.positionDeltas.size) { i ->
										val j = jac[i / 2]
										require(j[4] > 0)
										val x = value.positionDeltas[i / 2 * 2]
										val y = value.positionDeltas[i / 2 * 2 + 1]
										((if (i % 2 == 0) j[0] * x + j[1] * y
											else j[2] * x + j[3] * y) / j[4])
											.toFloat()
									},
									value.drawOrder,
									value.opacity,
									value.multiplyColor,
									value.screenColor,
								)
							}
						},
				)
			}
		val groups =
			plan.groups.map { g ->
				val input = g.inputs.single()
				val a = axis(ParameterId(input.parameter))
				val p = bindings[a]
				val r = range(a)
				val external = canonical.any { it.id.raw == input.parameter }
				g.copy(
					inputs =
						listOf(input.copy(parameter = remap(ParameterId(input.parameter)).raw)),
					normalization =
						g.normalization.copy(
							angleMin = r.first,
							angleMax = r.second,
							angleDefault = (r.first + r.second) / 2,
						),
				)
			}
		// Cubism blend shapes always have neutral VALUE zero. Existing sources may have another
		// default; split off F(0), including gated constants, without moving the original rest
		// mesh.
		val offset =
			Parameter(
				ParameterId("Param${id}Offset"),
				"${d.name} offset",
				0f,
				30f,
				30f,
				ParameterKind.BLEND_SHAPE,
			)
		var needsOffset = false
		fun at(b: BlendShapeBinding<MeshForm>, v: Float): FloatArray {
			val count = b.forms.firstNotNullOf { it?.positionDeltas?.size }
			val k = b.keys.binarySearch(v)
			if (k >= 0) return b.forms[k]?.positionDeltas?.copyOf() ?: FloatArray(count)
			val a = (-k - 2).coerceIn(0, b.keys.lastIndex - 1)
			val q = ((v - b.keys[a]) / (b.keys[a + 1] - b.keys[a])).coerceIn(0f, 1f)
			return FloatArray(count) {
				(b.forms[a]?.positionDeltas?.get(it) ?: 0f) * (1 - q) +
					(b.forms[a + 1]?.positionDeltas?.get(it) ?: 0f) * q
			}
		}
		fun weight(l: BlendWeightLimit, v: Float): Float {
			val p = l.points
			if (v <= p.first().value) return p.first().weight
			if (v >= p.last().value) return p.last().weight
			val i = p.indexOfLast { it.value <= v }
			val q = (v - p[i].value) / (p[i + 1].value - p[i].value)
			return p[i].weight * (1 - q) + p[i + 1].weight * q
		}
		val forms = rawForms.flatMap { b ->
			val zero = at(b, 0f)
			if (zero.all { it == 0f } && b.keys[b.neutralIndex] == 0f) listOf(b)
			else {
				require(b.limits.size <= 1)
				val template = b.forms.firstNotNullOf { it }
				fun form(a: FloatArray) =
					MeshForm(
						a,
						template.drawOrder,
						template.opacity,
						template.multiplyColor,
						template.screenColor,
					)
				val keys = (b.keys.toList() + 0f).distinct().sorted().toFloatArray()
				val parts =
					mutableListOf(
						b.copy(
							keys = keys,
							neutralIndex = keys.indexOfFirst { it == 0f },
							forms =
								keys.map { v ->
									if (v == 0f) null
									else
										form(
											at(b, v).let { a ->
												FloatArray(a.size) { a[it] - zero[it] }
											}
										)
								},
						)
					)
				val gate = b.limits.singleOrNull()
				val w0 = gate?.let { weight(it, 0f) } ?: 1f
				if (gate != null) {
					val gkeys =
						(gate.points.map { it.value } + 0f).distinct().sorted().toFloatArray()
					parts +=
						BlendShapeBinding(
							gate.parameterId,
							gkeys,
							gkeys.indexOfFirst { it == 0f },
							gkeys.map { v ->
								if (v == 0f) null
								else
									form(
										FloatArray(zero.size) { zero[it] * (weight(gate, v) - w0) }
									)
							},
						)
				}
				if (w0 != 0f && zero.any { it != 0f }) {
					needsOffset = true
					parts +=
						BlendShapeBinding(
							offset.id,
							floatArrayOf(0f, 30f),
							0,
							listOf(null, form(FloatArray(zero.size) { zero[it] * w0 })),
						)
				}
				parts
			}
		}
		val effect =
			NativeInteriorEffect(
				id,
				target,
				d.name,
				o["enabled"]?.jsonPrimitive?.boolean ?: old?.enabled ?: true,
				s,
				motion,
				bindings.map(RigIrMapper::parameterToIr),
				created,
				(generated + if (needsOffset) listOf(offset) else emptyList()).map(RigIrMapper::parameterToIr),
				forms.map(RigIrMapper::meshBindingToIr),
				groups,
				InteriorMeshStamp.of(mesh),
				guides,
				bake.errorPixels,
				bake.tolerancePixels,
				resolved.layer.contentHash.orEmpty(),
			)
		val others = overlay.interiorEffects.filterNot { it.id == id }
		require(
			others.none {
				it.target == target || it.parameterIds.any { p -> p in effect.parameterIds }
			}
		) {
			"Interior output already owned"
		}
		effect.apply(DocumentGenerators.generate(authored, overlay.copy(interiorEffects = others)))
		return overlay.copy(interiorEffects = others + effect)
	}
}
