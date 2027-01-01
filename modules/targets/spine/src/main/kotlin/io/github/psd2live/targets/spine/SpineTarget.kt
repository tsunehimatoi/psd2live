/** Export target lowering a [RigIR] to a Spine 4.2 skeleton (JSON or `.skel`) with atlas and pages. */
package io.github.psd2live.targets.spine

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.compile.document.ContentHash
import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A Spine 4.2 skeleton: JSON or binary `.skel`, a libGDX-style atlas and its pages.
 *
 * Spine has bones but no parameters. Rotation deformers become bones whose parents mirror the deformer
 * tree (a rotation under a warp hangs from the nearest rotation above it, or the root); every visible mesh
 * is an unweighted mesh attachment in a slot on the bone of its nearest rotation, and what the bone does not
 * carry (warps, mesh keyforms, glue) is baked as deform keys in that bone's space. Then
 * - each parameter becomes one animation, `param/<id>`, one second long, whose time is the parameter's
 *   normalized value (minimum at 0, maximum at 1), keying bone rotation, translation and scale relative to the
 *   setup pose and deform offsets at the parameter's sampled keys. A runtime plays each on its own track with
 *   additive mixing and sets the track time from the parameter, so rotations along a chain compose;
 * - each motion clip becomes one animation sampled at `clip_fps`.
 * What adding up parameters misses is measured with Spine's bone math and reported.
 *
 * Bone and deform keys interpolation can rebuild (deforms within `key_tolerance` pixels, default 0.25) are
 * dropped.
 *
 * Masks become clipping attachments in a slot just before the masked one, ending at it: the outline of a
 * single mask mesh, or the convex hull of several masks' outlines, deformed with them. Spine clips by the
 * polygon rather than the texture's alpha; inverted masks are dropped.
 *
 * Pendulum physics groups whose angle outputs key bone rotations become physics constraints on those bones,
 * with the pendulum's settings mapped approximately; other groups are dropped.
 *
 * Settings: `binary` (default false: JSON), `clip_fps` (default 15), `clips` (default true),
 * `key_tolerance` (default 0.25), `sample_pairs` (default 48).
 */
/**
 * The atlas region covering texture page [index], named like the page's image without its extension: runtimes find
 * it through the atlas, and Spine Editor, which imports data without the atlas, finds `<images>/<region>.png`.
 */
internal fun regionName(options: ExportOptions, index: Int): String = "${options.baseName}_$index"

public class SpineTarget(private val evaluator: GeometryEvaluator) : ExportTarget {
	override val id: String = "spine"
	override val family: TargetFamily = TargetFamily.RIG
	override val description: String = "Spine 4.2 skeleton (JSON or binary + atlas)"
	override val settings: List<TargetSetting> = listOf(
		TargetSetting.Flag("binary", false), TargetSetting.CLIPS, TargetSetting.Number("clip_fps", 15.0, 1.0, 60.0, 1.0, 0),
		TargetSetting.KEY_TOLERANCE, TargetSetting.SAMPLE_PAIRS,
	)
	override val capabilities: CapabilityProfile = CapabilityProfile(
		bones = true, skinning = true, warpLattice = false, parameterGrid = 0, blendShapes = false, timeline = true,
		physics = PhysicsSupport.CONSTRAINT, blendModes = setOf(ColorBlend.NORMAL, ColorBlend.ADD, ColorBlend.MULTIPLY, ColorBlend.SCREEN),
		masks = MaskSupport.POLYGON, keyedDrawOrder = true, glue = false,
	)

	override fun plan(ir: RigIR, options: ExportOptions): LoweredExport {
		require(ir.textures.pages.all { it.png.size > 0 }) { "Texture pages have no pixels" }
		val clipFps = options.float("clip_fps", 15f)
		require(clipFps in 1f..60f) { "clip_fps must be within 1..60" }
		val binary = options.flag("binary", false)
		val losses = ArrayList(CapabilityScan.scan(ir, capabilities, options, defaults = mapOf(
			Feature.PARAMETERS to Handling.BAKED, Feature.WARP_LATTICE to Handling.BAKED, Feature.BLEND_SHAPES to Handling.BAKED, Feature.GLUE to Handling.BAKED)))
		val inverted = (ir.meshes.filter { it.invertMask && it.maskedBy.isNotEmpty() }.map { it.id } +
			ir.surfaceSlices.filter { it.invertMask && it.maskedBy.isNotEmpty() }.map { it.id }).toSet()
		losses.replaceAll {
			when {
				it.feature != Feature.MASK -> it
				it.objectId in inverted -> it.copy(handling = Handling.DROPPED, note = "Spine clipping cannot invert a mask")
				else -> it.copy(handling = Handling.APPROXIMATED, note = "The mask clips by its outline polygon, not its texture alpha")
			}
		}
		val surfaces = collectSurfaces(ir)
		val skeleton = evaluator.open(ir).use { session -> SpineBuilder(ir, options, surfaces, session, clipFps, losses).build() }
		val skeletonFile = if (binary) "${options.baseName}.skel" else "${options.baseName}.json"
		val skeletonBytes = if (binary) SkeletonBinaryWriter.write(skeleton) else SkeletonJsonWriter.write(skeleton).encodeToByteArray()
		val pageNames = ir.textures.pages.indices.map { "${regionName(options, it)}.png" }
		val atlas = buildString {
			ir.textures.pages.forEachIndexed { index, page ->
				if (index > 0) append('\n')
				append(pageNames[index]).append('\n')
				append("\tsize: ${page.width}, ${page.height}\n\tfilter: Linear, Linear\n")
				append(regionName(options, index)).append("\n\tbounds: 0, 0, ${page.width}, ${page.height}\n")
			}
		}
		return object : LoweredExport {
			override val losses: List<LossEntry> = losses
			override fun write(sink: OutputSink) {
				sink.write(skeletonFile, skeletonBytes)
				sink.write("${options.baseName}.atlas", atlas.encodeToByteArray())
				ir.textures.pages.forEachIndexed { index, page -> sink.write(pageNames[index], page.png.shared()) }
			}
		}
	}
}

