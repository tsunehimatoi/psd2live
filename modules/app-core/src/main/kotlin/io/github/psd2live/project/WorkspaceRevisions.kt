/**
 * Computes deterministic canonical SHA-256 revision identities for workspace documents.
 * Encodes settings, rig edit overlays, source art, asset pools, scene state, and atlas state.
 */
package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.document.ModelSidecarSpecs
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.RuntimeExtensionSpecs
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.DeformerNode
import io.github.psd2live.document.scene.PartNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneParameterTreeNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.document.transform
import io.github.psd2live.util.IdentityWeakCache
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.ref.SoftReference
import java.lang.reflect.Modifier
import java.security.MessageDigest

/**
 * Deterministic canonical structured revision identity, shared by GUI and application commands.
 *
 * Hashes canonical binary encodings over sorted maps, sorted sets, normalized IEEE floats (`-0.0 -> +0.0`),
 * recursively key-sorted JSON trees, `AssetPool`, `SceneState`, `AtlasState`, `WorkspaceLayout`, and
 * trimmed `RigEditOverlay` directly from primitive arrays (zero boxed `JsonObject` trees for hot scene data).
 */
object WorkspaceRevisions {
	private const val FORMAT_TAG = "psd2live-canonical-revision-v4"
	private const val EXPECTED_OVERLAY_FIELDS = 22
	const val MAX_CANONICAL_BUFFER_SIZE = Int.MAX_VALUE - 8

	init {
		val actualOverlayFields = RigEditOverlay::class.java.declaredFields.count {
			!Modifier.isStatic(it.modifiers) && !it.isSynthetic && !it.name.endsWith("\$delegate")
		}
		check(actualOverlayFields == EXPECTED_OVERLAY_FIELDS) {
			"RigEditOverlay field count changed ($actualOverlayFields != $EXPECTED_OVERLAY_FIELDS); update WorkspaceRevisions canonical encoder"
		}
	}

	private val rasterDigestStripes = Array(16) { IdentityWeakCache<ByteArray, String>() }
	private fun rasterStripe(rgba: ByteArray) = rasterDigestStripes[System.identityHashCode(rgba) and 15]

	private val documentRevisionCache = IdentityWeakCache<WorkspaceDocument, String>()
	private val settingsBytesCache = IdentityWeakCache<JsonObject, ByteArray>()
	private val assetPoolDigestCache = IdentityWeakCache<AssetPool, ByteArray>()
	private val assetDigestCache = IdentityWeakCache<ImageAsset, ByteArray>()
	private val sceneDigestCache = IdentityWeakCache<SceneState, ByteArray>()
	private val meshDigestCache = IdentityWeakCache<ArtMeshNode, ByteArray>()
	private val deformerDigestCache = IdentityWeakCache<DeformerNode, ByteArray>()
	private val atlasDigestCache = IdentityWeakCache<AtlasState, ByteArray>()

	fun of(document: WorkspaceDocument): String = documentRevisionCache.getOrPut(document) {
		val digest = MessageDigest.getInstance("SHA-256")
		val settingsBytes = settingsBytesCache.getOrPut(document.settings) {
			canonicalBytes { writeJson(document.settings) }
		}
		val overlayBytes = OverlayPrefixCache.bytesOf(document.rigEdits)
		updateLengthPrefixed(digest, FORMAT_TAG.encodeToByteArray())
		updateLengthPrefixed(digest, settingsBytes)
		updateLengthPrefixed(digest, overlayBytes)
		updateLengthPrefixed(digest, encodeDocumentBody(document, cached = true))
		"revision-${hex(digest.digest())}"
	}

	/** Full uncached canonical digest; [of] always agrees with it byte-for-byte. */
	fun reference(document: WorkspaceDocument): String {
		val digest = MessageDigest.getInstance("SHA-256")
		val settingsBytes = canonicalBytes { writeJson(document.settings) }
		val overlayBytes = encodeOverlay(document.rigEdits)
		updateLengthPrefixed(digest, FORMAT_TAG.encodeToByteArray())
		updateLengthPrefixed(digest, settingsBytes)
		updateLengthPrefixed(digest, overlayBytes)
		updateLengthPrefixed(digest, encodeDocumentBody(document, cached = false))
		return "revision-${hex(digest.digest())}"
	}

