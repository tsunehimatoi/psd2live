package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.document.*
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.util.IdentityWeakCache
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.lang.ref.SoftReference
import java.lang.reflect.Modifier
import java.security.MessageDigest

/**
 * Deterministic canonical structured revision identity, shared by GUI and application commands.
 *
 * Replaces fragile `data class.toString()` + `lastIndexOf` string slicing with length-prefixed canonical
 * binary encoding over sorted maps, sorted sets, normalized IEEE floats (`-0.0 -> +0.0`), and recursively
 * key-sorted JSON trees. [of] uses an incremental [MessageDigest.clone] chain across `authoringJournal`
 * appends and always produces the exact same SHA-256 digest as [reference].
 */
internal object WorkspaceRevisions {
	private const val FORMAT_TAG = "psd2live-canonical-revision-v2"
	private const val EXPECTED_OVERLAY_FIELDS = 36
	internal const val MAX_CANONICAL_BUFFER_SIZE = Int.MAX_VALUE - 8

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

	private val seedCanonicalStripes = Array(16) { IdentityWeakCache<JsonObject, SoftReference<ByteArray>>() }
	private fun canonicalSeedBytes(seed: JsonObject): ByteArray {
		val stripe = seedCanonicalStripes[System.identityHashCode(seed) and 15]
		stripe.getOrPut(seed) { SoftReference(canonicalBytes { writeJson(seed) }) }.get()?.let { return it }
		return canonicalBytes { writeJson(seed) }.also { stripe.put(seed, SoftReference(it)) }
	}

	fun of(document: WorkspaceDocument): String = JournalCheckpoints.of(document)

	/** Full uncached canonical digest; [of] must always agree with it byte-for-byte. */
	internal fun reference(document: WorkspaceDocument): String {
		val digest = MessageDigest.getInstance("SHA-256")
		val settingsBytes = canonicalBytes { writeJson(document.settings) }
		val overlayPrefix = encodeOverlayNonJournal(document.rigEdits, useSeedCache = false)
		updateHeader(digest, settingsBytes, overlayPrefix)
		val journal = document.rigEdits.authoringJournal
		for (entry in journal) {
			updateLengthPrefixed(digest, JournalEntryCanonical.bytes(entry))
		}
		updateLengthPrefixed(digest, encodeJournalCountAndTail(journal.size, document))
		return "revision-${hex(digest.digest())}"
	}