/** Unified drawable surface for either a standalone [Mesh] or a [SurfaceSlice] sharing its host mesh's vertices. */
private class DrawableSurface(
	val id: String,
	val hostMesh: Mesh,
	val indices: Ints,
	val uvs: Floats,
	val drawOrder: Float,
	val opacity: Float,
	val blend: ColorBlend,
	val multiply: Rgb,
	val screen: Rgb,
	val maskedBy: List<String>,
	val invertMask: Boolean,
	val page: Int,
) {
	val parent: String? get() = hostMesh.parent
	val influences: List<DeformInfluence> get() = hostMesh.influences
	val vertexCount: Int get() = hostMesh.geometry!!.positions.size / 2
}

private fun renderRootMeshIds(node: RenderNode, out: MutableSet<String>) {
	when (node) {
		is RenderMesh -> out += node.id
		is RenderGroup -> node.children.forEach { renderRootMeshIds(it, out) }
	}
}

private fun collectSurfaces(ir: RigIR): List<DrawableSurface> {
	val meshesById = ir.meshes.associateBy { it.id }
	val visibleSlices = ir.surfaceSlices.filter { it.visible && meshesById[it.meshId]?.geometry != null }
	val slicedHosts = visibleSlices.map { it.meshId }.toSet()
	val explicitRenderIds = HashSet<String>().also { renderRootMeshIds(ir.renderRoot, it) }
	val out = ArrayList<DrawableSurface>()
	for (mesh in ir.meshes) {
		val g = mesh.geometry ?: continue
		if (!mesh.visible) continue
		if (mesh.id in slicedHosts && (explicitRenderIds.isEmpty() || mesh.id !in explicitRenderIds)) continue
		out += DrawableSurface(
			id = mesh.id, hostMesh = mesh, indices = g.indices, uvs = g.uvs,
			drawOrder = mesh.drawOrder, opacity = mesh.opacity, blend = mesh.blend,
			multiply = mesh.multiply, screen = mesh.screen, maskedBy = mesh.maskedBy,
			invertMask = mesh.invertMask, page = ir.textures.bindings[mesh.id] ?: mesh.page,
		)
	}
	for (slice in visibleSlices) {
		val host = meshesById.getValue(slice.meshId)
		val g = host.geometry!!
		val page = ir.textures.bindings[slice.id]
			?: slice.page.takeIf { it >= 0 }
			?: ir.textures.bindings[host.id]
			?: host.page
		out += DrawableSurface(
			id = slice.id, hostMesh = host, indices = slice.indices, uvs = slice.uvs ?: g.uvs,
			drawOrder = slice.drawOrder, opacity = slice.opacity, blend = slice.blend,
			multiply = slice.multiply, screen = slice.screen, maskedBy = slice.maskedBy,
			invertMask = slice.invertMask, page = page,
		)
	}
	return out
}

/** Collects extra parameter axes from native bones, mesh influences, and surface slices not already in [base]. */
private fun extraAxes(ir: RigIR, base: List<BakeAxis>): List<BakeAxis> {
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
	}
	for (bone in ir.bones) { grid(bone.pivot); shapes(bone.shapes) }
	for (mesh in ir.meshes) for (inf in mesh.influences) {
		inf.intensityChannels.forEach(::grid)
		grid(inf.localOffsets)
		shapes(inf.localShapes)
	}
	for (slice in ir.surfaceSlices) { channels(slice.channels); shapes(slice.shapes) }
	return ir.parameters.filter { it.id !in existing && it.id in keys && it.max > it.min }.map { p ->
		val ks = (keys[p.id].orEmpty() + listOf(p.min, p.default, p.max)).filter { it in p.min..p.max }.distinct().sorted()
		BakeAxis(p, ks, null, listOf(p.default))
	}
}

