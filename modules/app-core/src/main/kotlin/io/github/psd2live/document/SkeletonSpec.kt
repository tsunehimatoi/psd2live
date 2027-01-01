/** Authored skeleton model, bone roles, sampling settings, and JSON serialization. */
package io.github.psd2live.document

import io.github.psd2live.i18n.tr
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Anatomical role of a bone.
 *
 * The upper and lower body are the two halves of the torso, both turning about the waist: each has its
 * own deformer and parameter and carries the meshes bound to it, and the limbs hang from them - arms,
 * wings and the head rotation from the upper body, legs and tail from the lower. A limb rides its body
 * bone's turn but is skinned on its own, so swinging an arm never drags the torso with it.
 *
 * The head is an anchor: it stands on the pivot of the head Z rotation the face rig already builds, so it
 * carries no deformer of its own and only gives bones on the head a parent.
 *
 * The limits are in degrees after [SkeletonBone.direction] is applied, so a positive value swings
 * the limb away from the body on either side of the character. They are wide on purpose: a pose tool
 * that stops a drag short of where the artist is pulling reads as broken, and every rigid part turns
 * exactly at any angle anyway. Tighten them per bone when a joint must not go further.
 */
enum class BoneRole(val anchor: Boolean, val minAngle: Float, val maxAngle: Float) {
	UPPER_BODY(false, -30f, 30f),
	LOWER_BODY(false, -20f, 20f),
	HEAD(true, 0f, 0f),
	UPPER_ARM(false, -90f, 150f),
	FOREARM(false, -150f, 150f),
	HAND(false, -90f, 90f),
	THIGH(false, -60f, 120f),
	SHIN(false, -120f, 120f),
	FOOT(false, -60f, 60f),
	TAIL(false, -90f, 90f),
	WING(false, -60f, 120f),
	CUSTOM(false, -120f, 120f);

	/** A torso half: limbs hang from it but skin apart from it, and a skeleton always keeps it. */
	val body: Boolean get() = this == UPPER_BODY || this == LOWER_BODY

	/** An ordinary limb-class bone: neither the anchor nor a torso half, so it may be removed, subdivided or made flexible. */
	val limb: Boolean get() = !anchor && !body
}

/**
 * One bone in canvas pixels. The bone pivots about its head; a connected child's head sits on the
 * parent's tail, like an armature in Blender.
 */
