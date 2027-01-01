/**
 * DragonBones 5.5 export target baking RigIR meshes, bones, parameters, and clips into skeleton JSON and atlases.
 */
package io.github.psd2live.targets.dragonbones

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.eval.IrRotationWorld
import io.github.psd2live.format.eval.buildBoneWorld
import io.github.psd2live.format.eval.buildDeformerWorlds
import io.github.psd2live.format.eval.restInfluenceIntensity
import io.github.psd2live.format.eval.rotationXform
import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * A DragonBones 5.5 skeleton (`_ske.json`) with one texture atlas per page (`_tex_<i>.json` and `.png`).
 *
 * DragonBones has bones but no parameters, so the rig is baked the way the Spine target bakes it: one root
 * bone, every visible mesh an unweighted mesh display at its rest position (origin at the canvas' bottom
 * center, y down), and
 * - each parameter one animation, `param/<id>`, one second long, whose time is the parameter's normalized
 *   value; its deform (ffd) frames sit at the parameter's keys rounded to the armature's frames. Hosts
 *   play each on its own layer and seek it from the parameter;
 * - each clip one animation sampled every frame, with frames linear interpolation rebuilds dropped.
 * Opacity is keyed in whole percents. The runtime addresses each animation's deform data with 16-bit
 * offsets, so keys of an animation over that limit are dropped at doubling tolerances until it fits, and
 * the tolerance used is reported. What summing parameters misses is measured and reported.
 *
 * Settings: `frame_rate` (default 60), `clips` (default true), `key_tolerance` (default 0.25 px),
 * `sample_pairs` (default 48).
 */
public class DragonBonesTarget(private val evaluator: GeometryEvaluator) : ExportTarget {
	override val id: String = "dragonbones"
	override val family: TargetFamily = TargetFamily.RIG
	override val description: String = "DragonBones 5.5 skeleton (JSON + atlas)"
	override val settings: List<TargetSetting> = listOf(
		TargetSetting.CLIPS, TargetSetting.Number("frame_rate", 60.0, 1.0, 120.0, 1.0, 0), TargetSetting.KEY_TOLERANCE, TargetSetting.SAMPLE_PAIRS,
	)
	override val capabilities: CapabilityProfile = CapabilityProfile(
		bones = true, skinning = true, timeline = true,
		blendModes = setOf(ColorBlend.NORMAL, ColorBlend.ADD, ColorBlend.ADD_PREMULTIPLIED, ColorBlend.MULTIPLY, ColorBlend.MULTIPLY_PREMULTIPLIED,
			ColorBlend.SCREEN, ColorBlend.DARKEN, ColorBlend.LIGHTEN, ColorBlend.OVERLAY, ColorBlend.HARD_LIGHT),
		keyedDrawOrder = true,
	)

	override fun plan(ir: RigIR, options: ExportOptions): LoweredExport {
		require(ir.textures.pages.all { it.png.size > 0 }) { "Texture pages have no pixels" }
		val frameRate = options.int("frame_rate", 60)
		require(frameRate in 1..120) { "frame_rate must be within 1..120" }
		val losses = ArrayList(CapabilityScan.scan(ir, capabilities, options, defaults = mapOf(
			Feature.PARAMETERS to Handling.BAKED, Feature.WARP_LATTICE to Handling.BAKED, Feature.BLEND_SHAPES to Handling.BAKED, Feature.GLUE to Handling.BAKED)))
		val surfaces = collectDbSurfaces(ir)
		val name = options.baseName
		val skeleton = evaluator.open(ir).use { session ->
			val bake = ParameterBake(ir, session, linkedPairs = false)
			losses += bake.crossTermLosses(options.int("sample_pairs", 48))
			Skeleton(ir, options, surfaces, bake, session, frameRate, losses).json(name)
		}
		val atlases = ir.textures.pages.mapIndexed { index, page ->
			J.obj("name" to J.Str(name), "imagePath" to J.Str("${name}_tex_$index.png"), "width" to J.Num(page.width), "height" to J.Num(page.height),
				"SubTexture" to J.arr(listOf(J.obj("name" to J.Str("page$index"), "x" to J.Num(0), "y" to J.Num(0),
					"width" to J.Num(page.width), "height" to J.Num(page.height)))))
		}
		return object : LoweredExport {
			override val losses: List<LossEntry> = losses
			override fun write(sink: OutputSink) {
				sink.write("${name}_ske.json", skeleton.encodeToByteArray())
				ir.textures.pages.forEachIndexed { index, page ->
					sink.write("${name}_tex_$index.json", StringBuilder().also(atlases[index]::write).toString().encodeToByteArray())
					sink.write("${name}_tex_$index.png", page.png.shared())
				}
			}
		}
	}

