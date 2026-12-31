package io.github.psd2live.core.modifier.source

import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.modifier.SourceArtworkAbiV1
import io.github.psd2live.core.modifier.SourceArtworkViewV1
import io.github.psd2live.core.modifier.SourceLayerBoundsV1
import io.github.psd2live.core.modifier.SourceLayerSnapshotV1
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.LayerGroup
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.EyeLandmark
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.HeadAlignmentLandmark
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshLandmark
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.MouthLandmark
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Extracts, solidifies, and synchronizes first-class [MetaRigLandmarks] with live [RigIR] geometry
 * so modifiers consume `RigIR + Landmarks` directly and compose cleanly with upstream manual edits.
 */
internal object MetaRigLandmarksExtractor {
	private const val EPS = 1e-3f

	fun capture(
		analysis: PipelineAnalysis,
		config: PipelineConfig,
		layersByMesh: Map<String, String>,
		cache: PreviewMeshCache? = null,
		rig: RigIR? = null,
	): MetaRigLandmarks {
		val layersById = analysis.layers.associateBy { it.source.id.raw }
		val rigCtx = runCatching {
			RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
		}.getOrNull()
		val rigMeshesById = rig?.meshes?.associateBy { it.id }.orEmpty()
		val effectivePose = if (rig == null) emptyMap() else {
			val defaults = rig.parameters.associate { it.id to it.default }
			if (rig.restPose.isEmpty()) defaults else defaults + rig.restPose
		}

		val headAlignment = rigCtx?.headSpace?.let { hs ->
			val rad = hs.angleDegrees * PI.toFloat() / 180f
			HeadAlignmentLandmark(
				originX = hs.pivotX,
				originY = hs.pivotY,
				cosAngle = cos(rad),
				sinAngle = sin(rad),
				initialAngleZ = rigCtx.faceRig.initialAngleZ,
			)
		}

		val evaluatedWorld = lazy(LazyThreadSafetyMode.NONE) {
			rig?.let { ir ->
				runCatching {
					io.github.psd2live.format.eval.IrDeformationEvaluator.evaluate(ir, effectivePose).worldPositions
				}.getOrNull()
			}
		}

		val meshLandmarks = ArrayList<MeshLandmark>(layersByMesh.size)
		for ((meshId, layerId) in layersByMesh.entries.sortedBy { it.key }) {
			val layer = layersById[layerId] ?: continue
			val rect = rig?.let { ir -> rigMeshesById[meshId]?.let { computeWorldMeshRect(ir, it, effectivePose, evaluatedWorld) } }
				?: layer.bounds.toLandmarkRect()
			val cx = if (layer.centroidX.isFinite() && layer.opaquePixels > 0) layer.centroidX else rect.centerX
			val cy = if (layer.centroidY.isFinite() && layer.opaquePixels > 0) layer.centroidY else rect.centerY
			val group = runCatching {
				RigBuilder.inferredGroup(layer, analysis.anchors).name
			}.getOrNull()
			meshLandmarks += MeshLandmark(
				mesh = meshId,
				layer = layerId,
				semanticTag = layer.semantic.tag.name,
				side = layer.semantic.side.name,
				role = layer.semantic.role?.name,
				group = group,
				restBounds = rect,
				centroidX = cx,
				centroidY = cy,
			)
		}

		val eyes = buildEyeLandmarks(meshLandmarks, layersById, rigCtx)
		val mouth = buildMouthLandmark(meshLandmarks, layersById, rigCtx)
		val faceCenterX = rigCtx?.faceRig?.centerX ?: analysis.anchors.faceCenterX
		val faceCenterY = analysis.anchors.faceCenterY
		val headBounds = (rigCtx?.head ?: analysis.anchors.face).toLandmarkRect()
		val torsoBounds = (rigCtx?.bodyFrame ?: analysis.anchors.body).toLandmarkRect()
		val legsBounds = rigCtx?.stance?.legsFrame?.toLandmarkRect()
		val standingY = rigCtx?.let { RigBuilder.scaffoldStanding(it.stance) }
			?.let { standing -> standing.legs.maxOfOrNull { it.floorY }?.toFloat() ?: standing.frame.bottom }

		return MetaRigLandmarks(
			faceCenterX = faceCenterX,
			faceCenterY = faceCenterY,
			headBounds = headBounds,
			headAlignment = headAlignment,
			torsoBounds = torsoBounds,
			legsBounds = legsBounds,
			standingY = standingY,
			eyes = eyes,
			mouth = mouth,
			meshes = meshLandmarks,
		)
	}