	internal fun nextCanonicalCapacity(currentCapacity: Int, pos: Int, extra: Int): Int {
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

	private fun updateHeader(digest: MessageDigest, settingsBytes: ByteArray, overlayPrefix: ByteArray) {
		updateLengthPrefixed(digest, FORMAT_TAG.encodeToByteArray())
		updateLengthPrefixed(digest, settingsBytes)
		updateLengthPrefixed(digest, overlayPrefix)
	}

	private fun updateLengthPrefixed(digest: MessageDigest, bytes: ByteArray) {
		val n = bytes.size
		digest.update(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
		digest.update(bytes)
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

		fun writeByte(v: Int) {
			ensure(1)
			buf[pos++] = v.toByte()
		}

		fun writeBoolean(v: Boolean) {
			ensure(1)
			buf[pos++] = if (v) 1 else 0
		}

		fun writeInt(v: Int) {
			ensure(4)
			val b = buf
			var p = pos
			b[p++] = (v ushr 24).toByte()
			b[p++] = (v ushr 16).toByte()
			b[p++] = (v ushr 8).toByte()
			b[p++] = v.toByte()
			pos = p
		}

		fun writeLong(v: Long) {
			ensure(8)
			val b = buf
			var p = pos
			b[p++] = (v ushr 56).toByte()
			b[p++] = (v ushr 48).toByte()
			b[p++] = (v ushr 40).toByte()
			b[p++] = (v ushr 32).toByte()
			b[p++] = (v ushr 24).toByte()
			b[p++] = (v ushr 16).toByte()
			b[p++] = (v ushr 8).toByte()
			b[p++] = v.toByte()
			pos = p
		}

		fun writeFloat(v: Float) {
			val bits = if (v == 0f) 0 else v.toRawBits()
			writeInt(bits)
		}

		fun writeDouble(v: Double) {
			val bits = if (v == 0.0) 0L else v.toRawBits()
			writeLong(bits)
		}

		fun writeRaw(bytes: ByteArray) {
			val n = bytes.size
			ensure(n)
			System.arraycopy(bytes, 0, buf, pos, n)
			pos += n
		}

		fun writeBytes(bytes: ByteArray) {
			writeInt(bytes.size)
			writeRaw(bytes)
		}

		fun writeString(s: String) {
			val n = s.length
			var ascii = true
			for (i in 0 until n) {
				if (s[i].code >= 0x80) { ascii = false; break }
			}
			if (ascii) {
				writeInt(n)
				ensure(n)
				val b = buf
				var p = pos
				for (i in 0 until n) b[p++] = s[i].code.toByte()
				pos = p
			} else {
				writeBytes(s.encodeToByteArray())
			}
		}

		fun writeNullableString(s: String?) {
			if (s == null) writeByte(0) else {
				writeByte(1)
				writeString(s)
			}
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

		fun writeSortedStringMap(values: Map<String, String>) {
			val sorted = values.toSortedMap()
			writeInt(sorted.size)
			for ((k, v) in sorted) {
				writeString(k)
				writeString(v)
			}
		}

		fun writeJson(element: JsonElement) {
			when (element) {
				is JsonNull -> writeByte(0)
				is JsonPrimitive -> {
					if (element.isString) {
						writeByte(1)
						writeString(element.content)
					} else {
						val c = element.content
						if (c.equals("true", ignoreCase = true)) {
							writeByte(2)
							writeBoolean(true)
						} else if (c.equals("false", ignoreCase = true)) {
							writeByte(2)
							writeBoolean(false)
						} else {
							var isFloatSyntax = false
							for (i in 0 until c.length) {
								val ch = c[i]
								if (ch == '.' || ch == 'e' || ch == 'E') {
									isFloatSyntax = true
									break
								}
							}
							if (!isFloatSyntax) {
								val l = c.toLongOrNull()
								if (l != null) {
									writeByte(3)
									writeLong(l)
									return
								}
							}
							val d = c.toDoubleOrNull()
							if (d != null && d.isFinite()) {
								writeByte(4)
								writeDouble(d)
							} else {
								writeByte(5)
								writeString(c)
							}
						}
					}
				}
				is JsonArray -> {
					writeByte(6)
					writeInt(element.size)
					for (child in element) writeJson(child)
				}
				is JsonObject -> {
					writeByte(7)
					val sorted = element.entries.sortedBy { it.key }
					writeInt(sorted.size)
					for ((k, v) in sorted) {
						writeString(k)
						writeJson(v)
					}
				}
			}
		}
	}

	private inline fun canonicalBytes(block: CanonicalWriter.() -> Unit): ByteArray =
		CanonicalWriter().apply(block).toByteArray()

	private fun CanonicalWriter.writeTargetRef(ref: RigTargetRef) {
		writeString(ref.kind.name)
		writeString(ref.id)
		writeNullableString(ref.secondaryId)
		writeNullableString(ref.glueId)
	}

	private fun CanonicalWriter.writeChannelsEdit(ch: RigKeyformChannelsEdit?) {
		if (ch == null) {
			writeByte(0)
			return
		}
		writeByte(1)
		if (ch.opacity == null) writeByte(0) else { writeByte(1); writeFloat(ch.opacity!!) }
		if (ch.drawOrder == null) writeByte(0) else { writeByte(1); writeFloat(ch.drawOrder!!) }
		if (ch.multiplyColor == null) writeByte(0) else {
			writeByte(1)
			val mc = ch.multiplyColor!!
			writeInt(mc.size)
			for (v in mc) writeFloat(v)
		}
		if (ch.screenColor == null) writeByte(0) else {
			writeByte(1)
			val sc = ch.screenColor!!
			writeInt(sc.size)
			for (v in sc) writeFloat(v)
		}
		if (ch.flipX == null) writeByte(0) else { writeByte(1); writeBoolean(ch.flipX!!) }
		if (ch.flipY == null) writeByte(0) else { writeByte(1); writeBoolean(ch.flipY!!) }
		if (ch.glueIntensity == null) writeByte(0) else { writeByte(1); writeFloat(ch.glueIntensity!!) }
	}

	/** Canonical structured encoding of all 34 non-journal fields of [RigEditOverlay]. */
	private fun encodeOverlayNonJournal(rig: RigEditOverlay, useSeedCache: Boolean = true): ByteArray = canonicalBytes {
		writeNullableString(rig.importedCmo3)
		writeSortedStringMap(rig.importedLayerIds)
		if (rig.skeleton == null) writeByte(0) else { writeByte(1); writeJson(rig.skeleton.toJson()) }
		writeInt(rig.parameterEdits.size)
		for (p in rig.parameterEdits) {
			writeString(p.id); writeString(p.name)
			writeFloat(p.min); writeFloat(p.max); writeFloat(p.default)
			writeString(p.kind.name); writeBoolean(p.repeat); writeBoolean(p.created)
		}
		writeSortedStringSet(rig.deletedParameterIds)
		writeInt(rig.keyformSetEdits.size)
		for (s in rig.keyformSetEdits) {
			writeTargetRef(s.target)
			val coord = s.coordinate.toSortedMap()
			writeInt(coord.size)
			for ((k, v) in coord) { writeString(k); writeFloat(v) }
			val geo = s.geometry
			if (geo == null) writeByte(0) else {
				writeByte(1)
				if (geo.controlPoints == null) writeByte(0) else {
					writeByte(1); writeInt(geo.controlPoints.size); for (v in geo.controlPoints) writeFloat(v)
				}
				if (geo.originX == null) writeByte(0) else { writeByte(1); writeFloat(geo.originX) }
				if (geo.originY == null) writeByte(0) else { writeByte(1); writeFloat(geo.originY) }
				if (geo.angle == null) writeByte(0) else { writeByte(1); writeFloat(geo.angle) }
				if (geo.scale == null) writeByte(0) else { writeByte(1); writeFloat(geo.scale) }
				if (geo.positionDeltas == null) writeByte(0) else {
					writeByte(1); writeInt(geo.positionDeltas.size); for (v in geo.positionDeltas) writeFloat(v)
				}
			}
			writeChannelsEdit(s.channels)
		}
		writeInt(rig.keyformDeleteEdits.size)
		for (d in rig.keyformDeleteEdits) {
			writeTargetRef(d.target)
			writeString(d.parameterId)
			if (d.keyValue == null) writeByte(0) else { writeByte(1); writeFloat(d.keyValue) }
			writeNullableString(d.channel)
		}
		writeInt(rig.keyformCopyEdits.size)
		for (c in rig.keyformCopyEdits) {
			writeTargetRef(c.sourceTarget)
			val srcCoord = c.sourceCoordinate.toSortedMap()
			writeInt(srcCoord.size)
			for ((k, v) in srcCoord) { writeString(k); writeFloat(v) }
			writeTargetRef(c.destinationTarget)
			val dstCoord = c.destinationCoordinate.toSortedMap()
			writeInt(dstCoord.size)
			for ((k, v) in dstCoord) { writeString(k); writeFloat(v) }
			if (c.channels == null) writeByte(0) else { writeByte(1); writeStringList(c.channels) }
		}
		writeInt(rig.warpEdits.size)
		for (w in rig.warpEdits) writeJson(w.toJson())
		writeInt(rig.physicsEdits.size)
		for (p in rig.physicsEdits) writeJson(p.toJson())
		writeSortedStringSet(rig.disabledPhysicsIds)
		writeStringList(rig.physicsOrder)
		writeInt(rig.physicsFps)
		writeInt(rig.swingEdits.size)
		for (sw in rig.swingEdits) writeJson(sw.toJson())
		val sortedAssets = rig.assetLayers.toSortedMap()
		writeInt(sortedAssets.size)
		for ((k, v) in sortedAssets) { writeString(k); writeJson(v) }
		writeSortedStringSet(rig.calibrationLayerIds)
		writeSortedStringSet(rig.splitBaselineLayerIds)
		writeSortedStringMap(rig.splitDrawableIds)
		writeInt(rig.structureEdits.size)
		for (st in rig.structureEdits) writeJson(st)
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
		val sortedSeeds = rig.meshSeeds.entries.sortedBy { it.key }
		writeInt(sortedSeeds.size)
		if (!useSeedCache) {
			for ((k, v) in sortedSeeds) {
				writeString(k)
				writeJson(v)
			}
		} else if (sortedSeeds.size >= 8) {
			val encoded = sortedSeeds.parallelStream().map { (_, v) -> canonicalSeedBytes(v) }.toList()
			for (i in sortedSeeds.indices) {
				writeString(sortedSeeds[i].key)
				writeRaw(encoded[i])
			}
		} else {
			for ((k, v) in sortedSeeds) {
				writeString(k)
				writeRaw(canonicalSeedBytes(v))
			}
		}
		val lm = rig.landmarks
		if (lm == null) writeByte(0) else {
			writeByte(1)
			writeJson(io.github.psd2live.document.MetaRigLandmarksJson.toJson(lm))
		}
	}

	private fun CanonicalWriter.writeSourceArt(source: SourceArt) {
		writeInt(source.widthPx)
		writeInt(source.heightPx)
		writeInt(source.groups.size)
		for (group in source.groups) {
			writeString(group.path)
			writeString(group.name)
			writeBoolean(group.visible)
			writeFloat(group.opacity)
			writeBoolean(group.clipped)
			writeString(group.blend.name)
			writeBoolean(group.passThrough)
		}
		writeInt(source.layers.size)
		for (layer in source.layers) {
			writeString(layer.id.raw)
			writeBoolean(layer.idIsStable)
			writeString(layer.name)
			writeString(layer.groupPath)
			writeString(layer.kind.name)
			writeBoolean(layer.visible)
			writeInt(layer.order)
			writeInt(layer.bounds.left); writeInt(layer.bounds.top)
			writeInt(layer.bounds.width); writeInt(layer.bounds.height)
			writeFloat(layer.opacity)
			writeBoolean(layer.clipped)
			writeString(layer.blend.name)
			writeBoolean(layer.channelMask.red); writeBoolean(layer.channelMask.green)
			writeBoolean(layer.channelMask.blue); writeBoolean(layer.channelMask.alpha)
			writeInt(layer.raster.width)
			writeInt(layer.raster.height)
			writeString(rasterDigest(layer.raster.rgba))
			val rect = layer.storedCanvasRect
			if (rect == null) writeByte(0) else {
				writeByte(1)
				writeFloat(rect.left); writeFloat(rect.top); writeFloat(rect.width); writeFloat(rect.height)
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

	private fun encodeJournalCountAndTail(journalCount: Int, document: WorkspaceDocument): ByteArray = canonicalBytes {
		writeInt(journalCount)
		writeSourceArt(document.source)

		val vis = document.layerVisibility.toSortedMap()
		writeInt(vis.size)
		for ((k, v) in vis) { writeString(k); writeBoolean(v) }

		writeSortedStringSet(document.deletedLayerIds)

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

		val to = document.storedTextureOverrides.toSortedMap()
		writeInt(to.size)
		for ((k, v) in to) { writeString(k); writeString(TextureOverrideCodec.canonical(v)) }

		if (document.generationSource == null) writeByte(0) else { writeByte(1); writeSourceArt(document.generationSource) }
		if (document.meshSource == null) writeByte(0) else { writeByte(1); writeSourceArt(document.meshSource) }

		writeString(WorkspaceLayoutCodec.canonical(document.layout))
	}

	/** SHA-256 of an immutable raster, cached by array identity. */
	fun rasterDigest(rgba: ByteArray): String = rasterStripe(rgba).getOrPut(rgba) {
		io.github.psd2live.util.StageProfiler.threadStage("raster: SHA-256") { sha256(rgba) }
	}

	/** Records [digest] as [rgba]'s SHA-256 when the caller has just verified it. */
	fun seedRasterDigest(rgba: ByteArray, digest: String) { rasterStripe(rgba).put(rgba, digest) }

	internal fun sha256(value: ByteArray): String = PackFileV3.sha256Hex(value)
	internal fun hex(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(bytes)

	/** Canonical bytes of one authoring-journal entry, cached softly by entry reference identity. */
	private object JournalEntryCanonical {
		private val cache = IdentityWeakCache<JsonObject, SoftReference<ByteArray>>()

		fun bytes(entry: JsonObject): ByteArray {
			cache.getOrPut(entry) { SoftReference(canonicalBytes { writeJson(entry) }) }.get()?.let { return it }
			return canonicalBytes { writeJson(entry) }.also { cache.put(entry, SoftReference(it)) }
		}
	}

	/** Caches canonical non-journal overlay bytes by the reference identity of [RigEditOverlay]'s 35 non-journal fields. */
	private object OverlayPrefixCache {
		class Entry(val values: Array<Any?>, val bytes: ByteArray)

		private const val CACHED = 8
		private val recent = ArrayDeque<SoftReference<Entry>>()

		private fun snapshotValues(rig: RigEditOverlay): Array<Any?> = arrayOf(
			rig.importedCmo3, rig.importedLayerIds, rig.skeleton, rig.parameterEdits, rig.deletedParameterIds,
			rig.keyformSetEdits, rig.keyformDeleteEdits, rig.keyformCopyEdits, rig.warpEdits, rig.physicsEdits,
			rig.disabledPhysicsIds, rig.physicsOrder, rig.physicsFps, rig.swingEdits, rig.assetLayers,
			rig.calibrationLayerIds, rig.splitBaselineLayerIds, rig.splitDrawableIds, rig.structureEdits,
			rig.motionClips, rig.motionSources, rig.motionPresets, rig.simEdits, rig.interiorEffects,
			rig.hitAreas, rig.expressions, rig.pose, rig.modifierStack, rig.touchPolicies,
			rig.meshColliders, rig.dynamicSurfaces, rig.logicGraph, rig.colliders, rig.meshSeeds,
			rig.landmarks,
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
			val encoded = encodeOverlayNonJournal(rig)
			synchronized(recent) {
				recent.addFirst(SoftReference(Entry(values, encoded)))
				while (recent.size > CACHED) recent.removeLast()
			}
			return encoded
		}
	}

	/** Incremental SHA-256 chain across `authoringJournal` prefixes so appending commands only hashes new entries. */
	private object JournalCheckpoints {
		private const val CHAINS = 4

		private class Chain(
			val settingsBytes: ByteArray,
			val overlayPrefix: ByteArray,
			val base: MessageDigest,
			val entries: List<JsonObject>,
			val states: List<MessageDigest>,
		)

		private val chains = ArrayDeque<SoftReference<Chain>>()

		fun of(document: WorkspaceDocument): String {
			val settingsBytes = canonicalBytes { writeJson(document.settings) }
			val overlayPrefix = OverlayPrefixCache.bytesOf(document.rigEdits)
			val journal = document.rigEdits.authoringJournal
			val found = synchronized(chains) {
				val it = chains.iterator()
				var hit: Chain? = null
				while (it.hasNext()) {
					val c = it.next().get()
					if (c == null) { it.remove(); continue }
					if (hit == null &&
						(c.overlayPrefix === overlayPrefix || c.overlayPrefix.contentEquals(overlayPrefix)) &&
						c.settingsBytes.contentEquals(settingsBytes)
					) {
						hit = c
					}
				}
				hit
			}
			var shared = 0
			val states = ArrayList<MessageDigest>(journal.size)
			val base: MessageDigest
			if (found != null) {
				base = found.base
				val limit = minOf(found.entries.size, journal.size)
				while (shared < limit && found.entries[shared] === journal[shared]) shared++
				for (i in 0 until shared) states.add(found.states[i])
			} else {
				base = MessageDigest.getInstance("SHA-256")
				updateHeader(base, settingsBytes, overlayPrefix)
			}
			val digest = (if (shared == 0) base else states[shared - 1]).clone() as MessageDigest
			for (i in shared until journal.size) {
				updateLengthPrefixed(digest, JournalEntryCanonical.bytes(journal[i]))
				states.add(digest.clone() as MessageDigest)
			}
			val chain = Chain(settingsBytes, overlayPrefix, base, ArrayList(journal), states)
			synchronized(chains) {
				val it = chains.iterator()
				while (it.hasNext()) {
					val c = it.next().get()
					if (c == null || c === found) it.remove()
				}
				chains.addFirst(SoftReference(chain))
				while (chains.size > CHAINS) chains.removeLast()
			}
			updateLengthPrefixed(digest, encodeJournalCountAndTail(journal.size, document))
			return "revision-${hex(digest.digest())}"
		}
	}
}

/** Per-entry digests of authoring-journal commands, cached by entry identity (entries are immutable). */
internal object JournalEntryDigests {
	class Digest(val sha256: String, val length: Int)

	private val cache = IdentityWeakCache<JsonObject, Digest>()

	fun of(entry: JsonObject): Digest = cache.getOrPut(entry) {
		val text = JournalEntryText.bytes(entry)
		Digest(WorkspaceRevisions.sha256(text), utf16Length(text))
	}

	/** The length of the string [utf8] encodes, in UTF-16 units: a four-byte sequence is a surrogate pair. */
	private fun utf16Length(utf8: ByteArray): Int {
		var length = 0
		for (byte in utf8) {
			val b = byte.toInt() and 0xff
			if (b and 0xc0 != 0x80) length += if (b and 0xf8 == 0xf0) 2 else 1
		}
		return length
	}
}

/**
 * The UTF-8 text of authoring-journal commands, cached by entry identity.
 */
internal object JournalEntryText {
	private val cache = IdentityWeakCache<JsonObject, SoftReference<ByteArray>>()

	fun bytes(entry: JsonObject): ByteArray {
		cache.getOrPut(entry) { SoftReference(entry.toString().encodeToByteArray()) }.get()?.let { return it }
		return entry.toString().encodeToByteArray().also { cache.put(entry, SoftReference(it)) }
	}
}