	private companion object {
		/** Deform floats one animation can hold: the runtime's frame offsets are signed 16-bit. */
		const val DEFORM_BUDGET = 32000
	}

	private class DbSurface(
		val id: String,
		val hostMesh: Mesh,
		val indices: Ints,
		val uvs: Floats,
		val drawOrder: Float,
		val opacity: Float,
		val blend: ColorBlend,
		val multiply: Rgb,
		val screen: Rgb,
		val page: Int,
	) {
		val influences: List<DeformInfluence> get() = hostMesh.influences
		val vertexCount: Int get() = hostMesh.geometry!!.positions.size / 2
	}

	private fun renderRootIds(node: RenderNode, out: MutableSet<String>) {
		when (node) {
			is RenderMesh -> out += node.id
			is RenderGroup -> node.children.forEach { renderRootIds(it, out) }
		}
	}

	private fun collectDbSurfaces(ir: RigIR): List<DbSurface> {
		val byId = ir.meshes.associateBy { it.id }
		val visibleSlices = ir.surfaceSlices.filter { it.visible && byId[it.meshId]?.geometry != null }
		val slicedHosts = visibleSlices.map { it.meshId }.toSet()
		val explicit = HashSet<String>().also { renderRootIds(ir.renderRoot, it) }
		val out = ArrayList<DbSurface>()
		for (mesh in ir.meshes) {
			val g = mesh.geometry ?: continue
			if (!mesh.visible) continue
			if (mesh.id in slicedHosts && (explicit.isEmpty() || mesh.id !in explicit)) continue
			val page = ir.textures.bindings[mesh.id] ?: mesh.page
			if (page !in ir.textures.pages.indices) continue
			out += DbSurface(
				id = mesh.id, hostMesh = mesh, indices = g.indices, uvs = g.uvs,
				drawOrder = mesh.drawOrder, opacity = mesh.opacity, blend = mesh.blend,
				multiply = mesh.multiply, screen = mesh.screen, page = page,
			)
		}
		for (slice in visibleSlices) {
			val host = byId.getValue(slice.meshId)
			val g = host.geometry!!
			val page = ir.textures.bindings[slice.id]
				?: slice.page.takeIf { it >= 0 }
				?: ir.textures.bindings[host.id]
				?: host.page
			if (page !in ir.textures.pages.indices) continue
			out += DbSurface(
				id = slice.id, hostMesh = host, indices = slice.indices, uvs = slice.uvs ?: g.uvs,
				drawOrder = slice.drawOrder, opacity = slice.opacity, blend = slice.blend,
				multiply = slice.multiply, screen = slice.screen, page = page,
			)
		}
		return out
	}

	private class DbBoneData(
		val bone: Bone,
		val parentName: String,
		val localX: Float,
		val localY: Float,
		val localAngle: Float,
		val scaleX: Float,
		val scaleY: Float,
		val worldMatrix: FloatArray, // [a, b, c, d, tx, ty] in armature space (y down)
	)

	private class DbSurfaceSkin(
		val weights: List<J>,
		val bonePose: List<J>,
	)