data class SkeletonBone(
	val id: String,
	val name: String,
	val parentId: String?,
	val role: BoneRole,
	val side: Side = Side.NONE,
	val headX: Float,
	val headY: Float,
	val tailX: Float,
	val tailY: Float,
	/** Meshes skinned to this bone's limb. Which vertices follow which bone is weighted automatically. */
	val drawableIds: List<String> = emptyList(),
	/** Position within a tail chain, 1-based; 0 for every other bone. */
	val chainIndex: Int = 0,
	/** +1 or -1 so that a positive parameter swings the limb away from the body on either side. */
	val direction: Float = 1f,
	/** Lower limit of the joint, degrees in parameter space. */
	val minAngle: Float = role.minAngle,
	/** Upper limit of the joint, degrees in parameter space. */
	val maxAngle: Float = role.maxAngle,
	/**
	 * Half width in pixels of the band around this bone's head joint where its meshes blend from the
	 * parent bone into this one; null sizes it from the bone lengths.
	 */
	val blendWidth: Float? = null,
	/** Null preserves the inferred connection of legacy projects; false explicitly separates coincident joints. */
	val connected: Boolean? = null,
	/** Duplicated semantic bones keep their role but drive an independent parameter. */
	val parameterOverride: String? = null,
	val mirrorId: String? = null,
	val ik: SkeletonIkSettings = SkeletonIkSettings(),
	/**
	 * A segment of a flexible chain (see [SkeletonFlex]): where its parent is flexible too, the joint between them
	 * bends as a smooth curve rather than a corner, and the meshes on the chain follow that curve by the mesh's
	 * connectivity, each vertex turning with the curve's frame wherever along it it lies.
	 */
	val flex: Boolean = false,
	/**
	 * Degrees, in the rig's heading convention, by which the drawn art bends at this bone's head beyond the
	 * bone's rest geometry: what [SkeletonFlex.straighten] took out of the chain. The art is bound in the bent
	 * pose and rests straight; turning the bone by this angle brings the drawing back.
	 */
	val drawnBend: Float = 0f,
) {
	init {
		require(id.isNotBlank() && id.none(Char::isISOControl)) { "Bone ID must not be blank" }
		require(parentId != id) { "A bone cannot be its own parent" }
		require(listOf(headX, headY, tailX, tailY, direction, minAngle, maxAngle, drawnBend).all(Float::isFinite)) { "Bone coordinates must be finite" }
		require(minAngle <= 0f && maxAngle >= 0f) { "Bone limits must contain the rest pose" }
		require(blendWidth == null || (blendWidth.isFinite() && blendWidth >= 0f)) { "Blend width must be positive" }
	}

	val length: Float get() = kotlin.math.hypot(tailX - headX, tailY - headY)

	/** Angle of the bone vector from head to tail in degrees (Cubism standard: 0° is UP, positive clockwise). */
	val angleDeg: Float
		get() {
			val dx = tailX - headX
			val dy = tailY - headY
			return if (kotlin.math.hypot(dx, dy) < 1e-4f) 0f
			else Math.toDegrees(kotlin.math.atan2(dx.toDouble(), -dy.toDouble())).toFloat()
		}

	/** The parameter that drives this joint. Standard Cubism IDs where one exists. */
	val parameterId: String
		get() {
			parameterOverride?.let { return it }
			val s = when (side) {
				Side.LEFT -> "L"
				Side.RIGHT -> "R"
				Side.NONE -> ""
			}
			return when (role) {
				BoneRole.UPPER_BODY -> "ParamSkelUpperBody"
				BoneRole.LOWER_BODY -> "ParamSkelLowerBody"
				BoneRole.UPPER_ARM -> "ParamArm${s}A"
				BoneRole.FOREARM -> "ParamArm${s}B"
				BoneRole.HAND -> "ParamHand$s"
				BoneRole.THIGH -> "ParamLeg${s}A"
				BoneRole.SHIN -> "ParamLeg${s}B"
				BoneRole.FOOT -> "ParamFoot$s"
				BoneRole.TAIL -> "ParamTail${chainIndex.coerceAtLeast(1)}"
				BoneRole.WING -> "ParamWing$s"
				else -> "ParamSkel_${id.filter { it.isLetterOrDigit() || it == '_' }}"
			}
		}

	val deformerId: String get() = io.github.psd2live.format.model.skeletonDeformerId(id)

	fun toJson(): JsonObject = buildJsonObject {
		put("id", id)
		put("name", name)
		parentId?.let { put("parent", it) }
		put("role", role.name)
		put("side", side.name)
		putJsonArray("head") { add(JsonPrimitive(headX)); add(JsonPrimitive(headY)) }
		putJsonArray("tail") { add(JsonPrimitive(tailX)); add(JsonPrimitive(tailY)) }
		putJsonArray("drawables") { drawableIds.forEach { add(JsonPrimitive(it)) } }
		put("chainIndex", chainIndex)
		put("direction", direction)
		put("minAngle", minAngle)
		put("maxAngle", maxAngle)
		blendWidth?.let { put("blendWidth", it) }
		connected?.let { put("connected", it) }
		parameterOverride?.let { put("parameterOverride", it) }
		mirrorId?.let { put("mirror", it) }
		put("ik", ik.toJson())
		if (flex) put("flex", true)
		if (drawnBend != 0f) put("drawnBend", drawnBend)
	}

	companion object {
		/** Version 2 anchors; [SkeletonSpec.fromJson] folds the root and neck away after reading. */
		val legacyRoles = mapOf(
			"ROOT" to BoneRole.LOWER_BODY,
			"HIP" to BoneRole.LOWER_BODY,
			"CHEST" to BoneRole.UPPER_BODY,
			"NECK" to BoneRole.UPPER_BODY,
		)

		fun fromJson(o: JsonObject): SkeletonBone {
			val head = o.getValue("head").jsonArray
			val tail = o.getValue("tail").jsonArray
			val roleName = o.getValue("role").jsonPrimitive.content
			val role = legacyRoles[roleName] ?: BoneRole.valueOf(roleName)
			// Version 1 stored a per-bone "joint" mode; every joint now uses the same skinning, so it is ignored.
			return SkeletonBone(
				id = o.getValue("id").jsonPrimitive.content,
				name = o["name"]?.jsonPrimitive?.contentOrNull ?: o.getValue("id").jsonPrimitive.content,
				parentId = o["parent"]?.jsonPrimitive?.contentOrNull,
				role = role,
				side = o["side"]?.jsonPrimitive?.contentOrNull?.let(Side::valueOf) ?: Side.NONE,
				headX = head[0].jsonPrimitive.float,
				headY = head[1].jsonPrimitive.float,
				tailX = tail[0].jsonPrimitive.float,
				tailY = tail[1].jsonPrimitive.float,
				drawableIds = o["drawables"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
				chainIndex = o["chainIndex"]?.jsonPrimitive?.intOrNull ?: 0,
				direction = o["direction"]?.jsonPrimitive?.float ?: 1f,
				minAngle = o["minAngle"]?.jsonPrimitive?.floatOrNull ?: role.minAngle,
				maxAngle = o["maxAngle"]?.jsonPrimitive?.floatOrNull ?: role.maxAngle,
				blendWidth = o["blendWidth"]?.jsonPrimitive?.floatOrNull,
				connected = o["connected"]?.jsonPrimitive?.booleanOrNull,
				parameterOverride = o["parameterOverride"]?.jsonPrimitive?.contentOrNull,
				mirrorId = o["mirror"]?.jsonPrimitive?.contentOrNull,
				ik = o["ik"]?.jsonObject?.let(SkeletonIkSettings::fromJson) ?: SkeletonIkSettings(),
				flex = o["flex"]?.jsonPrimitive?.booleanOrNull ?: false,
				drawnBend = o["drawnBend"]?.jsonPrimitive?.floatOrNull ?: 0f,
			)
		}
	}
}

/** Sampling controls for skeleton keys and joint meshes; legacy JSON retains indexed topology. */
data class SkeletonSampling(
	val tolerancePx: Float = 1f,
	val minimumStepDegrees: Float = 7.5f,
	val maxMeshKeyforms: Int = 600,
	val jointMeshSegments: Int = 16,
) {
	init {
		require(tolerancePx.isFinite() && tolerancePx in TOLERANCE_RANGE)
		require(minimumStepDegrees.isFinite() && minimumStepDegrees in STEP_RANGE)
		require(maxMeshKeyforms in MESH_LIMIT_RANGE)
		require(jointMeshSegments in 4..32 && jointMeshSegments % 2 == 0)
	}

	fun toJson(): JsonObject = buildJsonObject {
		put("tolerancePx", tolerancePx)
		put("minimumStepDegrees", minimumStepDegrees)
		put("maxMeshKeyforms", maxMeshKeyforms)
		put("jointMeshSegments", jointMeshSegments)
	}

	companion object {
		val TOLERANCE_RANGE = 0.25f..4f
		val STEP_RANGE = 2.5f..20f
		val MESH_LIMIT_RANGE = 100..1200

		fun fromJson(o: JsonObject): SkeletonSampling = SkeletonSampling(
			tolerancePx = o["tolerancePx"]?.jsonPrimitive?.floatOrNull ?: 1f,
			minimumStepDegrees = o["minimumStepDegrees"]?.jsonPrimitive?.floatOrNull ?: 7.5f,
			maxMeshKeyforms = o["maxMeshKeyforms"]?.jsonPrimitive?.intOrNull ?: 600,
			// Vertex-group journals store indexed arrays. Keep their original topology until
			// a skeleton edit explicitly migrates the weights in canvas space.
			jointMeshSegments = o["jointMeshSegments"]?.jsonPrimitive?.intOrNull ?: 4,
		)
	}
}

/**
 * The authored skeleton. [enabled] false keeps the legacy rig where every body layer hangs under the
 * shared breath warp.
 */
data class SkeletonSpec(
	val enabled: Boolean = true,
	val bones: List<SkeletonBone> = emptyList(),
	val sampling: SkeletonSampling = SkeletonSampling(),
	val symmetryAxisX: Float? = null,
	val savedPoses: Map<String, Map<String, Float>> = emptyMap(),
	val ikTargets: Map<String, SkeletonIkTarget> = emptyMap(),
	val manualWeights: Map<String, SkeletonWeightMap> = emptyMap(),
	val attachment: BoneAttachment = BoneAttachment.SemanticSlot(),
	val rigPoses: Boolean = attachment == BoneAttachment.SemanticSlot(),
) {
	init {
		require(symmetryAxisX == null || symmetryAxisX.isFinite())
		require(savedPoses.all { (name, values) -> name.isNotBlank() && name.none(Char::isISOControl) &&
			values.all { (id, value) -> id.isNotBlank() && value.isFinite() } })
		require(bones.map { it.id }.distinct().size == bones.size) { "Duplicate bone IDs" }
		val ids = bones.map { it.id }.toSet()
		require(ikTargets.keys.all { it in ids }) { "IK target bone not found" }
		require(bones.all { it.parentId == null || it.parentId in ids }) { "Bone parent not found" }
		val byId = bones.associateBy { it.id }
		for (bone in bones) {
			val seen = mutableSetOf(bone.id)
			var parent = bone.parentId
			while (parent != null) {
				require(seen.add(parent)) { "Bone hierarchy contains a cycle at ${bone.id}" }
				parent = byId[parent]?.parentId
			}
		}
	}

	fun bone(id: String): SkeletonBone? = bones.firstOrNull { it.id == id }

	fun children(id: String?): List<SkeletonBone> = bones.filter { it.parentId == id }

	fun descendants(id: String): Set<String> {
		val result = linkedSetOf<String>()
		fun visit(parent: String) { for (child in children(parent)) { result += child.id; visit(child.id) } }
		visit(id)
		return result
	}

	fun isConnected(id: String): Boolean {
		val child = bone(id) ?: return false
		val parent = child.parentId?.let(::bone) ?: return false
		return child.connected != false && kotlin.math.hypot(child.headX - parent.tailX, child.headY - parent.tailY) < 0.5f
	}

	fun withBoneRenamed(id: String, name: String): SkeletonSpec {
		require(name.isNotBlank() && name.none(Char::isISOControl)) { "Bone name must not be blank or contain control characters" }
		val bone = bone(id) ?: return this
		return withBone(bone.copy(name = name.trim()))
	}

	fun withSavedPose(name: String, values: Map<String, Float>): SkeletonSpec {
		require(name.isNotBlank() && name.none(Char::isISOControl))
		return copy(savedPoses = savedPoses + (name.trim() to values.toMap()))
	}

	fun withoutSavedPose(name: String): SkeletonSpec = copy(savedPoses = savedPoses - name)

	fun withIkTarget(id: String, target: SkeletonIkTarget?): SkeletonSpec {
		require(bone(id) != null)
		return copy(ikTargets = if (target == null) ikTargets - id else ikTargets + (id to target))
	}

	/** Reparents without changing rest geometry, or translates the whole subtree to connect at the new tip. */
	fun withBoneParent(id: String, parentId: String?, connect: Boolean = false): SkeletonSpec {
		val child = bone(id) ?: return this
		require(parentId != id && parentId !in descendants(id)) { "Bone hierarchy would contain a cycle" }
		val parent = parentId?.let { requireNotNull(bone(it)) { "Bone parent not found: $it" } }
		val dx = if (connect && parent != null) parent.tailX - child.headX else 0f
		val dy = if (connect && parent != null) parent.tailY - child.headY else 0f
		val subtree = descendants(id) + id
		return copy(bones = bones.map { b ->
			val moved = if (b.id in subtree) b.copy(headX = b.headX + dx, headY = b.headY + dy, tailX = b.tailX + dx, tailY = b.tailY + dy) else b
			if (b.id == id) moved.copy(parentId = parentId, connected = connect && parent != null) else moved
		})
	}

	/** Selected bones transform as a unit; external connected endpoints follow without transforming twice. */
	fun withBonesTransformed(ids: Set<String>, dx: Float = 0f, dy: Float = 0f, degrees: Float = 0f,
		scale: Float = 1f, includeDescendants: Boolean = false): SkeletonSpec {
		require(listOf(dx, dy, degrees, scale).all(Float::isFinite) && scale > 0f)
		val selected = (ids + if (includeDescendants) ids.flatMap(::descendants) else emptyList()).intersect(bones.map { it.id }.toSet())
		if (selected.isEmpty()) return this
		val group = bones.filter { it.id in selected }
		val cx = group.sumOf { (it.headX + it.tailX).toDouble() }.toFloat() / (group.size * 2)
		val cy = group.sumOf { (it.headY + it.tailY).toDouble() }.toFloat() / (group.size * 2)
		val angle = Math.toRadians(degrees.toDouble())
		val c = kotlin.math.cos(angle).toFloat(); val s = kotlin.math.sin(angle).toFloat()
		fun point(x: Float, y: Float): Pair<Float, Float> =
			(cx + ((x - cx) * c - (y - cy) * s) * scale + dx) to
			(cy + ((x - cx) * s + (y - cy) * c) * scale + dy)
		val heads = mutableMapOf<String, Pair<Float, Float>>()
		val tails = mutableMapOf<String, Pair<Float, Float>>()
		for (b in group) { heads[b.id] = point(b.headX, b.headY); tails[b.id] = point(b.tailX, b.tailY) }
		for (child in bones.filter { isConnected(it.id) }) {
			val parent = child.parentId!!
			if (child.id in selected && parent !in selected) tails[parent] = heads.getValue(child.id)
		}
		for (child in bones.filter { isConnected(it.id) }) tails[child.parentId]?.let { heads[child.id] = it }
		return copy(bones = bones.map { b -> b.copy(headX = heads[b.id]?.first ?: b.headX, headY = heads[b.id]?.second ?: b.headY,
			tailX = tails[b.id]?.first ?: b.tailX, tailY = tails[b.id]?.second ?: b.tailY) })
	}

	/** Segment/rectangle intersection, including bones which cross the box with both endpoints outside. */
	fun bonesInBox(x1: Float, y1: Float, x2: Float, y2: Float): Set<String> {
		val left = minOf(x1, x2); val right = maxOf(x1, x2)
		val top = minOf(y1, y2); val bottom = maxOf(y1, y2)
		return bones.filter { b ->
			val dx = b.tailX - b.headX; val dy = b.tailY - b.headY
			var from = 0f; var to = 1f
			fun clip(p: Float, q: Float): Boolean {
				if (p == 0f) return q >= 0f
				val r = q / p
				if (p < 0f) from = maxOf(from, r) else to = minOf(to, r)
				return from <= to
			}
			clip(-dx, b.headX - left) && clip(dx, right - b.headX) && clip(-dy, b.headY - top) && clip(dy, bottom - b.headY)
		}.mapTo(linkedSetOf()) { it.id }
	}

	/** Parents before children. */
	fun topological(): List<SkeletonBone> {
		val out = ArrayList<SkeletonBone>(bones.size)
		fun visit(parent: String?) {
			for (child in children(parent)) {
				out += child
				visit(child.id)
			}
		}
		visit(null)
		return out
	}

	/** Moves a joint: the bone head and the tail of a parent that ends on it travel together. */
	fun withJointMoved(boneId: String, end: BoneEnd, x: Float, y: Float): SkeletonSpec {
		val bone = bone(boneId) ?: return this
		val (oldX, oldY) = if (end == BoneEnd.HEAD) bone.headX to bone.headY else bone.tailX to bone.tailY
		fun near(ax: Float, ay: Float) = kotlin.math.hypot(ax - oldX, ay - oldY) < 0.5f
		val linked = mutableSetOf(bone.id to end)
		if (end == BoneEnd.HEAD) {
			if (isConnected(bone.id)) bone.parentId?.let { linked += it to BoneEnd.TAIL }
		}
		val jointOwner = if (end == BoneEnd.TAIL) bone.id else bone.parentId?.takeIf { isConnected(bone.id) }
		for (child in bones.filter { it.parentId == jointOwner && it.id != bone.id }) {
			if (isConnected(child.id) && near(child.headX, child.headY)) linked += child.id to BoneEnd.HEAD
		}
		if (end == BoneEnd.TAIL) {
			for (child in children(bone.id)) if (isConnected(child.id) && near(child.headX, child.headY)) linked += child.id to BoneEnd.HEAD
		}
		return copy(bones = bones.map { b ->
			var next = b
			if ((b.id to BoneEnd.HEAD) in linked) next = next.copy(headX = x, headY = y)
			if ((b.id to BoneEnd.TAIL) in linked) next = next.copy(tailX = x, tailY = y)
			next
		})
	}

	/** Rebinds [drawableId] to [boneId] alone, or unbinds it when [boneId] is null. */
	fun withDrawableBound(drawableId: String, boneId: String?): SkeletonSpec {
		require(boneId == null || bone(boneId) != null) { "Bone not found: $boneId" }
		fun skinRoot(id: String?): String? {
			val start = id?.let(::bone) ?: return null
			return generateSequence(start) { b -> b.parentId?.let(::bone)?.takeUnless { it.role.body || it.role.anchor } }.last().id
		}
		val previous = bones.firstOrNull { drawableId in it.drawableIds }?.id
		val retained = if (skinRoot(previous) == skinRoot(boneId) && boneId != null) manualWeights else manualWeights - drawableId
		return copy(manualWeights = retained, bones = bones.map { b ->
		when {
			b.id == boneId -> if (drawableId in b.drawableIds) b else b.copy(drawableIds = b.drawableIds + drawableId)
			drawableId in b.drawableIds -> b.copy(drawableIds = b.drawableIds - drawableId)
			else -> b
		}
		})
	}

	fun withDrawablesBound(drawableIds: Set<String>, boneId: String?): SkeletonSpec {
		require(boneId == null || bone(boneId) != null) { "Bone not found: $boneId" }
		return drawableIds.fold(this) { next, id -> next.withDrawableBound(id, boneId) }
	}

	fun withManualWeights(drawableId: String, weights: SkeletonWeightMap?): SkeletonSpec =
		copy(manualWeights = if (weights == null) manualWeights - drawableId else manualWeights + (drawableId to weights.forDrawable(drawableId)))

	fun withBone(bone: SkeletonBone): SkeletonSpec {
		val index = bones.indexOfFirst { it.id == bone.id }
		return copy(bones = if (index < 0) bones + bone else bones.toMutableList().also { it[index] = bone })
	}

	/** Creates an unbound custom bone; a parent makes its head connect to that parent's tail. */
	fun withCustomBone(headX: Float, headY: Float, tailX: Float, tailY: Float, parentId: String? = null): SkeletonSpec {
		require(listOf(headX, headY, tailX, tailY).all(Float::isFinite)) { "Bone coordinates must be finite" }
		val parent = parentId?.let { requireNotNull(bone(it)) { "Bone parent not found: $it" } }
		val x = parent?.tailX ?: headX
		val y = parent?.tailY ?: headY
		if (kotlin.math.hypot(tailX - x, tailY - y) < 0.001f) return this
		val id = generateSequence(1) { it + 1 }.map { "custom_$it" }.first { bone(it) == null }
		return withBone(SkeletonBone(id, SkeletonNames.bone(BoneRole.CUSTOM, Side.NONE), parentId, BoneRole.CUSTOM,
			headX = x, headY = y, tailX = tailX, tailY = tailY, connected = parentId != null))
	}

	/** Removes a bone and re-parents its children to the removed bone's parent. */
	fun withoutBone(boneId: String): SkeletonSpec {
		val bone = bone(boneId) ?: return this
		return copy(ikTargets = ikTargets - boneId, manualWeights = manualWeights.mapValues { it.value.remapBones(mapOf(boneId to bone.parentId)) },
			bones = bones.filter { it.id != boneId }.map {
			val next = if (it.parentId == boneId) it.copy(parentId = bone.parentId, connected = false) else it
			if (next.mirrorId == boneId) next.copy(mirrorId = null) else next
		})
	}

	fun toJson(): JsonObject = buildJsonObject {
		put("version", VERSION)
		if (attachment != BoneAttachment.SemanticSlot()) put("attachment", attachment.toJson())
		if (!rigPoses || attachment != BoneAttachment.SemanticSlot()) put("rigPoses", rigPoses)
		putJsonObject("manualWeights") { manualWeights.forEach { (id, map) -> put(id, map.toJson()) } }
		putJsonObject("ikTargets") { ikTargets.forEach { (id, target) -> put(id, target.toJson()) } }
		symmetryAxisX?.let { put("symmetryAxisX", it) }
		putJsonObject("savedPoses") { savedPoses.forEach { (name, values) ->
			putJsonObject(name) { values.forEach { (id, value) -> put(id, value) } }
		} }
		put("enabled", enabled)
		put("sampling", sampling.toJson())
		putJsonArray("bones") { bones.forEach { add(it.toJson()) } }
	}

	companion object {
		val Disabled = SkeletonSpec(enabled = false)

		fun fromJson(o: JsonObject): SkeletonSpec {
			val raw = o["bones"]?.jsonArray?.map { it.jsonObject }.orEmpty()
			val spec = SkeletonSpec(
				enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
				bones = raw.map(SkeletonBone::fromJson),
				sampling = o["sampling"]?.jsonObject?.let(SkeletonSampling::fromJson) ?: SkeletonSampling(jointMeshSegments = 4),
				symmetryAxisX = o["symmetryAxisX"]?.jsonPrimitive?.floatOrNull,
				savedPoses = o["savedPoses"]?.jsonObject?.mapValues { (_, values) -> values.jsonObject.mapValues { it.value.jsonPrimitive.float } }.orEmpty(),
				ikTargets = o["ikTargets"]?.jsonObject?.mapValues { SkeletonIkTarget.fromJson(it.value.jsonObject) }.orEmpty(),
				attachment = BoneAttachment.fromJson(o["attachment"]?.jsonObject),
				rigPoses = o["rigPoses"]?.jsonPrimitive?.boolean ?: (BoneAttachment.fromJson(o["attachment"]?.jsonObject) == BoneAttachment.SemanticSlot()),
				manualWeights = o["manualWeights"]?.jsonObject?.mapValues { SkeletonWeightMap.fromJson(it.key, it.value.jsonObject) }.orEmpty(),
			)
			val anchored = migrateAnchors(spec, raw.associate { it.getValue("id").jsonPrimitive.content to it.getValue("role").jsonPrimitive.content })
			val version = o["version"]?.jsonPrimitive?.intOrNull ?: 0
			return if (version < FLEX_VERSION) migrateFlexTails(anchored) else anchored
		}

		/** Before version 11 a tail was a chain of rigid bones; it now bends as one flexible chain. */
		private fun migrateFlexTails(read: SkeletonSpec): SkeletonSpec =
			if (read.bones.none { it.role == BoneRole.TAIL && !it.flex }) read
			else read.copy(bones = read.bones.map { if (it.role == BoneRole.TAIL) it.copy(flex = true) else it })

		const val VERSION = 11
		private const val FLEX_VERSION = 11

		/**
		 * Version 2 anchored the limbs on a root, a hip, a chest and a neck. The root and the neck only
		 * relayed their parent, so they go (the neck's meshes join the upper body); the hip and the chest
		 * become the lower and upper body under the IDs the auto builder uses.
		 */
		private fun migrateAnchors(read: SkeletonSpec, roleById: Map<String, String>): SkeletonSpec {
			var spec = read
			for ((id, role) in roleById) {
				if (role != "ROOT" && role != "NECK") continue
				val bone = spec.bone(id) ?: continue
				spec.bone(bone.parentId ?: "")?.let { parent ->
					spec = spec.withBone(parent.copy(drawableIds = (parent.drawableIds + bone.drawableIds).distinct()))
				}
				spec = spec.withoutBone(id)
			}
			for ((id, role) in roleById) {
				val target = when (role) {
					"HIP" -> LOWER_BODY_ID
					"CHEST" -> UPPER_BODY_ID
					else -> continue
				}
				val bone = spec.bone(id) ?: continue
				if (id == target || spec.bone(target) != null) continue
				val name = SkeletonNames.bone(bone.role, Side.NONE)
				spec = spec.copy(bones = spec.bones.map {
					when {
						it.id == id -> it.copy(id = target, name = name)
						it.parentId == id -> it.copy(parentId = target)
						else -> it
					}
				})
			}
			return spec
		}

		const val UPPER_BODY_ID = "upper_body"
		const val LOWER_BODY_ID = "lower_body"
		const val HEAD_ID = "head"
	}
}

enum class BoneEnd { HEAD, TAIL }

object SkeletonNames {
	fun bone(role: BoneRole, side: Side, chainIndex: Int = 0): String {
		val base = when (role) {
			BoneRole.UPPER_BODY -> tr("skeleton.bone.upperBody")
			BoneRole.LOWER_BODY -> tr("skeleton.bone.lowerBody")
			BoneRole.HEAD -> tr("skeleton.bone.head")
			BoneRole.UPPER_ARM -> tr("skeleton.bone.upperArm")
			BoneRole.FOREARM -> tr("skeleton.bone.forearm")
			BoneRole.HAND -> tr("skeleton.bone.hand")
			BoneRole.THIGH -> tr("skeleton.bone.thigh")
			BoneRole.SHIN -> tr("skeleton.bone.shin")
			BoneRole.FOOT -> tr("skeleton.bone.foot")
			BoneRole.TAIL -> tr("skeleton.bone.tail", chainIndex)
			BoneRole.WING -> tr("skeleton.bone.wing")
			BoneRole.CUSTOM -> tr("skeleton.bone.custom")
		}
		return when (side) {
			Side.LEFT -> tr("skeleton.side.left", base)
			Side.RIGHT -> tr("skeleton.side.right", base)
			Side.NONE -> base
		}
	}
}
