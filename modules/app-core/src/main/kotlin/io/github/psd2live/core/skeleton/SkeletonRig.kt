/**
 * Bakes authored skeletons into Cubism deformer rigs or native bone influences.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.core.mesh.Point
import io.github.psd2live.core.mesh.pointInTriangleInclusive
import io.github.psd2live.document.BoneRole
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.SkeletonBakeMemo
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.document.SkeletonIkSettings
import io.github.psd2live.document.SkeletonSampling
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.SkeletonStoredBake
import io.github.psd2live.rig.eval.DeformerWorld
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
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
 *   blends across a band there (see [BodyBend], [SkeletonBodyAndLegIk.addBodyWarps]). Every body turn,
 *   breath and bend above passes straight through it, to the torso meshes and to the limbs and the head
 *   that hang from it. The legs stand apart from it in the legs warp of [BodyStance], so nothing that
 *   moves the body moves the feet.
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
 *   axis, so its keys add to the others' instead of multiplying them (see [SkeletonBodyAndLegIk.planBlend]).
 *
 * On top of these, every preset pose of [SkeletonPoses] - a crouch, a weight shift, a tail swing - is one
 * blend-shape parameter that adds its turns to the bones and its bends to the meshes (see [addPoses]).
 * The leg poses move the pelvis and bend the legs warp as [BodyStance] poses, and legs skinned to bones
 * are solved by two-bone IK at bake time so the feet stay where they are while the hips move.
 */
object SkeletonRig {
	val bodyId = DeformerId("DeformBodyXY")
	val breathId = DeformerId("DeformBodyZBreath")
	val headRotationId = DeformerId("DeformHeadRotation")

	/** The torso's bend: under the breath warp, over every mesh and limb the torso carries. */
	val torsoWarpId = DeformerId("DeformSkelTorso")

	/** Default half width of a body half's waist band, as a fraction of the bone's length. */
	private const val WAIST_BAND = 0.25f

	/** Widest waist band, as a fraction of the bone's length. */
	private const val MAX_WAIST_BAND = 0.45f

	/** Columns of a body half's warp; its rows follow the waist band so the bend stays smooth. */
	private const val BODY_WARP_COLUMNS = 4

	/** Home-space units below which a pose leaves a mesh no shape of its own. */
	const val POSE_EPSILON = 1e-4f

	val legRoles = setOf(BoneRole.THIGH, BoneRole.SHIN, BoneRole.FOOT)

	/**
	 * A bake as a project's head cache stores it ([io.github.psd2live.project.ProjectHeadCache]): the cache key,
	 * the output as IR without what every hit takes from the new base (atlas, sources, deform paths), and the
	 * record of what the bake did to the objects the key leaves out. Seeding it makes a later [generate] with the
	 * same inputs hit as if this process had baked it; with other inputs the key differs and it is never used.
	 */
	typealias StoredBake = SkeletonStoredBake

	const val BAKE_VERSION = SkeletonBakeMemo.BAKE_VERSION

	init {
		SkeletonBakeCache.ensureInitialized()
	}

	/** Hits and misses of the skeleton cache, for tests and measurements. */
	val cacheHits: Int get() = SkeletonBakeCache.cacheHits
	val cacheMisses: Int get() = SkeletonBakeCache.cacheMisses

	/** How often the cache was cleared: a cache of rigs holding bakes keys by it, so clearing reaches them too. */
	val clears: Int get() = SkeletonBakeCache.clears

	val skinCacheHits: Int get() = SkeletonBakeCache.skinCacheHits
	val skinCacheMisses: Int get() = SkeletonBakeCache.skinCacheMisses

	/** Whether [skinDrawable] solves its samples in parallel; off only to check that it changes nothing. */
	@Volatile
	var parallelSamples = true