	private class Skeleton(
		val ir: RigIR, val options: ExportOptions, surfaces: List<DbSurface>, val bake: ParameterBake, val session: GeometrySession,
		val frameRate: Int, val losses: MutableList<LossEntry>,
	) {
		val rest = bake.rest
		val allAxes: List<BakeAxis> = bake.axes + extraDbAxes(ir, bake.axes)
		val allSamples: Map<BakeAxis, List<List<PoseGeometry>>> = buildMap {
			putAll(bake.samples)
			for (axis in allAxes) if (axis !in this) {
				put(axis, axis.xKeys.indices.map { xi -> axis.yKeys.indices.map { yi -> session.evaluate(axis.pose(xi, yi)) } })
			}
		}
		val tolerance = options.float("key_tolerance", 0.25f)
		val ordered = surfaces.withIndex().sortedWith(compareBy({ rest.drawOrder[it.value.id] ?: it.value.drawOrder }, { it.index })).map { it.value }
		val slotIndex = ordered.withIndex().associate { it.value.id to it.index }
		// Armature space: origin at the canvas' bottom center, y down, in pixels.
		val cx = ir.canvas.width / 2f
		val bottom = ir.canvas.height
		fun place(points: FloatArray) = FloatArray(points.size) { if (it % 2 == 0) points[it] - cx else points[it] - bottom }

		val bones: List<DbBoneData> = buildBones()
		/** Armature bone index (0 = root, 1..N = native bones). */
		val boneIndex: Map<String, Int> = bones.withIndex().associate { it.value.bone.id to it.index + 1 }

		private fun buildBones(): List<DbBoneData> {
			val enabled = ir.bones.filter { it.enabled }
			if (enabled.isEmpty()) return emptyList()
			val byId = enabled.associateBy { it.id }
			val topo = buildList {
				val seen = HashSet<String>()
				fun visit(b: Bone, path: Set<String>) {
					if (b.id in seen || b.id in path) return
					b.parent?.let { byId[it] }?.let { visit(it, path + b.id) }
					if (seen.add(b.id)) add(b)
				}
				enabled.forEach { visit(it, emptySet()) }
			}
			val evalWorlds = buildDeformerWorlds(ir)
			val worlds = HashMap<String, FloatArray>(topo.size)
			fun clean(v: Float): Float = if (abs(v) < 1e-7f) 0f else v
			return topo.map { b ->
				val xf = (evalWorlds[b.id] as? IrRotationWorld)?.xform
					?: buildBoneWorld(b.copy(pivot = null), { 0f }, { 0f }, b.parent?.let { evalWorlds[it] })?.xform
					?: rotationXform(b.restAngle, 1f, b.flipX, b.flipY, b.restX, b.restY)
				val worldM = floatArrayOf(xf.c12, xf.c14, xf.c15, xf.c13, xf.ox - cx, xf.oy - bottom)
				worlds[b.id] = worldM
				val pId = b.parent?.takeIf { it in worlds }
				val localM = if (pId == null) worldM else mulAffine(invAffine(worlds.getValue(pId)), worldM)
				val a = localM[0]; val bv = localM[1]; val c = localM[2]; val d = localM[3]
				val lenX = hypot(a.toDouble(), bv.toDouble()).toFloat()
				val lenY = hypot(c.toDouble(), d.toDouble()).toFloat()
				val det = a * d - bv * c
				val sx: Float; val sy: Float; val rotRad: Double
				if (det >= 0f) {
					if (b.flipX && b.flipY) {
						sx = -lenX; sy = -lenY; rotRad = atan2(-bv.toDouble(), -a.toDouble())
					} else {
						sx = lenX; sy = lenY; rotRad = atan2(bv.toDouble(), a.toDouble())
					}
				} else {
					if (b.flipX && !b.flipY) {
						sx = -lenX; sy = lenY; rotRad = atan2(-c.toDouble(), d.toDouble())
					} else {
						sx = lenX; sy = -lenY; rotRad = atan2(bv.toDouble(), a.toDouble())
					}
				}
				DbBoneData(
					bone = b,
					parentName = pId ?: "root",
					localX = clean(localM[4]),
					localY = clean(localM[5]),
					localAngle = clean(Math.toDegrees(rotRad).toFloat()),
					scaleX = clean(sx),
					scaleY = clean(sy),
					worldMatrix = worldM,
				)
			}
		}

		private fun invAffine(m: FloatArray): FloatArray {
			val det = m[0] * m[3] - m[2] * m[1]
			if (abs(det) <= 1e-8f) return floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
			val ia = m[3] / det; val ib = -m[1] / det; val ic = -m[2] / det; val id = m[0] / det
			return floatArrayOf(ia, ib, ic, id, -(ia * m[4] + ic * m[5]), -(ib * m[4] + id * m[5]))
		}

		/** DragonBones 2x3 matrix multiply: [a, b, c, d, tx, ty] where x' = a*x + c*y + tx, y' = b*x + d*y + ty. */
		private fun mulAffine(p: FloatArray, l: FloatArray): FloatArray = floatArrayOf(
			p[0] * l[0] + p[2] * l[1],
			p[1] * l[0] + p[3] * l[1],
			p[0] * l[2] + p[2] * l[3],
			p[1] * l[2] + p[3] * l[3],
			p[0] * l[4] + p[2] * l[5] + p[4],
			p[1] * l[4] + p[3] * l[5] + p[5],
		)

		private fun surfacePositions(surface: DbSurface, pose: PoseGeometry): FloatArray =
			pose.positions[surface.id]
				?: pose.positions[surface.hostMesh.id]
				?: rest.positions[surface.id]
				?: rest.positions[surface.hostMesh.id]
				?: surface.hostMesh.geometry!!.positions.shared()

		private fun surfaceSkin(surface: DbSurface): DbSurfaceSkin? {
			val boneInfs = surface.influences.filter { inf ->
				val src = inf.source
				src is InfluenceSource.Bone && src.boneId in boneIndex
			}
			if (boneInfs.isEmpty()) return null
			val vCount = surface.vertexCount
			val perVertex = Array(vCount) { LinkedHashMap<Int, Float>() }
			for (inf in boneInfs) {
				val bIdx = boneIndex.getValue((inf.source as InfluenceSource.Bone).boneId)
				val scaleW = restInfluenceIntensity(ir, inf)
				if (scaleW <= 1e-5f) continue
				if (inf.vertexIndices.size == 0) {
					val limit = minOf(vCount, inf.weights.size)
					for (v in 0 until limit) {
						val w = inf.weights[v] * scaleW
						if (w > 1e-5f) perVertex[v].merge(bIdx, w, Float::plus)
					}
				} else {
					val limit = minOf(inf.vertexIndices.size, inf.weights.size)
					for (k in 0 until limit) {
						val v = inf.vertexIndices[k]
						if (v !in 0 until vCount) continue
						val w = inf.weights[k] * scaleW
						if (w > 1e-5f) perVertex[v].merge(bIdx, w, Float::plus)
					}
				}
			}
			if (perVertex.all { it.isEmpty() }) return null
			val usedBones = LinkedHashSet<Int>()
			val weightsOut = ArrayList<J>()
			for (v in 0 until vCount) {
				val map = perVertex[v]
				val sum = map.values.sum()
				if (sum <= 1e-5f) map[0] = 1f else if (sum < 1f - 1e-4f) map.merge(0, 1f - sum, Float::plus)
				val norm = map.values.sum()
				weightsOut += J.Num(map.size)
				for ((bIdx, rawW) in map) {
					usedBones += bIdx
					weightsOut += J.Num(bIdx)
					weightsOut += J.Num(rawW / norm)
				}
			}
			val bonePoseOut = ArrayList<J>()
			for (bIdx in usedBones) {
				bonePoseOut += J.Num(bIdx)
				val m = if (bIdx == 0) floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f) else bones[bIdx - 1].worldMatrix
				for (v in m) bonePoseOut += J.Num(v)
			}
			return DbSurfaceSkin(weightsOut, bonePoseOut)
		}