/** Lowers one rig to a [Skeleton], appending what it approximates or drops to [losses]. */
private class SpineBuilder(
	private val ir: RigIR, private val options: ExportOptions, surfaces: List<DrawableSurface>, private val session: GeometrySession,
	private val clipFps: Float, private val losses: MutableList<LossEntry>,
) {
	private class BoneNode(val id: String, val parent: String?, val handleLength: Float?, val nativeBone: Bone?)

	private val bake = ParameterBake(ir, session, linkedPairs = false)
	private val rest = bake.rest
	private val allAxes: List<BakeAxis> = bake.axes + extraAxes(ir, bake.axes)
	private val allSamples: Map<BakeAxis, List<List<PoseGeometry>>> = buildMap {
		putAll(bake.samples)
		for (axis in allAxes) if (axis !in this) {
			put(axis, axis.xKeys.indices.map { xi -> axis.yKeys.indices.map { yi -> session.evaluate(axis.pose(xi, yi)) } })
		}
	}
	private val tolerance = options.float("key_tolerance", 0.25f)
	/** Bone keys are dropped within the deform tolerance at the canvas diagonal: radians and scale factors. */
	private val boneTolerance = tolerance / maxOf(1f, kotlin.math.hypot(ir.canvas.width, ir.canvas.height))
	// Skeleton space: origin at the canvas' bottom center, y up, in pixels.
	private val cx = ir.canvas.width / 2f
	private val bottom = ir.canvas.height
	private fun spine(points: FloatArray) = FloatArray(points.size) { if (it % 2 == 0) points[it] - cx else bottom - points[it] }

	private fun surfacePositions(surface: DrawableSurface, pose: PoseGeometry): FloatArray =
		pose.positions[surface.id]
			?: pose.positions[surface.hostMesh.id]
			?: rest.positions[surface.id]
			?: rest.positions[surface.hostMesh.id]
			?: surface.hostMesh.geometry!!.positions.shared()

	private val ordered = surfaces.withIndex().sortedWith(compareBy({ rest.drawOrder[it.value.id] ?: it.value.drawOrder }, { it.index })).map { it.value }
	private val deformers = ir.deformers.associateBy { it.id }
	private val nativeBones = ir.bones.filter { it.enabled }.associateBy { it.id }
	private val frames = DeformerFrames(ir)
	private val restFrames = frames.at(emptyMap())
	private val axisFrames = allAxes.associateWith { axis -> axis.xKeys.indices.map { frames.at(axis.pose(it, 0)) } }
	private val clipPoses: List<Pair<String, List<Pair<Float, Map<String, Float>>>>> = if (!options.flag("clips", true)) emptyList() else {
		val used = HashSet<String>()
		ir.clips.map { clip ->
			var name = "clip/${clip.name}"; var n = 2
			while (!used.add(name)) name = "clip/${clip.name} ${n++}"
			val times = ClipSampler.frameTimes(clip, clipFps).let { if (clip.loop) it + clip.duration else it }
			name to times.map { t -> t to ClipSampler.valuesAt(clip, if (clip.loop && t >= clip.duration) 0f else t) }
		}
	}
	private val clipFrames = clipPoses.map { (_, poses) -> poses.map { (_, values) -> frames.at(values) } }

	/** Rotations and native bones that stay a usable frame (nonzero, finite scale) at every sampled pose become bones. */
	private val boneNodes: List<BoneNode> = frames.orderedNodes.mapNotNull { node ->
		val candidate = when (node) {
			is DeformerFrames.Node.Rotation -> BoneNode(node.id, node.parent, node.deformer.handleLength, null)
			is DeformerFrames.Node.NativeBone -> BoneNode(node.id, node.parent, node.bone.length, node.bone)
			is DeformerFrames.Node.Warp -> return@mapNotNull null
		}
		val valid = (sequenceOf(restFrames) + axisFrames.values.asSequence().flatten() + clipFrames.asSequence().flatten()).all { f ->
			val frame = f[candidate.id] as Frame.Rotation
			abs(frame.scale) > 1e-4f && frame.x.isFinite() && frame.y.isFinite() && frame.angle.isFinite() && frame.scale.isFinite()
		}
		if (!valid) {
			losses += LossEntry(candidate.id, Feature.BONES, Handling.BAKED, note = "The rotation's scale reaches zero; it is baked into the bone above")
			null
		} else candidate
	}
	private val boneIds = boneNodes.map { it.id }.toSet()

	private fun parentOfNode(id: String): String? = deformers[id]?.parent ?: nativeBones[id]?.parent

	/** The nearest rotation or native bone at or above [id] that is a bone, or null for the root. */
	private fun boneDeformerOf(id: String?): String? {
		var current = id
		val seen = HashSet<String>()
		while (current != null && seen.add(current)) {
			if (current in boneIds) return current
			current = parentOfNode(current)
		}
		return null
	}

	private val boneNames: List<String> = buildList {
		add("root")
		val taken = hashSetOf("root")
		for (r in boneNodes) { var name = r.id; var n = 2; while (!taken.add(name)) name = "${r.id} ${n++}"; add(name) }
	}
	/** Bone index per bone node id; 0 is the root. */
	private val boneIndex = boneNodes.withIndex().associate { it.value.id to it.index + 1 }
	private val parentBone = boneNodes.associate { it.id to boneDeformerOf(it.parent) }
	/** Bones whose frame is not a plain rotation of their parent bone's: their sampled angle is unwrapped. */
	private val wrapped = boneNodes.filter { it.parent != parentBone[it.id] }.map { it.id }.toSet()
	private val meshBone = ordered.associate { it.id to boneDeformerOf(it.parent) }

	init {
		for (r in boneNodes) {
			var current = r.parent
			while (current != null && current != parentBone[r.id]) {
				if (deformers[current] is Deformer.Warp) {
					losses += LossEntry(r.id, Feature.BONES, Handling.APPROXIMATED,
						note = "Rotation under a warp: its bone is keyed from the sampled frame; combined with other parameters its pivot does not follow the warp")
					break
				}
				current = parentOfNode(current)
			}
		}
	}

	/** Each bone's turn (pointing it at the content it carries) and length, from the rest pose. */
	private val turns = HashMap<String, Float>()
	private val lengths = HashMap<String, Float>()

	init {
		for (r in boneNodes) {
			if (r.nativeBone != null) {
				turns[r.id] = 0f
				lengths[r.id] = round(maxOf(0f, r.nativeBone.length), 100f)
			} else {
				val frame = boneFrame(r.id, restFrames, turn = 0f)
				val inverse = frame.world.inverse()
				val points = ordered.filter { meshBone[it.id] == r.id }.map { inverse.map(spine(surfacePositions(it, rest))) }
				var sx = 0.0; var sy = 0.0; var count = 0
				for (p in points) for (i in p.indices step 2) { sx += p[i]; sy += p[i + 1]; count++ }
				val turn = if (count > 0 && kotlin.math.hypot(sx / count, sy / count) > 1.0) round(Math.toDegrees(kotlin.math.atan2(sy, sx)).toFloat(), 100f) else 0f
				turns[r.id] = turn
				val c = kotlin.math.cos(Math.toRadians(turn.toDouble())).toFloat(); val s = kotlin.math.sin(Math.toRadians(turn.toDouble())).toFloat()
				val reach = points.maxOfOrNull { p -> (p.indices step 2).maxOfOrNull { p[it] * c + p[it + 1] * s } ?: 0f } ?: 0f
				lengths[r.id] = if (count > 0) round(maxOf(0f, reach), 100f) else r.handleLength ?: 0f
			}
		}
	}

	private fun round(value: Float, scale: Float) = (value * scale).roundToInt() / scale

	private fun boneFrame(id: String?, at: Map<String, Frame>, turn: Float? = null): BoneFrame {
		if (id == null) return BoneFrame.Root
		val f = at.getValue(id) as Frame.Rotation
		return BoneFrame(f.x - cx, bottom - f.y, f.angle, f.scale, f.flipX, f.flipY, turn ?: turns.getValue(id))
	}

	private fun worldAffines(at: Map<String, Frame>): List<Affine> = buildList(boneNodes.size + 1) {
		add(Affine.Identity)
		for (r in boneNodes) add(boneFrame(r.id, at).world)
	}

	private fun locals(at: Map<String, Frame>): List<BoneLocal> =
		boneNodes.map { r -> boneFrame(r.id, at).relativeTo(boneFrame(parentBone[r.id], at)) }

	private val setup = locals(restFrames)
	private val restWorldAffines = worldAffines(restFrames)
	private val restWorldInverses = restWorldAffines.map { it.inverse() }

	/** Per-surface weighted vertices when the host mesh has [InfluenceSource.Bone] influences targeting exported bones. */
	private val surfaceWeights: Map<String, List<WeightedVertex>> = buildMap {
		for (surface in ordered) {
			val boneInfluences = surface.influences.filter { inf ->
				val src = inf.source
				src is InfluenceSource.Bone && src.boneId in boneIndex
			}
			if (boneInfluences.isEmpty()) continue
			val vCount = surface.vertexCount
			val restSpine = spine(surfacePositions(surface, rest))
			val fallbackBone = meshBone[surface.id]?.let { boneIndex.getValue(it) } ?: 0
			val perVertex = Array(vCount) { LinkedHashMap<Int, Float>() }
			for (inf in boneInfluences) {
				val bIdx = boneIndex.getValue((inf.source as InfluenceSource.Bone).boneId)
				val scaleW = inf.intensity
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
			if (perVertex.all { it.isEmpty() }) continue
			val weighted = List(vCount) { v ->
				val map = perVertex[v]
				val sum = map.values.sum()
				if (sum <= 1e-5f) {
					map[fallbackBone] = 1f
				} else if (sum < 1f - 1e-4f) {
					map.merge(fallbackBone, 1f - sum, Float::plus)
				}
				val norm = map.values.sum()
				val entries = map.entries.toList()
				val bonesArr = IntArray(entries.size)
				val lxArr = FloatArray(entries.size)
				val lyArr = FloatArray(entries.size)
				val wArr = FloatArray(entries.size)
				val wx = restSpine[v * 2]; val wy = restSpine[v * 2 + 1]
				entries.forEachIndexed { j, (bIdx, rawW) ->
					bonesArr[j] = bIdx
					val inv = restWorldInverses[bIdx]
					lxArr[j] = inv.applyX(wx, wy)
					lyArr[j] = inv.applyY(wx, wy)
					wArr[j] = rawW / norm
				}
				WeightedVertex(bonesArr, lxArr, lyArr, wArr)
			}
			put(surface.id, weighted)
		}
	}

	/** Vertices of unweighted [surface] at a pose, in its bone's space. */
	private fun meshLocal(surface: DrawableSurface, pose: PoseGeometry, at: Map<String, Frame>): FloatArray {
		val points = spine(surfacePositions(surface, pose))
		val bone = meshBone[surface.id] ?: return points
		return boneFrame(bone, at).world.inverse().map(points)
	}

	/** Weighted deform residual (in each influencing bone's local space) for a weighted surface at [pose]. */
	private fun weightedResidual(weights: List<WeightedVertex>, surface: DrawableSurface, pose: PoseGeometry, at: Map<String, Frame>): FloatArray {
		val target = spine(surfacePositions(surface, pose))
		val worlds = worldAffines(at)
		var totalEntries = 0
		for (v in weights) totalEntries += v.bones.size
		val out = FloatArray(totalEntries * 2)
		var cursor = 0
		for (v in weights.indices) {
			val wv = weights[v]
			var sx = 0f; var sy = 0f
			for (j in wv.bones.indices) {
				val m = worlds[wv.bones[j]]
				val w = wv.weights[j]
				sx += m.applyX(wv.localX[j], wv.localY[j]) * w
				sy += m.applyY(wv.localX[j], wv.localY[j]) * w
			}
			val dx = target[v * 2] - sx
			val dy = target[v * 2 + 1] - sy
			val nonzero = abs(dx) >= 5e-4f || abs(dy) >= 5e-4f
			for (j in wv.bones.indices) {
				if (nonzero) {
					val m = worlds[wv.bones[j]]
					val det = m.a * m.d - m.b * m.c
					if (abs(det) > 1e-8f) {
						out[cursor] = (m.d * dx - m.b * dy) / det
						out[cursor + 1] = (-m.c * dx + m.a * dy) / det
					}
				}
				cursor += 2
			}
		}
		return out
	}

	private val restLocal = ordered.associate { it.id to meshLocal(it, rest, restFrames) }

	private val maskSurfacesById: Map<String, Triple<String, Ints, Int>> = buildMap {
		for (m in ir.meshes) m.geometry?.let { put(m.id, Triple(m.id, it.indices, it.positions.size / 2)) }
		for (s in ir.surfaceSlices) {
			val host = ir.meshes.firstOrNull { it.id == s.meshId }?.geometry ?: continue
			put(s.id, Triple(s.id, s.indices, host.positions.size / 2))
		}
	}

	private val clips = ordered.filter { it.maskedBy.isNotEmpty() && !it.invertMask }.mapNotNull { surface ->
		Clipping.polygonFromSurfaces(surface.maskedBy.mapNotNull { id -> maskSurfacesById[id] }, rest)?.let { surface.id to it }
	}.toMap()
	/** A clipping polygon sits on its masks' bone when they share one, else on the root. */
	private val clipBone = clips.mapValues { (_, clip) -> clip.points.map { meshBone[it.first] }.distinct().singleOrNull() }

	private fun clipLocal(mesh: String, pose: PoseGeometry, at: Map<String, Frame>): FloatArray {
		val points = spine(clips.getValue(mesh).positions(pose, rest))
		val bone = clipBone[mesh] ?: return points
		return boneFrame(bone, at).world.inverse().map(points)
	}

	private val restClip = clips.keys.associateWith { clipLocal(it, rest, restFrames) }

	/** Slot names in setup order: each clipped surface follows its clipping slot. */
	private fun slotsOf(meshOrder: List<String>) = meshOrder.flatMap { id -> if (id in clips) listOf("clip/$id", id) else listOf(id) }
	private val slotNames = slotsOf(ordered.map { it.id })
	private val slotIndex = slotNames.withIndex().associate { it.value to it.index }

	private fun color(surface: DrawableSurface, opacity: Float) =
		(channel(surface.multiply.red) shl 24) or (channel(surface.multiply.green) shl 16) or (channel(surface.multiply.blue) shl 8) or channel(opacity)
	private fun channel(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()

	/** Parameters whose animation keys a bone's rotation, and the bones; for physics. */
	private val rotatedBy = HashMap<String, MutableSet<Int>>()
	private val deformedBy = HashSet<String>()

	fun build(): Skeleton {
		clips.forEach { (mesh, clip) ->
			if (clip.hull) losses += LossEntry(mesh, Feature.MASK, Handling.APPROXIMATED, note = "Several masks or outlines clip by their convex hull")
		}
		ordered.filter { it.screen != Rgb.Black }.forEach {
			losses += LossEntry(it.id, Feature.BLEND_MODE, Handling.DROPPED, note = "Screen color is not written")
		}
		var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
		for (surface in ordered) {
			val points = spine(surfacePositions(surface, rest))
			for (i in points.indices step 2) {
				minX = minOf(minX, points[i]); maxX = maxOf(maxX, points[i]); minY = minOf(minY, points[i + 1]); maxY = maxOf(maxY, points[i + 1])
			}
		}
		if (ordered.isEmpty()) { minX = 0f; minY = 0f; maxX = 0f; maxY = 0f }

		val bones = listOf(SkBone("root", null, 0f, 0f, 0f, 1f, 1f, 0f)) + boneNodes.mapIndexed { i, r ->
			val local = setup[i]
			SkBone(boneNames[i + 1], boneIndex[parentBone[r.id]] ?: 0, local.x, local.y, local.rotation, local.scaleX, local.scaleY, lengths.getValue(r.id))
		}
		fun boneOf(id: String?) = id?.let { boneIndex.getValue(it) } ?: 0
		val slots = ordered.flatMap { surface ->
			listOfNotNull(
				clips[surface.id]?.let { SkSlot("clip/${surface.id}", boneOf(clipBone[surface.id]), SkeletonJsonWriter.WHITE, "clip/${surface.id}", SkBlend.NORMAL) },
				SkSlot(surface.id, boneOf(meshBone[surface.id]), color(surface, rest.opacity[surface.id] ?: surface.opacity), surface.id, blend(surface.blend)))
		}
		val attachments = ordered.map { surface ->
			SkAttachment.Mesh(
				slot = slotIndex.getValue(surface.id),
				name = surface.id,
				path = regionName(options, surface.page),
				uvs = surface.uvs.toArray(),
				triangles = surface.indices.toArray(),
				vertices = restLocal.getValue(surface.id),
				weights = surfaceWeights[surface.id],
			)
		} + clips.keys.map { mesh -> SkAttachment.Clipping(slotIndex.getValue("clip/$mesh"), "clip/$mesh", slotIndex.getValue(mesh), restClip.getValue(mesh)) }

		val animations = ArrayList<SkAnimation>()
		for (axis in allAxes) {
			val p = axis.x
			val samples = axis.xKeys.indices.map { xi -> Sample((axis.xKeys[xi] - p.min) / (p.max - p.min), allSamples.getValue(axis)[xi][0], axisFrames.getValue(axis)[xi]) }
			val animation = animation("param/${p.id}", samples)
			animation.bones.filter { it.rotate != null }.forEach { rotatedBy.getOrPut(p.id) { HashSet() } += it.bone }
			if (animation.deforms.isNotEmpty()) deformedBy += p.id
			animations += animation
		}
		clipPoses.forEachIndexed { c, (name, poses) ->
			animations += animation(name, poses.mapIndexed { i, (t, values) -> Sample(t, session.evaluate(values), clipFrames[c][i]) })
		}
		losses += crossTermLosses(options.int("sample_pairs", 48))
		return Skeleton(
			hash = ContentHash.of(ir.meshes.map { it.id } + ir.surfaceSlices.map { it.id }, ir.parameters.map { it.id }).take(16),
			x = minX, y = minY, width = maxX - minX, height = maxY - minY, fps = clipFps, images = "./",
			bones = bones, slots = slots, physics = physics(), attachments = attachments, animations = animations,
		)
	}

	private class Sample(val time: Float, val pose: PoseGeometry, val frames: Map<String, Frame>)

	private fun wrap(degrees: Float) = degrees - 360f * kotlin.math.round(degrees / 360f)

	/** A bone's keyed values at a sample, relative to its setup: rotation offset, translation offset, scale factor. */
	private fun boneDelta(i: Int, local: BoneLocal): FloatArray {
		val s = setup[i]
		val rotation = (local.rotation - s.rotation).let { if (boneNodes[i].id in wrapped) wrap(it) else it }
		return floatArrayOf(rotation, local.x - s.x, local.y - s.y, local.scaleX / s.scaleX, local.scaleY / s.scaleY)
	}

	/** A deform key: the offsets trimmed to their nonzero span, or none at all (the setup pose). */
	private fun deformKey(time: Float, offsets: FloatArray): DeformKey {
		val first = offsets.indexOfFirst { abs(it) >= 5e-4f }
		if (first < 0) return DeformKey(time, 0, FloatArray(0))
		val last = offsets.indexOfLast { abs(it) >= 5e-4f }
		// Thousandths of a pixel are below any visible difference and keep the file small.
		return DeformKey(time, first, FloatArray(last + 1 - first) { (offsets[first + it] * 1000f).roundToInt() / 1000f })
	}

	private fun deformTimeline(slot: String, offsets: List<Pair<Float, FloatArray>>): DeformTimeline? {
		if (offsets.none { (_, values) -> values.any { abs(it) >= 5e-4f } }) return null
		val kept = KeyReduction.reduce(offsets.map { it.first }, offsets.map { it.second }, tolerance)
		return DeformTimeline(slotIndex.getValue(slot), slot, kept.map { offsets[it] }.map { (time, values) -> deformKey(time, values) })
	}

	/** An animation from samples: bone transforms, deform, slot alpha and draw order where they change. */
	private fun animation(name: String, samples: List<Sample>): SkAnimation {
		val times = samples.map { it.time }
		val sampledLocals = samples.map { locals(it.frames) }
		val boneTimelines = boneNodes.indices.mapNotNull { i ->
			val deltas = sampledLocals.map { boneDelta(i, it[i]) }
			fun track(from: Int, to: Int, neutral: Float, epsilon: Float, tolerance: Float): List<Int>? {
				if (deltas.all { d -> (from until to).all { abs(d[it] - neutral) <= epsilon } }) return null
				return KeyReduction.reduce(times, deltas.map { it.copyOfRange(from, to) }, tolerance)
			}
			val rotate = track(0, 1, 0f, 1e-3f, Math.toDegrees(boneTolerance.toDouble()).toFloat())?.map { Key1(times[it], deltas[it][0]) }
			val translate = track(1, 3, 0f, 1e-4f, tolerance)?.map { Key2(times[it], deltas[it][1], deltas[it][2]) }
			val scale = track(3, 5, 1f, 1e-5f, boneTolerance)?.map { Key2(times[it], deltas[it][3], deltas[it][4]) }
			if (rotate == null && translate == null && scale == null) null else BoneTimelines(i + 1, rotate, translate, scale)
		}
		val deforms = ArrayList<DeformTimeline>()
		val slotColors = ArrayList<Pair<Int, List<SlotColorKey>>>()
		for (surface in ordered) {
			val weights = surfaceWeights[surface.id]
			if (weights != null) {
				deformTimeline(surface.id, samples.map { s -> s.time to weightedResidual(weights, surface, s.pose, s.frames) })?.let { deforms += it }
			} else {
				val restPoints = restLocal.getValue(surface.id)
				deformTimeline(surface.id, samples.map { s ->
					val posed = meshLocal(surface, s.pose, s.frames)
					s.time to FloatArray(posed.size) { posed[it] - restPoints[it] }
				})?.let { deforms += it }
			}
			val restOpacity = rest.opacity[surface.id] ?: surface.opacity
			if (samples.any { abs((it.pose.opacity[surface.id] ?: restOpacity) - restOpacity) > 1e-3f })
				slotColors += slotIndex.getValue(surface.id) to samples.map { SlotColorKey(it.time, color(surface, it.pose.opacity[surface.id] ?: restOpacity)) }
		}
		for (mesh in clips.keys) {
			val restPoints = restClip.getValue(mesh)
			deformTimeline("clip/$mesh", samples.map { s ->
				val posed = clipLocal(mesh, s.pose, s.frames)
				s.time to FloatArray(posed.size) { posed[it] - restPoints[it] }
			})?.let { deforms += it }
		}
		deforms.sortBy { it.slot }
		slotColors.sortBy { it.first }
		val orders = samples.map { s ->
			s.time to slotsOf(ordered.withIndex().sortedWith(compareBy({ s.pose.drawOrder[it.value.id] ?: rest.drawOrder[it.value.id] ?: it.value.drawOrder }, { it.index }))
				.map { it.value.id })
		}
		val drawOrder = if (orders.none { (_, order) -> order != slotNames }) null else orders.map { (time, order) ->
			val moved = order.withIndex().filter { (index, id) -> slotIndex.getValue(id) != index }.sortedBy { slotIndex.getValue(it.value) }
			DrawOrderKey(time, moved.map { (index, id) -> slotIndex.getValue(id) to index - slotIndex.getValue(id) })
		}
		return SkAnimation(name, slotColors, boneTimelines, deforms, drawOrder)
	}

	/**
	 * The largest deviation, per surface, between the rig and Spine adding up the parameter animations (bone
	 * values and deform offsets summed, bones composed), over [count] poses combining two parameters at sampled
	 * keys. Surfaces within half a pixel are left out.
	 */
	private fun crossTermLosses(count: Int): List<LossEntry> {
		val axes = allAxes
		if (axes.size < 2 || count <= 0) return emptyList()
		var seed = 0x2545F491L
		fun next(bound: Int): Int { seed = seed * 6364136223846793005L + 1442695040888963407L; return ((seed ushr 33) % bound).toInt() }
		val sampledLocals = axes.associateWith { axis -> axisFrames.getValue(axis).map { locals(it) } }
		val worst = HashMap<String, Float>()
		repeat(count) {
			val a = axes[next(axes.size)]
			val b = axes[next(axes.size)].let { if (it === a) axes[(axes.indexOf(a) + 1) % axes.size] else it }
			val picks = listOf(a, b).map { axis -> Triple(axis, next(axis.xKeys.size), next(axis.yKeys.size)) }
			val actual = session.evaluate(picks.fold(emptyMap()) { pose, (axis, xi, yi) -> pose + axis.pose(xi, yi) })
			// Spine's additive mix: setup plus each track's offset; scale adds (factor - 1) times the setup scale.
			val world = ArrayList<Affine>(boneNodes.size + 1).apply { add(Affine.Identity) }
			boneNodes.forEachIndexed { i, r ->
				val s = setup[i]
				var x = s.x; var y = s.y; var rotation = s.rotation; var scaleX = s.scaleX; var scaleY = s.scaleY
				for ((axis, xi, _) in picks) {
					val d = boneDelta(i, sampledLocals.getValue(axis)[xi][i])
					rotation += d[0]; x += d[1]; y += d[2]; scaleX += (d[3] - 1f) * s.scaleX; scaleY += (d[4] - 1f) * s.scaleY
				}
				world += world[boneIndex[parentBone[r.id]] ?: 0] * Affine.local(x, y, rotation, scaleX, scaleY)
			}
			for (surface in ordered) {
				val evaluated = actual.positions[surface.id] ?: actual.positions[surface.hostMesh.id] ?: continue
				val weights = surfaceWeights[surface.id]
				val placed = if (weights != null) {
					var totalEntries = 0
					for (v in weights) totalEntries += v.bones.size
					val deform = FloatArray(totalEntries * 2)
					for ((axis, xi, yi) in picks) {
						val res = weightedResidual(weights, surface, allSamples.getValue(axis)[xi][yi], axisFrames.getValue(axis)[xi])
						for (k in deform.indices) deform[k] += res[k]
					}
					val out = FloatArray(weights.size * 2)
					var cursor = 0
					for (v in weights.indices) {
						val wv = weights[v]
						var wx = 0f; var wy = 0f
						for (j in wv.bones.indices) {
							val m = world[wv.bones[j]]
							val lx = wv.localX[j] + deform[cursor++]
							val ly = wv.localY[j] + deform[cursor++]
							val w = wv.weights[j]
							wx += m.applyX(lx, ly) * w
							wy += m.applyY(lx, ly) * w
						}
						out[v * 2] = wx; out[v * 2 + 1] = wy
					}
					out
				} else {
					val local = restLocal.getValue(surface.id).copyOf()
					for ((axis, xi, yi) in picks) {
						val posed = meshLocal(surface, allSamples.getValue(axis)[xi][yi], axisFrames.getValue(axis)[xi])
						val restPoints = restLocal.getValue(surface.id)
						for (i in local.indices) local[i] += posed[i] - restPoints[i]
					}
					world[meshBone[surface.id]?.let { boneIndex.getValue(it) } ?: 0].map(local)
				}
				var error = 0f
				for (i in placed.indices step 2) {
					error = maxOf(error, abs(placed[i] + cx - evaluated[i]), abs(bottom - placed[i + 1] - evaluated[i + 1]))
				}
				worst[surface.id] = maxOf(worst[surface.id] ?: 0f, error)
			}
		}
		return worst.filterValues { it > 0.5f }.toSortedMap().map { (mesh, error) ->
			LossEntry(mesh, Feature.PARAMETER_GRID, Handling.APPROXIMATED, error,
				"Parameters combining on this mesh are added up per parameter (max ${"%.1f".format(error)} px at sampled poses)")
		}
	}

	/**
	 * Physics constraints: a pendulum output keying a parameter whose animation rotates bones puts a rotating
	 * constraint on each of those bones. Spine simulates from the bone's own motion; the pendulum's settings map
	 * approximately (inertia full, strength 100 × acceleration, damping ← mobility, mix ← output weight).
	 */
	private fun physics(): List<SkPhysics> {
		val constrained = LinkedHashMap<Int, SkPhysics>()
		val fps = (ir.physics.fps ?: 60f).roundToInt().coerceIn(1, 255)
		for (group in ir.physics.groups) {
			val mapped = ArrayList<String>()
			val unmapped = ArrayList<String>()
			for (output in group.outputs) {
				val bones = if (output.source == PhysicsSource.ANGLE) rotatedBy[output.parameter].orEmpty().sorted() else emptyList()
				if (bones.isEmpty()) { unmapped += output.parameter; continue }
				mapped += output.parameter
				val segment = group.segments.getOrNull(output.vertex) ?: group.segments.lastOrNull()
				for (bone in bones) if (bone !in constrained) constrained[bone] = SkPhysics(
					name = "${group.id}/${boneNames[bone]}", bone = bone, rotate = 1f, fps = fps, inertia = 1f,
					strength = round((100f * (segment?.acceleration ?: 1f)).coerceIn(1f, 1000f), 1000f),
					damping = round((segment?.mobility ?: 1f).coerceIn(0f, 1f), 1000f), mass = 1f,
					mix = round((output.weight / 100f).coerceIn(0f, 1f), 1000f))
			}
			losses += if (mapped.isEmpty()) LossEntry(group.id, Feature.PHYSICS, Handling.DROPPED, note = "No angle output of the pendulum keys a bone's rotation")
			else LossEntry(group.id, Feature.PHYSICS, Handling.APPROXIMATED, note = buildString {
				append("Becomes physics constraints on the bones that ${mapped.joinToString()} rotate; Spine simulates from the bones' own motion with approximated settings")
				val deformed = mapped.filter { it in deformedBy }
				if (deformed.isNotEmpty()) append("; deformation keyed by ${deformed.joinToString()} is not simulated")
				if (unmapped.isNotEmpty()) append("; outputs ${unmapped.joinToString()} are dropped")
			})
		}
		return constrained.values.toList()
	}

	private fun blend(mode: ColorBlend) = when (mode) {
		ColorBlend.ADD, ColorBlend.ADD_GLOW, ColorBlend.ADD_PREMULTIPLIED -> SkBlend.ADDITIVE
		ColorBlend.MULTIPLY, ColorBlend.MULTIPLY_PREMULTIPLIED -> SkBlend.MULTIPLY
		ColorBlend.SCREEN -> SkBlend.SCREEN
		else -> SkBlend.NORMAL
	}
}