	/**
	 * Marks the bake under [key] most recently used, as a hit would: a caller that reuses a rig with that bake
	 * without asking again (the rig builder's stage cache) keeps it the one [storedBake] hands a saved project.
	 */
	fun touch(key: String) = SkeletonBakeCache.touch(key)

	/** [apply] through the bake cache. The key covers every input the bake reads, including the names' language. */
	fun generate(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		onBakeKey: (String) -> Unit = {},
	): PuppetModel = SkeletonBakeCache.generate(base, spec, frame, lockedTopology, stance, canvasSkinned, onBakeKey)

	fun clearCache() = SkeletonBakeCache.clearCache()

	/** The most recently used bake of [spec], to store with a project whose head has that skeleton; null when none. */
	fun storedBake(spec: SkeletonSpec): StoredBake? = SkeletonBakeCache.storedBake(spec)

	/** Adds [stored] to the bake cache under its key; a bake this process already holds for that key is kept. */
	fun seed(stored: StoredBake) = SkeletonBakeCache.seed(stored)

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
		val candidates = SkeletonBodyAndLegIk.blendCandidates(model, joints)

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
		val seams = RigBuildProfile.stage("skeleton: seams") {
			weldSplitParts(model, canvas, drawableRoot, drawnTrees, drawnParentOf, lockedTopology, candidates, spec.manualWeights, meshCache?.stages)
		}
		model = seams.model
		canvas = seams.canvas

		// 2c. The bone each mesh hangs under, and the bone parameters whose turns only ever add.
		val plan = RigBuildProfile.stage("skeleton: plan") {
			SkeletonBodyAndLegIk.planBlend(model, canvas, drawableRoot, drawnTrees, drawnParentOf, candidates, spec.manualWeights, canvasSkinned)
		}

		// 2d. Meshes on a straightened chain rest unrolled along it: the drawn canvas binds, the rest canvas rests.
		val drawn = canvas
		canvas = SkeletonBodyAndLegIk.straightened(model, canvas, drawableRoot, treeBones, drawnTrees, parentOf, drawnParentOf, spec.manualWeights)