		fun percent(value: Float) = (value.coerceIn(0f, 1f) * 100f).roundToInt()

		fun color(surface: DbSurface, opacity: Float): J = J.obj("aM" to J.Num(percent(opacity)),
			"rM" to J.Num(percent(surface.multiply.red)), "gM" to J.Num(percent(surface.multiply.green)), "bM" to J.Num(percent(surface.multiply.blue)))

		fun blend(mode: ColorBlend) = when (mode) {
			ColorBlend.ADD, ColorBlend.ADD_GLOW, ColorBlend.ADD_PREMULTIPLIED -> "add"
			ColorBlend.MULTIPLY, ColorBlend.MULTIPLY_PREMULTIPLIED -> "multiply"
			ColorBlend.SCREEN -> "screen"
			ColorBlend.DARKEN -> "darken"
			ColorBlend.LIGHTEN -> "lighten"
			ColorBlend.OVERLAY -> "overlay"
			ColorBlend.HARD_LIGHT -> "hardlight"
			else -> "normal"
		}

		/** Frames of [durations] in frames between consecutive keys; the last frame holds. */
		fun durations(frames: List<Int>) = frames.indices.map { if (it + 1 < frames.size) frames[it + 1] - frames[it] else 0 }

		/** A deform frame: the offsets trimmed to their nonzero span, or none (the setup pose). */
		fun deformFrame(duration: Int, offsets: FloatArray, last: Boolean): J {
			val entries = mutableListOf<Pair<String, J>>("duration" to J.Num(duration))
			if (!last) entries += "tweenEasing" to J.Num(0)
			val first = offsets.indexOfFirst { abs(it) > 1e-4f }
			if (first >= 0) {
				val end = offsets.indexOfLast { abs(it) > 1e-4f }
				entries += "offset" to J.Num(first)
				entries += "vertices" to J.floats(FloatArray(end + 1 - first) { (offsets[first + it] * 1000f).roundToInt() / 1000f })
			}
			return J.Obj(entries)
		}