	private fun seedNeutralRect(seed: JsonObject?): LandmarkRect? {
		val arr = seed?.get("neutral_bounds") as? JsonArray ?: return null
		if (arr.size != 4) return null
		val left = arr[0].jsonPrimitive.floatOrNull ?: return null
		val top = arr[1].jsonPrimitive.floatOrNull ?: return null
		val right = arr[2].jsonPrimitive.floatOrNull ?: return null
		val bottom = arr[3].jsonPrimitive.floatOrNull ?: return null
		if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
		return LandmarkRect(left, top, right, bottom)
	}

	fun meshWorldBounds(rig: RigIR): Map<String, LandmarkRect> {
		if (rig.meshes.isEmpty()) return emptyMap()
		val defaults = rig.parameters.associate { it.id to it.default }
		val effectivePose = if (rig.restPose.isEmpty()) defaults else defaults + rig.restPose
		val evaluatedWorld = lazy(LazyThreadSafetyMode.NONE) {
			runCatching {
				io.github.psd2live.format.eval.IrDeformationEvaluator.evaluate(rig, effectivePose).worldPositions
			}.getOrNull()
		}
		val result = LinkedHashMap<String, LandmarkRect>(rig.meshes.size)
		for (mesh in rig.meshes) {
			computeWorldMeshRect(rig, mesh, effectivePose, evaluatedWorld)?.let { result[mesh.id] = it }
		}
		return result
	}

	/**
	 * Anchors only per-mesh [MeshLandmark.restBounds] to [rig]'s evaluated rest-pose world bounds
	 * without perturbing the captured pixel-level `eyes`/`mouth`/`headBounds`/`faceCenter` landmarks.
	 * Used during preset initialization so fitted meshes (e.g. eye/mouth) establish a fixed point
	 * with zero feedback amplification across rebuilds.
	 */
	fun anchorMeshBounds(
		rig: RigIR,
		fallback: MetaRigLandmarks? = rig.authoring.landmarks,
	): MetaRigLandmarks? {
		val base = fallback ?: return null
		if (base.meshes.isEmpty() || rig.meshes.isEmpty()) return base
		val boundsByMesh = meshWorldBounds(rig)
		var anyChanged = false
		val updatedMeshes = base.meshes.map { lm ->
			val worldRect = boundsByMesh[lm.mesh] ?: return@map lm
			if (sameRect(worldRect, lm.restBounds)) lm
			else {
				anyChanged = true
				lm.copy(restBounds = worldRect)
			}
		}
		return if (!anyChanged) base else base.copy(meshes = updatedMeshes)
	}

