/**
 * Body warp splicing, limb rotations, leg IK poses, and deformer transform helpers for [SkeletonRig].
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.algorithms.binding.LegacyBodyMotion
import io.github.psd2live.document.BoneRole
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.document.SkeletonSampling
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.SkeletonWeightMap
import io.github.psd2live.format.eval.buildDeformerWorlds as buildIrDeformerWorlds
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.eval.DeformerWorld
import io.github.psd2live.rig.eval.RotationWorld
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

internal object SkeletonBodyAndLegIk {
	private val skeletonGroupId = ParameterGroupId("ParamGroupSkeleton")

	/** Hips lowered at a full crouch, in leg lengths. */
	private const val CROUCH_DROP = 0.1

	/** A leg bone's stance warp: columns across the leg, rows down it this far apart, and its margin, in leg lengths. */
	private const val LEG_STANCE_COLUMNS = 4
	private const val LEG_STANCE_ROW_SPACING = 0.06
	private const val LEG_STANCE_PAD = 0.08

	/** Where each skinned mesh hangs, by its bone's index in its tree, and the bone parameters that are blend shapes. */
	class BlendPlan(val homes: Map<String, Int>, val blend: Set<ParameterId>)

	/**
	 * The bone parameters that may become blend shapes at all: none on a runtime without blend shapes on
	 * rotation deformers, and none the physics reads or writes (the tails and the wings, see
	 * [PhysicsGenerator]).
	 */
	fun blendCandidates(model: PuppetModel, joints: List<SkeletonBone>): Set<String> =
		if (!model.runtimeTarget.supports(RuntimeFeature.ExtendedBlendShapes)) emptySet()
		else joints.filter { it.role != BoneRole.TAIL && it.role != BoneRole.WING && !it.flex }.mapTo(HashSet()) { it.parameterId }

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
	fun planBlend(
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
			val skinBones = SkeletonRig.skinBones(tree, parentOf)
			val drawableId = DrawableId(id)
			val frame = canvas.getValue(drawableId)
			val triangles = model.drawables.first { it.id == drawableId }.mesh!!.indices
			val skins = SkeletonManualWeights.weights(frame, triangles, tree, parentOf, manualWeights[id])
			val home = SkeletonRig.homeBone(skins, skinBones, frame, triangles) { tree[it].parameterId in candidates }
			homes[id] = home
			// A mesh skinned in canvas space hangs from no bone: every bone up its limb moves it.
			for (moving in if (id in canvasSkinned) SkeletonRig.canvasDependencies(skins, skinBones) else SkeletonRig.dependencies(skins, skinBones, home)) {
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
	fun withLean(model: PuppetModel, bones: List<SkeletonBone>, stance: BodyStance): PuppetModel {
		val axes = (model.deformers.firstOrNull { it.id == DeformerId(BodyStance.leanWarpId) } as? Deformer.Warp)?.geometryGrid?.axes
			?.takeIf { it.size == 2 && it[0].parameterId == StandardParameters.BODY_LEAN } ?: return model
		val hosts = setOf(SkeletonRig.torsoWarpId, SkeletonRig.breathId, DeformerId(BodyStance.leanWarpId), SkeletonRig.bodyId)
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
	fun withArmSwing(model: PuppetModel, bones: List<SkeletonBone>, stance: BodyStance): PuppetModel {
		if (model.parameters.none { it.id == StandardParameters.BODY_X }) return model
		val keys = floatArrayOf(-10f, 0f, 10f)
		val hosts = setOf(SkeletonRig.torsoWarpId, SkeletonRig.breathId, DeformerId(BodyStance.leanWarpId), SkeletonRig.bodyId)
		val byDeformer = bones.filter { it.role == BoneRole.UPPER_ARM }.associateBy { it.deformerId }
		var result = model
		for (deformer in model.deformers) {
			if (deformer !is Deformer.Rotation || deformer.parent !in hosts) continue
			if (deformer.id.raw !in byDeformer) continue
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
	fun withSkeletonGroup(model: PuppetModel, bones: List<SkeletonBone>, poses: List<SkeletonPose>): PuppetModel {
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

	/**
	 * Every mesh's rest vertices once its limb's straightened chains rest straight: each vertex a chain binds placed on
	 * the chain's rest curve at its drawn arc length and offset ([SkeletonFlex]), blended with where its rigid parent
	 * leaves it at a chain's root. Meshes on trees with no drawn bend keep [drawn] as it is.
	 */
	fun straightened(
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
			flex.placed(SkeletonRig.skinBones(tree, parentOf), rest)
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
	fun addBodyWarps(
		base: PuppetModel,
		bodies: List<SkeletonBone>,
		frame: Bounds,
		bends: MutableMap<String, SkeletonRig.BodyBend>,
		sampling: SkeletonSampling,
	): PuppetModel {
		if (bodies.isEmpty()) return base
		val halves = bodies.sortedBy { if (it.role == BoneRole.UPPER_BODY) 0 else 1 }
		val torsoHost = if (base.deformers.any { it.id == SkeletonRig.breathId }) SkeletonRig.breathId else SkeletonRig.bodyId
		return splice(base, SkeletonRig.torsoWarpId, tr("model.deformer.skeletonTorso"), torsoHost, halves, frame, adoptDeformers = true, bends, sampling)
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
		bends: MutableMap<String, SkeletonRig.BodyBend>,
		sampling: SkeletonSampling,
	): PuppetModel {
		val hostRest = worlds(model, emptyMap(), setOf(host))[host] ?: return model
		val bend = SkeletonRig.BodyBend(id, hostRest, bones, frame)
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

	fun addRotations(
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
				val local = SkeletonIk.rotate(
					(bone.headX - parentBone.headX).toDouble(), (bone.headY - parentBone.headY).toDouble(),
					0.0, 0.0, -SkeletonRig.restOrientation(parentBone),
				)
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
				baseAngle = SkeletonIk.wrap(SkeletonRig.restOrientation(bone) - (parentBone?.let(SkeletonRig::restOrientation) ?: 0.0)).toFloat(),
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
			val drift = SkeletonIk.wrap((angleOf(world) - SkeletonRig.restOrientation(bone))).toFloat()
			val scale = scaleOf(world).takeIf { it > 1e-6f } ?: 1f
			val form = deformer.geometryGrid!!.cells.first().form
			deformer.copy(baseAngle = deformer.baseAngle - drift).withOwnAngle(bone, form.originX, form.originY, 1f / scale, blend)
		})
		return model
	}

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
		val turn = SkeletonRig.blendBinding(id, keys) { i ->
			RotationForm(originX, originY, keys[i] * bone.direction, scale, false, false, opacity, multiplyColor, screenColor)
		}
		return copy(
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(originX, originY, 0f, scale)))),
			blendShapes = blendShapes.filterNot { it.parameterId == id } + turn,
		)
	}

	fun addParameters(model: PuppetModel, bones: List<SkeletonBone>, blend: Set<ParameterId>): PuppetModel {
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

	/**
	 * The legs of [spec]: a thigh hanging from the body with a shin below it. A leg needs no mesh of its
	 * own - legs drawn on one layer bend in the legs warp by these joints (see [BodyStance]) - so every
	 * such chain stands.
	 */
	fun legs(spec: SkeletonSpec): List<SkeletonRig.Leg> {
		val bones = SkeletonRig.limbBones(spec)
		val ids = bones.mapTo(HashSet()) { it.id }
		val parentOf = bones.associate { it.id to SkeletonRig.limbParent(spec, it, ids) }
		return bones.filter { it.role == BoneRole.THIGH && parentOf[it.id]?.role?.body != false }.mapNotNull { thigh ->
			val shin = bones.firstOrNull { it.role == BoneRole.SHIN && parentOf[it.id]?.id == thigh.id } ?: return@mapNotNull null
			val foot = bones.firstOrNull { it.role == BoneRole.FOOT && parentOf[it.id]?.id == shin.id }
			SkeletonRig.Leg(thigh, shin, foot)
		}
	}

	/** Where the legs' knees give: away from the midpoint between the hips. */
	fun legCenter(legs: List<SkeletonRig.Leg>): Double = legs.map { it.thigh.headX.toDouble() }.average()

	/**
	 * How far the thigh and the shin of [leg] turn from rest, in world degrees, so that its ankle stays
	 * where it was drawn while its hip sits at ([hipX], [hipY]). Two-bone IK with the knee on the side
	 * away from [centerX], or toward it when [inward].
	 */
	fun legTurns(leg: SkeletonRig.Leg, hipX: Double, hipY: Double, centerX: Double, inward: Boolean = false): Pair<Double, Double> {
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

	/** The stance of a leg pose at [key]: how far the hips move and how the knees give. */
	fun stancePose(pose: SkeletonPose, key: Float, stance: BodyStance): BodyStance.Pose {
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

	/** How far [reach] stretches a bone of [length]; a zero-length bone keeps scale 1 instead of dividing by it. */
	private fun scaleTo(reach: Double, length: Double): Float =
		if (length < 1e-4) 1f else (reach / length).toFloat().takeIf(Float::isFinite) ?: 1f

	private fun finiteRatio(numerator: Float, denominator: Float): Float =
		if (denominator < 1e-4f) 1f else (numerator / denominator).takeIf(Float::isFinite) ?: 1f

	fun solveLegPoses(model: PuppetModel, legs: List<SkeletonRig.Leg>, stance: BodyStance? = null): Map<String, SkeletonRig.LegJointPose> {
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
						SkeletonIk.wrap(SkeletonIk.heading(knee[0] - hip[0], knee[1] - hip[1]) - SkeletonRig.restHeading(leg.thigh)) to
							SkeletonIk.wrap(SkeletonIk.heading(ankle[0] - knee[0], ankle[1] - knee[1]) - SkeletonRig.restHeading(leg.shin))
					} else legTurns(leg, hip[0].toDouble(), hip[1].toDouble(), centerX, pose == SkeletonPoses.kneesIn)
					put(leg.thigh.id, SkeletonIk.wrap(thighTurn - inherited).toFloat())
					put(leg.shin.id, SkeletonIk.wrap(shinTurn - thighTurn).toFloat())
					leg.foot?.let { put(it.id, (-shinTurn).toFloat()) }
				}
			}
		}
		val solved = SkeletonPoses.legPoses.associateWith { turns(it) }
		return legs.flatMap { listOfNotNull(it.thigh.id, it.shin.id, it.foot?.id) }.associateWith { id ->
			SkeletonRig.LegJointPose(solved.mapValues { (_, keys) -> FloatArray(keys.size) { keys[it][id] ?: 0f } }, mapOf(SkeletonPoses.weight to weightScales.getValue(id)))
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
	fun addLegStanceWarps(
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
			val warp = Deformer.Warp(id, tr("model.deformer.legStance", bone.name), boneId, rotation.partId, rows, columns, true, KeyformGrid(axes, cells))
			val at = model.deformers.indexOfFirst { it.id == boneId } + 1
			model = model.copy(deformers = model.deformers.subList(0, at) + warp + model.deformers.subList(at, model.deformers.size))
			hosts[bone.id] = id
		}
		return model
	}

	fun worlds(model: PuppetModel, values: Map<ParameterId, Float>, only: Set<DeformerId>? = null): Map<DeformerId, DeformerWorld> {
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
	fun angleOf(world: DeformerWorld): Float = when (world) {
		is RotationWorld -> Math.toDegrees(atan2(world.xform.c14.toDouble(), world.xform.c12.toDouble())).toFloat()
		else -> {
			val a = FloatArray(2).also { world.apply(0.5f, 0.5f, it, 0) }
			val b = FloatArray(2).also { world.apply(0.51f, 0.5f, it, 0) }
			Math.toDegrees(atan2((b[1] - a[1]).toDouble(), (b[0] - a[0]).toDouble())).toFloat()
		}
	}

	fun scaleOf(world: RotationWorld): Float = hypot(world.xform.c12, world.xform.c14)

	/** Where ([x], [y]) in world space sits in [world]'s local space. */
	fun inverse(world: DeformerWorld, x: Float, y: Float, guess: FloatArray? = null): FloatArray = when (world) {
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