		/** An animation from (frame, pose) samples: deform, slot color and z order where they change. */
		fun animation(name: String, duration: Int, playTimes: Int, samples: List<Pair<Int, PoseGeometry>>): J {
			val ffd = ArrayList<J>(); val slots = ArrayList<J>()
			val frames = samples.map { it.first }
			val times = frames.map { it.toFloat() }
			val moving = ordered.mapNotNull { surface ->
				val restPositions = surfacePositions(surface, rest)
				val offsets = samples.map { (_, pose) -> val posed = surfacePositions(surface, pose); FloatArray(posed.size) { posed[it] - restPositions[it] } }
				if (offsets.any { values -> values.any { abs(it) > 1e-4f } }) surface to offsets else null
			}
			// The runtime addresses an animation's deform floats (every frame holds all its mesh's vertices) with
			// 16-bit offsets: past the budget, keys are dropped at doubling tolerances until the animation fits.
			// Each mesh's track reduces on its own, in parallel; the results keep the meshes' order.
			fun reduce(t: Float): List<List<Int>> = moving.parallelStream().map { (_, offsets) -> KeyReduction.reduce(times, offsets, t) }.toList()
			fun floats(keys: List<List<Int>>) = moving.indices.sumOf { keys[it].size * moving[it].second[0].size }
			var used = tolerance
			var kept = reduce(used)
			if (floats(kept) > DEFORM_BUDGET) {
				// Double until it fits, then bisect toward the smallest tolerance that does.
				var low = used
				while (floats(kept) > DEFORM_BUDGET && used < 512f) { low = used; used *= 2f; kept = reduce(used) }
				repeat(8) {
					val middle = (low + used) / 2f
					val candidate = reduce(middle)
					if (floats(candidate) <= DEFORM_BUDGET) { used = middle; kept = candidate } else low = middle
				}
			}
			fun floats() = floats(kept)
			if (used > tolerance) losses += LossEntry(name, Feature.PARAMETERS, Handling.APPROXIMATED, used,
				"Deform keys within ${"%.1f".format(used)} px are dropped to fit DragonBones' per-animation data limit")
			if (floats() > DEFORM_BUDGET) losses += LossEntry(name, Feature.STRUCTURE, Handling.APPROXIMATED,
				note = "The animation's deform data exceeds what the DragonBones runtime addresses")
			for ((index, entry) in moving.withIndex()) {
				val (surface, offsets) = entry
				val keys = kept[index]
				val keptDurations = durations(keys.map { frames[it] })
				ffd += J.obj("name" to J.Str(surface.id), "slot" to J.Str(surface.id), "frame" to J.arr(keys.mapIndexed { i, k ->
					deformFrame(keptDurations[i], offsets[k], i == keys.size - 1)
				}))
			}
			for (surface in ordered) {
				val restOpacity = rest.opacity[surface.id] ?: surface.opacity
				val opacities = samples.map { (_, pose) -> pose.opacity[surface.id] ?: restOpacity }
				if (opacities.any { percent(it) != percent(restOpacity) }) {
					val all = durations(frames)
					slots += J.obj("name" to J.Str(surface.id), "colorFrame" to J.arr(opacities.mapIndexed { i, opacity ->
						J.obj(*listOfNotNull("duration" to J.Num(all[i]), if (i + 1 < opacities.size) "tweenEasing" to J.Num(0) else null,
							"value" to color(surface, opacity)).toTypedArray())
					}))
				}
			}
			val orders = samples.map { (_, pose) ->
				ordered.withIndex().sortedWith(compareBy({ pose.drawOrder[it.value.id] ?: rest.drawOrder[it.value.id] ?: it.value.drawOrder }, { it.index })).map { it.value.id }
			}
			val entries = mutableListOf<Pair<String, J>>("name" to J.Str(name), "duration" to J.Num(duration), "playTimes" to J.Num(playTimes))
			if (ffd.isNotEmpty()) entries += "ffd" to J.arr(ffd)
			if (slots.isNotEmpty()) entries += "slot" to J.arr(slots)
			if (orders.any { it != ordered.map(DbSurface::id) }) {
				val all = durations(frames)
				entries += "zOrder" to J.obj("frame" to J.arr(orders.mapIndexed { i, order ->
					// Moved slots by their setup index with the offset to their place; the rest keep their order.
					val moved = order.withIndex().filter { (index, id) -> slotIndex.getValue(id) != index }.sortedBy { slotIndex.getValue(it.value) }
					J.obj("duration" to J.Num(all[i]), "zOrder" to J.arr(moved.flatMap { (index, id) -> listOf(J.Num(slotIndex.getValue(id)), J.Num(index - slotIndex.getValue(id))) }))
				}))
			}
			return J.Obj(entries)
		}