	/**
	 * Synchronizes solidified [MetaRigLandmarks] with live [rig] world-space rest geometry so upstream manual
	 * mesh transforms, re-parenting, or landmark edits propagate directly to downstream modifiers.
	 */
	fun syncWithIr(
		rig: RigIR,
		fallback: MetaRigLandmarks? = rig.authoring.landmarks,
		unmodifiedBounds: Map<String, LandmarkRect> = emptyMap(),
	): MetaRigLandmarks? {
		val base = fallback ?: return null
		if (base.meshes.isEmpty() || rig.meshes.isEmpty()) return base
		val rigMeshesById = rig.meshes.associateBy { it.id }
		val defaults = rig.parameters.associate { it.id to it.default }
		val effectivePose = if (rig.restPose.isEmpty()) defaults else defaults + rig.restPose

		var anyMeshMoved = false
		var eyeMoved = false
		var mouthMoved = false
		var headMoved = false

		val evaluatedWorld = lazy(LazyThreadSafetyMode.NONE) {
			runCatching {
				io.github.psd2live.format.eval.IrDeformationEvaluator.evaluate(rig, effectivePose).worldPositions
			}.getOrNull()
		}

		val updatedMeshes = base.meshes.map { lm ->
			val irMesh = rigMeshesById[lm.mesh] ?: return@map lm
			val worldRect = computeWorldMeshRect(rig, irMesh, effectivePose, evaluatedWorld) ?: return@map lm
			if (sameRect(worldRect, lm.restBounds) ||
				(unmodifiedBounds[lm.mesh]?.let { sameRect(worldRect, it) } == true)) {
				lm
			} else {
				anyMeshMoved = true
				if (lm.semanticTag in EYE_TAGS) eyeMoved = true
				if (lm.semanticTag in MOUTH_TAGS) mouthMoved = true
				if (lm.group == LayerGroup.HEAD.name || lm.semanticTag in HEAD_FEATURE_TAGS) headMoved = true
				val nextCx = remapProportional(lm.centroidX, lm.restBounds.left, lm.restBounds.right, worldRect.left, worldRect.right)
				val nextCy = remapProportional(lm.centroidY, lm.restBounds.top, lm.restBounds.bottom, worldRect.top, worldRect.bottom)
				lm.copy(
					restBounds = worldRect,
					centroidX = nextCx,
					centroidY = nextCy,
				)
			}
		}

		if (!anyMeshMoved) return base

		val updatedEyes = if (!eyeMoved) base.eyes else recomputeEyesFromMeshes(updatedMeshes, base.eyes)
		val updatedMouth = if (!mouthMoved) base.mouth else recomputeMouthFromMeshes(updatedMeshes, base.meshes, base.mouth)
		val headMeshes = updatedMeshes.filter { it.group == LayerGroup.HEAD.name || it.semanticTag in HEAD_FEATURE_TAGS }
		val updatedHeadBounds = if (!headMoved || headMeshes.isEmpty()) base.headBounds else unionRects(headMeshes.map { it.restBounds })
		val faceMeshes = updatedMeshes.filter { it.semanticTag == SemanticTag.FACE.name }
		val nextFaceCenterX = if (headMoved && faceMeshes.isNotEmpty()) {
			val oldFaces = base.meshes.filter { it.semanticTag == SemanticTag.FACE.name }
			if (oldFaces.isNotEmpty()) {
				val dx = unionRects(faceMeshes.map { it.restBounds }).centerX - unionRects(oldFaces.map { it.restBounds }).centerX
				base.faceCenterX + dx
			} else base.faceCenterX
		} else base.faceCenterX
		val nextFaceCenterY = if (headMoved && faceMeshes.isNotEmpty()) {
			val oldFaces = base.meshes.filter { it.semanticTag == SemanticTag.FACE.name }
			if (oldFaces.isNotEmpty()) {
				val dy = unionRects(faceMeshes.map { it.restBounds }).centerY - unionRects(oldFaces.map { it.restBounds }).centerY
				base.faceCenterY + dy
			} else base.faceCenterY
		} else base.faceCenterY

		return base.copy(
			faceCenterX = nextFaceCenterX,
			faceCenterY = nextFaceCenterY,
			headBounds = updatedHeadBounds,
			eyes = updatedEyes,
			mouth = updatedMouth,
			meshes = updatedMeshes,
		)
	}

