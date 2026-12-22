package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.algorithms.binding.LegacyBodyMotion

import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.format.eval.buildDeformerWorlds as buildIrDeformerWorlds
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.eval.DeformerWorld
import io.github.psd2live.rig.eval.RotationWorld
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.meshGridDefaultDeltas
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.warpControlPointsAt
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.eval.buildTransformWorlds
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.rig.model.WarpForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.i18n.tr
import io.github.psd2live.core.mesh.Point
import io.github.psd2live.core.mesh.pointInTriangleInclusive
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max

/**
 * Bakes an authored skeleton into a Cubism rig.
 *
 * Cubism has no bones, and a rotation deformer passes on only a pivot and an angle: whatever bends the
 * warps above it never reaches what hangs below. So the skeleton is laid out the way the body deforms,
 * warps first and rotations only where a part really is rigid:
 *
 * - **The two body halves bend one warp at the end of the body chain.** The torso bend sits under the
 *   breath warp, an identity lattice over the body that turns what lies past the waist about it and
 *   blends across a band there (see [BodyBend], [addBodyWarps]). Every body turn, breath and bend above
 *   passes straight through it, to the torso meshes and to the limbs and the head that hang from it. The
 *   legs stand apart from it in the legs warp of [BodyStance], so nothing that moves the body moves the
 *   feet.
 * - **A rotation deformer per limb bone**, nested as the bones are and hung from its body half's bend. A
 *   rotation deformer interpolates its angle rather than its vertices, so a limb turned to any parameter
 *   value is an exact rigid rotation - it neither shortens between keys nor multiplies keyforms when
 *   several joints move at once.
 * - **Corrective mesh keyforms across each joint.** A mesh that spans a joint hangs under one of the
 *   bones (its "home") and its keyforms carry the rest of the limb: vertices past a joint turn with the
 *   bone across it, and vertices inside the joint band turn by a weighted fraction of that angle about the
 *   joint (see [SkeletonWeights]). Each axis takes the fewest keys that keep the linear blend between
 *   them on the arc. Where no vertex moves with two bones at once, their bends only add, and on a runtime
 *   with blend shapes on rotation deformers such a bone turns by blend shapes rather than by a keyform
 *   axis, so its keys add to the others' instead of multiplying them (see [planBlend]).
 *
 * On top of these, every preset pose of [SkeletonPoses] - a crouch, a weight shift, a tail swing - is one
 * blend-shape parameter that adds its turns to the bones and its bends to the meshes (see [addPoses]).
 * The leg poses move the pelvis and bend the legs warp as [BodyStance] poses, and legs skinned to bones
 * are solved by two-bone IK at bake time so the feet stay where they are while the hips move.
 */
internal object SkeletonRig {
	internal val bodyId = DeformerId("DeformBodyXY")
	internal val breathId = DeformerId("DeformBodyZBreath")
	internal val headRotationId = DeformerId("DeformHeadRotation")

	/** The torso's bend: under the breath warp, over every mesh and limb the torso carries. */
	val torsoWarpId = DeformerId("DeformSkelTorso")
	private val skeletonGroupId = ParameterGroupId("ParamGroupSkeleton")


	/** Default half width of a body half's waist band, as a fraction of the bone's length. */
	private const val WAIST_BAND = 0.25f

	/** Widest waist band, as a fraction of the bone's length. */
	private const val MAX_WAIST_BAND = 0.45f

	/** Columns of a body half's warp; its rows follow the waist band so the bend stays smooth. */
	private const val BODY_WARP_COLUMNS = 4

	/** Home-space units below which a pose leaves a mesh no shape of its own. */
	internal const val POSE_EPSILON = 1e-4f

	/** The bones of [spec] the rig moves: non-anchor bones with a usable length, body halves included. */
	fun limbBones(spec: SkeletonSpec): List<SkeletonBone> =
		spec.topological().filter { !it.role.anchor && it.length >= 1f }

	/**
	 * The bones IK may turn to move [effector]'s tip, the effector first: its [SkeletonIkSettings.chainLength] nearest limb
	 * ancestors, stopping at the body bone a limb hangs from, as pulling a hand should not tilt the torso.
	 */
	fun ikChain(spec: SkeletonSpec, effector: SkeletonBone, limbIds: Set<String>): List<SkeletonBone> =
		generateSequence(effector) { bone -> limbParent(spec, bone, limbIds)?.takeUnless { it.role.body } }.take(effector.ik.chainLength).toList()

	/** The bones that turn a rotation deformer and skin meshes: every moving bone but the body halves, which bend warps. */
	fun jointBones(spec: SkeletonSpec): List<SkeletonBone> = limbBones(spec).filterNot { it.role.body }

	/** Half width in pixels of the band about the waist across which [bone], a body half, bends. */
	fun waistBand(bone: SkeletonBone): Float {
		val limit = (bone.length * MAX_WAIST_BAND).coerceAtLeast(1f)
		return (bone.blendWidth ?: (bone.length * WAIST_BAND)).coerceIn(1f, limit)
	}

	/** Within a limb, a bone's parent is a limb bone: the body half a limb hangs from is not part of its skin. */
	fun jointParents(spec: SkeletonSpec): Map<String, SkeletonBone?> {
		val ids = limbBones(spec).mapTo(HashSet()) { it.id }
		return jointBones(spec).associate { it.id to limbParent(spec, it, ids)?.takeUnless { p -> p.role.body } }
	}

	/** The nearest ancestor of [bone] that is itself a limb bone, or null when it hangs from an anchor. */
	fun limbParent(spec: SkeletonSpec, bone: SkeletonBone, limbIds: Set<String>): SkeletonBone? {
		var parent = bone.parentId?.let(spec::bone)
		while (parent != null && parent.id !in limbIds) {
			if (parent.role.anchor) return null
			parent = parent.parentId?.let(spec::bone)
		}
		return parent
	}

	/**
	 * The skinning tree each limb bone belongs to, by the ID of the tree's root. A bone with no parent in
	 * [parentOf] roots its own tree, as every limb hanging from a body half does: the limb rides the body's
	 * warps, but its meshes and the torso's never blend into each other.
	 */
	fun skinRoots(bones: List<SkeletonBone>, parentOf: Map<String, SkeletonBone?>): Map<String, String> {
		val rootOf = HashMap<String, String>()
		for (bone in bones) {
			val parent = parentOf[bone.id]
			rootOf[bone.id] = if (parent == null || parent.role.body) bone.id else rootOf.getValue(parent.id)
		}
		return rootOf
	}

	/**
	 * Baked skeletons by the content hash of what the bake reads. Skinning takes seconds on a full figure while
	 * hashing its inputs takes milliseconds, so a rebuild with an unchanged skeleton and base rig - an undo, a
	 * history checkout, an export after the preview, a classification change elsewhere and back - reuses the bake.
	 *
	 * What the bake reads ([BakeInputs]): the meshes the bones bind; the deformers it hangs bones, warps and
	 * meshes from (the body, breath, lean and legs warps, the head rotation, the bones' own ids and the parents
	 * of the bound meshes) with all their ancestors; the parameters, parts, glues and parameter tree; and of
	 * every other deformer and drawable only its id, kind, order and parent - the torso warp adopts what hangs
	 * on its host. The atlas, the source files and the deform paths it neither reads nor writes, and of the
	 * hand-edited topology only the bound meshes matter. The key holds exactly that.
	 *
	 * A hit with a different base takes everything the key leaves out from the new base: the unread deformers
	 * and drawables (re-parented as the bake re-parented them), the atlas, the sources and the paths, and the
	 * draw order is derived again - what [apply] makes of the new base. A bake that changed an unread object any
	 * other way is kept only for a base whose whole IR matches. Rigs are large; only the last few are kept.
	 */
	private class BakeInputs(val drawables: Set<DrawableId>, val deformers: Set<DeformerId>)

	private class Bake(
		/** The base it was baked on; null for a bake read back from a project's head cache. */
		val base: PuppetModel?,
		val output: PuppetModel,
		val inputs: BakeInputs,
		/** The base's deformers the narrowed key leaves out: a hit takes them from the new base. */
		val unread: Set<DeformerId>,
		/** Unread drawables and deformers the bake moved under another deformer, and that deformer. */
		val reparentedDrawables: Map<DrawableId, DeformerId?>,
		val reparentedDeformers: Map<DeformerId, DeformerId?>,
		/** The full IR hash of [base] when the bake changed something the narrowed key leaves out; null otherwise. */
		val exact: String?,
		/** The skeleton definition baked, as JSON text, to find the bake of a document's skeleton. */
		val spec: String,
	)

	/**
	 * A bake as a project's head cache stores it ([io.github.psd2live.project.ProjectHeadCache]): the cache key,
	 * the output as IR without what every hit takes from the new base (atlas, sources, deform paths), and the
	 * record of what the bake did to the objects the key leaves out. Seeding it makes a later [generate] with the
	 * same inputs hit as if this process had baked it; with other inputs the key differs and it is never used.
	 */
	typealias StoredBake = io.github.psd2live.document.SkeletonStoredBake

	const val BAKE_VERSION = io.github.psd2live.document.SkeletonBakeMemo.BAKE_VERSION

	init {
		io.github.psd2live.document.SkeletonBakeMemo.exporter = ::storedBakeForJson
		io.github.psd2live.document.SkeletonBakeMemo.seeder = ::seed
		io.github.psd2live.document.SkeletonBakeMemo.drainPending().forEach(::seed)
	}