		fun json(name: String): String {
			val boneEntries = buildList<J> {
				add(J.obj("name" to J.Str("root")))
				for (b in bones) {
					val transformEntries = buildList<Pair<String, J>> {
						if (abs(b.localX) > 1e-6f) add("x" to J.Num(b.localX))
						if (abs(b.localY) > 1e-6f) add("y" to J.Num(b.localY))
						if (abs(b.localAngle) > 1e-6f) { add("skX" to J.Num(b.localAngle)); add("skY" to J.Num(b.localAngle)) }
						if (abs(b.scaleX - 1f) > 1e-6f) add("scX" to J.Num(b.scaleX))
						if (abs(b.scaleY - 1f) > 1e-6f) add("scY" to J.Num(b.scaleY))
					}
					add(J.obj(*listOfNotNull(
						"name" to J.Str(b.bone.id),
						"parent" to J.Str(b.parentName),
						if (b.bone.length > 0f) "length" to J.Num(b.bone.length) else null,
						if (transformEntries.isNotEmpty()) "transform" to J.Obj(transformEntries) else null,
					).toTypedArray()))
				}
			}
			val slots = ordered.map { surface ->
				J.obj("name" to J.Str(surface.id), "parent" to J.Str("root"), "color" to color(surface, rest.opacity[surface.id] ?: surface.opacity),
					"blendMode" to J.Str(blend(surface.blend)))
			}
			ordered.filter { it.screen != Rgb.Black }.forEach { losses += LossEntry(it.id, Feature.BLEND_MODE, Handling.DROPPED, note = "Screen color is not written") }
			val displays = ordered.map { surface ->
				val skin = surfaceSkin(surface)
				val displayEntries = buildList<Pair<String, J>> {
					add("type" to J.Str("mesh"))
					add("name" to J.Str(surface.id))
					add("path" to J.Str("page${surface.page}"))
					add("vertices" to J.floats(place(surfacePositions(surface, rest))))
					add("uvs" to J.floats(surface.uvs.shared()))
					add("triangles" to J.arr((0 until surface.indices.size).map { J.Num(surface.indices[it]) }))
					if (skin != null) {
						add("slotPose" to J.floats(floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)))
						add("bonePose" to J.arr(skin.bonePose))
						add("weights" to J.arr(skin.weights))
					}
				}
				J.obj("name" to J.Str(surface.id), "display" to J.arr(listOf(J.Obj(displayEntries))))
			}
			var quantized = false
			val animations = ArrayList<J>()
			for (axis in allAxes) {
				val p = axis.x
				// Keys rounded to frames; two keys on one frame keep the later.
				val byFrame = LinkedHashMap<Int, PoseGeometry>()
				axis.xKeys.indices.forEach { xi ->
					val exact = (axis.xKeys[xi] - p.min) / (p.max - p.min) * frameRate
					if (abs(exact - exact.roundToInt()) > 1e-3f) quantized = true
					byFrame[exact.roundToInt()] = allSamples.getValue(axis)[xi][0]
				}
				animations += animation("param/${p.id}", frameRate, 1, byFrame.entries.sortedBy { it.key }.map { it.key to it.value })
			}
			if (quantized) losses += LossEntry("*", Feature.PARAMETERS, Handling.APPROXIMATED,
				note = "Parameter keys are rounded to 1/$frameRate of each parameter's range")
			if (options.flag("clips", true)) {
				val used = HashSet<String>()
				for (clip in ir.clips) {
					var animationName = "clip/${clip.name}"; var n = 2
					while (!used.add(animationName)) animationName = "clip/${clip.name} ${n++}"
					val total = (clip.duration * frameRate).roundToInt().coerceAtLeast(1)
					val samples = (0..total).map { f ->
						val t = f / frameRate.toFloat()
						f to session.evaluate(ClipSampler.valuesAt(clip, if (clip.loop && t >= clip.duration) 0f else t))
					}
					animations += animation(animationName, total, if (clip.loop) 0 else 1, samples)
				}
			}
			val document = J.obj(
				"frameRate" to J.Num(frameRate), "name" to J.Str(name), "version" to J.Str("5.5"), "compatibleVersion" to J.Str("5.5"),
				"armature" to J.arr(listOf(J.obj(
					"type" to J.Str("Armature"), "frameRate" to J.Num(frameRate), "name" to J.Str(name),
					"bone" to J.arr(boneEntries),
					"slot" to J.arr(slots),
					"skin" to J.arr(listOf(J.obj("name" to J.Str(""), "slot" to J.arr(displays)))),
					"animation" to J.arr(animations),
				))),
			)
			return StringBuilder().also(document::write).toString()
		}
	}
}