	/**
	 * Projects live [rig] geometry and solidified [MetaRigLandmarks] onto [analysis] so binding modifiers
	 * evaluate against the current stage's `RigIR + Landmarks` rather than bypassing upstream edits.
	 * Returns [analysis] identically (`===`) when no spatial or landmark delta exists.
	 */
	fun projectOntoAnalysis(
		analysis: PipelineAnalysis,
		rig: RigIR,
		layersByMesh: Map<String, String>,
		baseline: MetaRigLandmarks? = null,
		unmodifiedBounds: Map<String, LandmarkRect> = emptyMap(),
	): PipelineAnalysis {
		val synced = syncWithIr(rig, unmodifiedBounds = unmodifiedBounds) ?: return analysis
		if (baseline != null && synced == baseline) return analysis
		val byLayer = LinkedHashMap<String, MeshLandmark>()
		for (lm in synced.meshes) {
			val layerKey = lm.layer ?: layersByMesh[lm.mesh] ?: continue
			byLayer.putIfAbsent(layerKey, lm)
		}
		val baseByMesh = baseline?.meshes?.associateBy { it.mesh }.orEmpty()
		var layersChanged = false
		val projectedLayers = analysis.layers.map { cl ->
			val lm = byLayer[cl.source.id.raw] ?: return@map cl
			val baseLm = baseByMesh[lm.mesh]
			val targetBounds = lm.restBounds.toBounds()
			val targetTag = SemanticTag.entries.firstOrNull { it.name == lm.semanticTag } ?: cl.semantic.tag
			val targetSide = Side.entries.firstOrNull { it.name == lm.side } ?: cl.semantic.side
			val targetRole = lm.role?.let { r -> PartRole.entries.firstOrNull { it.name == r } }
			val boundsDiff = if (baseLm != null) !sameRect(lm.restBounds, baseLm.restBounds)
				else !sameRect(lm.restBounds, cl.bounds.toLandmarkRect())
			val centroidDiff = if (baseLm != null) abs(lm.centroidX - baseLm.centroidX) > EPS || abs(lm.centroidY - baseLm.centroidY) > EPS
				else abs(lm.centroidX - cl.centroidX) > EPS || abs(lm.centroidY - cl.centroidY) > EPS
			// Landmarks hold the classification of the import, so only their change since [baseline] applies. The rest
			// would undo what the user has set on the layer since then, such as [PartRole.PLAIN].
			val semChanged = baseLm == null || lm.semanticTag != baseLm.semanticTag || lm.side != baseLm.side || lm.role != baseLm.role
			val semDiff = semChanged && (targetTag != cl.semantic.tag || targetSide != cl.semantic.side ||
				(targetRole != null && targetRole != cl.semantic.role))
			if (!boundsDiff && !centroidDiff && !semDiff) {
				cl
			} else {
				layersChanged = true
				cl.copy(
					bounds = if (boundsDiff) targetBounds else cl.bounds,
					centroidX = if (centroidDiff) lm.centroidX else cl.centroidX,
					centroidY = if (centroidDiff) lm.centroidY else cl.centroidY,
					semantic = if (semDiff) cl.semantic.copy(tag = targetTag, side = targetSide, role = targetRole ?: cl.semantic.role) else cl.semantic,
				)
			}
		}

		val anchors = analysis.anchors
		val faceDelta = if (baseline != null) {
			abs(synced.faceCenterX - baseline.faceCenterX) > EPS || abs(synced.faceCenterY - baseline.faceCenterY) > EPS
		} else {
			abs(synced.faceCenterX - anchors.faceCenterX) > EPS || abs(synced.faceCenterY - anchors.faceCenterY) > EPS
		}
		val headRectDiff = if (baseline != null) {
			synced.headBounds != null && baseline.headBounds != null && !sameRect(synced.headBounds!!, baseline.headBounds!!)
		} else {
			synced.headBounds != null && !sameRect(synced.headBounds!!, anchors.face.toLandmarkRect())
		}
		val torsoRectDiff = if (baseline != null) {
			synced.torsoBounds != null && baseline.torsoBounds != null && !sameRect(synced.torsoBounds!!, baseline.torsoBounds!!)
		} else {
			synced.torsoBounds != null && !sameRect(synced.torsoBounds!!, anchors.body.toLandmarkRect())
		}
		if (!layersChanged && !faceDelta && !headRectDiff && !torsoRectDiff) {
			return analysis
		}

		val projectedAnchors = if (!faceDelta && !headRectDiff && !torsoRectDiff) anchors else anchors.copy(
			faceCenterX = if (faceDelta) {
				if (baseline != null) anchors.faceCenterX + (synced.faceCenterX - baseline.faceCenterX) else synced.faceCenterX
			} else anchors.faceCenterX,
			faceCenterY = if (faceDelta) {
				if (baseline != null) anchors.faceCenterY + (synced.faceCenterY - baseline.faceCenterY) else synced.faceCenterY
			} else anchors.faceCenterY,
			face = if (headRectDiff) {
				val nextHead = synced.headBounds!!
				val oldHead = baseline?.headBounds
				if (oldHead != null) Bounds(
					left = anchors.face.left + (nextHead.left - oldHead.left),
					top = anchors.face.top + (nextHead.top - oldHead.top),
					right = anchors.face.right + (nextHead.right - oldHead.right),
					bottom = anchors.face.bottom + (nextHead.bottom - oldHead.bottom),
				) else nextHead.toBounds()
			} else anchors.face,
			body = if (torsoRectDiff) {
				val nextTorso = synced.torsoBounds!!
				val oldTorso = baseline?.torsoBounds
				if (oldTorso != null) Bounds(
					left = anchors.body.left + (nextTorso.left - oldTorso.left),
					top = anchors.body.top + (nextTorso.top - oldTorso.top),
					right = anchors.body.right + (nextTorso.right - oldTorso.right),
					bottom = anchors.body.bottom + (nextTorso.bottom - oldTorso.bottom),
				) else nextTorso.toBounds()
			} else anchors.body,
		)
		val projectedCalibration = analysis.calibration?.let { cal -> projectOntoAnalysis(cal, rig, layersByMesh, baseline) }
		return analysis.copyLazyPreview(
			layers = if (layersChanged) projectedLayers else analysis.layers,
			anchors = projectedAnchors,
			calibration = projectedCalibration,
		)
	}

