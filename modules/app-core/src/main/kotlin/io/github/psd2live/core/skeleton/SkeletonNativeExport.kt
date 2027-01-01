/**
 * Applies authored skeletons as native [Bone]s and DQS skin influences without pre-baking keyforms.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.LegacyBodyMotion
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.format.eval.buildDeformerWorlds as buildIrDeformerWorlds
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.eval.RotationWorld
import io.github.psd2live.rig.eval.buildTransformWorlds
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlin.math.abs

internal object SkeletonNativeExport {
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
		canvasSkinned: Set<String> = emptySet(),
	): PuppetModel {
		if (!spec.enabled || !spec.attachment.available(base)) return base
		val bones = SkeletonRig.limbBones(spec)
		if (bones.isEmpty()) return base
		val joints = bones.filterNot { it.role.body }
		val parentOf = SkeletonRig.jointParents(spec)
		val drawnSpec = SkeletonFlex.bound(spec)
		val drawnById = drawnSpec.bones.associateBy { it.id }
		val drawnParentOf = parentOf.mapValues { (_, p) -> p?.let { drawnById.getValue(it.id) } }

		var model = base
		var canvas = SkeletonRig.restCanvas(model)

		val rootOf = SkeletonRig.skinRoots(joints, parentOf)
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
			val skinBones = SkeletonRig.skinBones(drawnTrees.getValue(root), drawnParentOf)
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
		val bends = LinkedHashMap<String, SkeletonRig.BodyBend>()
		model = SkeletonBodyAndLegIk.addBodyWarps(model, bones.filter { it.role.body }, frame, bends, spec.sampling)
		model = SkeletonBodyAndLegIk.addParameters(model, bones, emptySet())
		model = addNativeBones(model, joints, parentOf, spec, frame, bends.mapValues { it.value.id })

		// 3. Preset poses applied directly to native bones as blend shape bindings.
		val poses = SkeletonPoses.available(spec).filter { it.rig }
		model = addNativePoses(model, spec, joints, poses)

		// 4. Attach per-mesh independent DeformInfluence(Bone, SKIN_DQS) directly (zero corrective keyform baking).
		val restWorlds = buildTransformWorlds(
			model.deformers, model.bones,
			{ id -> model.parameters.firstOrNull { it.id == id }?.default ?: 0f },
			{ id -> model.parameters.firstOrNull { it.id == id }?.default ?: 0f },
		)
		val updatedDrawables = HashMap<DrawableId, Drawable>()
		val boneVertexGroups = ArrayList<VertexGroup>()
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
				boneVertexGroups += VertexGroup(
					tree[bi].id,
					drawableId,
					VertexGroupKind.BONE,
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
					drawable.geometryGrid.axes,
					drawable.geometryGrid.cells.map { cell ->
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
		model = SkeletonBodyAndLegIk.withSkeletonGroup(model, bones, poses)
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
					0.0, 0.0, -SkeletonRig.restOrientation(parentBone),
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
				restAngle = SkeletonIk.wrap(SkeletonRig.restOrientation(bone) - (parentBone?.let(SkeletonRig::restOrientation) ?: 0.0)).toFloat(),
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
			val drift = SkeletonIk.wrap(SkeletonBodyAndLegIk.angleOf(world) - SkeletonRig.restOrientation(bone)).toFloat()
			val scale = SkeletonBodyAndLegIk.scaleOf(world).takeIf { it > 1e-6f } ?: 1f
			val invScale = 1f / scale
			val grid = b.geometryGrid?.let { g ->
				KeyformGrid(
					g.axes,
					g.cells.map { c ->
						KeyformCell(c.coordinate, RotationPivotForm(c.form.originX, c.form.originY, c.form.angle, c.form.scale * invScale))
					},
				)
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
				else SkeletonRig.blendBinding(pose.id, keys) { i ->
					RotationForm(
						restForm.originX, restForm.originY, restForm.angle + turns[i] * skelBone.direction, restForm.scale,
						false, false, 1f, ColorRgb.MultiplyIdentity, ColorRgb.ScreenIdentity,
					)
				}
			}
			if (bindings.isEmpty()) bone else bone.copy(blendShapes = bone.blendShapes + bindings)
		})
		return model
	}
}