private fun extraDbAxes(ir: RigIR, base: List<BakeAxis>): List<BakeAxis> {
	val existing = base.mapTo(HashSet()) { it.x.id }
	val keys = HashMap<String, MutableSet<Float>>()
	fun grid(grid: KeyGrid<*>?) {
		grid?.axes?.forEach { axis ->
			val set = keys.getOrPut(axis.parameter) { HashSet() }
			for (i in 0 until axis.keys.size) set += axis.keys[i]
		}
	}
	fun channels(channels: Channels) = channels.values.forEach(::grid)
	fun shapes(bindings: List<BlendBinding<*>>) = bindings.forEach { b ->
		val set = keys.getOrPut(b.parameter) { HashSet() }
		for (i in 0 until b.keys.size) set += b.keys[i]
		b.limits.forEach { lim ->
			val lset = keys.getOrPut(lim.parameter) { HashSet() }
			lim.points.forEach { pt -> lset += pt.value }
		}
	}
	for (bone in ir.bones) { grid(bone.pivot); shapes(bone.shapes) }
	for (mesh in ir.meshes) for (inf in mesh.influences) {
		inf.intensityChannels.forEach(::grid)
		inf.intensityModulators.forEach { mod -> grid(mod.track); shapes(mod.shapes) }
		grid(inf.localOffsets)
		shapes(inf.localShapes)
	}
	for (slice in ir.surfaceSlices) { channels(slice.channels); shapes(slice.shapes) }
	return ir.parameters.filter { it.id !in existing && it.id in keys && it.max > it.min }.map { p ->
		val ks = (keys[p.id].orEmpty() + listOf(p.min, p.default, p.max)).filter { it in p.min..p.max }.distinct().sorted()
		BakeAxis(p, ks, null, listOf(p.default))
	}
}