	/** Projects live [rig] + [MetaRigLandmarks] onto Host ABI `source_artwork/1` for external plugin modifiers. */
	fun projectSourceArtworkViewV1(
		rig: RigIR,
		base: SourceArtworkViewV1,
		layersByMesh: Map<String, String>,
		baseline: MetaRigLandmarks? = null,
		unmodifiedBounds: Map<String, LandmarkRect> = emptyMap(),
	): SourceArtworkViewV1 {
		val synced = syncWithIr(rig, unmodifiedBounds = unmodifiedBounds) ?: return base
		if (baseline != null && synced == baseline) return base
		val byLayer = LinkedHashMap<String, MeshLandmark>()
		for (lm in synced.meshes) {
			val layerKey = lm.layer ?: layersByMesh[lm.mesh] ?: continue
			byLayer.putIfAbsent(layerKey, lm)
		}
		val baseByMesh = baseline?.meshes?.associateBy { it.mesh }.orEmpty()
		var changed = false
		val updatedLayers = base.layers.map { snap ->
			val lm = byLayer[snap.layerId] ?: return@map snap
			val baseLm = baseByMesh[lm.mesh]
			val w = lm.restBounds.width.coerceAtLeast(0f)
			val h = lm.restBounds.height.coerceAtLeast(0f)
			val boundsDiff = if (baseLm != null) !sameRect(lm.restBounds, baseLm.restBounds) else {
				abs(lm.restBounds.left - snap.bounds.left) > EPS ||
					abs(lm.restBounds.top - snap.bounds.top) > EPS ||
					abs(w - snap.bounds.width) > EPS ||
					abs(h - snap.bounds.height) > EPS
			}
			val anchorDiff = if (baseLm != null) abs(lm.centroidX - baseLm.centroidX) > EPS || abs(lm.centroidY - baseLm.centroidY) > EPS
				else abs(lm.centroidX - snap.anchorX) > EPS || abs(lm.centroidY - snap.anchorY) > EPS
			val semChanged = baseLm != null &&
				(lm.semanticTag != baseLm.semanticTag || lm.side != baseLm.side || lm.role != baseLm.role)
			val nextTags = if (!semChanged && baseLm != null) snap.semanticTags else buildList {
				add(lm.semanticTag)
				if (lm.side != Side.NONE.name) add("side:${lm.side}")
				lm.role?.takeIf { it != PartRole.PLAIN.name }?.let { add("role:$it") }
			}
			val tagsDiff = nextTags != snap.semanticTags
			if (!boundsDiff && !anchorDiff && !tagsDiff) snap
			else {
				changed = true
				snap.copy(
					bounds = if (boundsDiff) SourceLayerBoundsV1(lm.restBounds.left, lm.restBounds.top, w, h) else snap.bounds,
					semanticTags = nextTags,
					anchorX = if (anchorDiff) lm.centroidX else snap.anchorX,
					anchorY = if (anchorDiff) lm.centroidY else snap.anchorY,
				)
			}
		}
		return if (!changed) base else base.copy(
			abiVersion = SourceArtworkAbiV1.ABI_VERSION,
			layers = updatedLayers,
		)
	}