	fun nextCanonicalCapacity(currentCapacity: Int, pos: Int, extra: Int): Int {
		require(extra >= 0) { "Negative buffer growth: $extra" }
		val needed = pos + extra
		if (needed < 0 || needed > MAX_CANONICAL_BUFFER_SIZE) {
			throw OutOfMemoryError("Canonical buffer exceeds maximum array size")
		}
		if (needed <= currentCapacity) return currentCapacity
		var cap = maxOf(currentCapacity, 1)
		while (cap < needed) {
			if (cap > MAX_CANONICAL_BUFFER_SIZE ushr 1) return MAX_CANONICAL_BUFFER_SIZE
			cap = cap shl 1
		}
		return cap
	}

	private fun updateLengthPrefixed(digest: MessageDigest, bytes: ByteArray) {
		val n = bytes.size
		digest.update(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
		digest.update(bytes)
	}

	private fun sha256Digest(block: CanonicalWriter.() -> Unit): ByteArray {
		val md = PackFileV3.threadLocalSha256()
		val w = CanonicalWriter()
		w.block()
		w.updateDigest(md)
		return md.digest()
	}

	private class CanonicalWriter(initialCapacity: Int = 512) {
		private var buf = ByteArray(initialCapacity)
		private var pos = 0

		private fun ensure(extra: Int) {
			val needed = pos + extra
			if (extra < 0 || needed < 0 || needed > buf.size) {
				buf = buf.copyOf(nextCanonicalCapacity(buf.size, pos, extra))
			}
		}

		fun toByteArray(): ByteArray = buf.copyOf(pos)
		fun updateDigest(md: MessageDigest) = md.update(buf, 0, pos)

		fun writeByte(v: Int) { ensure(1); buf[pos++] = v.toByte() }
		fun writeBoolean(v: Boolean) { ensure(1); buf[pos++] = if (v) 1 else 0 }

		fun writeInt(v: Int) {
			ensure(4)
			val b = buf; var p = pos
			b[p++] = (v ushr 24).toByte(); b[p++] = (v ushr 16).toByte()
			b[p++] = (v ushr 8).toByte(); b[p++] = v.toByte()
			pos = p
		}

		fun writeLong(v: Long) {
			ensure(8)
			val b = buf; var p = pos
			b[p++] = (v ushr 56).toByte(); b[p++] = (v ushr 48).toByte()
			b[p++] = (v ushr 40).toByte(); b[p++] = (v ushr 32).toByte()
			b[p++] = (v ushr 24).toByte(); b[p++] = (v ushr 16).toByte()
			b[p++] = (v ushr 8).toByte(); b[p++] = v.toByte()
			pos = p
		}

		fun writeFloat(v: Float) = writeInt(if (v == 0f) 0 else v.toRawBits())
		fun writeNullableFloat(v: Float?) { if (v == null) writeByte(0) else { writeByte(1); writeFloat(v) } }
		fun writeDouble(v: Double) = writeLong(if (v == 0.0) 0L else v.toRawBits())
		fun writeNullableBoolean(v: Boolean?) { if (v == null) writeByte(0) else { writeByte(1); writeBoolean(v) } }

		fun writeFloatArray(values: FloatArray) {
			writeInt(values.size)
			ensure(values.size * 4)
			val b = buf; var p = pos
			for (v in values) {
				val bits = if (v == 0f) 0 else v.toRawBits()
				b[p++] = (bits ushr 24).toByte(); b[p++] = (bits ushr 16).toByte()
				b[p++] = (bits ushr 8).toByte(); b[p++] = bits.toByte()
			}
			pos = p
		}

		fun writeNullableFloatArray(values: FloatArray?) {
			if (values == null) writeByte(0) else { writeByte(1); writeFloatArray(values) }
		}

		fun writeIntArray(values: IntArray) {
			writeInt(values.size)
			ensure(values.size * 4)
			val b = buf; var p = pos
			for (v in values) {
				b[p++] = (v ushr 24).toByte(); b[p++] = (v ushr 16).toByte()
				b[p++] = (v ushr 8).toByte(); b[p++] = v.toByte()
			}
			pos = p
		}

		fun writeRaw(bytes: ByteArray) {
			val n = bytes.size
			ensure(n)
			System.arraycopy(bytes, 0, buf, pos, n)
			pos += n
		}

		fun writeBytes(bytes: ByteArray) { writeInt(bytes.size); writeRaw(bytes) }

		fun writeString(s: String) {
			val n = s.length
			var ascii = true
			for (i in 0 until n) if (s[i].code >= 0x80) { ascii = false; break }
			if (ascii) {
				writeInt(n)
				ensure(n)
				val b = buf; var p = pos
				for (i in 0 until n) b[p++] = s[i].code.toByte()
				pos = p
			} else {
				writeBytes(s.encodeToByteArray())
			}
		}

		fun writeNullableString(s: String?) {
			if (s == null) writeByte(0) else { writeByte(1); writeString(s) }
		}

		fun writeSortedStringSet(values: Set<String>) {
			val sorted = values.sorted()
			writeInt(sorted.size)
			for (item in sorted) writeString(item)
		}

		fun writeStringList(values: List<String>) {
			writeInt(values.size)
			for (item in values) writeString(item)
		}

		fun writeSortedFloatMap(values: Map<String, Float>) {
			val sorted = values.entries.sortedBy { it.key }
			writeInt(sorted.size)
			for ((k, v) in sorted) { writeString(k); writeFloat(v) }
		}

		fun writeJson(element: JsonElement) {
			when (element) {
				is JsonNull -> writeByte(0)
				is JsonPrimitive -> {
					if (element.isString) {
						writeByte(1); writeString(element.content)
					} else {
						val c = element.content
						if (c.equals("true", ignoreCase = true)) { writeByte(2); writeBoolean(true) }
						else if (c.equals("false", ignoreCase = true)) { writeByte(2); writeBoolean(false) }
						else {
							var isFloatSyntax = false
							for (i in 0 until c.length) {
								val ch = c[i]
								if (ch == '.' || ch == 'e' || ch == 'E') { isFloatSyntax = true; break }
							}
							if (!isFloatSyntax) {
								c.toLongOrNull()?.let { writeByte(3); writeLong(it); return }
							}
							val d = c.toDoubleOrNull()
							if (d != null && d.isFinite()) { writeByte(4); writeDouble(d) }
							else { writeByte(5); writeString(c) }
						}
					}
				}
				is JsonArray -> {
					writeByte(6); writeInt(element.size)
					for (child in element) writeJson(child)
				}
				is JsonObject -> {
					writeByte(7)
					val sorted = element.entries.sortedBy { it.key }
					writeInt(sorted.size)
					for ((k, v) in sorted) { writeString(k); writeJson(v) }
				}
			}
		}
	}

	private inline fun canonicalBytes(block: CanonicalWriter.() -> Unit): ByteArray =
		CanonicalWriter().apply(block).toByteArray()

	/** Canonical structured encoding of all 22 durable fields of [RigEditOverlay]. */
	private fun encodeOverlay(rig: RigEditOverlay): ByteArray = canonicalBytes {
		if (rig.skeleton == null) writeByte(0) else { writeByte(1); writeJson(rig.skeleton.toJson()) }
		writeInt(rig.physicsEdits.size)
		for (p in rig.physicsEdits) writeJson(p.toJson())
		writeSortedStringSet(rig.disabledPhysicsIds)
		writeStringList(rig.physicsOrder)
		writeInt(rig.physicsFps)
		writeInt(rig.swingEdits.size)
		for (sw in rig.swingEdits) writeJson(sw.toJson())
		writeInt(rig.motionClips.size)
		for (mc in rig.motionClips) writeJson(MotionData.toJson(mc))
		val sortedSources = rig.motionSources.toSortedMap()
		writeInt(sortedSources.size)
		for ((k, v) in sortedSources) { writeString(k); writeJson(v) }
		writeJson(MotionPresetSettings.toJson(rig.motionPresets))
		writeInt(rig.simEdits.size)
		for (sim in rig.simEdits) writeJson(sim.toJson())
		writeInt(rig.interiorEffects.size)
		for (ie in rig.interiorEffects) writeJson(ie.toJson())
		writeInt(rig.hitAreas.size)
		for (ha in rig.hitAreas) writeJson(RigHitAreaSpec.toJson(ha))
		if (rig.expressions == null) writeByte(0) else {
			writeByte(1)
			writeInt(rig.expressions.size)
			for (ex in rig.expressions) writeJson(ModelSidecarSpecs.toJson(ex))
		}
		if (rig.pose == null) writeByte(0) else { writeByte(1); writeJson(ModelSidecarSpecs.toJson(rig.pose)) }
		if (rig.modifierStack == null) writeByte(0) else { writeByte(1); writeJson(rig.modifierStack) }
		val sortedTouch = rig.touchPolicies.toSortedMap()
		writeInt(sortedTouch.size)
		for ((k, v) in sortedTouch) { writeString(k); writeInt(v) }
		writeInt(rig.meshColliders.size)
		for (mc in rig.meshColliders) writeJson(RuntimeExtensionSpecs.meshColliderToJson(mc))
		writeInt(rig.dynamicSurfaces.size)
		for (ds in rig.dynamicSurfaces) writeJson(RuntimeExtensionSpecs.surfaceToJson(ds))
		val lg = rig.logicGraph?.takeIf { !it.isEmpty }
		if (lg == null) writeByte(0) else { writeByte(1); writeJson(RuntimeExtensionSpecs.logicGraphToJson(lg)) }
		writeInt(rig.colliders.size)
		for (col in rig.colliders) writeJson(RuntimeExtensionSpecs.colliderToJson(col))
		val lm = rig.landmarks
		if (lm == null) writeByte(0) else {
			writeByte(1)
			writeJson(io.github.psd2live.document.MetaRigLandmarksJson.toJson(lm))
		}
		writeInt(rig.generatorOverrides.size)
		for (ov in rig.generatorOverrides) writeJson(ov)
	}

	private fun CanonicalWriter.writePixelData(px: io.github.psd2live.document.asset.AssetPixelData) {
		writeInt(px.width); writeInt(px.height)
		when (px) {
			is DirectRasterPixelData -> writeString(rasterDigest(px.raster.rgba))
			is EncodedPngPixelData -> writeString(px.pngSha256)
			else -> writeString(px.sha256)
		}
	}

	private fun CanonicalWriter.writeSourceArt(source: SourceArt) {
		writeInt(source.widthPx)
		writeInt(source.heightPx)
		writeInt(source.groups.size)
		for (group in source.groups) {
			writeString(group.path); writeString(group.name)
			writeBoolean(group.visible); writeFloat(group.opacity)
			writeBoolean(group.clipped); writeString(group.blend.name); writeBoolean(group.passThrough)
		}
		writeInt(source.layers.size)
		for (layer in source.layers) {
			writeString(layer.id.raw); writeBoolean(layer.idIsStable)
			writeString(layer.name); writeString(layer.groupPath)
			writeString(layer.kind.name); writeBoolean(layer.visible); writeInt(layer.order)
			writeInt(layer.bounds.left); writeInt(layer.bounds.top)
			writeInt(layer.bounds.width); writeInt(layer.bounds.height)
			writeFloat(layer.opacity); writeBoolean(layer.clipped); writeString(layer.blend.name)
			writeBoolean(layer.channelMask.red); writeBoolean(layer.channelMask.green)
			writeBoolean(layer.channelMask.blue); writeBoolean(layer.channelMask.alpha)
			val backed = layer as? AssetBackedSourceLayer
			if (backed != null) {
				writeInt(-1)
				writeString(backed.assetId.raw)
				writePixelData(backed.pixels)
			} else {
				val raster = layer.raster
				writeInt(raster.width); writeInt(raster.height)
				writeString(rasterDigest(raster.rgba))
			}
			val rect = layer.storedCanvasRect
			if (rect == null) writeByte(0) else {
				writeByte(1); writeFloat(rect.left); writeFloat(rect.top); writeFloat(rect.width); writeFloat(rect.height)
			}
			val xf = layer.transform.takeUnless { it.isIdentity }
			if (xf == null) writeByte(0) else {
				writeByte(1)
				val elems = xf.toList()
				writeInt(elems.size)
				for (v in elems) writeFloat(v)
			}
		}
	}

	private fun digestOfAsset(asset: ImageAsset): ByteArray = sha256Digest {
		writeString(asset.id.raw); writeString(asset.name); writeNullableString(asset.folderId)
		writeString(asset.kind.name); writeString(asset.origin.name)
		writePixelData(asset.pixels)
		val hd = asset.hdOriginal
		if (hd == null) writeByte(0) else {
			writeByte(1); writePixelData(hd); writeNullableString(asset.hdOriginalAssetId?.raw)
		}
		val pl = asset.defaultPlacement
		if (pl == null) writeByte(0) else {
			writeByte(1); writeFloat(pl.left); writeFloat(pl.top); writeFloat(pl.width); writeFloat(pl.height)
		}
		writeInt(asset.placementWidth); writeInt(asset.placementHeight)
		writeNullableString(asset.svg)
		writeSortedStringSet(asset.tags)
		writeString(asset.sourceUri)
		writeFloat(asset.opacity); writeBoolean(asset.visible); writeBoolean(asset.defaultReference)
	}

	private fun digestOfAssetPool(pool: AssetPool, cached: Boolean): ByteArray = sha256Digest {
		writeInt(pool.folders.size)
		for (f in pool.folders) {
			writeString(f.id); writeString(f.name); writeNullableString(f.parentId)
			writeSortedStringSet(f.tags); writeString(f.origin); writeBoolean(f.systemReadOnly)
		}
		writeInt(pool.assets.size)
		for (a in pool.assets) {
			writeRaw(if (cached) assetDigestCache.getOrPut(a) { digestOfAsset(a) } else digestOfAsset(a))
		}
	}

	private fun digestOfMesh(m: ArtMeshNode): ByteArray = sha256Digest {
		writeString(m.id); writeString(m.name); writeString(m.assetId.raw); writeNullableString(m.layerId)
		writeFloatArray(m.restPositions); writeFloatArray(m.assetUvs); writeIntArray(m.indices)
		writeNullableString(m.parentDeformerId); writeNullableString(m.partId)
		writeFloat(m.drawOrder); writeFloat(m.opacity); writeStringList(m.maskedBy)
		writeBoolean(m.invertMask); writeString(m.blendMode); writeBoolean(m.visible)
		writeBoolean(m.locked); writeString(m.userData)
		if (m.meshingExplicit) {
			writeBoolean(true)
			writeIntArray(m.meshingUserEdges)
			writeIntArray(m.meshingSupportEdges)
		}
	}

	private fun digestOfDeformer(d: DeformerNode): ByteArray = sha256Digest {
		when (d) {
			is WarpDeformerNode -> {
				writeByte(1)
				writeString(d.id); writeString(d.name); writeNullableString(d.parentDeformerId); writeNullableString(d.partId)
				writeInt(d.rows); writeInt(d.columns); writeFloatArray(d.controlPoints)
				writeFloat(d.opacity); writeBoolean(d.visible); writeBoolean(d.locked); writeBoolean(d.isQuadTransform)
				writeInt(d.bezierRows); writeInt(d.bezierColumns)
				val sorted = d.bezierControlsByKey.entries.sortedBy { it.key }
				writeInt(sorted.size)
				for ((k, bc) in sorted) {
					writeString(k); writeInt(bc.rows); writeInt(bc.columns)
					writeInt(bc.anchors.size)
					for (a in bc.anchors) { writeInt(a.row); writeInt(a.col); writeFloat(a.x); writeFloat(a.y) }
					writeInt(bc.handles.size)
					for (h in bc.handles) { writeInt(h.row); writeInt(h.col); writeString(h.dir); writeFloat(h.x); writeFloat(h.y) }
					writeFloatArray(bc.residual); writeString(bc.basisFingerprint)
				}
			}
			is RotationDeformerNode -> {
				writeByte(2)
				writeString(d.id); writeString(d.name); writeNullableString(d.parentDeformerId); writeNullableString(d.partId)
				writeFloat(d.originX); writeFloat(d.originY); writeFloat(d.angle); writeFloat(d.scale)
				writeFloat(d.opacity); writeBoolean(d.visible); writeBoolean(d.locked)
				writeFloat(d.baseAngle); writeBoolean(d.flipX); writeBoolean(d.flipY)
			}
		}
	}

	private fun CanonicalWriter.writeChildRef(c: SceneChildRef) = when (c) {
		is SceneChildRef.PartRef -> { writeByte(1); writeString(c.id) }
		is SceneChildRef.MeshRef -> { writeByte(2); writeString(c.id) }
	}

	private fun CanonicalWriter.writeParamTree(node: SceneParameterTreeNode) {
		when (node) {
			is SceneParameterTreeNode.ParamRef -> { writeByte(1); writeString(node.id) }
			is SceneParameterTreeNode.GroupNode -> {
				writeByte(2)
				writeString(node.id); writeString(node.name); writeBoolean(node.initiallyOpen)
				writeNullableString(node.labelColorKind)
				if (node.labelColorArgb == null) writeByte(0) else { writeByte(1); writeInt(node.labelColorArgb) }
				writeInt(node.children.size)
				for (ch in node.children) writeParamTree(ch)
			}
		}
	}

	private fun CanonicalWriter.writeKeyform(kf: SceneKeyformEntry) {
		writeByte(kf.targetKind.ordinal); writeString(kf.targetId)
		writeSortedFloatMap(kf.coordinate)
		writeNullableFloatArray(kf.vertexDeltas)
		writeNullableFloatArray(kf.controlPoints)
		writeNullableFloat(kf.originX); writeNullableFloat(kf.originY)
		writeNullableFloat(kf.angle); writeNullableFloat(kf.scale)
		writeNullableFloat(kf.opacity); writeNullableFloat(kf.drawOrder)
		writeNullableFloatArray(kf.multiplyColor); writeNullableFloatArray(kf.screenColor)
		writeNullableFloat(kf.glueIntensity)
		writeNullableBoolean(kf.flipX); writeNullableBoolean(kf.flipY)
	}

	private fun CanonicalWriter.writePart(p: PartNode) {
		writeString(p.id); writeString(p.name); writeNullableString(p.parentPartId)
		writeBoolean(p.visible); writeBoolean(p.locked)
		writeInt(p.children.size)
		for (ch in p.children) writeChildRef(ch)
	}

	private fun digestOfSceneState(scene: SceneState, cached: Boolean): ByteArray = sha256Digest {
		writeInt(scene.canvasWidth); writeInt(scene.canvasHeight)
		writeNullableFloat(scene.worldOriginX); writeNullableFloat(scene.worldOriginY); writeNullableFloat(scene.pixelsPerUnit)
		writeNullableString(scene.rootPartId)
		writeInt(scene.parts.size); for (p in scene.parts) writePart(p)
		writeInt(scene.deformers.size)
		for (d in scene.deformers) writeRaw(if (cached) deformerDigestCache.getOrPut(d) { digestOfDeformer(d) } else digestOfDeformer(d))
		writeInt(scene.meshes.size)
		for (m in scene.meshes) writeRaw(if (cached) meshDigestCache.getOrPut(m) { digestOfMesh(m) } else digestOfMesh(m))
		writeInt(scene.rootChildren.size); for (ch in scene.rootChildren) writeChildRef(ch)
		writeInt(scene.parameters.size)
		for (p in scene.parameters) {
			writeString(p.id); writeString(p.name); writeFloat(p.min); writeFloat(p.max)
			writeFloat(p.default); writeBoolean(p.repeat); writeString(p.kind)
		}
		writeInt(scene.keyforms.size); for (kf in scene.keyforms) writeKeyform(kf)
		writeInt(scene.glues.size)
		for (g in scene.glues) {
			writeString(g.id); writeString(g.meshA); writeString(g.meshB); writeFloat(g.intensity)
			writeInt(g.pairs.size)
			for (pr in g.pairs) { writeInt(pr.indexA); writeInt(pr.indexB); writeFloat(pr.weightA); writeFloat(pr.weightB) }
		}
		writeInt(scene.deformPaths.size)
		for (dp in scene.deformPaths) {
			writeString(dp.id); writeString(dp.meshId); writeFloat(dp.width); writeFloat(dp.hardness)
			writeBoolean(dp.closed); writeInt(dp.editLevel); writeInt(dp.points.size)
			for (pt in dp.points) {
				writeInt(pt.a); writeInt(pt.b); writeInt(pt.c)
				writeFloat(pt.wa); writeFloat(pt.wb); writeFloat(pt.wc); writeBoolean(pt.corner)
			}
		}
		writeInt(scene.vertexGroups.size)
		for (vg in scene.vertexGroups) { writeString(vg.name); writeString(vg.meshId); writeString(vg.kind); writeFloatArray(vg.weights) }
		writeInt(scene.layers.size)
		for (l in scene.layers) {
			writeString(l.id.raw); writeString(l.assetId.raw); writeString(l.name); writeString(l.groupPath)
			writeString(l.kind.name); writeBoolean(l.visible); writeInt(l.order)
			writeInt(l.bounds.left); writeInt(l.bounds.top); writeInt(l.bounds.width); writeInt(l.bounds.height)
			writeFloat(l.opacity); writeBoolean(l.clipped); writeString(l.blend.name)
			writeBoolean(l.channelMask.red); writeBoolean(l.channelMask.green)
			writeBoolean(l.channelMask.blue); writeBoolean(l.channelMask.alpha)
			val r = l.rect
			if (r == null) writeByte(0) else { writeByte(1); writeFloat(r.left); writeFloat(r.top); writeFloat(r.width); writeFloat(r.height) }
			val xf = l.layerTransform?.takeUnless { it.isIdentity }
			if (xf == null) writeByte(0) else { writeByte(1); xf.toList().let { el -> writeInt(el.size); el.forEach(::writeFloat) } }
			writeBoolean(l.idIsStable); writeBoolean(l.derived); writeByte(l.role.ordinal); writeBoolean(l.locked)
		}
		writeInt(scene.references.size)
		for (rf in scene.references) {
			writeString(rf.id); writeString(rf.assetId.raw)
			writeFloat(rf.rect.left); writeFloat(rf.rect.top); writeFloat(rf.rect.width); writeFloat(rf.rect.height)
			writeFloat(rf.opacity); writeBoolean(rf.visible); writeFloat(rf.rotation)
			writeBoolean(rf.locked); writeBoolean(rf.under); writeInt(rf.pins.size)
			for (pin in rf.pins) writeSortedFloatMap(pin)
		}
		writeInt(scene.hitAreas.size); for (ha in scene.hitAreas) writeJson(RigHitAreaSpec.toJson(ha))
		writeInt(scene.motions.size); for (mc in scene.motions) writeJson(MotionData.toJson(mc))
		writeInt(scene.physics.size); for (ph in scene.physics) writeJson(ph.toJson())
		writeInt(scene.parameterTree.size); for (pt in scene.parameterTree) writeParamTree(pt)
		writeInt(scene.parameterLinks.size); for (pl in scene.parameterLinks) { writeString(pl.horizontal); writeString(pl.vertical) }
		writeInt(scene.authoredParameterRoles.size); for (rl in scene.authoredParameterRoles) { writeString(rl.role); writeStringList(rl.parameters) }
		writeSortedFloatMap(scene.authoredRestPose)
		writeStringList(scene.authoredVirtualBones)
	}

	private fun CanonicalWriter.writeAtlasConfig(c: AtlasPackConfig) {
		writeInt(c.pageSize); writeInt(c.maxPages); writeInt(c.safetyMarginPx)
		writeBoolean(c.bleedEdgeColors); writeString(c.rotationMode.name)
		writeBoolean(c.compressUniformRegions); writeBoolean(c.allowHollowNesting)
		writeBoolean(c.shrinkTailPage); writeInt(c.cellSizePx)
	}

	private fun CanonicalWriter.writeAtlasPlan(plan: AtlasLayoutPlan) {
		writeString(plan.mode.name); writeAtlasConfig(plan.config); writeFloat(plan.fit)
		writeInt(plan.pages.size)
		for (pg in plan.pages) { writeInt(pg.index); writeInt(pg.width); writeInt(pg.height) }
		writeInt(plan.placements.size)
		for ((id, p) in plan.placements) {
			writeString(id); writeString(p.islandId); writeString(p.assetId.raw)
			writeStringList(p.meshIds); writeInt(p.page); writeInt(p.x); writeInt(p.y)
			writeInt(p.width); writeInt(p.height); writeInt(p.sourceX); writeInt(p.sourceY)
			writeInt(p.sourceWidth); writeInt(p.sourceHeight); writeFloat(p.scaleX); writeFloat(p.scaleY)
			writeFloat(p.rotationDeg); writeString(p.kind.name); writeInt(p.collapsedRgba)
			writeInt(p.safetyMarginPx); writeFloat(p.rotatedOffsetX); writeFloat(p.rotatedOffsetY)
			writeBoolean(p.shaped)
		}
		writeStringList(plan.notices)
		writeInt(plan.lockedConflicts.size)
		for (lc in plan.lockedConflicts) { writeString(lc.islandId); writeString(lc.reason) }
	}

	private fun digestOfAtlasState(state: AtlasState): ByteArray = sha256Digest {
		writeString(state.mode.name)
		writeAtlasConfig(state.config)
		val nonDefault = state.overrides.filterValues { !it.isDefault }.toSortedMap()
		writeInt(nonDefault.size)
		for ((k, ov) in nonDefault) { writeString(k); writeFloat(ov.density); writeBoolean(ov.locked); writeNullableBoolean(ov.shaped) }
		val plan = state.plan
		if (plan == null) writeByte(0) else { writeByte(1); writeAtlasPlan(plan) }
	}

	private fun encodeDocumentBody(document: WorkspaceDocument, cached: Boolean): ByteArray = canonicalBytes {
		writeSourceArt(document.source)

		val vis = document.layerVisibility.toSortedMap()
		writeInt(vis.size)
		for ((k, v) in vis) { writeString(k); writeBoolean(v) }

		val ov = document.layerOverrides.toSortedMap()
		writeInt(ov.size)
		for ((k, v) in ov) {
			writeString(k)
			writeString(v.type.name); writeString(v.tag.name); writeString(v.side.name)
			writeString(v.parameter); writeInt(v.switchId); writeNullableString(v.role?.name)
		}

		val po = document.parentOverrides.toSortedMap()
		writeInt(po.size)
		for ((k, v) in po) { writeString(k); writeNullableString(v) }

		val mo = document.meshOverrides.toSortedMap()
		writeInt(mo.size)
		for ((k, s) in mo) {
			writeString(k)
			writeFloat(s.outerMargin); writeString(s.edgeMode.name); writeFloat(s.edgeWidth)
			writeFloat(s.maxEdgeDistance); writeFloat(s.interiorDensity); writeString(s.fillAlgorithm.name)
			writeBoolean(s.suppressBoundaryDiagonals)
			writeJson(WorkspaceSettingsCodec.encodeFillParameters(s.fillParameters))
			writeFloat(s.wrap)
			if (s.alphaCoverage == null) writeByte(0) else { writeByte(1); writeBoolean(s.alphaCoverage) }
			if (s.alphaThreshold == null) writeByte(0) else { writeByte(1); writeInt(s.alphaThreshold) }
		}

		writeString(WorkspaceLayoutCodec.canonical(document.layout))
		if (document.assets.isEmpty) writeByte(0) else {
			writeByte(1)
			writeRaw(if (cached) assetPoolDigestCache.getOrPut(document.assets) { digestOfAssetPool(document.assets, true) }
				else digestOfAssetPool(document.assets, false))
		}
		if (document.scene == SceneState.Empty) writeByte(0) else {
			writeByte(1)
			writeRaw(if (cached) sceneDigestCache.getOrPut(document.scene) { digestOfSceneState(document.scene, true) }
				else digestOfSceneState(document.scene, false))
		}
		if (document.atlas == DEFAULT_ATLAS_STATE) writeByte(0) else {
			writeByte(1)
			writeRaw(if (cached) atlasDigestCache.getOrPut(document.atlas) { digestOfAtlasState(document.atlas) }
				else digestOfAtlasState(document.atlas))
		}
	}

	private val DEFAULT_ATLAS_STATE = AtlasState()

	/** SHA-256 of an immutable raster, cached by array identity. */
	fun rasterDigest(rgba: ByteArray): String = rasterStripe(rgba).getOrPut(rgba) {
		io.github.psd2live.util.StageProfiler.threadStage("raster: SHA-256") { sha256(rgba) }
	}

	/** Records [digest] as [rgba]'s SHA-256 when the caller has just verified it. */
	fun seedRasterDigest(rgba: ByteArray, digest: String) { rasterStripe(rgba).put(rgba, digest) }

	fun sha256(value: ByteArray): String = PackFileV3.sha256Hex(value)
	fun hex(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(bytes)

	/** Caches canonical overlay bytes by the reference identity of [RigEditOverlay]'s 22 fields. */
	private object OverlayPrefixCache {
		class Entry(val values: Array<Any?>, val bytes: ByteArray)

		private const val CACHED = 8
		private val recent = ArrayDeque<SoftReference<Entry>>()

		private fun snapshotValues(rig: RigEditOverlay): Array<Any?> = arrayOf(
			rig.skeleton, rig.physicsEdits, rig.disabledPhysicsIds, rig.physicsOrder, rig.physicsFps,
			rig.swingEdits, rig.motionClips, rig.motionSources, rig.motionPresets, rig.simEdits,
			rig.interiorEffects, rig.hitAreas, rig.expressions, rig.pose, rig.modifierStack,
			rig.touchPolicies, rig.meshColliders, rig.dynamicSurfaces, rig.logicGraph, rig.colliders,
			rig.landmarks, rig.generatorOverrides,
		)

		private fun same(a: Any?, b: Any?): Boolean = a === b || ((a is Number || a is Boolean || a is Char) && a == b)

		fun bytesOf(rig: RigEditOverlay): ByteArray {
			val values = snapshotValues(rig)
			synchronized(recent) {
				val it = recent.iterator()
				while (it.hasNext()) {
					val entry = it.next().get()
					if (entry == null) { it.remove(); continue }
					if (values.indices.all { idx -> same(entry.values[idx], values[idx]) }) return entry.bytes
				}
			}
			val encoded = encodeOverlay(rig)
			synchronized(recent) {
				recent.addFirst(SoftReference(Entry(values, encoded)))
				while (recent.size > CACHED) recent.removeLast()
			}
			return encoded
		}
	}
}