	private const val CACHE_CAPACITY = 4
	private val bakes = object : LinkedHashMap<String, Bake>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bake>?): Boolean = size > CACHE_CAPACITY
	}
	private var hits = 0
	private var misses = 0
	/**
	 * Marks the bake under [key] most recently used, as a hit would: a caller that reuses a rig with that bake
	 * without asking again (the rig builder's stage cache) keeps it the one [storedBake] hands a saved project.
	 */
	internal fun touch(key: String) { synchronized(bakes) { bakes[key] } }

	/** [apply] through the bake cache. The key covers every input the bake reads, including the names' language. */
	fun generate(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		onBakeKey: (String) -> Unit = {},
	): PuppetModel {
		if (!spec.enabled || !spec.attachment.available(base) || limbBones(spec).isEmpty()) return base
		val inputs = bakeInputs(base, spec)
		val key = RigBuildProfile.stage("skeleton: key") { keyOf(base, spec, frame, lockedTopology, stance, inputs, canvasSkinned) }
		onBakeKey(key)
		synchronized(bakes) {
			val cached = bakes[key]
			if (cached != null && (cached.exact == null || cached.exact == RigBuildProfile.stage("skeleton: exact hash") { fullHash(base) })) {
				hits++
				return if (cached.base === base) cached.output else rebased(cached, base)
			}
			misses++
		}
		val output = RigBuildProfile.stage("skeleton: bake") { apply(base, spec, frame, lockedTopology, stance, canvasSkinned) }
		val bake = RigBuildProfile.stage("skeleton: record") { recordBake(base, output, inputs, spec.toJson().toString()) }
		synchronized(bakes) { bakes[key] = bake }
		return output
	}

	private fun bakeInputs(base: PuppetModel, spec: SkeletonSpec): BakeInputs {
		val bones = limbBones(spec)
		val drawables = bones.flatMapTo(HashSet()) { bone -> bone.drawableIds.map(::DrawableId) }
		val roots = hashSetOf(bodyId, breathId, headRotationId, torsoWarpId, DeformerId(BodyStance.legsWarpId), DeformerId(BodyStance.leanWarpId))
		(spec.attachment as? BoneAttachment.DeformerAnchor)?.let { roots += DeformerId(it.id) }
		for (bone in bones) { roots += DeformerId(bone.deformerId); roots += DeformerId(bone.deformerId + "Stance") }
		for (drawable in base.drawables) if (drawable.id in drawables) drawable.parentDeformerId?.let(roots::add)
		val byId = base.deformers.associateBy { it.id }
		val deformers = HashSet<DeformerId>()
		for (root in roots) {
			var next: DeformerId? = root
			while (next != null && deformers.add(next)) next = byId[next]?.parent
		}
		return BakeInputs(drawables, deformers)
	}

	/** A computed [cacheKey]: [base] by identity, every other input by value. Models are immutable. */
	private class KeyMemo(val base: java.lang.ref.WeakReference<PuppetModel>, val inputs: List<Any?>, val key: String)
	private const val KEY_MEMOS = 8
	private val keys = ArrayList<KeyMemo>()

	/**
	 * [cacheKey], computed once per base instance and inputs: hashing the base's IR is most of a cache hit's cost,
	 * and a rebuild that reuses its base rig (the rig builder's stage cache) or a second build of one commit asks again.
	 */
	private fun keyOf(base: PuppetModel, spec: SkeletonSpec, frame: Bounds, lockedTopology: Set<String>, stance: BodyStance?,
					  inputs: BakeInputs, canvasSkinned: Set<String>): String {
		val values = listOf(spec, frame, lockedTopology, stance?.contentKey, canvasSkinned, io.github.psd2live.i18n.I18n.currentLanguage.tag)
		synchronized(keys) {
			val index = keys.indexOfFirst { it.base.get() === base && it.inputs == values }
			if (index >= 0) return keys.removeAt(index).also { keys.add(0, it) }.key
		}
		val key = cacheKey(base, spec, frame, lockedTopology, stance, inputs, canvasSkinned)
		synchronized(keys) {
			keys.add(0, KeyMemo(java.lang.ref.WeakReference(base), values, key))
			keys.removeAll { it.base.get() == null }
			while (keys.size > KEY_MEMOS) keys.removeAt(keys.size - 1)
		}
		return key
	}

	private fun cacheKey(base: PuppetModel, spec: SkeletonSpec, frame: Bounds, lockedTopology: Set<String>, stance: BodyStance?,
						 inputs: BakeInputs, canvasSkinned: Set<String>): String {
		val read = base.copy(
			drawables = base.drawables.filter { it.id in inputs.drawables },
			deformers = base.deformers.filter { it.id in inputs.deformers },
			atlas = io.github.psd2live.rig.model.PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList(),
			renderRoot = io.github.psd2live.rig.model.RenderGroup(null, io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER, emptyList()),
		)
		return io.github.psd2live.format.compile.document.ContentHash.of(BAKE_VERSION, io.github.psd2live.rig.model.RigIrMapper.toIr(read),
			base.deformers.map { Triple(it.id.raw, it.parent?.raw, it.javaClass.simpleName) },
			base.drawables.map { it.id.raw to it.parentDeformerId?.raw }, spec.toJson(), frame,
			lockedTopology.filter { DrawableId(it) in inputs.drawables }.sorted(), stance?.contentKey, io.github.psd2live.i18n.I18n.currentLanguage.tag,
			// Only when there are any, so the key of every other bake stays what it was.
			*listOfNotNull(canvasSkinned.filter { DrawableId(it) in inputs.drawables }.sorted().takeIf { it.isNotEmpty() }).toTypedArray())
	}

	private fun fullHash(model: PuppetModel) =
		io.github.psd2live.format.compile.document.ContentHash.of(io.github.psd2live.rig.model.RigIrMapper.toIr(model))

	/** [deformer] hung from [parent]; null for a kind that has no parent to change. */
	private fun withParent(deformer: Deformer, parent: DeformerId?): Deformer? = when (deformer) {
		is Deformer.Warp -> deformer.copy(parent = parent)
		is Deformer.Rotation -> deformer.copy(parent = parent)
		else -> null
	}

	/** What the bake did to the objects the narrowed key leaves out, so a later base can take their place. */
	private fun recordBake(base: PuppetModel, output: PuppetModel, inputs: BakeInputs, spec: String): Bake {
		val drawablesBefore = base.drawables.associateBy { it.id }
		val deformersBefore = base.deformers.associateBy { it.id }
		val reparentedDrawables = HashMap<DrawableId, DeformerId?>()
		val reparentedDeformers = HashMap<DeformerId, DeformerId?>()
		var narrow = output.atlas === base.atlas && output.sources === base.sources && output.deformPaths === base.deformPaths &&
			output.drawables.filter { it.id !in inputs.drawables }.map { it.id } == base.drawables.filter { it.id !in inputs.drawables }.map { it.id }
		if (narrow) for (drawable in output.drawables) {
			if (drawable.id in inputs.drawables) continue
			val old = drawablesBefore.getValue(drawable.id)
			if (drawable === old) continue
			if (drawable != old.copy(parentDeformerId = drawable.parentDeformerId)) { narrow = false; break }
			reparentedDrawables[drawable.id] = drawable.parentDeformerId
		}
		if (narrow) for (deformer in output.deformers) {
			// A deformer the base lacked is the bake's own, made from what the key holds.
			if (deformer.id in inputs.deformers) continue
			val old = deformersBefore[deformer.id] ?: continue
			if (deformer === old) continue
			if (deformer.javaClass != old.javaClass || deformer != withParent(old, deformer.parent)) { narrow = false; break }
			reparentedDeformers[deformer.id] = deformer.parent
		}
		// Every unread base deformer must survive the bake, or a rebase could not take it from the new base.
		if (narrow) {
			val kept = output.deformers.mapTo(HashSet()) { it.id }
			narrow = base.deformers.all { it.id in inputs.deformers || it.id in kept }
		}
		val unread = base.deformers.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id !in inputs.deformers } }
		return Bake(base, output, inputs, unread, reparentedDrawables, reparentedDeformers, if (narrow) null else fullHash(base), spec)
	}

	/** [bake]'s output with what the narrowed key left out taken from [base] instead of the base it was baked on. */
	private fun rebased(bake: Bake, base: PuppetModel): PuppetModel {
		val drawables = base.drawables.associateBy { it.id }
		val deformers = base.deformers.associateBy { it.id }
		val unread = bake.unread
		return bake.output.copy(
			drawables = bake.output.drawables.map { drawable ->
				if (drawable.id in bake.inputs.drawables) drawable else {
					val next = drawables.getValue(drawable.id)
					if (drawable.id in bake.reparentedDrawables) next.copy(parentDeformerId = bake.reparentedDrawables[drawable.id]) else next
				}
			},
			deformers = bake.output.deformers.map { deformer ->
				if (deformer.id !in unread) deformer else {
					val next = deformers.getValue(deformer.id)
					if (deformer.id in bake.reparentedDeformers) withParent(next, bake.reparentedDeformers[deformer.id])!! else next
				}
			},
			atlas = base.atlas, sources = base.sources, deformPaths = base.deformPaths,
		).withDerivedRenderRoot()
	}

	/** Hits and misses of the skeleton cache, for tests and measurements. */
	internal val cacheHits: Int get() = synchronized(bakes) { hits }
	internal val cacheMisses: Int get() = synchronized(bakes) { misses }
	internal fun clearCache() {
		synchronized(bakes) { bakes.clear(); clears++ }
		synchronized(skins) { skins.clear() }
		synchronized(keys) { keys.clear() }
		SkeletonMeshRefine.clearCache()
	}

	/** How often the cache was cleared: a cache of rigs holding bakes keys by it, so clearing reaches them too. */
	@Volatile internal var clears = 0
		private set

	/** The most recently used bake of [spec], to store with a project whose head has that skeleton; null when none. */
	fun storedBake(spec: SkeletonSpec): StoredBake? = storedBakeForJson(spec.toJson().toString())

	private fun storedBakeForJson(text: String): StoredBake? {
		val (key, bake) = synchronized(bakes) { bakes.entries.lastOrNull { it.value.spec == text }?.toPair() } ?: return null
		val output = bake.output.copy(atlas = io.github.psd2live.rig.model.PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList())
		// A hit takes every unread drawable and deformer from its new base ([rebased]): only their ids and order matter.
		val ir = io.github.psd2live.rig.model.RigIrMapper.toIr(output).let { ir ->
			val drawables = bake.inputs.drawables.mapTo(HashSet()) { it.raw }
			val unread = bake.unread.mapTo(HashSet()) { it.raw }
			ir.copy(
				meshes = ir.meshes.map { if (it.id in drawables) it else io.github.psd2live.format.model.Mesh(it.id, "", null, geometry = null, offsets = null) },
				deformers = ir.deformers.map { if (it.id !in unread) it else io.github.psd2live.format.model.Deformer.Warp(it.id, "", null, null, 0, 0, false, null) },
			)
		}
		return StoredBake(key, bake.spec, ir,
			bake.inputs.drawables.map { it.raw }.sorted(), bake.inputs.deformers.map { it.raw }.sorted(), bake.unread.map { it.raw }.sorted(),
			bake.reparentedDrawables.entries.sortedBy { it.key.raw }.associate { it.key.raw to it.value?.raw },
			bake.reparentedDeformers.entries.sortedBy { it.key.raw }.associate { it.key.raw to it.value?.raw }, bake.exact)
	}

	/** Adds [stored] to the bake cache under its key; a bake this process already holds for that key is kept. */
	fun seed(stored: StoredBake) {
		val bake = Bake(null, io.github.psd2live.rig.model.RigIrMapper.fromIr(stored.output),
			BakeInputs(stored.drawables.mapTo(HashSet(), ::DrawableId), stored.deformers.mapTo(HashSet(), ::DeformerId)),
			stored.unread.mapTo(HashSet(), ::DeformerId),
			stored.reparentedDrawables.entries.associate { DrawableId(it.key) to it.value?.let(::DeformerId) },
			stored.reparentedDeformers.entries.associate { DeformerId(it.key) to it.value?.let(::DeformerId) }, stored.exact, stored.spec)
		synchronized(bakes) { bakes.putIfAbsent(stored.key, bake) }
	}

	/**
	 * Bakes [spec] into [base]. [frame] is the character bounds the body warp spans, and [stance] how the
	 * figure stands, which places the leg poses; without one it is read off the skeleton. Meshes in
	 * [lockedTopology] keep their vertices: they carry hand-made topology edits that replay by vertex
	 * index, which new vertices would misplace.
	 *
	 * Meshes in [canvasSkinned] are those the journal hangs under a deformer of its own (see [SkeletonCanvasSkin]):
	 * the bake refines and welds them with the rest of their limb and counts them in the blend plan, but leaves
	 * them where they hang, unskinned. The bone their limb would hang them from keeps its deformer, as if they
	 * hung there, and the skin is written onto them after the journal replays.
	 */
	fun apply(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		meshCache: PreviewMeshCache? = null,
		onFolded: ((List<Deformer.Rotation>) -> Unit)? = null,
	): PuppetModel {
		if (!spec.enabled || !spec.attachment.available(base)) return base
		val bones = limbBones(spec)
		if (bones.isEmpty()) return base
		val joints = bones.filterNot { it.role.body }
		val parentOf = jointParents(spec)
		// The bones where the art was drawn, which every weight is read against; the same as [joints] unless a
		// flexible chain was straightened (see [SkeletonFlex]).
		val drawnSpec = SkeletonFlex.bound(spec)
		val drawnById = drawnSpec.bones.associateBy { it.id }
		val drawnParentOf = parentOf.mapValues { (_, p) -> p?.let { drawnById.getValue(it.id) } }

		var model = base
		var canvas = restCanvas(model)

		// 1. Which meshes each limb tree skins: a mesh bound to any bone of the tree. A mesh bound to a body
		// half stays on the warp it hangs from, which that half's own warp is spliced above.
		val rootOf = skinRoots(joints, parentOf)
		val drawableRoot = LinkedHashMap<String, String>()
		for (bone in joints) for (id in bone.drawableIds) {
			val drawable = model.drawables.firstOrNull { it.id.raw == id } ?: continue
			if (drawable.mesh == null || drawable.id !in canvas) continue
			drawableRoot.putIfAbsent(id, rootOf.getValue(bone.id))
		}
		val treeBones = joints.groupBy { rootOf.getValue(it.id) }
		val drawnTrees = treeBones.mapValues { (_, tree) -> tree.map { drawnById.getValue(it.id) } }
		val candidates = blendCandidates(model, joints)

		// 2. Enough vertices across every joint the mesh crosses.
		for ((id, root) in drawableRoot) {
			if (id in lockedTopology) continue
			val skinBones = skinBones(drawnTrees.getValue(root), drawnParentOf)
			val bands = skinBones.indices.filter { skinBones[it].parent >= 0 }.map { child ->
				val n = SkeletonWeights.bandNormal(skinBones, child)
				val c = skinBones[child]
				JointBand(c.headX, c.headY, n[0], n[1], c.blend)
			}
			val drawableId = DrawableId(id)
			val (refined, frameAfter) = RigBuildProfile.stage("skeleton: refine") {
				SkeletonMeshRefine.refine(model, drawableId, canvas.getValue(drawableId), bands, spec.sampling.jointMeshSegments)
			}
			model = refined
			canvas = canvas + (drawableId to frameAfter)
		}

		// 2b. Split parts of one limb welded wherever they overlap, before skinning so every new vertex
		// gets its joints baked like the rest.
		val seams = RigBuildProfile.stage("skeleton: seams") { weldSplitParts(model, canvas, drawableRoot, drawnTrees, drawnParentOf, lockedTopology, candidates, spec.manualWeights, meshCache?.stages) }
		model = seams.model
		canvas = seams.canvas

		// 2c. The bone each mesh hangs under, and the bone parameters whose turns only ever add.
		val plan = RigBuildProfile.stage("skeleton: plan") { planBlend(model, canvas, drawableRoot, drawnTrees, drawnParentOf, candidates, spec.manualWeights, canvasSkinned) }

		// 2d. Meshes on a straightened chain rest unrolled along it: the drawn canvas binds, the rest canvas rests.
		val drawn = canvas
		canvas = straightened(model, canvas, drawableRoot, treeBones, drawnTrees, parentOf, drawnParentOf, spec.manualWeights)

		// 3. The body halves spliced into the body chain as a warp - the head rotation and everything else on
		// the breath warp ends up under it - and a rotation deformer per limb bone hung from it, the legs'
		// from the legs warp.
		val bends = LinkedHashMap<String, BodyBend>()
		model = addBodyWarps(model, bones.filter { it.role.body }, frame, bends, spec.sampling)
		model = addRotations(model, joints, parentOf, spec, frame, bends.mapValues { it.value.id }, plan.blend)
		model = addParameters(model, bones, plan.blend)

		// 4. The preset poses, hips that move while the feet stay put among them.
		val poses = SkeletonPoses.available(spec).filter { it.rig }
		val standing = stance ?: BodyStanceSource.of(spec, frame)
		model = RigBuildProfile.stage("skeleton: poses") { addPoses(model, spec, bones, poses, bends, standing) }

		// 4b. A leg bone that skinned meshes hang under carries them through a warp of its own on Body X and
		// Body Y, since its rotation passes on none of the legs warp's bend.
		val legHomes = LinkedHashMap<SkeletonBone, MutableList<DrawableId>>()
		for ((id, root) in drawableRoot) {
			if (id in canvasSkinned) continue
			val home = treeBones.getValue(root)[plan.homes.getValue(id)]
			if (home.role in legRoles) legHomes.getOrPut(home) { ArrayList() } += DrawableId(id)
		}
		val hosts = HashMap<String, DeformerId>()
		model = addLegStanceWarps(model, legHomes, canvas, standing, hosts)

		// 5. Every skinned mesh under its home bone, with its joints baked into its keyforms and its poses
		// into its blend shapes.
		// A mesh a flexible chain carries whole and bends at several joints rides a chain of warps instead (see
		// [SkeletonFlexWarps]): its own keyforms would multiply the joints' keys past any budget.
		val riders = LinkedHashMap<String, MutableList<SkeletonFlexWarps.Rider>>()
		for ((id, root) in drawableRoot) {
			if (id in canvasSkinned) continue
			val drawableId = DrawableId(id)
			val tree = treeBones.getValue(root)
			val mesh = model.drawables.first { it.id == drawableId }.mesh ?: continue
			if (tree.none { it.flex }) continue
			val drawnTree = drawnTrees.getValue(root)
			val (skins, flex) = SkeletonManualWeights.weightsAndFlex(drawn.getValue(drawableId), mesh.indices, drawnTree, drawnParentOf, spec.manualWeights[id])
			if (!SkeletonFlexWarps.carries(tree, flex, skins)) continue
			// Straightened, it rests unrolled along the straight chain, which the warps posed at the drawn bends curve back
			// to the drawing.
			riders.getOrPut(root) { ArrayList() } += SkeletonFlexWarps.Rider(drawableId, drawn.getValue(drawableId), canvas.getValue(drawableId),
				flex!!, skins, skinBones(drawnTree, drawnParentOf))
		}
		val lowered = riders.values.flatMapTo(HashSet()) { list -> list.map { it.id.raw } }
		for ((root, list) in riders) {
			val tree = treeBones.getValue(root)
			model = RigBuildProfile.stage("skeleton: flex warps") {
				SkeletonFlexWarps.lower(model, tree, skinBones(tree, parentOf), DeformerId(tree.first().deformerId), list, poses, spec, spec.sampling)
			}
		}
		for ((id, root) in drawableRoot) {
			if (id in canvasSkinned || id in lowered) continue
			val drawableId = DrawableId(id)
			val tree = treeBones.getValue(root)
			val home = plan.homes.getValue(id)
			model = skinCached(model, drawableId, canvas.getValue(drawableId), drawn.getValue(drawableId), tree, drawnTrees.getValue(root),
				parentOf, drawnParentOf, poses, home, plan.blend, spec.sampling, spec.manualWeights[id], hosts[tree[home].id], meshCache?.skeletonSkins ?: skins)
		}

		// 6. The welded parts glued, no deformer left holding nothing, and no joint inside one mesh left as a
		// rotation of its own.
		model = model.copy(glues = model.glues + seams.glues)
		// The bone each mesh skinned after the journal would hang from holds it all the same.
		val held = drawableRoot.filterKeys { it in canvasSkinned }.mapTo(HashSet()) { (id, root) ->
			DeformerId(treeBones.getValue(root)[plan.homes.getValue(id)].deformerId)
		}
		val jointIds = if (onFolded == null) emptySet() else joints.filter { it.role !in legRoles }.mapTo(hashSetOf()) { it.deformerId }
        val rotations = if (onFolded == null) emptyList() else model.deformers.filterIsInstance<Deformer.Rotation>().filter { it.id.raw in jointIds }
		model = pruneEmptyBones(model, joints, held)
		model = RigBuildProfile.stage("skeleton: fold links") { foldLinkBones(model, joints, spec.sampling, held) }
        onFolded?.let { capture ->
            val surviving = model.deformers.mapTo(hashSetOf()) { it.id }
            capture(rotations.filterNot { it.id in surviving })
        }
		stance?.let { model = RigBuildProfile.stage("skeleton: lean") { withLean(model, joints, it) } }
		model = RigBuildProfile.stage("skeleton: arm swing") { withArmSwing(model, joints, standing) }
		model = withSkeletonGroup(model, bones, poses)
		return model.withDerivedRenderRoot()
	}

	/**
	 * Applies [spec] using first-class native [Bone]s and per-mesh [DeformInfluence] (`SKIN_DQS`)
	 * bindings instead of pre-baking corrective mesh keyforms and limb rotation deformers inside the
	 * modifier stack. Cubism export lowers native bones on demand in `:targets:cubism`.
	 */
	fun applyNative(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		meshCache: PreviewMeshCache? = null,
	): PuppetModel {
		if (!spec.enabled || !spec.attachment.available(base)) return base
		val bones = limbBones(spec)
		if (bones.isEmpty()) return base
		val joints = bones.filterNot { it.role.body }
		val parentOf = jointParents(spec)
		val drawnSpec = SkeletonFlex.bound(spec)
		val drawnById = drawnSpec.bones.associateBy { it.id }
		val drawnParentOf = parentOf.mapValues { (_, p) -> p?.let { drawnById.getValue(it.id) } }

		var model = base
		var canvas = restCanvas(model)

		val rootOf = skinRoots(joints, parentOf)
		val drawableRoot = LinkedHashMap<String, String>()
		for (bone in joints) for (id in bone.drawableIds) {
			val drawable = model.drawables.firstOrNull { it.id.raw == id } ?: continue
			if (drawable.mesh == null || drawable.id !in canvas) continue
			drawableRoot.putIfAbsent(id, rootOf.getValue(bone.id))
		}
		val treeBones = joints.groupBy { rootOf.getValue(it.id) }
		val drawnTrees = treeBones.mapValues { (_, tree) -> tree.map { drawnById.getValue(it.id) } }

		// 1. Refine joint bands so DQS skinning bends smoothly across joints.
		for ((id, root) in drawableRoot) {
			if (id in lockedTopology) continue
			val skinBones = skinBones(drawnTrees.getValue(root), drawnParentOf)
			val bands = skinBones.indices.filter { skinBones[it].parent >= 0 }.map { child ->
				val n = SkeletonWeights.bandNormal(skinBones, child)
				val c = skinBones[child]
				JointBand(c.headX, c.headY, n[0], n[1], c.blend)
			}
			val drawableId = DrawableId(id)
			val (refined, frameAfter) = RigBuildProfile.stage("skeleton: refine") {
				SkeletonMeshRefine.refine(model, drawableId, canvas.getValue(drawableId), bands, spec.sampling.jointMeshSegments)
			}
			model = refined
			canvas = canvas + (drawableId to frameAfter)
		}

		// 2. Body half warps stay as DEFM warps; limb bones hang under them to inherit torso perspective.
		val bends = LinkedHashMap<String, BodyBend>()
		model = addBodyWarps(model, bones.filter { it.role.body }, frame, bends, spec.sampling)
		model = addParameters(model, bones, emptySet())
		model = addNativeBones(model, joints, parentOf, spec, frame, bends.mapValues { it.value.id })

		// 3. Preset poses applied directly to native bones as blend shape bindings.
		val poses = SkeletonPoses.available(spec).filter { it.rig }
		val standing = stance ?: BodyStanceSource.of(spec, frame)
		model = addNativePoses(model, spec, joints, poses, bends, standing)

		// 4. Attach per-mesh independent DeformInfluence(Bone, SKIN_DQS) directly (zero corrective keyform baking).
		val restWorlds = buildTransformWorlds(model.deformers, model.bones, { id -> model.parameters.firstOrNull { it.id == id }?.default ?: 0f }, { id -> model.parameters.firstOrNull { it.id == id }?.default ?: 0f })
		val updatedDrawables = HashMap<DrawableId, Drawable>()
		val boneVertexGroups = ArrayList<io.github.psd2live.rig.model.VertexGroup>()
		for ((id, root) in drawableRoot) {
			if (id in canvasSkinned) continue
			val drawableId = DrawableId(id)
			val drawable = model.drawables.firstOrNull { it.id == drawableId } ?: continue
			val mesh = drawable.mesh ?: continue
			val tree = treeBones.getValue(root)
			val drawnTree = drawnTrees.getValue(root)
			val canvasPos = canvas.getValue(drawableId)
			val vertexSkins = SkeletonManualWeights.weights(canvasPos, mesh.indices, drawnTree, drawnParentOf, spec.manualWeights[id])
			val perBone = Array(tree.size) { FloatArray(mesh.vertexCount) }
			for (v in 0 until mesh.vertexCount) {
				val skin = vertexSkins[v]
				if (skin.rigid) {
					if (skin.from in perBone.indices) perBone[skin.from][v] = 1f
				} else {
					if (skin.from in perBone.indices) perBone[skin.from][v] += (1f - skin.weight)
					if (skin.to in perBone.indices) perBone[skin.to][v] += skin.weight
				}
			}
			val boneInfluences = ArrayList<DeformInfluence>()
			for (bi in tree.indices) {
				val w = perBone[bi]
				boneVertexGroups += io.github.psd2live.rig.model.VertexGroup(
					tree[bi].id,
					drawableId,
					io.github.psd2live.rig.model.VertexGroupKind.BONE,
					w.copyOf(),
				)
				if (w.all { it <= 1e-6f }) continue
				val boneId = BoneId(tree[bi].deformerId)
				boneInfluences += DeformInfluence(
					source = InfluenceSource.Bone(boneId),
					weights = w,
					blendMode = InfluenceBlendMode.SKIN_DQS,
					id = "infl:$id:bone:${boneId.raw}",
					order = bi,
				)
			}
			// Native bone skin transforms include the ancestor warp/body chain, so skinned meshes live at
			// canvas root (`parentDeformerId = null`) with rest positions in canvas space to avoid double-warping.
			val parentWorld = drawable.parentDeformerId?.let { restWorlds[it.raw] }
			val canvasGrid = if (parentWorld == null || drawable.geometryGrid == null) drawable.geometryGrid else {
				val baseLocal = mesh.positions
				val scratch = FloatArray(2)
				KeyformGrid(
					drawable.geometryGrid!!.axes,
					drawable.geometryGrid!!.cells.map { cell ->
						val d = cell.form.positionDeltas
						val out = FloatArray(canvasPos.size)
						for (v in 0 until mesh.vertexCount) {
							val vx = v * 2
							parentWorld.apply(baseLocal[vx] + d.getOrElse(vx) { 0f }, baseLocal[vx + 1] + d.getOrElse(vx + 1) { 0f }, scratch, 0)
							out[vx] = scratch[0] - canvasPos[vx]
							out[vx + 1] = scratch[1] - canvasPos[vx + 1]
						}
						KeyformCell(cell.coordinate, MeshDeltaForm(out))
					},
				)
			}
			val canvasBlendShapes = if (parentWorld == null || drawable.blendShapes.isEmpty()) drawable.blendShapes else {
				val baseLocal = mesh.positions
				val scratch = FloatArray(2)
				drawable.blendShapes.map { binding ->
					binding.copy(
						forms = binding.forms.map { form ->
							if (form == null || form.positionDeltas.isEmpty()) form else {
								val d = form.positionDeltas
								val out = FloatArray(canvasPos.size)
								for (v in 0 until mesh.vertexCount) {
									val vx = v * 2
									parentWorld.apply(
										baseLocal[vx] + d.getOrElse(vx) { 0f },
										baseLocal[vx + 1] + d.getOrElse(vx + 1) { 0f },
										scratch,
										0,
									)
									out[vx] = scratch[0] - canvasPos[vx]
									out[vx + 1] = scratch[1] - canvasPos[vx + 1]
								}
								MeshForm(
									positionDeltas = out,
									drawOrder = form.drawOrder,
									opacity = form.opacity,
									multiplyColor = form.multiplyColor,
									screenColor = form.screenColor,
								)
							}
						},
					)
				}
			}
			val nonSkeletonInfluences = drawable.influences.filterNot { it.source is InfluenceSource.Bone && it.id?.startsWith("infl:$id:bone:") == true }
			updatedDrawables[drawableId] = drawable.copy(
				parentDeformerId = null,
				mesh = DrawableMesh(canvasPos.copyOf(), mesh.uvs.copyOf(), mesh.indices.copyOf()),
				geometryGrid = canvasGrid,
				blendShapes = canvasBlendShapes,
				influences = nonSkeletonInfluences + boneInfluences,
			)
		}
		if (updatedDrawables.isNotEmpty()) {
			val vgKeys = boneVertexGroups.mapTo(HashSet()) { it.drawableId to it.name }
			model = model.copy(
				drawables = model.drawables.map { updatedDrawables[it.id] ?: it },
				vertexGroups = model.vertexGroups.filterNot { (it.drawableId to it.name) in vgKeys } + boneVertexGroups,
			)
		}
		model = withSkeletonGroup(model, bones, poses)
		return model.withDerivedRenderRoot()
	}

	private fun addNativeBones(
		base: PuppetModel,
		bones: List<SkeletonBone>,
		parentOf: Map<String, SkeletonBone?>,
		spec: SkeletonSpec,
		frame: Bounds,
		bends: Map<String, DeformerId>,
	): PuppetModel {
		val defaults = base.parameters.associate { it.id.raw to it.default }
		val restWorlds = buildIrDeformerWorlds(base.deformers.map(RigIrMapper::deformerToIr), { defaults[it] ?: 0f }, { defaults[it] ?: 0f })
		val partId = base.parts.firstOrNull { it.id.raw == "PartBody" }?.id
		val nativeBones = bones.map { bone ->
			val parentBone = parentOf[bone.id]
			val parentId = parentBone?.deformerId ?: attachDeformer(base, spec, bone, bends)?.raw
			val origin = if (parentBone != null) {
				val local = SkeletonIk.rotate(
					(bone.headX - parentBone.headX).toDouble(),
					(bone.headY - parentBone.headY).toDouble(),
					0.0, 0.0, -restOrientation(parentBone),
				)
				floatArrayOf(local[0].toFloat(), local[1].toFloat())
			} else if (parentId == null) {
				floatArrayOf(bone.headX, bone.headY)
			} else {
				LegacyBodyMotion.invertWorld(
					restWorlds.getValue(parentId), bone.headX, bone.headY,
					floatArrayOf((bone.headX - frame.left) / frame.width.coerceAtLeast(1f), (bone.headY - frame.top) / frame.height.coerceAtLeast(1f)),
				)
			}
			val paramId = ParameterId(bone.parameterId)
			val keys = floatArrayOf(bone.minAngle, 0f, bone.maxAngle).distinct().sorted().toFloatArray()
			val grid = KeyformGrid(
				listOf(KeyformAxis(paramId, keys)),
				keys.indices.map { i -> KeyformCell(intArrayOf(i), RotationPivotForm(origin[0], origin[1], keys[i] * bone.direction, 1f)) },
			)
			Bone(
				id = BoneId(bone.deformerId),
				name = bone.name,
				parent = parentId,
				partId = partId,
				restX = origin[0],
				restY = origin[1],
				restAngle = SkeletonIk.wrap(restOrientation(bone) - (parentBone?.let(::restOrientation) ?: 0.0)).toFloat(),
				length = bone.length,
				geometryGrid = grid,
			)
		}
		val boneIds = nativeBones.mapTo(HashSet()) { it.id }
		var model = base.copy(bones = base.bones.filterNot { it.id in boneIds } + nativeBones)
		val defaultById = model.parameters.associate { it.id to it.default }
		val rest = buildTransformWorlds(model.deformers, model.bones, { defaultById[it] ?: 0f }, { defaultById[it] ?: 0f })
		model = model.copy(bones = model.bones.map { b ->
			val bone = bones.firstOrNull { it.deformerId == b.id.raw } ?: return@map b
			if (parentOf[bone.id] != null) return@map b
			val world = rest[b.id.raw] as? RotationWorld ?: return@map b
			val drift = SkeletonIk.wrap(angleOf(world) - restOrientation(bone)).toFloat()
			val scale = scaleOf(world).takeIf { it > 1e-6f } ?: 1f
			val invScale = 1f / scale
			val grid = b.geometryGrid?.let { g ->
				KeyformGrid(g.axes, g.cells.map { c ->
					KeyformCell(c.coordinate, RotationPivotForm(c.form.originX, c.form.originY, c.form.angle, c.form.scale * invScale))
				})
			}
			b.copy(restAngle = b.restAngle - drift, geometryGrid = grid)
		})
		return model
	}

	private fun addNativePoses(
		base: PuppetModel,
		spec: SkeletonSpec,
		joints: List<SkeletonBone>,
		poses: List<SkeletonPose>,
		bends: Map<String, BodyBend>,
		standing: BodyStance,
	): PuppetModel {
		if (poses.isEmpty()) return base
		var model = base
		val existingParams = model.parameters.mapTo(HashSet()) { it.id }
		val newParams = ArrayList<Parameter>()
		for (pose in poses) {
			if (pose.id !in existingParams) {
				newParams += Parameter(pose.id, tr(pose.nameKey), pose.min, pose.max, 0f, kind = ParameterKind.BLEND_SHAPE)
			}
		}
		if (newParams.isNotEmpty()) model = model.copy(parameters = model.parameters + newParams)
		val defaults = model.parameters.associate { it.id to it.default }
		val jointByDeformer = joints.associateBy { it.deformerId }
		model = model.copy(bones = model.bones.map { bone ->
			val skelBone = jointByDeformer[bone.id.raw] ?: return@map bone
			val restForm = rotationFormAt(bone.geometryGrid) { defaults[it] ?: 0f }
				?: RotationPivotForm(bone.restX, bone.restY, 0f, 1f)
			val bindings = poses.mapNotNull { pose ->
				val keys = floatArrayOf(pose.min, 0f, pose.max).distinct().sorted().toFloatArray()
				val turns = FloatArray(keys.size) { i -> SkeletonPoses.turnsAt(spec, pose, keys[i])[skelBone.id] ?: 0f }
				if (turns.all { abs(it) < 1e-4f }) null
				else blendBinding(pose.id, keys) { i ->
					RotationForm(restForm.originX, restForm.originY, restForm.angle + turns[i] * skelBone.direction, restForm.scale,
						false, false, 1f, io.github.psd2live.rig.model.ColorRgb.MultiplyIdentity, io.github.psd2live.rig.model.ColorRgb.ScreenIdentity)
				}
			}
			if (bindings.isEmpty()) bone else bone.copy(blendShapes = bone.blendShapes + bindings)
		})
		return model
	}

	/**
	 * The arm and head bones [model] has no rotation for any more - folded into the keyforms of the meshes they
	 * bend, as [pruneEmptyBones] and [foldLinkBones] leave them - rebuilt as the rotations [apply] first gave
	 * them, parents first. Never part of the rig: the runtime's advanced mode turns them to skin those meshes
	 * along their arcs instead of the keyforms' chords. Legs bend in their stance warps and are left out.
	 */
	fun virtualBones(model: PuppetModel, spec: SkeletonSpec, frame: Bounds): List<Deformer.Rotation> {
		if (!spec.enabled || !spec.attachment.available(model)) return emptyList()
		val bones = limbBones(spec)
		val present = model.deformers.mapTo(HashSet()) { it.id }
		val missing = bones.filter { !it.role.body && it.role !in legRoles && DeformerId(it.deformerId) !in present }
		if (missing.isEmpty()) return emptyList()
		val parentOf = jointParents(spec)
		// Parents first, so each one's frame exists by the time its children's are measured.
		val ordered = ArrayList<SkeletonBone>()
		fun visit(bone: SkeletonBone) {
			if (bone in ordered) return
			parentOf[bone.id]?.takeIf { it in missing }?.let(::visit)
			ordered += bone
		}
		missing.forEach(::visit)
		val bends = if (torsoWarpId in present) bones.filter { it.role.body }.associate { it.id to torsoWarpId } else emptyMap()
		val ids = ordered.mapTo(HashSet()) { DeformerId(it.deformerId) }
		return addRotations(model, ordered, parentOf, spec, frame, bends, emptySet()).deformers
			.filter { it.id in ids }.filterIsInstance<Deformer.Rotation>()
			.sortedBy { d -> ordered.indexOfFirst { it.deformerId == d.id.raw } }
	}

	/**
	 * The bone parameters that may become blend shapes at all: none on a runtime without blend shapes on
	 * rotation deformers, and none the physics reads or writes (the tails and the wings, see
	 * [PhysicsGenerator]).
	 */
	private fun blendCandidates(model: PuppetModel, joints: List<SkeletonBone>): Set<String> =
		if (!model.runtimeTarget.supports(RuntimeFeature.ExtendedBlendShapes)) emptySet()
		else joints.filter { it.role != BoneRole.TAIL && it.role != BoneRole.WING && !it.flex }.mapTo(HashSet()) { it.parameterId }

	/** Where each skinned mesh hangs, by its bone's index in its tree, and the bone parameters that are blend shapes. */
	private class BlendPlan(val homes: Map<String, Int>, val blend: Set<ParameterId>)

	/**
	 * Which of the [candidates] become blend shapes.
	 *
	 * A keyform grid holds a form for every combination of its axes, so a mesh bent at two joints carries
	 * the product of both bones' keys. Where no vertex moves with more than one of them the bends simply
	 * add, and blend shapes - which add - need only the sum of the keys. A parameter becomes a blend shape
	 * when that holds everywhere it acts: in every mesh, and in every rotation its bone folds into as a link
	 * (two links in a row carry a pivot round both turns at once). A parameter has one kind for the whole
	 * model, so one use that multiplies it with another keeps it a keyform axis everywhere.
	 */
	private fun planBlend(
		model: PuppetModel,
		canvas: Map<DrawableId, FloatArray>,
		drawableRoot: Map<String, String>,
		treeBones: Map<String, List<SkeletonBone>>,
		parentOf: Map<String, SkeletonBone?>,
		candidates: Set<String>,
		manualWeights: Map<String, SkeletonWeightMap>,
		canvasSkinned: Set<String> = emptySet(),
	): BlendPlan {
		val homes = HashMap<String, Int>()
		val coupled = HashSet<String>()
		for ((id, root) in drawableRoot) {
			val tree = treeBones.getValue(root)
			val skinBones = skinBones(tree, parentOf)
			val drawableId = DrawableId(id)
			val frame = canvas.getValue(drawableId)
			val triangles = model.drawables.first { it.id == drawableId }.mesh!!.indices
			val skins = SkeletonManualWeights.weights(frame, triangles, tree, parentOf, manualWeights[id])
			val home = homeBone(skins, skinBones, frame, triangles) { tree[it].parameterId in candidates }
			homes[id] = home
			// A mesh skinned in canvas space hangs from no bone: every bone up its limb moves it.
			for (moving in if (id in canvasSkinned) canvasDependencies(skins, skinBones) else dependencies(skins, skinBones, home)) {
				val parameters = moving.mapTo(HashSet()) { tree[it].parameterId }
				if (parameters.size > 1) coupled += parameters
			}
		}
		// A link holds no mesh but carries meshes below it, and folds into its children (see [foldLinkBones]).
		val homeIds = drawableRoot.mapTo(HashSet()) { (id, root) -> treeBones.getValue(root)[homes.getValue(id)].id }
		val bones = treeBones.values.flatten()
		val children = bones.groupBy { parentOf[it.id]?.id }
		fun holds(bone: SkeletonBone): Boolean = bone.id in homeIds || children[bone.id].orEmpty().any(::holds)
		fun isLink(bone: SkeletonBone) = parentOf[bone.id] != null && bone.id !in homeIds && holds(bone)
		for (bone in bones) {
			val parent = parentOf[bone.id] ?: continue
			if (isLink(bone) && isLink(parent)) {
				coupled += bone.parameterId
				coupled += parent.parameterId
			}
		}
		return BlendPlan(homes, (candidates - coupled).mapTo(HashSet(), ::ParameterId))
	}

	/**
	 * Every limb rotation hung straight from the body warps, growing and shrinking with the body's lean and
	 * proportions (see [BodyStance.limbScale]): a warp passes a rotation its pivot and its turn but never its
	 * scale, so an arm would otherwise stay its size while the chest it hangs from comes toward the viewer.
	 * The lean warp's axes join its own, keyed as the lean warp keys them.
	 */
	private fun withLean(model: PuppetModel, bones: List<SkeletonBone>, stance: BodyStance): PuppetModel {
		val axes = (model.deformers.firstOrNull { it.id == DeformerId(BodyStance.leanWarpId) } as? Deformer.Warp)?.geometryGrid?.axes
			?.takeIf { it.size == 2 && it[0].parameterId == StandardParameters.BODY_LEAN } ?: return model
		val hosts = setOf(torsoWarpId, breathId, DeformerId(BodyStance.leanWarpId), bodyId)
		val combos = axes[0].keys.indices.flatMap { a -> axes[1].keys.indices.map { b -> intArrayOf(a, b) } }
		val byDeformer = bones.associateBy { it.deformerId }
		return model.copy(deformers = model.deformers.map { deformer ->
			if (deformer !is Deformer.Rotation || deformer.parent !in hosts) return@map deformer
			val bone = byDeformer[deformer.id.raw] ?: return@map deformer
			val grid = deformer.geometryGrid ?: return@map deformer
			if (grid.axes.any { axis -> axes.any { it.parameterId == axis.parameterId } }) return@map deformer
			val scales = combos.map { c -> stance.limbScale(bone.headY.toDouble(), axes[0].keys[c[0]], axes[1].keys[c[1]]).toFloat() }
			if (scales.all { abs(it - 1f) < 5e-3f }) return@map deformer
			deformer.copy(geometryGrid = KeyformGrid(grid.axes + axes, grid.cells.flatMap { cell ->
				combos.indices.map { n -> KeyformCell(cell.coordinate + combos[n], cell.form.let { RotationPivotForm(it.originX, it.originY, it.angle, it.scale * scales[n]) }) }
			}))
		})
	}

	/**
	 * Every upper arm hung straight from the body warps keyed on Body X, so the arm swings about its shoulder
	 * as [BodyStance.armSwing] has it rather than turning with the torso: a rotation takes from the warp it
	 * hangs on the warp's turn at its pivot, which goes the way the body turns and would carry the hand
	 * further out. Each key takes that turn back out and adds the swing.
	 */
	private fun withArmSwing(model: PuppetModel, bones: List<SkeletonBone>, stance: BodyStance): PuppetModel {
		if (model.parameters.none { it.id == StandardParameters.BODY_X }) return model
		val keys = floatArrayOf(-10f, 0f, 10f)
		val hosts = setOf(torsoWarpId, breathId, DeformerId(BodyStance.leanWarpId), bodyId)
		val byDeformer = bones.filter { it.role == BoneRole.UPPER_ARM }.associateBy { it.deformerId }
		var result = model
		for (deformer in model.deformers) {
			if (deformer !is Deformer.Rotation || deformer.parent !in hosts) continue
			byDeformer[deformer.id.raw] ?: continue
			val grid = deformer.geometryGrid ?: continue
			if (grid.axes.any { it.parameterId == StandardParameters.BODY_X }) continue
			fun turned(by: Float) = result.copy(deformers = result.deformers.map { d ->
				if (d.id != deformer.id) d else deformer.copy(geometryGrid = KeyformGrid(grid.axes, grid.cells.map { cell ->
					KeyformCell(cell.coordinate, cell.form.let { RotationPivotForm(it.originX, it.originY, it.angle + by, it.scale) })
				}))
			})
			fun angle(m: PuppetModel, x: Float) = angleOf(worlds(m, mapOf(StandardParameters.BODY_X to x), setOf(deformer.id)).getValue(deformer.id))
			val rest = angle(result, 0f)
			// How the key's angle reads in the world: a rotation's handle turns clockwise on the canvas.
			val sense = SkeletonIk.wrap((angle(turned(1f), 0f) - rest).toDouble()).toFloat()
			if (abs(sense) < 0.5f) continue
			val offsets = keys.map { x ->
				if (x == 0f) 0f else {
					val inherited = SkeletonIk.wrap((angle(result, x) - rest).toDouble()).toFloat()
					(stance.armSwing(x).toFloat() - inherited) / sense
				}
			}
			if (offsets.all { abs(it) < 1e-3f }) continue
			val swung = deformer.copy(geometryGrid = KeyformGrid(grid.axes + KeyformAxis(StandardParameters.BODY_X, keys), grid.cells.flatMap { cell ->
				keys.indices.map { k ->
					KeyformCell(cell.coordinate + k, cell.form.let { RotationPivotForm(it.originX, it.originY, it.angle + offsets[k], it.scale) })
				}
			}))
			result = result.copy(deformers = result.deformers.map { if (it.id == deformer.id) swung else it })
		}
		return result
	}

	/**
	 * The bone and pose parameters gathered into one folder of the parameter tree, after the folders
	 * already there. A model with no tree lists every parameter flat and is left so.
	 */
	private fun withSkeletonGroup(model: PuppetModel, bones: List<SkeletonBone>, poses: List<SkeletonPose>): PuppetModel {
		if (model.parameterTree.isEmpty()) return model
		val present = model.parameters.mapTo(HashSet()) { it.id }
		val ids = (bones.map { ParameterId(it.parameterId) } + poses.map { it.id }).distinct().filter { it in present }
		if (ids.isEmpty()) return model
		val skeletonIds = ids.toSet()
		fun without(nodes: List<ParameterNode>): List<ParameterNode> = nodes.mapNotNull { node ->
			when (node) {
				is ParameterNode.Param -> node.takeIf { it.id !in skeletonIds }
				is ParameterNode.Group -> if (node.id == skeletonGroupId) null else node.copy(children = without(node.children))
			}
		}
		val group = ParameterNode.Group(skeletonGroupId, tr("model.group.skeleton"), true, ids.map { ParameterNode.Param(it) })
		return model.copy(parameterTree = without(model.parameterTree) + group)
	}

	/** Every drawable's rest vertices in canvas pixels (y down), before glue. */
	internal fun restCanvas(model: PuppetModel): Map<DrawableId, FloatArray> =
		RigDeformationEvaluator().evaluate(model.copy(glues = emptyList()), emptyMap()).worldPositions
			.mapValues { (_, world) -> FloatArray(world.size) { if (it % 2 == 1) -world[it] else world[it] } }

	/**
	 * Every mesh's rest vertices once its limb's straightened chains rest straight: each vertex a chain binds placed on
	 * the chain's rest curve at its drawn arc length and offset ([SkeletonFlex]), blended with where its rigid parent
	 * leaves it at a chain's root. Meshes on trees with no drawn bend keep [drawn] as it is.
	 */
	private fun straightened(
		model: PuppetModel,
		drawn: Map<DrawableId, FloatArray>,
		drawableRoot: Map<String, String>,
		treeBones: Map<String, List<SkeletonBone>>,
		drawnTrees: Map<String, List<SkeletonBone>>,
		parentOf: Map<String, SkeletonBone?>,
		drawnParentOf: Map<String, SkeletonBone?>,
		manualWeights: Map<String, SkeletonWeightMap>,
	): Map<DrawableId, FloatArray> {
		if (treeBones.values.none { tree -> tree.any { it.flex && it.drawnBend != 0f } }) return drawn
		val out = HashMap(drawn)
		for ((id, root) in drawableRoot) {
			val tree = treeBones.getValue(root)
			if (tree.none { it.flex && it.drawnBend != 0f }) continue
			val drawableId = DrawableId(id)
			val frame = drawn.getValue(drawableId)
			val triangles = model.drawables.first { it.id == drawableId }.mesh!!.indices
			val (skins, flex) = SkeletonManualWeights.weightsAndFlex(frame, triangles, drawnTrees.getValue(root), drawnParentOf, manualWeights[id])
			flex ?: continue
			val rest = frame.copyOf()
			flex.placed(skinBones(tree, parentOf), rest)
			for (v in skins.indices) {
				val skin = skins[v]
				if (skin.rigid || !flex.bound(v) || flex.chains.flex[skin.from]) continue
				// Blending out of a rigid parent, which stays where it was drawn.
				for (axis in 0..1) rest[v * 2 + axis] = frame[v * 2 + axis] + (rest[v * 2 + axis] - frame[v * 2 + axis]) * skin.weight
			}
			out[drawableId] = rest
		}
		return out
	}

	/** [tree] as the skinning sees it, parents indexed within the tree. */
	internal fun skinBones(tree: List<SkeletonBone>, parentOf: Map<String, SkeletonBone?>): List<SkinBone> {
		val index = tree.withIndex().associate { it.value.id to it.index }
		return tree.map { bone ->
			val parent = parentOf[bone.id]
			SkinBone(
				parent = parent?.let { index[it.id] } ?: -1,
				headX = bone.headX.toDouble(),
				headY = bone.headY.toDouble(),
				tailX = bone.tailX.toDouble(),
				tailY = bone.tailY.toDouble(),
				blend = when {
					parent == null || parent.id !in index -> 0.0
					// A flexible joint bends across half of each bone it joins.
					bone.flex && parent.flex -> SkeletonFlex.rampHalf(bone, parent)
					else -> SkeletonWeights.blendHalfWidth(bone, parent.length)
				},
			)
		}
	}

	// ---------------------------------------------------------------------------------------------------
	// Body warps

	/**
	 * How the body halves bend: an identity lattice over its host's space in which each half turns every
	 * point past the waist about the bone's head - the joint of the two halves - fading in across
	 * [waistBand] on either side of it. Past the band the turn is rigid, so a shoulder or a hip joint turns
	 * exactly with its half, and inside it the torso bends instead of creasing.
	 *
	 * The lattice is fine because nothing below resamples it: a warp under a warp only moves the child's
	 * control points, so each bend warp is the last warp above the meshes and limbs it carries.
	 */
	internal class BodyBend(val id: DeformerId, hostRest: DeformerWorld, val bones: List<SkeletonBone>, frame: Bounds) {
		private val host = hostRest
		private val bands = DoubleArray(bones.size) { waistBand(bones[it]).toDouble() }
		val columns = BODY_WARP_COLUMNS

		/** A row every half width of the narrowest band, so each bend spans two rows. */
		val rows = ceil(frame.height / bands.min()).toInt().coerceIn(6, 16)

		private val local = FloatArray((rows + 1) * (columns + 1) * 2).also { points ->
			var i = 0
			for (row in 0..rows) for (column in 0..columns) {
				points[i++] = column.toFloat() / columns
				points[i++] = row.toFloat() / rows
			}
		}
		private val canvas = FloatArray(local.size).also { for (i in local.indices step 2) hostRest.apply(local[i], local[i + 1], it, i) }

		/** How much of the turn of bone [index] canvas point ([x], [y]) takes: none short of its band, all past it. */
		fun weight(index: Int, x: Double, y: Double): Double {
			val bone = bones[index]
			val length = bone.length.toDouble().coerceAtLeast(1e-6)
			val along = ((x - bone.headX) * (bone.tailX - bone.headX) + (y - bone.headY) * (bone.tailY - bone.headY)) / length
			val t = ((along + bands[index]) / (2.0 * bands[index])).coerceIn(0.0, 1.0)
			return t * t * (3.0 - 2.0 * t)
		}

		/** The lattice in the host's space with each of [bones] turned by [degrees] (the rig's convention). */
		fun lattice(degrees: DoubleArray): FloatArray {
			if (degrees.all { it == 0.0 }) return local.copyOf()
			val out = FloatArray(local.size)
			for (i in local.indices step 2) {
				val x = canvas[i].toDouble()
				val y = canvas[i + 1].toDouble()
				var p = doubleArrayOf(x, y)
				for (b in bones.indices) {
					if (degrees[b] == 0.0) continue
					p = SkeletonIk.rotate(p[0], p[1], bones[b].headX.toDouble(), bones[b].headY.toDouble(), degrees[b] * weight(b, x, y))
				}
				val back = inverse(host, p[0].toFloat(), p[1].toFloat(), floatArrayOf(local[i], local[i + 1]))
				out[i] = back[0]
				out[i + 1] = back[1]
			}
			return out
		}

		/** Every bone's own parameter as an axis, keyed densely enough that the turn stays on its arc. */
		fun grid(sampling: SkeletonSampling = SkeletonSampling()): KeyformGrid<WarpLatticeForm> {
			val axes = bones.map { KeyformAxis(ParameterId(it.parameterId), angleKeys(it.minAngle to it.maxAngle, sampling.minimumStepDegrees.toDouble())) }
			return KeyformGrid(axes, cartesian(axes).map { coordinate ->
				KeyformCell(coordinate, WarpLatticeForm(lattice(DoubleArray(bones.size) { b ->
					axes[b].keys[coordinate[b]] * bones[b].direction.toDouble()
				})))
			})
		}
	}

	/**
	 * Splices the body halves' bend into the body chain.
	 *
	 * The torso bend goes under the breath warp (the body warp when there is none) and takes over all its
	 * children: the torso and the clothes, the arms, the wings, the tail and the head. It turns with both
	 * halves, so a skirt and a tail follow the hips and a coat bends at the waist. The legs are not among
	 * them: they stand in the legs warp, so neither the breath nor a turn of the hips lifts the feet.
	 *
	 * Being the identity in its host's space at rest, a bend warp moves nothing it takes over and changes
	 * none of its coordinates. [bends] receives the warp each body bone is read from.
	 */
	private fun addBodyWarps(base: PuppetModel, bodies: List<SkeletonBone>, frame: Bounds, bends: MutableMap<String, BodyBend>, sampling: SkeletonSampling): PuppetModel {
		if (bodies.isEmpty()) return base
		val halves = bodies.sortedBy { if (it.role == BoneRole.UPPER_BODY) 0 else 1 }
		val torsoHost = if (base.deformers.any { it.id == breathId }) breathId else bodyId
		return splice(base, torsoWarpId, tr("model.deformer.skeletonTorso"), torsoHost, halves, frame, adoptDeformers = true, bends, sampling)
	}

	/**
	 * Adds the bend warp [id] of [bones] under [host], taking over the host's meshes - the limb meshes the
	 * rig builder leaves on the body warp, bound to a bone or not - and its deformers when [adoptDeformers].
	 */
	private fun splice(
		model: PuppetModel,
		id: DeformerId,
		name: String,
		host: DeformerId,
		bones: List<SkeletonBone>,
		frame: Bounds,
		adoptDeformers: Boolean,
		bends: MutableMap<String, BodyBend>,
		sampling: SkeletonSampling,
	): PuppetModel {
		val hostRest = worlds(model, emptyMap(), setOf(host))[host] ?: return model
		val bend = BodyBend(id, hostRest, bones, frame)
		val partId = model.parts.firstOrNull { it.id.raw == "PartBody" }?.id
		val warp = Deformer.Warp(id, name, host, partId, bend.rows, bend.columns, true, bend.grid(sampling))
		val deformers = if (!adoptDeformers) model.deformers else model.deformers.map { deformer ->
			when {
				deformer.parent != host -> deformer
				deformer is Deformer.Warp -> deformer.copy(parent = id)
				deformer is Deformer.Rotation -> deformer.copy(parent = id)
				else -> deformer
			}
		}
		val at = deformers.indexOfFirst { it.id == host } + 1
		for (bone in bones) bends[bone.id] = bend
		return model.copy(
			deformers = deformers.subList(0, at) + warp + deformers.subList(at, deformers.size),
			drawables = model.drawables.map { if (it.parentDeformerId == host) it.copy(parentDeformerId = id) else it },
		)
	}

	/**
	 * The deformer [bone] turns: a limb bone's own rotation, or the bend warp a body half is read from. A
	 * leg bone with no rotation of its own - legs drawn on one layer - is read from the legs warp they bend in.
	 */
	fun deformerOf(model: PuppetModel, bone: SkeletonBone): DeformerId = when {
		bone.role in legRoles && model.deformers.none { it.id.raw == bone.deformerId } &&
			model.deformers.any { it.id == DeformerId(BodyStance.legsWarpId) } -> DeformerId(BodyStance.legsWarpId)
		!bone.role.body -> DeformerId(bone.deformerId)
		else -> torsoWarpId
	}

	internal val legRoles = setOf(BoneRole.THIGH, BoneRole.SHIN, BoneRole.FOOT)

	// ---------------------------------------------------------------------------------------------------
	// Rotation deformers


	private fun addRotations(
		base: PuppetModel,
		bones: List<SkeletonBone>,
		parentOf: Map<String, SkeletonBone?>,
		spec: SkeletonSpec,
		frame: Bounds,
		bends: Map<String, DeformerId>,
		blend: Set<ParameterId>,
	): PuppetModel {
		val defaults = base.parameters.associate { it.id.raw to it.default }
		val restWorlds = buildIrDeformerWorlds(base.deformers.map(RigIrMapper::deformerToIr), { defaults[it] ?: 0f }, { defaults[it] ?: 0f })
		val partId = base.parts.firstOrNull { it.id.raw == "PartBody" }?.id
		val rotations = bones.map { bone ->
			val parentBone = parentOf[bone.id]
			val parentId = parentBone?.let { DeformerId(it.deformerId) } ?: attachDeformer(base, spec, bone, bends)
			// A bone's local frame has its up axis (-y) along the bone, so its children sit in the parent's
			// frame turned by the parent's own orientation.
			val origin = if (parentBone != null) {
				val local = SkeletonIk.rotate((bone.headX - parentBone.headX).toDouble(), (bone.headY - parentBone.headY).toDouble(),
					0.0, 0.0, -restOrientation(parentBone))
				floatArrayOf(local[0].toFloat(), local[1].toFloat())
			} else if (parentId == null) {
				floatArrayOf(bone.headX, bone.headY)
			} else {
				LegacyBodyMotion.invertWorld(
					restWorlds.getValue(parentId.raw), bone.headX, bone.headY,
					floatArrayOf((bone.headX - frame.left) / frame.width.coerceAtLeast(1f), (bone.headY - frame.top) / frame.height.coerceAtLeast(1f)),
				)
			}
			Deformer.Rotation(
				id = DeformerId(bone.deformerId),
				name = bone.name,
				parent = parentId,
				partId = partId,
				baseAngle = SkeletonIk.wrap(restOrientation(bone) - (parentBone?.let(::restOrientation) ?: 0.0)).toFloat(),
				geometryGrid = null,
				handleLength = bone.length,
			).withOwnAngle(bone, origin[0], origin[1], 1f, blend)
		}
		var model = base.copy(deformers = base.deformers + rotations)
		// A warp can carry a slight turn or scale at rest; take it out of the base angle and the scale so
		// each bone rests exactly along the segment it was drawn as, with pixel-sized children.
		val rest = worlds(model, emptyMap())
		model = model.copy(deformers = model.deformers.map { deformer ->
			val bone = bones.firstOrNull { it.deformerId == deformer.id.raw } ?: return@map deformer
			if (parentOf[bone.id] != null || deformer !is Deformer.Rotation) return@map deformer
			val world = rest[deformer.id] as? RotationWorld ?: return@map deformer
			val drift = SkeletonIk.wrap((angleOf(world) - restOrientation(bone))).toFloat()
			val scale = scaleOf(world).takeIf { it > 1e-6f } ?: 1f
			val form = deformer.geometryGrid!!.cells.first().form
			deformer.copy(baseAngle = deformer.baseAngle - drift).withOwnAngle(bone, form.originX, form.originY, 1f / scale, blend)
		})
		return model
	}

	/** Direction of [bone] from head to tail in degrees, in the rig's convention (+x is 0, turning toward +y). */
	internal fun restHeading(bone: SkeletonBone): Double =
		SkeletonIk.heading((bone.tailX - bone.headX).toDouble(), (bone.tailY - bone.headY).toDouble())

	/**
	 * The rotation that points a deformer along [bone]. A Cubism rotation deformer's handle points up
	 * (local -y) at angle 0 and turns clockwise, so a bone pointing up rests at 0 and one pointing down
	 * at 180.
	 */
	internal fun restOrientation(bone: SkeletonBone): Double = SkeletonIk.wrap(restHeading(bone) + 90.0)

	/**
	 * The bone's own axis: the angle it turns from its rest heading. Keys at the limits and at rest are
	 * enough - a rotation deformer interpolates the angle itself, so every value between is exact. A bone
	 * in [blend] keeps one rest form and turns by a blend shape over the same keys, which interpolates the
	 * angle just as exactly.
	 */
	private fun Deformer.Rotation.withOwnAngle(
		bone: SkeletonBone,
		originX: Float,
		originY: Float,
		scale: Float,
		blend: Set<ParameterId>,
	): Deformer.Rotation {
		val id = ParameterId(bone.parameterId)
		val keys = floatArrayOf(bone.minAngle, 0f, bone.maxAngle).distinct().sorted().toFloatArray()
		if (id !in blend) {
			return copy(geometryGrid = KeyformGrid(listOf(KeyformAxis(id, keys)), keys.indices.map { i ->
				KeyformCell(intArrayOf(i), RotationPivotForm(originX, originY, keys[i] * bone.direction, scale))
			}))
		}
		val turn = blendBinding(id, keys) { i ->
			RotationForm(originX, originY, keys[i] * bone.direction, scale, false, false, opacity, multiplyColor, screenColor)
		}
		return copy(
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(originX, originY, 0f, scale)))),
			blendShapes = blendShapes.filterNot { it.parameterId == id } + turn,
		)
	}

	private fun addParameters(model: PuppetModel, bones: List<SkeletonBone>, blend: Set<ParameterId>): PuppetModel {
		var parameters = model.parameters
		for (bone in bones) {
			val id = ParameterId(bone.parameterId)
			val kind = if (id in blend) ParameterKind.BLEND_SHAPE else ParameterKind.NORMAL
			val existing = parameters.firstOrNull { it.id == id }
			parameters = if (existing == null) {
				parameters + Parameter(id, bone.name, bone.minAngle, bone.maxAngle, 0f, kind = kind)
			} else {
				parameters.map { if (it.id == id) it.copy(min = minOf(it.min, bone.minAngle), max = maxOf(it.max, bone.maxAngle), kind = kind) else it }
			}
		}
		return model.copy(parameters = parameters)
	}

	// ---------------------------------------------------------------------------------------------------
	// Leg poses

	/** A leg the poses can drive: a thigh and its shin, and the foot below them when there is one. */
	internal class Leg(val thigh: SkeletonBone, val shin: SkeletonBone, val foot: SkeletonBone?) {
		val ankleX: Double get() = shin.tailX.toDouble()
		val ankleY: Double get() = shin.tailY.toDouble()
		val reach: Double get() = (thigh.length + shin.length).toDouble()
	}

	/**
	 * The legs of [spec]: a thigh hanging from the body with a shin below it. A leg needs no mesh of its
	 * own - legs drawn on one layer bend in the legs warp by these joints (see [BodyStance]) - so every
	 * such chain stands.
	 */
	internal fun legs(spec: SkeletonSpec): List<Leg> {
		val bones = limbBones(spec)
		val ids = bones.mapTo(HashSet()) { it.id }
		val parentOf = bones.associate { it.id to limbParent(spec, it, ids) }
		return bones.filter { it.role == BoneRole.THIGH && parentOf[it.id]?.role?.body != false }.mapNotNull { thigh ->
			val shin = bones.firstOrNull { it.role == BoneRole.SHIN && parentOf[it.id]?.id == thigh.id } ?: return@mapNotNull null
			val foot = bones.firstOrNull { it.role == BoneRole.FOOT && parentOf[it.id]?.id == shin.id }
			Leg(thigh, shin, foot)
		}
	}

	/** Where the legs' knees give: away from the midpoint between the hips. */
	internal fun legCenter(legs: List<Leg>): Double = legs.map { it.thigh.headX.toDouble() }.average()

	/**
	 * How far the thigh and the shin of [leg] turn from rest, in world degrees, so that its ankle stays
	 * where it was drawn while its hip sits at ([hipX], [hipY]). Two-bone IK with the knee on the side
	 * away from [centerX], or toward it when [inward].
	 */
	internal fun legTurns(leg: Leg, hipX: Double, hipY: Double, centerX: Double, inward: Boolean = false): Pair<Double, Double> {
		val kneeX = leg.shin.headX.toDouble()
		val kneeY = leg.shin.headY.toDouble()
		val l1 = hypot(kneeX - leg.thigh.headX, kneeY - leg.thigh.headY)
		val l2 = hypot(leg.ankleX - kneeX, leg.ankleY - kneeY)
		val outward = (if (leg.thigh.headX < centerX) -1.0 else 1.0) * (if (inward) -1.0 else 1.0)
		val knee = listOf(1.0, -1.0)
			.map { SkeletonIk.twoBone(hipX, hipY, l1, l2, leg.ankleX, leg.ankleY, it) }
			.maxBy { it[0] * outward }
		val thighTurn = SkeletonIk.wrap(
			SkeletonIk.heading(knee[0] - hipX, knee[1] - hipY) - SkeletonIk.heading(kneeX - leg.thigh.headX, kneeY - leg.thigh.headY),
		)
		val shinTurn = SkeletonIk.wrap(
			SkeletonIk.heading(leg.ankleX - knee[0], leg.ankleY - knee[1]) - SkeletonIk.heading(leg.ankleX - kneeX, leg.ankleY - kneeY),
		)
		return thighTurn to shinTurn
	}


	/** A blend binding of [parameterId] over [keys], which hold 0, with [form] at every key but the neutral one. */
	internal fun <T : Any> blendBinding(parameterId: ParameterId, keys: FloatArray, form: (Int) -> T): BlendShapeBinding<T> {
		val neutral = keys.indexOfFirst { it == 0f }
		return BlendShapeBinding(parameterId, keys, neutral, keys.indices.map { if (it == neutral) null else form(it) })
	}


	/** Hips lowered at a full crouch, in leg lengths. */
	private const val CROUCH_DROP = 0.1

	/** The stance of a leg pose at [key]: how far the hips move and how the knees give. */
	internal fun stancePose(pose: SkeletonPose, key: Float, stance: BodyStance): BodyStance.Pose {
		val k = key.toDouble()
		return when (pose) {
			SkeletonPoses.weight -> stance.weightPose(key)
			// Knees that meet in the middle need less drop than a crouch to read.
			SkeletonPoses.kneesIn -> BodyStance.Pose(drop = 0.05 * k, kneeIn = 40.0 * k)
			SkeletonPoses.hop -> BodyStance.Pose(lift = 0.18 * k)
			// A crouch bends the knees toward the viewer and a little apart.
			else -> BodyStance.Pose(drop = CROUCH_DROP * k, kneeIn = -8.0 * k)
		}
	}

	/**
	 * One leg joint under the leg poses: its turn relative to its parent, in world degrees, at every key
	 * of each of [SkeletonPoses.legPoses], each solved with the others at rest.
	 */
	internal class LegJointPose(val turns: Map<SkeletonPose, FloatArray>, val scales: Map<SkeletonPose, FloatArray> = emptyMap()) {
		/** The turn at the pose values [value], weighed between keys the way the evaluator weighs blend shapes. */
		fun turnAt(value: (SkeletonPose) -> Float): Float =
			turns.entries.sumOf { (pose, keys) -> at(pose, keys, value(pose)).toDouble() }.toFloat()

		fun scaleAt(value: (SkeletonPose) -> Float): Float =
			scales.entries.fold(1f) { scale, (pose, keys) -> scale * at(pose, keys, value(pose)) }

		private fun at(pose: SkeletonPose, turns: FloatArray, value: Float): Float =
			SkeletonPoses.bracket(pose, value).sumOf { (key, t) -> (turns[pose.keys.indexOfFirst { it == key }] * t).toDouble() }.toFloat()
	}

	/**
	 * Every leg joint of [legs] under the leg poses of [model], whose body warp already carries the hip
	 * motion. The IK is read against the body the evaluator actually builds, so the pivots it starts
	 * from are the ones the runtime will use. A thigh's turn is only right before the thighs carry their
	 * own pose shapes; the joints below it read the same either way.
	 */
	/** How far [reach] stretches a bone of [length]; a zero-length bone keeps scale 1 instead of dividing by it. */
	private fun scaleTo(reach: Double, length: Double): Float =
		if (length < 1e-4) 1f else (reach / length).toFloat().takeIf(Float::isFinite) ?: 1f

	private fun finiteRatio(numerator: Float, denominator: Float): Float =
		if (denominator < 1e-4f) 1f else (numerator / denominator).takeIf(Float::isFinite) ?: 1f

	internal fun solveLegPoses(model: PuppetModel, legs: List<Leg>, stance: BodyStance? = null): Map<String, LegJointPose> {
		if (legs.isEmpty()) return emptyMap()
		val centerX = legCenter(legs)
		val rest = worlds(model, emptyMap())
		val weightScales = legs.flatMap { listOfNotNull(it.thigh.id, it.shin.id, it.foot?.id) }
			.associateWith { FloatArray(SkeletonPoses.weight.keys.size) { 1f } }
		fun turns(pose: SkeletonPose): List<Map<String, Float>> = pose.keys.map { key ->
			if (key == 0f || pose.airborne) return@map emptyMap()
			val posed = worlds(model, mapOf(pose.id to key))
			buildMap {
				for (leg in legs) {
					val thighId = DeformerId(leg.thigh.deformerId)
					val thigh = posed[thighId] as? RotationWorld ?: continue
					val hip = FloatArray(2).also { thigh.apply(0f, 0f, it, 0) }
					val inherited = SkeletonIk.wrap((angleOf(thigh) - angleOf(rest.getValue(thighId))).toDouble())
					val (thighTurn, shinTurn) = if (pose == SkeletonPoses.weight) {
						// Weight transfer bends toward the viewer, not sideways. Read the projected
						// joints from the stance warp and foreshorten each segment to reach them.
						val restWarp = rest[DeformerId(BodyStance.legsWarpId)]
						val posedWarp = posed[DeformerId(BodyStance.legsWarpId)]
						val fallback = stance?.Solved(stance.weightPose(key))
						fun project(x: Float, y: Float): DoubleArray {
							if (restWarp == null || posedWarp == null) return fallback?.legPoint(x.toDouble(), y.toDouble()) ?: doubleArrayOf(x.toDouble(), y.toDouble())
							val local = inverse(restWarp, x, y)
							val point = FloatArray(2).also { posedWarp.apply(local[0], local[1], it, 0) }
							return doubleArrayOf(point[0].toDouble(), point[1].toDouble())
						}
						val knee = project(leg.shin.headX, leg.shin.headY)
						val ankle = project(leg.ankleX.toFloat(), leg.ankleY.toFloat())
						val thighScale = scaleTo(hypot(knee[0] - hip[0], knee[1] - hip[1]), leg.thigh.length.toDouble())
						val shinScale = scaleTo(hypot(ankle[0] - knee[0], ankle[1] - knee[1]), leg.shin.length.toDouble())
						val inheritedScale = scaleOf(thigh) / scaleOf(rest.getValue(thighId) as RotationWorld)
						val index = pose.keys.indexOfFirst { it == key }
						weightScales.getValue(leg.thigh.id)[index] = finiteRatio(thighScale, inheritedScale)
						weightScales.getValue(leg.shin.id)[index] = finiteRatio(shinScale, thighScale)
						leg.foot?.let { weightScales.getValue(it.id)[index] = finiteRatio(1f, shinScale) }
						SkeletonIk.wrap(SkeletonIk.heading(knee[0] - hip[0], knee[1] - hip[1]) - restHeading(leg.thigh)) to
							SkeletonIk.wrap(SkeletonIk.heading(ankle[0] - knee[0], ankle[1] - knee[1]) - restHeading(leg.shin))
					} else legTurns(leg, hip[0].toDouble(), hip[1].toDouble(), centerX, pose == SkeletonPoses.kneesIn)
					put(leg.thigh.id, SkeletonIk.wrap(thighTurn - inherited).toFloat())
					put(leg.shin.id, SkeletonIk.wrap(shinTurn - thighTurn).toFloat())
					leg.foot?.let { put(it.id, (-shinTurn).toFloat()) }
				}
			}
		}
		val solved = SkeletonPoses.legPoses.associateWith { turns(it) }
		return legs.flatMap { listOfNotNull(it.thigh.id, it.shin.id, it.foot?.id) }.associateWith { id ->
			LegJointPose(solved.mapValues { (_, keys) -> FloatArray(keys.size) { keys[it][id] ?: 0f } }, mapOf(SkeletonPoses.weight to weightScales.getValue(id)))
		}
	}

	/**
	 * A warp under each leg bone of [homes] over the meshes that hang from it, keyed on Body X, Body Y and
	 * the proportions.
	 *
	 * The legs warp moves the hips and bends the knees with the body parameters (see [BodyStance]), but a
	 * rotation deformer passes on only its pivot and its angle, so a leg skinned to bones would stand still
	 * under them. At every key the warp's lattice holds each of its points where the stance puts the point
	 * it covers at rest, read back through the bone as the evaluator places it there: the hips follow the
	 * body, the knees give and the feet stay down, whatever the bone itself inherits. At rest it is the
	 * identity, and the bone's own turns carry it as they carry the meshes. [hosts] receives the warp of
	 * each bone.
	 */
	private fun addLegStanceWarps(
		base: PuppetModel,
		homes: Map<SkeletonBone, List<DrawableId>>,
		canvas: Map<DrawableId, FloatArray>,
		stance: BodyStance,
		hosts: MutableMap<String, DeformerId>,
	): PuppetModel {
		if (!stance.standing || homes.isEmpty()) return base
		val axes = listOf(
			KeyformAxis(StandardParameters.BODY_X, floatArrayOf(-10f, 0f, 10f)),
			KeyformAxis(StandardParameters.BODY_Y, floatArrayOf(-10f, 0f, 10f)),
			KeyformAxis(StandardParameters.PROPORTION, floatArrayOf(-10f, 0f, 10f)),
		)
		var model = base
		for ((bone, drawables) in homes) {
			val boneId = DeformerId(bone.deformerId)
			val rotation = model.deformers.firstOrNull { it.id == boneId } as? Deformer.Rotation ?: continue
			val rest = worlds(model, emptyMap(), setOf(boneId)).getValue(boneId)
			var left = Float.MAX_VALUE; var top = Float.MAX_VALUE; var right = -Float.MAX_VALUE; var bottom = -Float.MAX_VALUE
			for (id in drawables) {
				val points = canvas[id] ?: continue
				for (i in points.indices step 2) {
					val local = inverse(rest, points[i], points[i + 1])
					left = minOf(left, local[0]); right = maxOf(right, local[0])
					top = minOf(top, local[1]); bottom = maxOf(bottom, local[1])
				}
			}
			if (left > right || top > bottom) continue
			// Room for the bone's own turns of the meshes' far ends, which the lattice carries on past its edges.
			val pad = (stance.legLength * LEG_STANCE_PAD).toFloat()
			left -= pad; right += pad; top -= pad; bottom += pad
			val columns = LEG_STANCE_COLUMNS
			val rows = ((bottom - top) / (stance.legLength * LEG_STANCE_ROW_SPACING)).toInt().coerceIn(4, 16)
			val restPoints = FloatArray((columns + 1) * (rows + 1) * 2)
			for (row in 0..rows) for (column in 0..columns) {
				val i = (row * (columns + 1) + column) * 2
				restPoints[i] = left + (right - left) * column / columns
				restPoints[i + 1] = top + (bottom - top) * row / rows
			}
			val restCanvas = FloatArray(restPoints.size)
			for (i in restPoints.indices step 2) rest.apply(restPoints[i], restPoints[i + 1], restCanvas, i)
			val cells = ArrayList<KeyformCell<WarpLatticeForm>>()
			for ((si, size) in axes[2].keys.withIndex()) for ((yi, y) in axes[1].keys.withIndex()) for ((xi, x) in axes[0].keys.withIndex()) {
				if (x == 0f && y == 0f && size == 0f) {
					cells += KeyformCell(intArrayOf(xi, yi, si), WarpLatticeForm(restPoints.copyOf()))
					continue
				}
				val solved = stance.Solved(stance.bodyPose(x, y))
				val values = mapOf(StandardParameters.BODY_X to x, StandardParameters.BODY_Y to y, StandardParameters.PROPORTION to size)
				val world = worlds(model, values, setOf(boneId)).getValue(boneId)
				val points = FloatArray(restPoints.size)
				for (i in restPoints.indices step 2) {
					val target = stance.legsAt(solved.legPoint(restCanvas[i].toDouble(), restCanvas[i + 1].toDouble()), size)
					val local = inverse(world, target[0].toFloat(), target[1].toFloat(), floatArrayOf(restPoints[i], restPoints[i + 1]))
					points[i] = local[0]
					points[i + 1] = local[1]
				}
				cells += KeyformCell(intArrayOf(xi, yi, si), WarpLatticeForm(points))
			}
			val id = DeformerId(bone.deformerId + "Stance")
			val warp = Deformer.Warp(id, tr("model.deformer.legStance", bone.name), boneId, rotation.partId, rows, columns, true,
				KeyformGrid(axes, cells))
			val at = model.deformers.indexOfFirst { it.id == boneId } + 1
			model = model.copy(deformers = model.deformers.subList(0, at) + warp + model.deformers.subList(at, model.deformers.size))
			hosts[bone.id] = id
		}
		return model
	}

	/** A leg bone's stance warp: columns across the leg, rows down it this far apart, and its margin, in leg lengths. */
	private const val LEG_STANCE_COLUMNS = 4
	private const val LEG_STANCE_ROW_SPACING = 0.06
	private const val LEG_STANCE_PAD = 0.08

	// ---------------------------------------------------------------------------------------------------
	// Skinning


	/**
	 * The skin at one pose: [target] (each vertex where its bones carry it, blended across its joint) corrected by
	 * the joint templates, the ARAP solve seeded with [seed] and the surface fairing. [angles] is each bone's turn
	 * from rest in degrees and [carry] the linear part of each bone's transform, row-major.
	 */
	internal fun corrected(arap: SkeletonArap, jointTemplates: SkeletonJointTemplates, surface: SkeletonSurfaceFairing,
						   target: FloatArray, seed: FloatArray, angles: FloatArray, carry: List<DoubleArray>): FloatArray {
		val (guide, guideWeights) = RigBuildProfile.stage("skeleton: skin templates") { jointTemplates.guide(seed, angles, carry, target) }
		val folding = jointTemplates.folding(angles)
		val corrected = RigBuildProfile.stage("skeleton: skin arap") { arap.solve(target, seed, guide, guideWeights, folding) }
		val closedFold = jointTemplates.folding(angles, closed = true)
		for (v in 0 until corrected.size / 2) if (closedFold[v]) {
			corrected[v * 2] = guide[v * 2]; corrected[v * 2 + 1] = guide[v * 2 + 1]
		}
		RigBuildProfile.stage("skeleton: skin fairing") { surface.apply(corrected, jointTemplates.fairing(angles, closedFold)) }
		return corrected
	}

	/** Painter order for a folded 2D limb: draw proximal material before distal material.
	 * Delaunay insertion order is unrelated to surface depth and alternates the two branches
	 * along the contact seam. Vertex IDs, winding, UVs and connectivity stay unchanged. */
	internal fun foldDrawOrder(canvas: FloatArray, indices: IntArray, skins: List<VertexSkin>, bones: List<SkinBone>): IntArray {
		if (skins.isEmpty() || skins.all { it.rigid && it.from == skins[0].from }) return indices
		fun depth(bone: Int): Double = if (bones[bone].parent < 0) 0.0 else 1.0 + depth(bones[bone].parent)
		val depths = DoubleArray(bones.size) { depth(it) }
		val material = DoubleArray(skins.size) { v ->
			val skin = skins[v]
			val bone = bones[skin.to]
			val ux = bone.tailX - bone.headX; val uy = bone.tailY - bone.headY
			val length2 = ux * ux + uy * uy
			val axial = if (length2 > 1e-8) ((canvas[v * 2] - bone.headX) * ux + (canvas[v * 2 + 1] - bone.headY) * uy) / length2 else 0.0
			depths[skin.to] + axial.coerceIn(-1.0, 1.0)
		}
		val faces = (0 until indices.size / 3).sortedBy { face -> (0..2).sumOf { material[indices[face * 3 + it]] } }
		return IntArray(indices.size) { indices[faces[it / 3] * 3 + it % 3] }
	}

	/** Whether [skinDrawable] solves its samples in parallel; off only to check that it changes nothing. */
	@Volatile internal var parallelSamples = true

	/** What [skinDrawable] changes on a mesh: the skin, kept by [skinCached]. */
	internal class Skin(val parent: DeformerId?, val mesh: DrawableMesh?, val grid: KeyformGrid<MeshDeltaForm>?,
					   val blendShapes: List<BlendShapeBinding<MeshForm>>, val groups: List<io.github.psd2live.rig.model.VertexGroup>)

	/** Version of [skinKey]; raise it whenever [skinDrawable] or what the key covers changes. */
	private const val SKIN_VERSION = "skin-4"
	private const val SKIN_CAPACITY = 128
	private val skins = io.github.psd2live.format.compile.document.GenerationCache<Skin>(SKIN_CAPACITY)
    internal val skinCacheHits get() = synchronized(skins) { skins.hits }
    internal val skinCacheMisses get() = synchronized(skins) { skins.misses }

	/**
	 * [skinDrawable] through a cache of single-mesh skins, keyed by everything it reads ([skinKey]). A skeleton edit
	 * that leaves a limb tree, its meshes and their deformer chains alone - a new bone elsewhere, a moved joint
	 * on another limb, a renamed bone - rebakes only the trees it touched; every other mesh takes its skin back.
	 */
	private fun skinCached(
		base: PuppetModel, drawableId: DrawableId, canvas: FloatArray, drawn: FloatArray, tree: List<SkeletonBone>, drawnTree: List<SkeletonBone>,
		parentOf: Map<String, SkeletonBone?>, drawnParentOf: Map<String, SkeletonBone?>,
		poses: List<SkeletonPose>, home: Int, blend: Set<ParameterId>, sampling: SkeletonSampling, manual: SkeletonWeightMap?, host: DeformerId?, cache: io.github.psd2live.format.compile.document.GenerationCache<Skin>,
	): PuppetModel {
		fun bake() = RigBuildProfile.stage("skeleton: skin mesh (baked)") {
			skinDrawable(base, drawableId, canvas, drawn, tree, drawnTree, parentOf, drawnParentOf, poses, home, blend, sampling, manual, host)
		}
		val drawable = base.drawables.firstOrNull { it.id == drawableId } ?: return base
		val mesh = drawable.mesh ?: return base
		if (canvas.size != mesh.positions.size) return base
		val key = RigBuildProfile.stage("skeleton: skin key") {
			skinKey(base, drawable, canvas, tree, parentOf, poses, home, blend, sampling, manual, host, drawn.takeUnless { it === canvas })
		}
		val cached = cache.getOrPut("$key/groups") {
            val baked = bake()
            val skinned = baked.drawables.single { it.id == drawableId }
            Skin(skinned.parentDeformerId, skinned.mesh, skinned.geometryGrid, skinned.blendShapes, baked.vertexGroups.drop(base.vertexGroups.size))
        }
        val names = cached.groups.mapTo(hashSetOf()) { it.name }
        require(base.vertexGroups.none { it.drawableId == drawableId && it.name in names && it.kind != io.github.psd2live.rig.model.VertexGroupKind.BONE }) {
            "A bone group conflicts with an authored vertex group on ${drawableId.raw}"
        }
        return base.copy(vertexGroups = base.vertexGroups.filterNot { it.drawableId == drawableId && it.name in names } + cached.groups,
            drawables = base.drawables.map {
            if (it.id == drawableId) it.copy(parentDeformerId = cached.parent, mesh = cached.mesh, geometryGrid = cached.grid, blendShapes = cached.blendShapes)
            else it
        })
	}

	/**
	 * Everything [skinDrawable] reads, as one hash: the mesh itself and the deformers its transforms go through
	 * (its tree's bones, its parent, its host and all their ancestors - what [worlds] evaluates) in their lossless
	 * IR, the defaults of every parameter that IR names (the transforms and the pose shapes read them), the rest
	 * canvas positions, the tree's bones and their parents, the poses, the home, the blend-shape bones among
	 * the tree's, the sampling, the manual weights and the host. Nothing else of [base] reaches the skin, so a
	 * skeleton edit elsewhere keeps the key.
	 */
	private fun skinKey(
		base: PuppetModel, drawable: Drawable, canvas: FloatArray, tree: List<SkeletonBone>, parentOf: Map<String, SkeletonBone?>,
		poses: List<SkeletonPose>, home: Int, blend: Set<ParameterId>, sampling: SkeletonSampling, manual: SkeletonWeightMap?, host: DeformerId?,
		drawn: FloatArray? = null,
	): String {
		val homeId = host ?: DeformerId(tree[home].deformerId)
		val relevant = tree.map { DeformerId(it.deformerId) } + listOfNotNull(drawable.parentDeformerId, homeId)
		val byId = base.deformers.associateBy { it.id }
		val chain = HashSet<DeformerId>()
		for (id in relevant) {
			var next: DeformerId? = id
			while (next != null && chain.add(next)) next = byId[next]?.parent
		}
		val read = base.copy(
			parameters = emptyList(), parts = emptyList(), rootChildren = emptyList(), rootPartId = null, glues = emptyList(),
			drawables = listOf(drawable), deformers = base.deformers.filter { it.id in chain },
			parameterLinks = emptyList(), parameterTree = emptyList(),
			atlas = io.github.psd2live.rig.model.PuppetAtlas.Empty, sources = emptyList(), deformPaths = emptyList(), vertexGroups = emptyList(),
			renderRoot = io.github.psd2live.rig.model.RenderGroup(null, io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER, emptyList()),
		)
		val ir = io.github.psd2live.rig.model.RigIrMapper.toIr(read).toString()
		val treeParameters = tree.mapTo(HashSet()) { ParameterId(it.parameterId) }
		val poseIds = poses.mapTo(HashSet()) { it.id }
		// A parameter the IR names anywhere, or one the skin turns: a name that merely contains another's only adds to the key.
		val defaults = base.parameters.filter { it.id in treeParameters || it.id in poseIds || ir.contains(it.id.raw) }
			.map { listOf(it.id.raw, it.min, it.max, it.default) }
		return io.github.psd2live.format.compile.document.ContentHash.of(SKIN_VERSION, ir, defaults, canvas.contentToString(),
			tree.map { it.toJson() }, tree.map { parentOf[it.id]?.toJson() }, home,
			poses.map { listOf(it.id.raw, it.nameKey, it.min, it.max, it.keys.contentToString(), it.legs, it.airborne, it.rig) },
			blend.filter { it in treeParameters }.map { it.raw }.sorted(), sampling, manual, host?.raw,
			// Only when it differs, so the key of every other skin stays what it was.
			*listOfNotNull(drawn?.contentToString()).toTypedArray())
	}


	/**
	 * The bone a mesh hangs under: its most proximal covered joint, then a geometric fallback.
	 *
	 * A mesh reaching the limb's attachment follows that bone exactly at the attachment, even if most
	 * vertices lie farther down the limb. When its art starts below that joint, the first joint inside
	 * the mesh is its home. If the mesh covers no joint, prefer an uncoupled bone with the most skin load.
	 * Every other joint is baked into the mesh's own keyforms. This choice is shared with seam welding
	 * and blend-shape planning, so the rig and glue agree on which bone carries each part.
	 */
	internal fun homeBone(skins: List<VertexSkin>, bones: List<SkinBone>, canvas: FloatArray, triangles: IntArray,
		blendable: (Int) -> Boolean = { false }): Int {
		val load = DoubleArray(bones.size)
		for (skin in skins) {
			load[skin.from] += 1.0 - skin.weight
			load[skin.to] += skin.weight.toDouble()
		}
		// A joint covered by the mesh is an attachment point, regardless of how many vertices lie
		// farther along the limb. Choose the most proximal covered joint: its portion then follows a
		// rotation deformer exactly, with no inverse keyform arc that can drift between parameter keys.
		// This also places a short sleeve under its elbow when the shoulder lies outside that mesh.
		fun depth(index: Int): Int {
			var current = index
			var result = 0
			while (bones[current].parent >= 0) { result++; current = bones[current].parent }
			return result
		}
		val points = List(canvas.size / 2) { Point(canvas[it * 2].toDouble(), canvas[it * 2 + 1].toDouble()) }
		val covered = bones.indices.filter { load[it] > 0.0 && covers(points, triangles, bones[it].headX, bones[it].headY) }
		if (covered.isNotEmpty()) return covered.minWith(compareBy<Int> { depth(it) }.thenByDescending { load[it] })
		// A mesh that covers no joint keeps the geometric choice that minimizes coupled axes.
		fun coupled(home: Int) = dependencies(skins, bones, home).any { moving -> moving.size > 1 && moving.any(blendable) }
		val carrying = load.indices.filter { load[it] > 0.0 }.ifEmpty { load.indices.toList() }
		return carrying.minWith(compareBy<Int> { if (coupled(it)) 1 else 0 }.thenByDescending { load[it] })
	}

	/** Whether a joint lies on the mesh surface in the rest pose. */
	private fun covers(points: List<Point>, triangles: IntArray, x: Double, y: Double): Boolean {
		val joint = Point(x, y)
		for (i in triangles.indices step 3) {
			val a = points[triangles[i]]
			val b = points[triangles[i + 1]]
			val c = points[triangles[i + 2]]
			if (x < minOf(a.x, b.x, c.x) || x > maxOf(a.x, b.x, c.x) ||
				y < minOf(a.y, b.y, c.y) || y > maxOf(a.y, b.y, c.y)) continue
			val twiceArea = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
			if (abs(twiceArea) > 1e-8 && pointInTriangleInclusive(joint, a, b, c)) return true
		}
		return false
	}

	/**
	 * Per vertex, the bones whose turn moves it relative to [home]: every joint between the bone it
	 * follows and home, and the joint it blends across.
	 */
	internal fun dependencies(skins: List<VertexSkin>, bones: List<SkinBone>, home: Int, flex: SkeletonFlex.Binding? = null): List<Set<Int>> {
		fun chain(index: Int): Set<Int> = generateSequence(index) { bones[it].parent.takeIf { p -> p >= 0 } }.toSet()
		val homeChain = chain(home)
		val chains = HashMap<Int, Set<Int>>()
		return skins.mapIndexed { vertex, skin ->
			// A vertex on a flexible chain rides its chain's root, and bends with the joints along its path up to it
			// whether or not home turns with them too.
			val curved = flex?.takeIf { it.bound(vertex) }
			val rider = curved?.root(vertex) ?: skin.from
			val own = chains.getOrPut(rider) { chain(rider) }
			val moving = (own - homeChain) + (homeChain - own) + (curved?.bending(vertex) ?: emptySet())
			if (skin.rigid) moving else moving + skin.to
		}
	}

	/** Per vertex, every bone whose turn moves it on the canvas: the bones up from the one it follows, and the joint it blends across. */
	internal fun canvasDependencies(skins: List<VertexSkin>, bones: List<SkinBone>): List<Set<Int>> {
		val chains = HashMap<Int, Set<Int>>()
		fun chain(index: Int): Set<Int> = chains.getOrPut(index) { generateSequence(index) { bones[it].parent.takeIf { p -> p >= 0 } }.toSet() }
		return skins.map { skin -> if (skin.rigid) chain(skin.from) else chain(skin.from) + chain(skin.to) }
	}

	/**
	 * How many evenly spaced keys each side of 0 needs across [range] so the linear blend between two
	 * neighbours of [at] - a mesh's home-space deltas at a value - strays from it by no more than
	 * the configured tolerance, with keys never closer than the configured minimum step.
	 */
	internal fun fittedSides(range: Pair<Float, Float>, sampling: SkeletonSampling, at: (Float) -> FloatArray): Pair<Int, Int> =
		fittedSides(mapOf(Unit to range), sampling, {}) { _, value -> at(value) }.getValue(Unit)

	/**
	 * [fittedSides] of every range in [ranges] at once. Each side checks its key counts from 1 up and the spans
	 * of a count in order, stopping at the first span that is not straight, exactly as its own search would; the
	 * sides advance together in waves, and before each wave [prefetch] receives the values its spans read that
	 * [at] has not given yet, a few spans ahead per side so that the wave has about [width] values to compute.
	 * The spans read past a failing one are the only extra work, and the result is each side's own.
	 */
	internal fun <K> fittedSides(ranges: Map<K, Pair<Float, Float>>, sampling: SkeletonSampling,
		prefetch: (List<Pair<K, Float>>) -> Unit, width: Int = 1,
		rigidWitness: ((K, Float) -> FloatArray)? = null, at: (K, Float) -> FloatArray): Map<K, Pair<Int, Int>> {
		class Side(val key: K, val limit: Float) {
			val most = ceil(abs(limit) / sampling.minimumStepDegrees - 1e-6).toInt()
			var found: Int? = if (most < 1) most else null
			var n = 1
			var span = 0
			fun values(i: Int) = listOf(limit * i / n, limit * (i + 1) / n, limit * (i + 0.5f) / n)
		}
		val witnesses = HashMap<Pair<K, Float>, FloatArray>()
		fun rejects(side: Side): Boolean {
			val witness = rigidWitness ?: return false
			fun points(value: Float) = witnesses.getOrPut(side.key to value) { witness(side.key, value) }
			return (0 until side.n).any { span ->
				val (a, b, middle) = side.values(span)
				!straight(points(a), points(b), points(middle), sampling.tolerancePx)
			}
		}
		val memo = HashMap<Pair<K, Float>, FloatArray>()
		fun sample(key: K, value: Float) = memo.getOrPut(key to value) { at(key, value) }
		val sides = ranges.map { (key, range) -> Side(key, range.first) to Side(key, range.second) }
		val all = sides.flatMap { listOf(it.first, it.second) }
		while (true) {
			for (side in all) if (side.found == null && side.span == 0) {
				// One rigid vertex outside tolerance disproves the entire subdivision. At the
				// configured limit either answer returns this same count.
				while (side.n < side.most && rejects(side)) side.n++
				if (side.n == side.most) side.found = side.n
			}
			val open = all.filter { it.found == null }
			if (open.isEmpty()) break
			val ahead = maxOf(1, width / (open.size * 3))
			prefetch(open.flatMap { side ->
				(side.span until minOf(side.n, side.span + ahead)).flatMap { i -> side.values(i).map { side.key to it } }
			}.distinct().filter { it !in memo })
			for (side in open) for (step in 0 until ahead) {
				val i = side.span
				val (a, b, middle) = side.values(i)
				if (straight(sample(side.key, a), sample(side.key, b), sample(side.key, middle), sampling.tolerancePx)) {
					side.span++
					if (side.span < side.n) continue
					side.found = side.n
				} else if (side.n < side.most) {
					side.n++; side.span = 0
				} else side.found = side.most
				break
			}
		}
		return sides.associate { (low, high) -> low.key to (low.found!! to high.found!!) }
	}

	/** Whether every vertex of [middle] lies within [tolerance] of halfway between [a] and [b]. */
	private fun straight(a: FloatArray, b: FloatArray, middle: FloatArray, tolerance: Float): Boolean {
		for (i in middle.indices step 2) {
			val dx = middle[i] - (a[i] + b[i]) * 0.5
			val dy = middle[i + 1] - (a[i + 1] + b[i + 1]) * 0.5
			if (dx * dx + dy * dy > tolerance * tolerance) return false
		}
		return true
	}

	/**
	 * The keyform axes of a mesh's multiplying bones, each with the keys of [sides] on either side of 0,
	 * thinned from the densest side down while the grid would hold more than the configured limit.
	 */
	internal fun gridAxes(sides: Map<ParameterId, Pair<Int, Int>>, ranges: Map<ParameterId, Pair<Float, Float>>, sampling: SkeletonSampling): List<KeyformAxis> {
		val counts = sides.mapValues { intArrayOf(it.value.first, it.value.second) }
		while (counts.values.fold(1L) { acc, c ->
			if (acc > sampling.maxMeshKeyforms) acc else acc * (c[0] + c[1] + 1)
		} > sampling.maxMeshKeyforms) {
			val densest = counts.values.maxBy { it[0] + it[1] }
			val side = if (densest[0] >= densest[1]) 0 else 1
			if (densest[side] <= 1) break
			densest[side]--
		}
		return counts.map { (id, c) -> KeyformAxis(id, keysOf(ranges.getValue(id), c[0], c[1])) }
	}

	/** Keys across [range] (which holds 0) no more than [step] degrees apart, even on each side of 0. */
	internal fun angleKeys(range: Pair<Float, Float>, step: Double): FloatArray =
		keysOf(range, ceil(abs(range.first) / step - 1e-6).toInt(), ceil(range.second / step - 1e-6).toInt())

	/**
	 * The widest step that keeps a pivot [radius] pixels out within the configured tolerance of its arc
	 * between two keys, and never narrower than the configured minimum step.
	 */
	internal fun arcStep(radius: Double, sampling: SkeletonSampling): Double =
		if (radius <= sampling.tolerancePx) 90.0 else max(sampling.minimumStepDegrees.toDouble(), Math.toDegrees(2.0 * acos(1.0 - sampling.tolerancePx / radius)))

	/** [below] evenly spaced keys from [range]'s start to 0 and [above] from 0 to its end, 0 among them. */
	internal fun keysOf(range: Pair<Float, Float>, below: Int, above: Int): FloatArray {
		return (-below..above).map { i ->
			when {
				i < 0 -> range.first * (-i).toFloat() / below
				i > 0 -> range.second * i.toFloat() / above
				else -> 0f
			}
		}.toFloatArray()
	}

	/** Every coordinate of a grid over [axes], axis 0 fastest. */
	internal fun cartesian(axes: List<KeyformAxis>): List<IntArray> {
		val total = axes.fold(1) { acc, axis -> acc * axis.keys.size }
		return (0 until total).map { linear ->
			var rest = linear
			IntArray(axes.size) { axis ->
				val size = axes[axis].keys.size
				(rest % size).also { rest /= size }
			}
		}
	}




	// ---------------------------------------------------------------------------------------------------
	// Deformer transforms

	internal fun worlds(model: PuppetModel, values: Map<ParameterId, Float>, only: Set<DeformerId>? = null): Map<DeformerId, DeformerWorld> {
		val defaults = model.parameters.associate { it.id to it.default }
		val deformers = if (only == null) model.deformers else {
			// [only] and every ancestor, which is all a transform of [only] depends on.
			val byId = model.deformers.associateBy { it.id }
			val keep = HashSet<DeformerId>()
			for (id in only) {
				var next: DeformerId? = id
				while (next != null && keep.add(next)) next = byId[next]?.parent
			}
			model.deformers.filter { it.id in keep }
		}
		return buildRigDeformerWorlds(deformers, { values[it] ?: defaults[it] ?: 0f }, { defaults[it] ?: 0f })
	}

	/** World angle of a deformer's local x axis, degrees. A warp reads as the turn at its center. */
	internal fun angleOf(world: DeformerWorld): Float = when (world) {
		is RotationWorld -> Math.toDegrees(atan2(world.xform.c14.toDouble(), world.xform.c12.toDouble())).toFloat()
		else -> {
			val a = FloatArray(2).also { world.apply(0.5f, 0.5f, it, 0) }
			val b = FloatArray(2).also { world.apply(0.51f, 0.5f, it, 0) }
			Math.toDegrees(atan2((b[1] - a[1]).toDouble(), (b[0] - a[0]).toDouble())).toFloat()
		}
	}

	private fun scaleOf(world: RotationWorld): Float = hypot(world.xform.c12, world.xform.c14)

	/** Where ([x], [y]) in world space sits in [world]'s local space. */
	internal fun inverse(world: DeformerWorld, x: Float, y: Float, guess: FloatArray? = null): FloatArray = when (world) {
		is RotationWorld -> {
			val m = world.xform
			val det = m.c12 * m.c13 - m.c15 * m.c14
			val dx = x - m.ox
			val dy = y - m.oy
			floatArrayOf((m.c13 * dx - m.c15 * dy) / det, (-m.c14 * dx + m.c12 * dy) / det)
		}
		else -> {
			var u = (guess?.get(0) ?: 0.5f).toDouble()
			var v = (guess?.get(1) ?: 0.5f).toDouble()
			val p = FloatArray(2)
			val pu = FloatArray(2)
			val pv = FloatArray(2)
			repeat(40) {
				world.apply(u.toFloat(), v.toFloat(), p, 0)
				val ex = x - p[0].toDouble()
				val ey = y - p[1].toDouble()
				if (ex * ex + ey * ey < 1e-8) return floatArrayOf(u.toFloat(), v.toFloat())
				val h = 1e-3
				world.apply((u + h).toFloat(), v.toFloat(), pu, 0)
				world.apply(u.toFloat(), (v + h).toFloat(), pv, 0)
				val a = (pu[0] - p[0]) / h
				val c = (pu[1] - p[1]) / h
				val b = (pv[0] - p[0]) / h
				val d = (pv[1] - p[1]) / h
				val det = a * d - b * c
				if (abs(det) < 1e-12) return floatArrayOf(u.toFloat(), v.toFloat())
				u += (d * ex - b * ey) / det
				v += (-c * ex + a * ey) / det
			}
			floatArrayOf(u.toFloat(), v.toFloat())
		}
	}
}