		// 3. The body halves spliced into the body chain as a warp - the head rotation and everything else on
		// the breath warp ends up under it - and a rotation deformer per limb bone hung from it, the legs'
		// from the legs warp.
		val bends = LinkedHashMap<String, BodyBend>()
		model = SkeletonBodyAndLegIk.addBodyWarps(model, bones.filter { it.role.body }, frame, bends, spec.sampling)
		model = SkeletonBodyAndLegIk.addRotations(model, joints, parentOf, spec, frame, bends.mapValues { it.value.id }, plan.blend)
		model = SkeletonBodyAndLegIk.addParameters(model, bones, plan.blend)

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
		model = SkeletonBodyAndLegIk.addLegStanceWarps(model, legHomes, canvas, standing, hosts)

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
			riders.getOrPut(root) { ArrayList() } += SkeletonFlexWarps.Rider(
				drawableId, drawn.getValue(drawableId), canvas.getValue(drawableId),
				flex!!, skins, skinBones(drawnTree, drawnParentOf),
			)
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
			model = SkeletonBakeCache.skinCached(
				model, drawableId, canvas.getValue(drawableId), drawn.getValue(drawableId), tree, drawnTrees.getValue(root),
				parentOf, drawnParentOf, poses, home, plan.blend, spec.sampling, spec.manualWeights[id], hosts[tree[home].id],
				meshCache?.skeletonSkins ?: SkeletonBakeCache.skins,
			)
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
		stance?.let { model = RigBuildProfile.stage("skeleton: lean") { SkeletonBodyAndLegIk.withLean(model, joints, it) } }
		model = RigBuildProfile.stage("skeleton: arm swing") { SkeletonBodyAndLegIk.withArmSwing(model, joints, standing) }
		model = SkeletonBodyAndLegIk.withSkeletonGroup(model, bones, poses)
		return model.withDerivedRenderRoot()
	}

	/**
	 * Applies [spec] using first-class native [io.github.psd2live.rig.model.Bone]s and per-mesh
	 * [io.github.psd2live.rig.model.DeformInfluence] (`SKIN_DQS`) bindings instead of pre-baking corrective
	 * mesh keyforms and limb rotation deformers inside the modifier stack.
	 */
	fun applyNative(
		base: PuppetModel,
		spec: SkeletonSpec,
		frame: Bounds,
		lockedTopology: Set<String> = emptySet(),
		stance: BodyStance? = null,
		canvasSkinned: Set<String> = emptySet(),
		meshCache: PreviewMeshCache? = null,
	): PuppetModel = SkeletonNativeExport.applyNative(base, spec, frame, lockedTopology, canvasSkinned)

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
		return SkeletonBodyAndLegIk.addRotations(model, ordered, parentOf, spec, frame, bends, emptySet()).deformers
			.filter { it.id in ids }.filterIsInstance<Deformer.Rotation>()
			.sortedBy { d -> ordered.indexOfFirst { it.deformerId == d.id.raw } }
	}

	/** Every drawable's rest vertices in canvas pixels (y down), before glue. */
	fun restCanvas(model: PuppetModel): Map<DrawableId, FloatArray> =
		RigDeformationEvaluator().evaluate(model.copy(glues = emptyList()), emptyMap()).worldPositions
			.mapValues { (_, world) -> FloatArray(world.size) { if (it % 2 == 1) -world[it] else world[it] } }

	/** [tree] as the skinning sees it, parents indexed within the tree. */
	fun skinBones(tree: List<SkeletonBone>, parentOf: Map<String, SkeletonBone?>): List<SkinBone> {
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

	/**
	 * How the body halves bend: an identity lattice over its host's space in which each half turns every
	 * point past the waist about the bone's head - the joint of the two halves - fading in across
	 * [waistBand] on either side of it. Past the band the turn is rigid, so a shoulder or a hip joint turns
	 * exactly with its half, and inside it the torso bends instead of creasing.
	 *
	 * The lattice is fine because nothing below resamples it: a warp under a warp only moves the child's
	 * control points, so each bend warp is the last warp above the meshes and limbs it carries.
	 */
	class BodyBend(val id: DeformerId, hostRest: DeformerWorld, val bones: List<SkeletonBone>, frame: Bounds) {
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
			return KeyformGrid(
				axes,
				cartesian(axes).map { coordinate ->
					KeyformCell(
						coordinate,
						WarpLatticeForm(
							lattice(
								DoubleArray(bones.size) { b ->
									axes[b].keys[coordinate[b]] * bones[b].direction.toDouble()
								},
							),
						),
					)
				},
			)
		}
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

	/** Direction of [bone] from head to tail in degrees, in the rig's convention (+x is 0, turning toward +y). */
	fun restHeading(bone: SkeletonBone): Double =
		SkeletonIk.heading((bone.tailX - bone.headX).toDouble(), (bone.tailY - bone.headY).toDouble())

	/**
	 * The rotation that points a deformer along [bone]. A Cubism rotation deformer's handle points up
	 * (local -y) at angle 0 and turns clockwise, so a bone pointing up rests at 0 and one pointing down
	 * at 180.
	 */
	fun restOrientation(bone: SkeletonBone): Double = SkeletonIk.wrap(restHeading(bone) + 90.0)

	/** A leg the poses can drive: a thigh and its shin, and the foot below them when there is one. */
	class Leg(val thigh: SkeletonBone, val shin: SkeletonBone, val foot: SkeletonBone?) {
		val ankleX: Double get() = shin.tailX.toDouble()
		val ankleY: Double get() = shin.tailY.toDouble()
		val reach: Double get() = (thigh.length + shin.length).toDouble()
	}

	fun legs(spec: SkeletonSpec): List<Leg> = SkeletonBodyAndLegIk.legs(spec)

	fun legCenter(legs: List<Leg>): Double = SkeletonBodyAndLegIk.legCenter(legs)

	fun legTurns(leg: Leg, hipX: Double, hipY: Double, centerX: Double, inward: Boolean = false): Pair<Double, Double> =
		SkeletonBodyAndLegIk.legTurns(leg, hipX, hipY, centerX, inward)

	/** A blend binding of [parameterId] over [keys], which hold 0, with [form] at every key but the neutral one. */
	fun <T : Any> blendBinding(parameterId: ParameterId, keys: FloatArray, form: (Int) -> T): BlendShapeBinding<T> {
		val neutral = keys.indexOfFirst { it == 0f }
		return BlendShapeBinding(parameterId, keys, neutral, keys.indices.map { if (it == neutral) null else form(it) })
	}

	fun stancePose(pose: SkeletonPose, key: Float, stance: BodyStance): BodyStance.Pose =
		SkeletonBodyAndLegIk.stancePose(pose, key, stance)

	/**
	 * One leg joint under the leg poses: its turn relative to its parent, in world degrees, at every key
	 * of each of [SkeletonPoses.legPoses], each solved with the others at rest.
	 */
	class LegJointPose(val turns: Map<SkeletonPose, FloatArray>, val scales: Map<SkeletonPose, FloatArray> = emptyMap()) {
		/** The turn at the pose values [value], weighed between keys the way the evaluator weighs blend shapes. */
		fun turnAt(value: (SkeletonPose) -> Float): Float =
			turns.entries.sumOf { (pose, keys) -> at(pose, keys, value(pose)).toDouble() }.toFloat()

		fun scaleAt(value: (SkeletonPose) -> Float): Float =
			scales.entries.fold(1f) { scale, (pose, keys) -> scale * at(pose, keys, value(pose)) }

		private fun at(pose: SkeletonPose, turns: FloatArray, value: Float): Float =
			SkeletonPoses.bracket(pose, value).sumOf { (key, t) -> (turns[pose.keys.indexOfFirst { it == key }] * t).toDouble() }.toFloat()
	}

	fun solveLegPoses(model: PuppetModel, legs: List<Leg>, stance: BodyStance? = null): Map<String, LegJointPose> =
		SkeletonBodyAndLegIk.solveLegPoses(model, legs, stance)

	/** What [skinDrawable] changes on a mesh: the skin, kept by [SkeletonBakeCache.skinCached]. */
	class Skin(
		val parent: DeformerId?, val mesh: DrawableMesh?, val grid: KeyformGrid<MeshDeltaForm>?,
		val blendShapes: List<BlendShapeBinding<MeshForm>>, val groups: List<VertexGroup>,
	)

	/**
	 * The skin at one pose: [target] (each vertex where its bones carry it, blended across its joint) corrected by
	 * the joint templates, the ARAP solve seeded with [seed] and the surface fairing. [angles] is each bone's turn
	 * from rest in degrees and [carry] the linear part of each bone's transform, row-major.
	 */
	fun corrected(
		arap: SkeletonArap, jointTemplates: SkeletonJointTemplates, surface: SkeletonSurfaceFairing,
		target: FloatArray, seed: FloatArray, angles: FloatArray, carry: List<DoubleArray>,
	): FloatArray {
		val (guide, guideWeights) = RigBuildProfile.stage("skeleton: skin templates") { jointTemplates.guide(seed, angles, carry, target) }
		val folding = jointTemplates.folding(angles)
		val corrected = RigBuildProfile.stage("skeleton: skin arap") { arap.solve(target, seed, guide, guideWeights, folding) }
		val closedFold = jointTemplates.folding(angles, closed = true)
		for (v in 0 until corrected.size / 2) if (closedFold[v]) {
			corrected[v * 2] = guide[v * 2]
			corrected[v * 2 + 1] = guide[v * 2 + 1]
		}
		RigBuildProfile.stage("skeleton: skin fairing") { surface.apply(corrected, jointTemplates.fairing(angles, closedFold)) }
		return corrected
	}

	/**
	 * Painter order for a folded 2D limb: draw proximal material before distal material.
	 * Delaunay insertion order is unrelated to surface depth and alternates the two branches
	 * along the contact seam. Vertex IDs, winding, UVs and connectivity stay unchanged.
	 */
	fun foldDrawOrder(canvas: FloatArray, indices: IntArray, skins: List<VertexSkin>, bones: List<SkinBone>): IntArray {
		if (skins.isEmpty() || skins.all { it.rigid && it.from == skins[0].from }) return indices
		fun depth(bone: Int): Double = if (bones[bone].parent < 0) 0.0 else 1.0 + depth(bones[bone].parent)
		val depths = DoubleArray(bones.size) { depth(it) }
		val material = DoubleArray(skins.size) { v ->
			val skin = skins[v]
			val bone = bones[skin.to]
			val ux = bone.tailX - bone.headX
			val uy = bone.tailY - bone.headY
			val length2 = ux * ux + uy * uy
			val axial = if (length2 > 1e-8) ((canvas[v * 2] - bone.headX) * ux + (canvas[v * 2 + 1] - bone.headY) * uy) / length2 else 0.0
			depths[skin.to] + axial.coerceIn(-1.0, 1.0)
		}
		val faces = (0 until indices.size / 3).sortedBy { face -> (0..2).sumOf { material[indices[face * 3 + it]] } }
		return IntArray(indices.size) { indices[faces[it / 3] * 3 + it % 3] }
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
	fun homeBone(
		skins: List<VertexSkin>, bones: List<SkinBone>, canvas: FloatArray, triangles: IntArray,
		blendable: (Int) -> Boolean = { false },
	): Int {
		val load = DoubleArray(bones.size)
		for (skin in skins) {
			load[skin.from] += 1.0 - skin.weight
			load[skin.to] += skin.weight.toDouble()
		}
		fun depth(index: Int): Int {
			var current = index
			var result = 0
			while (bones[current].parent >= 0) { result++; current = bones[current].parent }
			return result
		}
		val points = List(canvas.size / 2) { Point(canvas[it * 2].toDouble(), canvas[it * 2 + 1].toDouble()) }
		val covered = bones.indices.filter { load[it] > 0.0 && covers(points, triangles, bones[it].headX, bones[it].headY) }
		if (covered.isNotEmpty()) return covered.minWith(compareBy<Int> { depth(it) }.thenByDescending { load[it] })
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
				y < minOf(a.y, b.y, c.y) || y > maxOf(a.y, b.y, c.y)
			) continue
			val twiceArea = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
			if (abs(twiceArea) > 1e-8 && pointInTriangleInclusive(joint, a, b, c)) return true
		}
		return false
	}

	/**
	 * Per vertex, the bones whose turn moves it relative to [home]: every joint between the bone it
	 * follows and home, and the joint it blends across.
	 */
	fun dependencies(skins: List<VertexSkin>, bones: List<SkinBone>, home: Int, flex: SkeletonFlex.Binding? = null): List<Set<Int>> {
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
	fun canvasDependencies(skins: List<VertexSkin>, bones: List<SkinBone>): List<Set<Int>> {
		val chains = HashMap<Int, Set<Int>>()
		fun chain(index: Int): Set<Int> = chains.getOrPut(index) { generateSequence(index) { bones[it].parent.takeIf { p -> p >= 0 } }.toSet() }
		return skins.map { skin -> if (skin.rigid) chain(skin.from) else chain(skin.from) + chain(skin.to) }
	}

	/**
	 * How many evenly spaced keys each side of 0 needs across [range] so the linear blend between two
	 * neighbours of [at] - a mesh's home-space deltas at a value - strays from it by no more than
	 * the configured tolerance, with keys never closer than the configured minimum step.
	 */
	fun fittedSides(range: Pair<Float, Float>, sampling: SkeletonSampling, at: (Float) -> FloatArray): Pair<Int, Int> =
		fittedSides(mapOf(Unit to range), sampling, {}) { _, value -> at(value) }.getValue(Unit)

	/**
	 * [fittedSides] of every range in [ranges] at once. Each side checks its key counts from 1 up and the spans
	 * of a count in order, stopping at the first span that is not straight, exactly as its own search would; the
	 * sides advance together in waves, and before each wave [prefetch] receives the values its spans read that
	 * [at] has not given yet, a few spans ahead per side so that the wave has about [width] values to compute.
	 * The spans read past a failing one are the only extra work, and the result is each side's own.
	 */
	fun <K> fittedSides(
		ranges: Map<K, Pair<Float, Float>>, sampling: SkeletonSampling,
		prefetch: (List<Pair<K, Float>>) -> Unit, width: Int = 1,
		rigidWitness: ((K, Float) -> FloatArray)? = null, at: (K, Float) -> FloatArray,
	): Map<K, Pair<Int, Int>> {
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
			prefetch(
				open.flatMap { side ->
					(side.span until minOf(side.n, side.span + ahead)).flatMap { i -> side.values(i).map { side.key to it } }
				}.distinct().filter { it !in memo },
			)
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
	fun gridAxes(sides: Map<ParameterId, Pair<Int, Int>>, ranges: Map<ParameterId, Pair<Float, Float>>, sampling: SkeletonSampling): List<KeyformAxis> {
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
	fun angleKeys(range: Pair<Float, Float>, step: Double): FloatArray =
		keysOf(range, ceil(abs(range.first) / step - 1e-6).toInt(), ceil(range.second / step - 1e-6).toInt())

	/**
	 * The widest step that keeps a pivot [radius] pixels out within the configured tolerance of its arc
	 * between two keys, and never narrower than the configured minimum step.
	 */
	fun arcStep(radius: Double, sampling: SkeletonSampling): Double =
		if (radius <= sampling.tolerancePx) 90.0 else max(sampling.minimumStepDegrees.toDouble(), Math.toDegrees(2.0 * acos(1.0 - sampling.tolerancePx / radius)))

	/** [below] evenly spaced keys from [range]'s start to 0 and [above] from 0 to its end, 0 among them. */
	fun keysOf(range: Pair<Float, Float>, below: Int, above: Int): FloatArray =
		(-below..above).map { i ->
			when {
				i < 0 -> range.first * (-i).toFloat() / below
				i > 0 -> range.second * i.toFloat() / above
				else -> 0f
			}
		}.toFloatArray()

	/** Every coordinate of a grid over [axes], axis 0 fastest. */
	fun cartesian(axes: List<KeyformAxis>): List<IntArray> {
		val total = axes.fold(1) { acc, axis -> acc * axis.keys.size }
		return (0 until total).map { linear ->
			var rest = linear
			IntArray(axes.size) { axis ->
				val size = axes[axis].keys.size
				(rest % size).also { rest /= size }
			}
		}
	}

	fun worlds(model: PuppetModel, values: Map<ParameterId, Float>, only: Set<DeformerId>? = null): Map<DeformerId, DeformerWorld> =
		SkeletonBodyAndLegIk.worlds(model, values, only)

	/** World angle of a deformer's local x axis, degrees. A warp reads as the turn at its center. */
	fun angleOf(world: DeformerWorld): Float = SkeletonBodyAndLegIk.angleOf(world)

	/** Where ([x], [y]) in world space sits in [world]'s local space. */
	fun inverse(world: DeformerWorld, x: Float, y: Float, guess: FloatArray? = null): FloatArray =
		SkeletonBodyAndLegIk.inverse(world, x, y, guess)
}