	private fun computeWorldMeshRect(
		rig: RigIR,
		mesh: Mesh,
		parameters: Map<String, Float>,
		evaluatedWorld: Lazy<Map<String, FloatArray>?>? = null,
	): LandmarkRect? {
		val geo = mesh.geometry ?: return null
		val n = geo.positions.size
		if (n < 2 || n % 2 != 0) return null
		val coords: FloatArray
		val yNegated: Boolean
		if (mesh.parent == null && mesh.offsets == null && mesh.shapes.isEmpty() && mesh.influences.isEmpty()) {
			coords = geo.positions.shared()
			yNegated = false
		} else {
			val fromBatch = evaluatedWorld?.value?.get(mesh.id)
			if (fromBatch != null) {
				coords = fromBatch
				yNegated = true
			} else if (mesh.shapes.isEmpty() && mesh.influences.isEmpty()) {
				val local = io.github.psd2live.format.eval.meshLocalPosed(rig, parameters, mesh.id) ?: geo.positions.shared()
				val mapping = runCatching { meshSpaceMapping(rig, parameters, mesh.id) }.getOrNull() ?: return null
				coords = mapping.localToWorld(local)
				yNegated = true
			} else {
				coords = runCatching {
					io.github.psd2live.format.eval.IrDeformationEvaluator.evaluate(rig, parameters).worldPositions
				}.getOrNull()?.get(mesh.id) ?: return null
				yNegated = true
			}
		}
		var minX = Float.POSITIVE_INFINITY
		var minY = Float.POSITIVE_INFINITY
		var maxX = Float.NEGATIVE_INFINITY
		var maxY = Float.NEGATIVE_INFINITY
		var i = 0
		while (i < coords.size) {
			val x = coords[i]
			val y = if (yNegated) -coords[i + 1] else coords[i + 1]
			if (x.isFinite() && y.isFinite()) {
				minX = min(minX, x)
				minY = min(minY, y)
				maxX = max(maxX, x)
				maxY = max(maxY, y)
			}
			i += 2
		}
		if (!minX.isFinite() || !minY.isFinite()) return null
		return LandmarkRect(minX, minY, maxX, maxY)
	}

	private fun buildEyeLandmarks(
		meshes: List<MeshLandmark>,
		layersById: Map<String, ClassifiedLayer>,
		rigCtx: RigBuilder.RigContext?,
	): List<EyeLandmark> {
		val sides = listOf(Side.LEFT.name, Side.RIGHT.name)
		return sides.mapNotNull { side ->
			val sideEyes = meshes.filter { it.side == side && it.semanticTag in EYE_TAGS }
			if (sideEyes.isEmpty()) return@mapNotNull null
			val whites = sideEyes.filter { it.semanticTag == SemanticTag.EYEWHITE.name }
			val lashes = sideEyes.filter { it.semanticTag == SemanticTag.EYELASH.name || it.semanticTag == SemanticTag.EYE_CLOSE.name }
			val irides = sideEyes.filter { it.semanticTag == SemanticTag.IRIDES.name && it.role != PartRole.HIGHLIGHT.name }
			val whiteRect = whites.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) }
			val lashRect = lashes.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) }
			val irisRect = irides.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) }
			val anchorGroup = irides.ifEmpty { whites.ifEmpty { sideEyes } }
			val cx = anchorGroup.map { it.centroidX }.average().toFloat()
			val cy = anchorGroup.map { it.centroidY }.average().toFloat()
			val primaryLashLayer = lashes.firstNotNullOfOrNull { it.layer?.let(layersById::get) }
			val centerline = if (rigCtx != null && primaryLashLayer != null && rigCtx.faceRig.initialAngleZ == 0f) {
				runCatching {
					val cl = RigBuilder.eyelashCenterline(rigCtx.rigLayer(primaryLashLayer))
					if (cl != null && cl.isNotEmpty()) Floats.wrap(cl) else null
				}.getOrNull()
			} else null
			EyeLandmark(
				side = side,
				whiteBounds = whiteRect,
				lashBounds = lashRect,
				irisBounds = irisRect,
				centroidX = cx,
				centroidY = cy,
				centerline = centerline,
			)
		}
	}

	private fun buildMouthLandmark(
		meshes: List<MeshLandmark>,
		layersById: Map<String, ClassifiedLayer>,
		rigCtx: RigBuilder.RigContext?,
	): MouthLandmark? {
		val mouthMeshes = meshes.filter { it.semanticTag in MOUTH_TAGS }
		if (mouthMeshes.isEmpty()) return null
		val aperture = mouthMeshes.firstNotNullOfOrNull { lm ->
			val cl = lm.layer?.let(layersById::get) ?: return@firstNotNullOfOrNull null
			if (rigCtx == null) null else runCatching { RigBuilder.mouthApertureFor(rigCtx.rigLayer(cl))?.toLandmarkRect() }.getOrNull()
		} ?: unionRects(mouthMeshes.map { it.restBounds })
		val upperY = mouthMeshes.filter { it.role == PartRole.UPPER_LIP.name || it.role == PartRole.UPPER_LINE.name }.takeIf { it.isNotEmpty() }
			?.let { unionRects(it.map { m -> m.restBounds }).centerY } ?: aperture.top
		val lowerY = mouthMeshes.filter { it.role == PartRole.LOWER_LIP.name || it.role == PartRole.LOWER_LINE.name }.takeIf { it.isNotEmpty() }
			?.let { unionRects(it.map { m -> m.restBounds }).centerY } ?: aperture.bottom
		return MouthLandmark(apertureBounds = aperture, upperLipY = upperY, lowerLipY = lowerY)
	}

	private fun recomputeEyesFromMeshes(
		meshes: List<MeshLandmark>,
		previous: List<EyeLandmark>,
	): List<EyeLandmark> {
		val prevBySide = previous.associateBy { it.side }
		return listOf(Side.LEFT.name, Side.RIGHT.name).mapNotNull { side ->
			val sideEyes = meshes.filter { it.side == side && it.semanticTag in EYE_TAGS }
			if (sideEyes.isEmpty()) return@mapNotNull prevBySide[side]
			val whites = sideEyes.filter { it.semanticTag == SemanticTag.EYEWHITE.name }
			val lashes = sideEyes.filter { it.semanticTag == SemanticTag.EYELASH.name || it.semanticTag == SemanticTag.EYE_CLOSE.name }
			val irides = sideEyes.filter { it.semanticTag == SemanticTag.IRIDES.name && it.role != PartRole.HIGHLIGHT.name }
			val anchorGroup = irides.ifEmpty { whites.ifEmpty { sideEyes } }
			EyeLandmark(
				side = side,
				whiteBounds = whites.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) },
				lashBounds = lashes.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) },
				irisBounds = irides.takeIf { it.isNotEmpty() }?.let { unionRects(it.map { m -> m.restBounds }) },
				centroidX = anchorGroup.map { it.centroidX }.average().toFloat(),
				centroidY = anchorGroup.map { it.centroidY }.average().toFloat(),
				centerline = prevBySide[side]?.centerline,
			)
		}
	}

	private fun recomputeMouthFromMeshes(
		meshes: List<MeshLandmark>,
		previousMeshes: List<MeshLandmark>,
		previous: MouthLandmark?,
	): MouthLandmark? {
		val mouthMeshes = meshes.filter { it.semanticTag in MOUTH_TAGS }
		if (mouthMeshes.isEmpty()) return previous
		val aperture = unionRects(mouthMeshes.map { it.restBounds })
		val oldMouthMeshes = previousMeshes.filter { it.semanticTag in MOUTH_TAGS }
		if (previous != null && oldMouthMeshes.isNotEmpty()) {
			val oldUnion = unionRects(oldMouthMeshes.map { it.restBounds })
			val nextAperture = LandmarkRect(
				left = remapProportional(previous.apertureBounds.left, oldUnion.left, oldUnion.right, aperture.left, aperture.right),
				top = remapProportional(previous.apertureBounds.top, oldUnion.top, oldUnion.bottom, aperture.top, aperture.bottom),
				right = remapProportional(previous.apertureBounds.right, oldUnion.left, oldUnion.right, aperture.left, aperture.right),
				bottom = remapProportional(previous.apertureBounds.bottom, oldUnion.top, oldUnion.bottom, aperture.top, aperture.bottom),
			)
			val nextUpperY = remapProportional(previous.upperLipY, oldUnion.top, oldUnion.bottom, aperture.top, aperture.bottom)
			val nextLowerY = remapProportional(previous.lowerLipY, oldUnion.top, oldUnion.bottom, aperture.top, aperture.bottom)
			return MouthLandmark(apertureBounds = nextAperture, upperLipY = nextUpperY, lowerLipY = nextLowerY)
		}
		val upperY = mouthMeshes.filter { it.role == PartRole.UPPER_LIP.name || it.role == PartRole.UPPER_LINE.name }.takeIf { it.isNotEmpty() }
			?.let { unionRects(it.map { m -> m.restBounds }).centerY } ?: aperture.top
		val lowerY = mouthMeshes.filter { it.role == PartRole.LOWER_LIP.name || it.role == PartRole.LOWER_LINE.name }.takeIf { it.isNotEmpty() }
			?.let { unionRects(it.map { m -> m.restBounds }).centerY } ?: aperture.bottom
		return MouthLandmark(apertureBounds = aperture, upperLipY = upperY, lowerLipY = lowerY)
	}

	private fun remapProportional(value: Float, oldMin: Float, oldMax: Float, newMin: Float, newMax: Float): Float {
		val oldSpan = oldMax - oldMin
		if (abs(oldSpan) < 1e-4f) return newMin + (value - oldMin)
		val t = (value - oldMin) / oldSpan
		return newMin + t * (newMax - newMin)
	}

	private fun sameRect(a: LandmarkRect, b: LandmarkRect): Boolean =
		abs(a.left - b.left) <= EPS &&
			abs(a.top - b.top) <= EPS &&
			abs(a.right - b.right) <= EPS &&
			abs(a.bottom - b.bottom) <= EPS

	private fun unionRects(rects: List<LandmarkRect>): LandmarkRect {
		var l = Float.POSITIVE_INFINITY
		var t = Float.POSITIVE_INFINITY
		var r = Float.NEGATIVE_INFINITY
		var b = Float.NEGATIVE_INFINITY
		for (rect in rects) {
			l = min(l, rect.left)
			t = min(t, rect.top)
			r = max(r, rect.right)
			b = max(b, rect.bottom)
		}
		return LandmarkRect(l, t, r, b)
	}

	private fun Bounds.toLandmarkRect(): LandmarkRect = LandmarkRect(left, top, right, bottom)
	private fun LandmarkRect.toBounds(): Bounds = Bounds(left, top, right, bottom)

	private val EYE_TAGS = setOf(
		SemanticTag.EYEWHITE.name,
		SemanticTag.EYELASH.name,
		SemanticTag.EYE_CLOSE.name,
		SemanticTag.IRIDES.name,
	)
	private val MOUTH_TAGS = setOf(
		SemanticTag.MOUTH.name,
		SemanticTag.MOUTH_OPEN.name,
		SemanticTag.MOUTH_CLOSE.name,
		SemanticTag.TONGUE.name,
		SemanticTag.TOOTH_T.name,
		SemanticTag.TOOTH_B.name,
	)
	private val HEAD_FEATURE_TAGS = EYE_TAGS + MOUTH_TAGS + setOf(
		SemanticTag.FACE.name,
		SemanticTag.NOSE.name,
		SemanticTag.EARS.name,
		SemanticTag.EYEBROW.name,
		SemanticTag.FACE_DETAIL.name,
		SemanticTag.FRONT_HAIR.name,
	)
}
