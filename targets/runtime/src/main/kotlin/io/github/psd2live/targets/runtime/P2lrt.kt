package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.model.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs

/**
 * `.p2lrt`, the compiled rig the PSD2Live runtime plays. Version 2 (the default) holds the records below in
 * chunks - a string table, one chunk per table, arrays tagged with a codec and four-byte aligned - each
 * 16-byte aligned, CRC-checked and optionally deflated; its layout is `docs/zh/spec/P2LRT_V2.md`. Version 1,
 * still written on request for older players, is one little-endian stream:
 *
 * ```
 * "P2LRT\0\0\0" u32 version
 * canvas      f32 width, height, originX, originY, pixelsPerUnit (-1: none)
 * parameters  u32 n × { str id, str name, f32 min, max, default, u8 flags (1 blend, 2 repeat) }
 * deformers   u32 n × deformer, parents before children
 * parts       u32 n × part
 * meshes      u32 n × mesh
 * glues       u32 n × glue
 * render      group (the draw-order tree)
 * textures    u32 n × { u32 width, height, bytes png }
 * physics     f32 fps (0: runtime default), u32 n × group
 * clips       u32 n × clip
 * roles       u32 n × { str role, u32 n × u32 parameter }
 * ```
 * `str` is u32 byte length + UTF-8, `floats` is u32 count + f32s, `bytes` is u32 length + bytes, references
 * are u32 indices (i32 -1 for none). A grid is `u16 axes × { u32 parameter, floats keys }`, then
 * `u32 cells × { u16 coordinate per axis, form }`; a missing grid is `u16 0xFFFF`. Channels are
 * `u8 n × { u8 channel, u8 kind (0 scalar, 1 color, 2 flag), grid of values }`. Blend bindings are
 * `u16 n × { u32 parameter, floats keys, u32 neutral, u8 present + shape per key, u16 n × limit }`.
 * The reader rejects any other version.
 */
public object P2lrt {
	/** The version [write] produces by default. */
	public const val VERSION: Int = 2

	/**
	 * How to write: [version] 1 or 2; in version 2, [compression] packs the chunks that shrink (never the PNG
	 * pages), [stripNames] leaves every display name empty, keeping the ids, and [advanced] adds what the runtime's
	 * advanced mode reads.
	 */
	public data class Options(
		val version: Int = VERSION, val compression: Compression = Compression.NONE, val stripNames: Boolean = false,
		/** Version 2 only: the chunks the runtime's advanced mode reads (bones, arcs, skins). */
		val advanced: Boolean = true,
		/** Version 2 only: encode positions/deltas/lattice points as IEEE f16 and [0, 1] UVs as unorm16 when in range. */
		val compactFloats: Boolean = false,
	) {
		init { require(version == 1 || version == 2) { "Unsupported .p2lrt version $version" } }
	}

	/** How version 2 stores its chunks: as they are, as zlib streams, or as zstd frames. */
	public enum class Compression { NONE, DEFLATE, ZSTD }

	/** Whether [ir]'s physics travels vertically anywhere, which needs version 2 of the physics chunk. */
	internal fun usesVertical(ir: RigIR): Boolean =
		ir.physics.groups.any { g -> g.inputs.any { it.source == PhysicsSource.Y } || g.outputs.any { it.source == PhysicsSource.Y } }

	/** Whether [ir]'s physics has non-default gravity or wind forces, requiring version 3 of the physics chunk. */
	internal fun usesPhysicsForces(ir: RigIR): Boolean =
		ir.physics.gravityX != 0f || ir.physics.gravityY != -1f || ir.physics.windX != 0f || ir.physics.windY != 0f

	/** Whether [clip] carries what only CEXT holds. */
	internal fun extends(clip: Clip): Boolean =
		clip.events.isNotEmpty() || clip.targetCurves.isNotEmpty() || clip.curves.any { it.fadeIn != null || it.fadeOut != null }

	/** What version 1 cannot hold of [ir]: vertical physics, physics forces, clips' extensions, hit areas, native bones, influences, and surface slices. */
	public fun version1Losses(ir: RigIR): List<LossEntry> = buildList {
		if (usesVertical(ir)) add(LossEntry("*", Feature.PHYSICS, Handling.DROPPED, note = "Version 1 has no vertical physics travel; its inputs and outputs are left out"))
		if (usesPhysicsForces(ir)) add(LossEntry("*", Feature.PHYSICS, Handling.DROPPED, note = "Version 1 has no custom physics gravity or wind forces"))
		for (c in ir.clips.filter(::extends)) {
			add(LossEntry(c.id, Feature.TIMELINE, Handling.DROPPED, note = "Version 1 has no clip events, part or rig opacity curves, blink or lip sync effects or curve fades"))
		}
		for (h in ir.hitAreas) add(LossEntry(h.id, Feature.STRUCTURE, Handling.DROPPED, note = "Version 1 has no hit areas"))
		for (b in ir.bones) add(LossEntry(b.id, Feature.BONES, Handling.DROPPED, note = "Version 1 has no native bones"))
		for (m in ir.meshes) {
			if (m.influences.isNotEmpty()) {
				add(LossEntry(m.id, Feature.SKINNING, Handling.DROPPED, note = "Version 1 has no mesh deform influences"))
			}
		}
		for (s in ir.surfaceSlices) add(LossEntry(s.id, Feature.STRUCTURE, Handling.DROPPED, note = "Version 1 has no surface slices"))
	}

	public fun write(ir: RigIR, options: Options = Options()): ByteArray =
		if (options.version == 1) {
			Writer(ir, Out(null), false).v1()
		} else {
			val prepared = if (ir.glues.isNotEmpty()) liftLegacyGlues(ir) else ir
			Writer(prepared, Out(Strings(), options.compactFloats), options.stripNames, options.compactFloats).v2(options)
		}

	private const val LEGACY_LIFT_WEIGHT_EPS: Float = 1e-7f
	/** Safe upper bound on symbolic terms per vertex when lifting chained dynamic glues. */
	internal const val MAX_LEGACY_LIFT_TERMS_PER_VERTEX: Int = 256
	/** Safe upper bound on total symbolic terms across all vertices when lifting legacy glues. */
	internal const val MAX_LEGACY_LIFT_TOTAL_TERMS: Int = 262_144

	private data class LegacyLiftTermKey(
		val originMesh: String,
		val originVertex: Int,
		val channelIds: List<Int>,
	)

	private data class LegacyLiftTermMeta(
		val weight: Float,
		val groupId: String?,
		val order: Int,
	)

	private data class LegacyLiftBucketKey(
		val originMesh: String,
		val channelIds: List<Int>,
		val groupId: String?,
		val order: Int,
	)

	private data class LegacyLiftVertexEntry(
		val targetVertex: Int,
		val originVertex: Int,
		val weight: Float,
	)

	/**
	 * Lifts unlifted legacy cross-mesh bindings (`ir.glues`) into per-mesh independent
	 * [DeformInfluence] (`WEIGHTED_SUM`) entries before v2 encoding so v2 emits zero `GLUE` chunks
	 * without silently dropping glue deformation (matching `IrDeformEval.kt` and `rig.rs`).
	 */
	internal fun liftLegacyGlues(ir: RigIR): RigIR {
		if (ir.glues.isEmpty()) return ir
		val meshById = ir.meshes.associateBy { it.id }
		val dynamicChannels = ArrayList<KeyGrid<ChannelValue>>()
		val state = HashMap<String, HashMap<Int, MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>>>()
		var totalTerms = 0

		fun exprOf(meshId: String, vertex: Int): MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta> {
			val byVertex = state.getOrPut(meshId) { HashMap() }
			return byVertex.getOrPut(vertex) {
				totalTerms++
				LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>().apply {
					put(LegacyLiftTermKey(meshId, vertex, emptyList()), LegacyLiftTermMeta(1f, null, -1))
				}
			}
		}

		fun mergeInto(
			target: MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>,
			key: LegacyLiftTermKey,
			deltaWeight: Float,
			groupId: String?,
			order: Int,
			targetMesh: String,
			targetVertex: Int,
			activeGlueId: String,
			activeGlueIndex: Int,
			prevVertexTerms: Int,
		) {
			if (abs(deltaWeight) < LEGACY_LIFT_WEIGHT_EPS) return
			val prev = target[key]
			if (prev == null) {
				if (target.size >= MAX_LEGACY_LIFT_TERMS_PER_VERTEX) {
					throw IllegalStateException(
						"Legacy glue lifting exceeded maximum $MAX_LEGACY_LIFT_TERMS_PER_VERTEX symbolic terms on mesh '$targetMesh' vertex $targetVertex " +
							"while lifting glue '$activeGlueId' (index $activeGlueIndex); chained dynamic glues cause exponential expansion",
					)
				}
				if (totalTerms - prevVertexTerms + target.size >= MAX_LEGACY_LIFT_TOTAL_TERMS) {
					throw IllegalStateException(
						"Legacy glue lifting exceeded maximum $MAX_LEGACY_LIFT_TOTAL_TERMS total symbolic terms while lifting glue '$activeGlueId' " +
							"(index $activeGlueIndex) on mesh '$targetMesh' vertex $targetVertex",
					)
				}
				target[key] = LegacyLiftTermMeta(deltaWeight, groupId, order)
			} else {
				val nextWeight = prev.weight + deltaWeight
				if (abs(nextWeight) < LEGACY_LIFT_WEIGHT_EPS) {
					target.remove(key)
				} else {
					target[key] = LegacyLiftTermMeta(nextWeight, prev.groupId ?: groupId, if (prev.order >= 0) prev.order else order)
				}
			}
		}

		for ((glueIndex, glue) in ir.glues.withIndex()) {
			val meshA = meshById[glue.meshA] ?: continue
			val meshB = meshById[glue.meshB] ?: continue
			val vertCountA = (meshA.geometry?.positions?.size ?: 0) / 2
			val vertCountB = (meshB.geometry?.positions?.size ?: 0) / 2
			if (vertCountA == 0 || vertCountB == 0 || glue.pairs.isEmpty()) continue

			val groupId = glue.id?.takeIf { it.isNotEmpty() } ?: "Seam_${glue.meshA}_${glue.meshB}_$glueIndex"
			val dynamicTrack = glue.channels[Channel.GLUE_INTENSITY]
			val dynamicChannelId = if (dynamicTrack != null) {
				dynamicChannels.add(dynamicTrack)
				dynamicChannels.lastIndex
			} else {
				-1
			}
			val staticIntensity = if (dynamicTrack == null) glue.intensity else 1f
			if (dynamicTrack == null && abs(staticIntensity) < LEGACY_LIFT_WEIGHT_EPS) continue

			for (pair in glue.pairs) {
				if (pair.a !in 0 until vertCountA || pair.b !in 0 until vertCountB) continue
				if (abs(pair.weightA) < LEGACY_LIFT_WEIGHT_EPS && abs(pair.weightB) < LEGACY_LIFT_WEIGHT_EPS) continue

				val snapA = exprOf(glue.meshA, pair.a).toMap()
				val snapB = exprOf(glue.meshB, pair.b).toMap()

				fun applyUpdate(
					targetMesh: String,
					targetVertex: Int,
					selfSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
					otherSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
					weight: Float,
				) {
					if (abs(weight) < LEGACY_LIFT_WEIGHT_EPS) return
					val byVertex = state.getOrPut(targetMesh) { HashMap() }
					val prevVertexTerms = byVertex[targetVertex]?.size ?: 0
					val next = LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>()
					if (dynamicChannelId < 0) {
						val f = weight * staticIntensity
						val invF = 1f - f
						for ((k, meta) in selfSnap) mergeInto(next, k, meta.weight * invF, meta.groupId, meta.order, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
						for ((k, meta) in otherSnap) {
							mergeInto(next, k, meta.weight * f, meta.groupId ?: groupId, if (meta.order >= 0) meta.order else glueIndex, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
						}
					} else {
						for ((k, meta) in selfSnap) mergeInto(next, k, meta.weight, meta.groupId, meta.order, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
						for ((k, meta) in otherSnap) {
							val nextCh = (k.channelIds + dynamicChannelId).sorted()
							mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), meta.weight * weight, meta.groupId ?: groupId, if (meta.order >= 0) meta.order else glueIndex, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
						}
						for ((k, meta) in selfSnap) {
							val nextCh = (k.channelIds + dynamicChannelId).sorted()
							mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), -meta.weight * weight, meta.groupId ?: groupId, if (meta.order >= 0) meta.order else glueIndex, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
						}
					}
					byVertex[targetVertex] = next
					totalTerms = totalTerms - prevVertexTerms + next.size
				}

				applyUpdate(glue.meshA, pair.a, snapA, snapB, pair.weightA)
				applyUpdate(glue.meshB, pair.b, snapB, snapA, pair.weightB)
			}
		}

		if (state.isEmpty()) return ir.copy(glues = emptyList())

		val liftedMeshes = ir.meshes.map { mesh ->
			val byVertex = state[mesh.id] ?: return@map mesh
			val buckets = LinkedHashMap<LegacyLiftBucketKey, ArrayList<LegacyLiftVertexEntry>>()
			for (v in byVertex.keys.sorted()) {
				val terms = byVertex[v] ?: continue
				for ((key, meta) in terms) {
					if (key.originMesh == mesh.id && key.originVertex == v) continue
					if (abs(meta.weight) < LEGACY_LIFT_WEIGHT_EPS) continue
					val bucketKey = LegacyLiftBucketKey(
						originMesh = key.originMesh,
						channelIds = key.channelIds,
						groupId = meta.groupId,
						order = if (meta.order >= 0) meta.order else 0,
					)
					buckets.getOrPut(bucketKey) { ArrayList() }.add(LegacyLiftVertexEntry(v, key.originVertex, meta.weight))
				}
			}
			if (buckets.isEmpty()) return@map mesh

			val lifted = ArrayList<DeformInfluence>(buckets.size)
			for ((bucketKey, allEntries) in buckets) {
				val srcMesh = meshById[bucketKey.originMesh] ?: continue
				val srcBase = srcMesh.geometry?.positions?.shared() ?: continue
				val tracks = bucketKey.channelIds.map { dynamicChannels[it] }
				val layers = partitionUniqueLiftVertices(allEntries)
				for ((layerIdx, entries) in layers.withIndex()) {
					val count = entries.size
					val vertexIndices = IntArray(count)
					val weights = FloatArray(count)
					val restPositions = FloatArray(count * 2)
					val originVertices = IntArray(count)
					for (i in 0 until count) {
						val e = entries[i]
						vertexIndices[i] = e.targetVertex
						weights[i] = e.weight
						originVertices[i] = e.originVertex
						val srcIdx = e.originVertex * 2
						if (srcIdx + 1 < srcBase.size) {
							restPositions[i * 2] = srcBase[srcIdx]
							restPositions[i * 2 + 1] = srcBase[srcIdx + 1]
						}
					}
					val slicedOffsets = sliceLiftOffsets(srcMesh.offsets, originVertices)
					val slicedShapes = sliceLiftShapes(srcMesh.shapes, originVertices)
					val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
					val infId = bucketKey.groupId?.let { "${it}_${mesh.id}$idSuffix" }
					lifted.add(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(srcMesh.parent),
							weights = Floats.wrap(weights),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.wrap(vertexIndices),
							intensity = 1f,
							intensityChannels = tracks,
							sourceRestPositions = Floats.wrap(restPositions),
							localOffsets = slicedOffsets,
							localShapes = slicedShapes,
							id = infId,
							groupId = bucketKey.groupId,
							order = bucketKey.order,
						),
					)
				}
			}
			if (lifted.isEmpty()) mesh else mesh.copy(influences = mesh.influences + lifted)
		}
		return ir.copy(meshes = liftedMeshes, glues = emptyList())
	}

	private fun partitionUniqueLiftVertices(entries: List<LegacyLiftVertexEntry>): List<List<LegacyLiftVertexEntry>> {
		val layers = ArrayList<ArrayList<LegacyLiftVertexEntry>>()
		val seenPerLayer = ArrayList<HashSet<Int>>()
		for (entry in entries) {
			var placed = false
			for (i in layers.indices) {
				if (seenPerLayer[i].add(entry.targetVertex)) {
					layers[i].add(entry)
					placed = true
					break
				}
			}
			if (!placed) {
				layers.add(arrayListOf(entry))
				seenPerLayer.add(hashSetOf(entry.targetVertex))
			}
		}
		return layers
	}

	private fun sliceLiftOffsets(grid: KeyGrid<MeshOffsets>?, originVertices: IntArray): KeyGrid<MeshOffsets>? {
		if (grid == null || originVertices.isEmpty()) return null
		var anyNonZero = false
		val slicedCells = ArrayList<KeyCell<MeshOffsets>>(grid.cells.size)
		for (cell in grid.cells) {
			val srcDeltas = cell.form.deltas.shared()
			val out = FloatArray(originVertices.size * 2)
			for (i in originVertices.indices) {
				val srcIdx = originVertices[i] * 2
				if (srcIdx + 1 < srcDeltas.size) {
					val dx = srcDeltas[srcIdx]
					val dy = srcDeltas[srcIdx + 1]
					out[i * 2] = dx
					out[i * 2 + 1] = dy
					if (dx != 0f || dy != 0f) anyNonZero = true
				}
			}
			slicedCells.add(KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(out))))
		}
		return if (anyNonZero) KeyGrid(grid.axes, slicedCells) else null
	}

	private fun sliceLiftShapes(bindings: List<BlendBinding<MeshShape>>, originVertices: IntArray): List<BlendBinding<MeshShape>> {
		if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
		val result = ArrayList<BlendBinding<MeshShape>>()
		for (binding in bindings) {
			var anyNonZero = false
			val slicedShapes = binding.shapes.map { shape ->
				if (shape == null) null
				else {
					val srcDeltas = shape.deltas.shared()
					val out = FloatArray(originVertices.size * 2)
					for (i in originVertices.indices) {
						val srcIdx = originVertices[i] * 2
						if (srcIdx + 1 < srcDeltas.size) {
							val dx = srcDeltas[srcIdx]
							val dy = srcDeltas[srcIdx + 1]
							out[i * 2] = dx
							out[i * 2 + 1] = dy
							if (dx != 0f || dy != 0f) anyNonZero = true
						}
					}
					shape.copy(deltas = Floats.wrap(out))
				}
			}
			if (anyNonZero) result.add(binding.copy(shapes = slicedShapes))
		}
		return result
	}

	/** Version 2's string table: each distinct string once, in first-use order; empty strings are not stored. */
	private class Strings {
		val index = LinkedHashMap<String, Int>()
		fun ref(v: String): Int = if (v.isEmpty()) -1 else index.getOrPut(v) { index.size }
	}

	/** Bytes being written: one version 1 stream, or one version 2 chunk when [strings] is set. */
	private class Out(val strings: Strings?, val compactFloats: Boolean = false) {
		private val buffer = ByteArrayOutputStream()
		private val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
		fun u8(v: Int) { buffer.write(v) }
		fun u16(v: Int) { require(v in 0..0xFFFF) { "Value $v exceeds u16" }; scratch.clear(); scratch.putShort(v.toShort()); buffer.write(scratch.array(), 0, 2) }
		fun u32(v: Int) { scratch.clear(); scratch.putInt(v); buffer.write(scratch.array(), 0, 4) }
		fun u64(v: Long) { scratch.clear(); scratch.putLong(v); buffer.write(scratch.array(), 0, 8) }
		fun i32(v: Int) = u32(v)
		fun f32(v: Float) { require(v.isFinite()) { "Non-finite value in the rig" }; scratch.clear(); scratch.putFloat(v); buffer.write(scratch.array(), 0, 4) }
		fun bool(v: Boolean) = u8(if (v) 1 else 0)
		fun str(v: String) {
			if (strings != null) { u32(strings.ref(v)); return }
			val b = v.encodeToByteArray(); u32(b.size); buffer.write(b)
		}
		/** A version 2 array header: zero padding to four bytes, the codec, three reserved bytes, the count. */
		private fun array(codec: Int, count: Int) {
			while (buffer.size() % 4 != 0) buffer.write(0)
			u8(codec); u8(0); u8(0); u8(0); u32(count)
		}
		fun floats(v: Floats) { if (strings != null) array(F32, v.size) else u32(v.size); for (i in 0 until v.size) f32(v[i]) }
		fun floats(v: FloatArray) { if (strings != null) array(F32, v.size) else u32(v.size); v.forEach(::f32) }
		fun floatsF16(v: Floats) {
			if (strings == null || !compactFloats || !canEncodeF16(v)) { floats(v); return }
			array(F16, v.size)
			for (i in 0 until v.size) u16(java.lang.Float.floatToFloat16(v[i]).toInt() and 0xFFFF)
		}
		fun floatsUnorm16(v: Floats) {
			if (strings == null || !compactFloats || !canEncodeUnorm16(v)) { floats(v); return }
			array(UNORM16, v.size)
			for (i in 0 until v.size) u16((v[i] * 65535f + 0.5f).toInt().coerceIn(0, 65535))
		}
		private fun canEncodeF16(v: Floats): Boolean {
			for (i in 0 until v.size) {
				val x = v[i]
				if (!x.isFinite() || abs(x) > MAX_F16) return false
			}
			return true
		}
		private fun canEncodeUnorm16(v: Floats): Boolean {
			for (i in 0 until v.size) {
				val x = v[i]
				if (!x.isFinite() || x < 0f || x > 1f) return false
			}
			return true
		}
		fun indices(v: Ints) {
			val short = strings != null && (0 until v.size).all { v[it] in 0..0xFFFF }
			if (strings != null) array(if (short) U16 else U32, v.size) else u32(v.size)
			for (i in 0 until v.size) if (short) u16(v[i]) else u32(v[i])
		}
		/**
		 * Writes mesh/slice triangle indices in `.p2lrt` runtime winding (`(b - a) × (c - a) < 0` in canvas
		 * coordinates, y down — GPU CCW front faces, matching `Live2DCubismCore`'s load-time reversal of
		 * on-disk `.moc3` triangles). `RigIR` keeps on-disk Cubism/mesher winding (`(b - a) × (c - a) > 0`),
		 * so each triangle `(a, b, c)` is emitted as `(c, b, a)`.
		 */
		fun triangleIndices(v: Ints) {
			val count = v.size
			val short = strings != null && (0 until count).all { v[it] in 0..0xFFFF }
			if (strings != null) array(if (short) U16 else U32, count) else u32(count)
			val triEnd = count - (count % 3)
			var i = 0
			while (i < triEnd) {
				if (short) {
					u16(v[i + 2]); u16(v[i + 1]); u16(v[i])
				} else {
					u32(v[i + 2]); u32(v[i + 1]); u32(v[i])
				}
				i += 3
			}
			while (i < count) {
				if (short) u16(v[i]) else u32(v[i])
				i++
			}
		}
		fun bytes(v: ByteArray) { if (strings != null) array(U8, v.size) else u32(v.size); buffer.write(v) }
		fun raw(v: ByteArray) { buffer.write(v) }
		fun pad(alignment: Int) { while (buffer.size() % alignment != 0) buffer.write(0) }
		fun size(): Int = buffer.size()
		fun rgb(c: Rgb) { f32(c.red); f32(c.green); f32(c.blue) }
		fun result(): ByteArray = buffer.toByteArray()
	}

	private const val F32 = 0
	private const val F16 = 1
	private const val UNORM16 = 2
	private const val MAX_F16 = 65504f
	private const val U16 = 16
	private const val U32 = 17
	private const val U8 = 32
	private const val REQUIRED = 1
	private const val HAS_CRC = 2
	private const val DEFLATED = 1 shl 2
	private const val ZSTD_FRAME = 2 shl 2
	private const val NAMES_STRIPPED = 1
	// Advanced features and the evaluation hooks extension chunks declare.
	private const val SKIN = 1
	private const val EXACT_LINKS = 2
	private const val SIM = 4
	private const val COLLISION = 8
	private const val H1 = 1
	private const val H2 = 2
	private const val H3 = 4
	private const val H4 = 8
	private const val H6 = 32

	private class Chunk(val tag: String, val required: Boolean, val data: ByteArray, val compressible: Boolean = true, val version: Int = 1)

	private class Writer(private val ir: RigIR, private var out: Out, private val stripNames: Boolean, private val compactFloats: Boolean = false) {
		/** A display name: empty when names are stripped. */
		private fun name(v: String) = out.str(if (stripNames) "" else v)
		private val parameterIndex = ir.parameters.withIndex().associate { it.value.id to it.index }
		private val deformers = parentsFirst(ir.deformers)
		private val bones = bonesParentsFirst(ir.bones)
		private val deformerIndex = deformers.withIndex().associate { it.value.id to it.index }
		private val boneIndex = bones.withIndex().associate { it.value.id to it.index }
		private val transformIndex: Map<String, Int> = buildMap(deformers.size + bones.size) {
			deformers.forEachIndexed { i, d -> put(d.id, i) }
			bones.forEachIndexed { i, b -> put(b.id, deformers.size + i) }
		}
		private val partIndex = ir.parts.withIndex().associate { it.value.id to it.index }
		private val meshIndex = ir.meshes.withIndex().associate { it.value.id to it.index }
		private val drawableIndex: Map<String, Int> = buildMap(ir.meshes.size + ir.surfaceSlices.size) {
			ir.meshes.forEachIndexed { i, m -> put(m.id, i) }
			ir.surfaceSlices.forEachIndexed { i, s -> put(s.id, ir.meshes.size + i) }
		}

		private fun parameter(id: String) = parameterIndex[id] ?: throw IllegalArgumentException("Unknown parameter: $id")
		private fun deformer(id: String?): Int {
			if (id == null) return -1
			if (v1Mode) {
				deformerIndex[id]?.let { return it }
				if (id in boneIndex) return -1
				throw IllegalArgumentException("Unknown deformer: $id")
			}
			return transformIndex[id] ?: throw IllegalArgumentException("Unknown deformer/bone: $id")
		}
		private fun boneOnly(id: String) = boneIndex[id] ?: throw IllegalArgumentException("Unknown bone: $id")
		private fun part(id: String?) = id?.let { partIndex[it] ?: throw IllegalArgumentException("Unknown part: $it") } ?: -1
		private fun mesh(id: String) = meshIndex[id] ?: throw IllegalArgumentException("Unknown mesh: $id")
		private fun drawable(id: String) = drawableIndex[id] ?: throw IllegalArgumentException("Unknown drawable: $id")

		private fun magic() { "P2LRT".forEach { out.u8(it.code) }; out.u8(0); out.u8(0); out.u8(0) }
		private fun canvas() = with(ir.canvas) { out.f32(width); out.f32(height); out.f32(originX); out.f32(originY); out.f32(pixelsPerUnit ?: -1f) }
		private fun parameters() {
			out.u32(ir.parameters.size)
			for (p in ir.parameters) { out.str(p.id); name(p.name); out.f32(p.min); out.f32(p.max); out.f32(p.default); out.u8((if (p.blend) 1 else 0) or (if (p.repeat) 2 else 0)) }
		}
		/** Version 1 has no vertical travel: its physics leaves Y inputs and outputs out. */
		private var vertical = true
		/** Version 1 has no native bones or surface slices: bone parents become -1 and slice references are dropped. */
		private var v1Mode = false
		private fun physics(includeForces: Boolean = false) {
			out.f32(ir.physics.fps ?: 0f)
			if (includeForces) {
				out.f32(ir.physics.gravityX); out.f32(ir.physics.gravityY)
				out.f32(ir.physics.windX); out.f32(ir.physics.windY)
			}
			out.u32(ir.physics.groups.size); ir.physics.groups.forEach(::physics)
		}
		private fun nonEmptyRoles(): List<Pair<String, List<String>>> = ir.parameterRoles.mapNotNull { role ->
			val present = role.parameters.filter { it in parameterIndex }
			if (present.isEmpty()) null else role.role to present
		}
		private fun roles(entries: List<Pair<String, List<String>>> = nonEmptyRoles()) {
			out.u32(entries.size)
			for ((role, present) in entries) {
				out.str(role); out.u32(present.size); present.forEach { out.u32(parameter(it)) }
			}
		}

		fun v1(): ByteArray {
			vertical = false
			v1Mode = true
			magic(); out.u32(1)
			canvas(); parameters()
			out.u32(deformers.size); deformers.forEach(::deformer)
			out.u32(ir.parts.size); ir.parts.forEach(::part)
			out.u32(ir.meshes.size); ir.meshes.forEach(::mesh)
			out.u32(ir.glues.size); ir.glues.forEach(::glue)
			group(ir.renderRoot)
			out.u32(ir.textures.pages.size)
			for (page in ir.textures.pages) { out.u32(page.width); out.u32(page.height); out.bytes(page.png.shared()) }
			physics()
			out.u32(ir.clips.size); ir.clips.forEach(::clip)
			roles()
			return out.result()
		}

		private class ClipExtra(
			val index: Int,
			val events: List<ClipEvent>,
			val targets: List<TargetCurve>,
			val faded: List<IndexedValue<Curve>>,
		)

		fun v2(options: Options): ByteArray {
			val strings = out.strings!!
			fun chunk(tag: String, required: Boolean = true, compressible: Boolean = true, body: () -> Unit): Chunk {
				out = Out(strings, compactFloats); body(); return Chunk(tag, required, out.result(), compressible)
			}
			val chunks = ArrayList<Chunk>()
			chunks += chunk("CANV") { canvas() }
			chunks += chunk("PARM") { parameters() }
			chunks += chunk("DEFM") { out.u32(deformers.size); deformers.forEach(::deformer) }
			if (bones.isNotEmpty()) {
				chunks += chunk("BONE") { out.u32(bones.size); bones.forEach(::nativeBone) }.let { Chunk(it.tag, it.required, it.data, it.compressible, 2) }
			}
			chunks += chunk("PART") { out.u32(ir.parts.size); ir.parts.forEach(::part) }
			chunks += chunk("MESH") { out.u32(ir.meshes.size); ir.meshes.forEach(::mesh) }
			val allInfluences = ir.meshes.withIndex().flatMap { (mIdx, m) -> m.influences.map { mIdx to it } }
			if (allInfluences.isNotEmpty()) {
				val inflVersion = if (allInfluences.any { (_, inf) -> inf.intensityModulators.isNotEmpty() }) 2 else 1
				chunks += chunk("INFL") {
					out.u32(allInfluences.size)
					for ((mIdx, inf) in allInfluences) influence(mIdx, inf)
				}.let { Chunk(it.tag, it.required, it.data, it.compressible, inflVersion) }
			}
			if (ir.surfaceSlices.isNotEmpty()) {
				chunks += chunk("SLCE") { out.u32(ir.surfaceSlices.size); ir.surfaceSlices.forEach(::surfaceSlice) }
			}
			chunks += chunk("DRAW") { group(ir.renderRoot) }
			if (ir.textures.pages.isNotEmpty()) chunks += chunk("TEXR", compressible = false) {
				out.u32(ir.textures.pages.size)
				for (page in ir.textures.pages) { out.u8(0); out.u32(page.width); out.u32(page.height); out.bytes(page.png.shared()) }
			}
			val hasForces = P2lrt.usesPhysicsForces(ir)
			if (ir.physics.groups.isNotEmpty() || ir.physics.fps != null || hasForces) {
				val version = when {
					hasForces -> 3
					P2lrt.usesVertical(ir) -> 2
					else -> 1
				}
				chunks += chunk("PHYS") { physics(includeForces = version >= 3) }.let { Chunk(it.tag, it.required, it.data, it.compressible, version) }
			}
			if (ir.clips.isNotEmpty()) chunks += chunk("CLIP") { out.u32(ir.clips.size); ir.clips.forEach(::clip) }
			// Events, curves on parts and the rig, and curve fades: optional, so an older runtime plays the clips' parameters.
			val extended = ir.clips.withIndex().mapNotNull { (i, c) ->
				val events = c.events.sortedBy { it.time }
				val targets = c.targetCurves.filter { t -> (t.target as? CurveTarget.PartOpacity)?.let { it.part in partIndex } ?: true }
				val faded = c.curves.filter { it.parameter in parameterIndex }.withIndex().filter { (_, k) -> k.fadeIn != null || k.fadeOut != null }
				if (events.isEmpty() && targets.isEmpty() && faded.isEmpty()) null else ClipExtra(i, events, targets, faded)
			}
			if (extended.isNotEmpty()) chunks += chunk("CEXT", required = false) {
				out.u32(extended.size)
				for (extra in extended) clipExtras(extra)
			}
			val nonEmptyRoles = nonEmptyRoles()
			if (nonEmptyRoles.isNotEmpty()) chunks += chunk("ROLE") { roles(nonEmptyRoles) }
			if (options.advanced) advanced().forEach { (tag, version, body) ->
				chunks += chunk(tag, required = false) { body() }.let { Chunk(it.tag, it.required, it.data, it.compressible, version) }
			}
			// What a host builds interaction on: expressions, hit areas and the meshes' user data.
			val expressions = ir.advanced.expressions.map { e -> e to e.parameters.filter { it.parameter in parameterIndex } }.filter { it.second.isNotEmpty() }
			if (expressions.isNotEmpty()) chunks += chunk("EXPR", required = false) {
				out.u32(expressions.size)
				for ((e, parameters) in expressions) {
					out.str(e.id); name(e.name); out.f32(e.fadeIn); out.f32(e.fadeOut)
					out.u32(parameters.size); parameters.forEach { out.u32(parameter(it.parameter)); out.u8(it.blend.ordinal); out.f32(it.value) }
				}
			}
			// The document's own hit areas, else those derived from the rig.
			val hitAreas = ir.hitAreas.ifEmpty { ir.advanced.hitAreas }.map { h -> h to h.meshes.filter { it in drawableIndex } }.filter { it.second.isNotEmpty() }
			if (hitAreas.isNotEmpty()) chunks += chunk("HITA", required = false) {
				out.u32(hitAreas.size)
				for ((h, meshes) in hitAreas) { out.str(h.id); name(h.name); out.u32(meshes.size); meshes.forEach { out.u32(drawable(it)) } }
			}
			if (options.advanced) {
				val meshColliders = ir.advanced.meshColliders.filter { it.mesh in meshIndex }
				if (meshColliders.isNotEmpty()) {
					chunks += chunk("MCOL", required = false) {
						out.u32(meshColliders.size)
						for (mc in meshColliders) {
							out.u32(mesh(mc.mesh)); out.f32(mc.friction); out.f32(mc.margin)
							out.u8(mc.mode.coerceIn(0, 4))
							out.f32(mc.extendTop); out.f32(mc.extendBottom); out.f32(mc.extendLeft); out.f32(mc.extendRight)
							out.f32(mc.stiffness.coerceIn(0.05f, 1f))
							out.f32(mc.restitution.coerceIn(0f, 1f))
							out.f32(mc.normalAngle)
							val legacyMask32 = if (mc.simMask == -1L && mc.simIds.isEmpty()) -1 else mc.simMask.toInt()
							out.u32(legacyMask32)
							out.bool(mc.inside)
							out.u32(mc.openEdges.size)
							for (e in mc.openEdges) out.u32(e)
						}
					}
					val wideTargets = meshColliders.withIndex().filter { (_, mc) ->
						mc.simIds.isNotEmpty() || (mc.simMask != -1L && ((mc.simMask ushr 32) != 0L || mc.simMask.toInt() == -1))
					}
					if (wideTargets.isNotEmpty()) {
						// Optional companion chunk preserving 64-bit simMask and explicit simIds without breaking MCOL v1 readers.
						chunks += chunk("MCSM", required = false) {
							out.u32(wideTargets.size)
							for ((idx, mc) in wideTargets) {
								out.u32(idx)
								out.u64(mc.simMask)
								out.u32(mc.simIds.size)
								for (sid in mc.simIds) out.str(sid)
							}
						}
					}
				}
				val wallColliders = ir.advanced.wallColliders.filter { it.mesh == null || it.mesh in meshIndex }
				if (wallColliders.isNotEmpty()) {
					chunks += chunk("WALL", required = false) {
						out.u32(wallColliders.size)
						for (w in wallColliders) {
							out.str(w.id)
							out.i32(w.mesh?.let(::mesh) ?: -1)
							out.u32(w.vertex)
							out.floats(w.points)
							out.u32(w.openSegments.size)
							for (seg in w.openSegments) out.u32(seg)
							out.bool(w.twoSided)
							out.bool(w.flipNormal)
							out.f32(w.friction.coerceIn(0f, 1f))
							out.f32(w.stiffness.coerceIn(0.05f, 1f))
							out.f32(w.restitution.coerceIn(0f, 1f))
							out.u32(w.simMask)
						}
					}
				}
			}
			val surfaces = ir.advanced.dynamicSurfaces.filter { it.mesh in meshIndex }
			if (surfaces.isNotEmpty()) chunks += chunk("SURF", required = false) {
				out.u32(surfaces.size)
				for (s in surfaces) {
					out.str(s.id); out.u32(mesh(s.mesh))
					out.f32(s.tlU); out.f32(s.tlV); out.f32(s.trU); out.f32(s.trV)
					out.f32(s.brU); out.f32(s.brV); out.f32(s.blU); out.f32(s.blV)
				}
			}
			val touchPolicies = ir.advanced.touchPolicies.entries.filter { it.key in meshIndex && it.value in 0..2 }
			if (touchPolicies.isNotEmpty()) chunks += chunk("TOCH", required = false) {
				out.u32(touchPolicies.size)
				for ((meshId, policy) in touchPolicies) { out.u32(mesh(meshId)); out.u8(policy) }
			}
			val logicGraph = ir.advanced.logicGraph
			if (logicGraph != null && !logicGraph.isEmpty) {
				val clipIndex = ir.clips.withIndex().associate { it.value.id to it.index }
				val exprIndex = expressions.withIndex().associate { it.value.first.id to it.index }
				val validOps = logicGraph.ops.filter { op ->
					when (op) {
						is GraphOpIR.ReadParam -> op.param in parameterIndex
						is GraphOpIR.WriteParam -> op.param in parameterIndex
						is GraphOpIR.SetExpression -> op.expression in exprIndex
						else -> true
					}
				}
				chunks += chunk("GRPH", required = false) {
					out.u16(logicGraph.registerCount)
					out.u16(logicGraph.stateSlots)
					out.u32(logicGraph.inputs.size)
					for (inp in logicGraph.inputs) { out.str(inp.name); out.f32(inp.defaultValue) }
					out.u32(validOps.size)
					for (op in validOps) {
						when (op) {
							is GraphOpIR.Const -> { out.u8(0); out.u16(op.dst); out.f32(op.value) }
							is GraphOpIR.ReadTime -> { out.u8(1); out.u16(op.dst) }
							is GraphOpIR.ReadDt -> { out.u8(2); out.u16(op.dst) }
							is GraphOpIR.ReadInput -> { out.u8(3); out.u16(op.slot); out.u16(op.dst) }
							is GraphOpIR.ReadParam -> { out.u8(4); out.u16(parameter(op.param)); out.u16(op.dst) }
							is GraphOpIR.ReadState -> { out.u8(5); out.u16(op.sm); out.u16(op.state); out.u16(op.dst) }
							is GraphOpIR.ReadStateTime -> { out.u8(6); out.u16(op.sm); out.u16(op.dst) }
							is GraphOpIR.Add -> { out.u8(10); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Sub -> { out.u8(11); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Mul -> { out.u8(12); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Div -> { out.u8(13); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Neg -> { out.u8(14); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Abs -> { out.u8(15); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Min -> { out.u8(16); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Max -> { out.u8(17); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Clamp -> { out.u8(18); out.u16(op.x); out.u16(op.lo); out.u16(op.hi); out.u16(op.dst) }
							is GraphOpIR.Mix -> { out.u8(19); out.u16(op.a); out.u16(op.b); out.u16(op.t); out.u16(op.dst) }
							is GraphOpIR.Smoothstep -> { out.u8(20); out.u16(op.edge0); out.u16(op.edge1); out.u16(op.x); out.u16(op.dst) }
							is GraphOpIR.Sin -> { out.u8(21); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Cos -> { out.u8(22); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Sqrt -> { out.u8(23); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Lt -> { out.u8(30); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Le -> { out.u8(31); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Gt -> { out.u8(32); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Ge -> { out.u8(33); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.And -> { out.u8(34); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Or -> { out.u8(35); out.u16(op.a); out.u16(op.b); out.u16(op.dst) }
							is GraphOpIR.Not -> { out.u8(36); out.u16(op.a); out.u16(op.dst) }
							is GraphOpIR.Select -> { out.u8(37); out.u16(op.cond); out.u16(op.tVal); out.u16(op.fVal); out.u16(op.dst) }
							is GraphOpIR.SmoothDamp -> { out.u8(40); out.u16(op.target); out.u16(op.smoothTime); out.u16(op.stateSlot); out.u16(op.dst) }
							is GraphOpIR.Spring -> { out.u8(41); out.u16(op.target); out.u16(op.stiffness); out.u16(op.damping); out.u16(op.stateSlot); out.u16(op.dst) }
							is GraphOpIR.WriteParam -> { out.u8(50); out.u16(parameter(op.param)); out.u16(op.src); out.u16(op.weight); out.u8(op.mode.code) }
							is GraphOpIR.SetExpression -> { out.u8(51); out.u16(exprIndex.getValue(op.expression)); out.u16(op.active) }
						}
					}
					out.u32(logicGraph.machines.size)
					for (sm in logicGraph.machines) {
						val stateIdx = sm.states.withIndex().associate { it.value.id to it.index }
						out.str(sm.id)
						out.u16(stateIdx[sm.initialState] ?: 0)
						out.u32(sm.states.size)
						for (st in sm.states) {
							out.str(st.id)
							out.i32(st.clip?.let { clipIndex[it] } ?: -1)
							out.u8(st.layer.coerceIn(0, 15))
							out.f32(st.fadeIn)
							out.u16(st.onFinish?.let { stateIdx[it] } ?: 0xFFFF)
							out.i32(st.expression?.let { exprIndex[it] } ?: -1)
						}
						val validTr = sm.transitions.filter { (it.from == null || it.from in stateIdx) && it.to in stateIdx }
						out.u32(validTr.size)
						for (tr in validTr) {
							out.u16(tr.from?.let { stateIdx[it] } ?: 0xFFFF)
							out.u16(stateIdx.getValue(tr.to))
							out.u16(tr.condReg)
							out.u8(tr.priority.coerceIn(0, 255))
							out.f32(tr.fadeTime)
						}
					}
				}
			}
			// Pose groups of parts the file has; a group left with one part has nothing to switch.
			val poseGroups = ir.advanced.pose?.groups.orEmpty().map { g -> g.filter { it.part in partIndex } }.filter { it.size > 1 }
			if (poseGroups.isNotEmpty()) chunks += chunk("POSE", required = false) {
				out.f32(ir.advanced.pose!!.fadeIn)
				out.u32(poseGroups.size)
				for (g in poseGroups) {
					out.u32(g.size)
					for (e in g) { out.u32(part(e.part)); val links = e.links.filter { it in partIndex }; out.u32(links.size); links.forEach { out.u32(part(it)) } }
				}
			}
			val userData = buildList {
				for (m in ir.meshes) if (m.userData.isNotEmpty()) add(drawable(m.id) to m.userData)
				for (s in ir.surfaceSlices) if (s.userData.isNotEmpty()) add(drawable(s.id) to s.userData)
			}
			if (userData.isNotEmpty()) chunks += chunk("UDAT", required = false) {
				out.u32(userData.size)
				userData.forEach { (idx, data) -> out.u8(0); out.u32(idx); out.str(data) }
			}
			val gui = Gui(ir, parameterIndex)
			if (!gui.isEmpty) chunks += chunk("PGUI", required = false) { gui.write() }
			chunks += chunk("META", required = false) {
				val meta = listOf("generator" to "psd2live", "generator_version" to Compiler.version)
				out.u32(meta.size); meta.forEach { (k, v) -> out.str(k); out.str(v) }
			}
			// The string table goes first; every other chunk has added its strings by now.
			out = Out(null)
			out.u32(strings.index.size)
			val utf8 = strings.index.keys.map { it.encodeToByteArray() }
			var at = 0
			out.u32(0); utf8.forEach { at += it.size; out.u32(at) }
			utf8.forEach(out::raw)
			chunks.add(0, Chunk("STRS", true, out.result()))
			return container(chunks, options)
		}

		/** The optional advanced chunks the rig offers: real-time soft-body physics (`COLL`, `SIMS`). */
		private fun advanced(): List<Triple<String, Int, () -> Unit>> {
			val sims = ir.advanced.simulations.filter { sim ->
				sim.targets.all { it.mesh in meshIndex } && sim.particles.anchorMesh.all { it.isEmpty() || it in meshIndex } &&
					sim.statics.all { st -> st.parameter in parameterIndex && st.offsets.keys.all { it in meshIndex } }
			}
			// Keep colliders referenced by any surviving simulation, plus standalone colliders that are not
			// exclusively owned by a dropped simulation (SimExport lists every simulation-owned collider in
			// SimulationIR.colliders; standalone colliders are absent from dropped simulations' lists even
			// if their user-authored ID contains '#').
			val keptSimColliders = sims.flatMapTo(HashSet()) { it.colliders }
			val allSimColliders = ir.advanced.simulations.flatMapTo(HashSet()) { it.colliders }
			val colliders = ir.advanced.colliders.filter { c ->
				(c.id in keptSimColliders || c.id !in allSimColliders) &&
					(c.mesh == null || c.mesh in meshIndex) &&
					(c.deformer == null || c.deformer in transformIndex)
			}
			val colliderIndex = colliders.withIndex().associate { it.value.id to it.index }
			val groupIndex = ir.physics.groups.withIndex().associate { it.value.id to it.index }
			return buildList {
				if (colliders.isNotEmpty()) {
					val collV2 = colliders.any {
						it.mode != 0 || it.stiffness != 1f || it.restitution != 0f || it.normalAngle != 90f ||
							it.openArcSweep > 0f || it.inside
					}
					add(Triple("COLL", if (collV2) 2 else 1) {
						extensionHeader(COLLISION, H6)
						out.u32(colliders.size)
						for (c in colliders) {
							out.str(c.id); out.bool(c.capsule); out.i32(c.deformer?.let(::deformer) ?: -1); out.i32(c.mesh?.let(::mesh) ?: -1)
							out.u32(c.vertexA); out.u32(c.vertexB)
							out.f32(c.ax); out.f32(c.ay); out.f32(c.bx); out.f32(c.by); out.f32(c.radiusA); out.f32(c.radiusB); out.f32(c.friction)
							if (collV2) {
								out.u8(c.mode.coerceIn(0, 4))
								out.f32(c.stiffness.coerceIn(0.05f, 1f))
								out.f32(c.restitution.coerceIn(0f, 1f))
								out.f32(c.normalAngle)
								out.f32(c.openArcStart)
								out.f32(c.openArcSweep.coerceIn(0f, 360f))
								out.bool(c.inside)
							}
						}
					})
				}
				if (sims.isNotEmpty()) {
					val simsV2 = sims.any { it.particles.collKind.size > 0 }
					add(Triple("SIMS", if (simsV2) 2 else 1) {
						val parameters = sims.flatMap { it.parameters }.filter { it in parameterIndex }.distinct()
						val groups = sims.flatMap { it.physicsGroups }.mapNotNull(groupIndex::get).distinct()
						extensionHeader(SIM, H1 or H4 or H6, parameters = parameters.map(::parameter), groups = groups)
						out.u32(sims.size)
						sims.forEach { simulation(it, ::mesh, groupIndex, colliderIndex, simsV2) }
					})
				}
			}
		}

		/** One simulation's scene; an infinite compliance (no constraint) is written as -1. */
		private fun simulation(sim: SimulationIR, mesh: (String) -> Int, groups: Map<String, Int>, colliders: Map<String, Int>, v2: Boolean) {
			fun compliances(values: Floats) = out.floats(FloatArray(values.size) { values[it].takeIf(Float::isFinite) ?: -1f })
			out.str(sim.id); out.f32(sim.fps); out.u32(sim.substeps)
			out.f32(sim.gravityX); out.f32(sim.gravityY); out.f32(sim.windX); out.f32(sim.windY); out.f32(sim.pinCompliance)
			out.u32(sim.targets.size); sim.targets.forEach { out.u32(mesh(it.mesh)); out.u32(it.vertexCount) }
			with(sim.particles) {
				out.floats(invMass); out.floats(damping); out.floats(windFactor); out.floats(pinWeight); compliances(goalCompliance)
				out.floats(goalOffsetX); out.floats(goalOffsetY)
				out.indices(Ints.wrap(IntArray(anchorMesh.size) { if (anchorMesh[it].isEmpty()) -1 else mesh(anchorMesh[it]) })); out.indices(anchorVertex)
			}
			with(sim.stretch) { out.indices(a); out.indices(b); out.floats(rest); out.floats(compliance); out.floats(compressionCompliance) }
			with(sim.triangles) { out.indices(a); out.indices(b); out.indices(c); compliances(areaCompliance) }
			with(sim.bends) { out.indices(t1); out.indices(t2); out.floats(compliance) }
			with(sim.welds) { out.indices(a); out.indices(b); out.floats(weightA); out.floats(weightB); out.floats(compliance) }
			with(sim.longRange) { out.indices(particle); out.indices(root); out.floats(maxDistance) }
			val parameters = sim.parameters.filter { it in parameterIndex }
			out.u32(parameters.size); parameters.forEach { out.u32(parameter(it)) }
			val own = sim.physicsGroups.mapNotNull(groups::get)
			out.u32(own.size); own.forEach(out::u32)
			out.u32(sim.statics.size)
			for (st in sim.statics) {
				out.u32(parameter(st.parameter)); out.floats(st.keys)
				out.u32(st.offsets.size)
				for ((m, per) in st.offsets) { out.u32(mesh(m)); require(per.size == st.keys.size) { "Static offsets must match their keys" }; per.forEach(out::floats) }
			}
			val used = sim.colliders.mapNotNull(colliders::get)
			out.u32(used.size); used.forEach(out::u32)
			if (v2) {
				val hasPaint = sim.particles.collKind.size > 0
				out.bool(hasPaint)
				if (hasPaint) {
					out.indices(sim.particles.collKind)
					out.floats(sim.particles.collWeight)
					out.floats(sim.particles.collDirX)
					out.floats(sim.particles.collDirY)
				}
			}
		}

		/** An extension chunk's opening: its feature bit and hooks, then what it overrides. */
		private fun extensionHeader(feature: Int, hooks: Int, deformers: List<Int> = emptyList(), parameters: List<Int> = emptyList(), groups: List<Int> = emptyList()) {
			out.u16(feature); out.u16(hooks)
			out.u32(parameters.size); parameters.forEach(out::u32)
			out.u32(groups.size); groups.forEach(out::u32)
			out.u32(deformers.size); deformers.forEach(out::u32)
			out.u32(0); out.u32(0)
		}

		/** The parameter panel: snap values, two-dimensional pads and the group tree, for parameters the file has. */
		private inner class Gui(ir: RigIR, known: Map<String, Int>) {
			val snaps = ir.parameters.filter { it.keys != null && it.keys!!.size > 0 }
			val joysticks = ir.parameterLinks.filter { it.horizontal in known && it.vertical in known }
			val tree: List<ParameterNode> = prune(ir.parameterTree, known)
			val isEmpty get() = snaps.isEmpty() && joysticks.isEmpty() && tree.isEmpty()

			private fun prune(nodes: List<ParameterNode>, known: Map<String, Int>): List<ParameterNode> = nodes.mapNotNull { node ->
				when (node) {
					is ParameterNode.Param -> node.takeIf { it.id in known }
					is ParameterNode.Group -> {
						val children = prune(node.children, known)
						if (children.isEmpty()) null else node.copy(children = children)
					}
				}
			}

			fun write() {
				out.u32(snaps.size)
				for (p in snaps) { out.u32(parameter(p.id)); out.floats(p.keys!!) }
				out.u32(joysticks.size)
				for (link in joysticks) { out.u32(parameter(link.horizontal)); out.u32(parameter(link.vertical)) }
				out.u32(count(tree))
				tree.forEach(::node)
			}

			private fun count(nodes: List<ParameterNode>): Int = nodes.sumOf { 1 + if (it is ParameterNode.Group) count(it.children) else 0 }

			private fun node(n: ParameterNode) {
				when (n) {
					is ParameterNode.Param -> {
						out.u8(0); out.u8(0); out.u8(0); out.u8(0); out.i32(parameter(n.id))
						out.str(""); out.str(""); out.str(""); out.u32(0); out.u32(0)
					}
					is ParameterNode.Group -> {
						val label = n.label
						out.u8(1); out.bool(n.open); out.u8(when (label) { GroupLabel.None -> 0; is GroupLabel.Preset -> 1; is GroupLabel.Custom -> 2 }); out.u8(0)
						out.i32(-1); out.str(n.id); name(n.name)
						out.str((label as? GroupLabel.Preset)?.name ?: ""); out.u32((label as? GroupLabel.Custom)?.argb ?: 0)
						out.u32(n.children.size)
						n.children.forEach(::node)
					}
				}
			}
		}

		/** The header, the chunk table and the chunks, each 16-byte aligned. */
		private fun container(chunks: List<Chunk>, options: Options): ByteArray {
			val stored = chunks.map { c ->
				if (options.compression == Compression.NONE || !c.compressible) return@map c.data to 0
				val (packed, flag) = if (options.compression == Compression.ZSTD) zstd(c.data) to ZSTD_FRAME else deflate(c.data) to DEFLATED
				if (packed.size < c.data.size) packed to flag else c.data to 0
			}
			val file = Out(null)
			"P2LRT".forEach { file.u8(it.code) }; file.u8(0); file.u8(0); file.u8(0)
			file.u16(2); file.u16(0); file.u32(if (options.stripNames) NAMES_STRIPPED else 0)
			file.u32(chunks.size); file.u32(32); file.u32(0); file.u32(0)
			var offset = 32 + chunks.size * 40
			chunks.forEachIndexed { i, c ->
				val (bytes, compression) = stored[i]
				offset = (offset + 15) / 16 * 16
				val crc = CRC32().apply { update(bytes) }.value.toInt()
				c.tag.forEach { file.u8(it.code) }
				file.u16(c.version); file.u16((if (c.required) REQUIRED else 0) or HAS_CRC or compression)
				file.u64(offset.toLong()); file.u64(bytes.size.toLong()); file.u64(c.data.size.toLong())
				file.u32(crc); file.u32(0)
				offset += bytes.size
			}
			for ((bytes, _) in stored) { file.pad(16); file.raw(bytes) }
			return file.result()
		}

		/** One zstd frame of [data] (aircompressor's pure-Java encoder). */
		private fun zstd(data: ByteArray): ByteArray {
			val compressor = io.airlift.compress.zstd.ZstdCompressor()
			val out = ByteArray(compressor.maxCompressedLength(data.size))
			val n = compressor.compress(data, 0, data.size, out, 0, out.size)
			return out.copyOf(n)
		}

		private fun deflate(data: ByteArray): ByteArray {
			val deflater = Deflater(Deflater.BEST_COMPRESSION)
			try {
				deflater.setInput(data); deflater.finish()
				val packed = ByteArrayOutputStream()
				val buffer = ByteArray(65536)
				while (!deflater.finished()) packed.write(buffer, 0, deflater.deflate(buffer))
				return packed.toByteArray()
			} finally {
				deflater.end()
			}
		}

		private fun <F> grid(grid: KeyGrid<F>?, form: (F) -> Unit) {
			if (grid == null) { out.u16(0xFFFF); return }
			out.u16(grid.axes.size)
			for (axis in grid.axes) { out.u32(parameter(axis.parameter)); out.floats(axis.keys) }
			out.u32(grid.cells.size)
			for (cell in grid.cells) {
				require(cell.coordinate.size == grid.axes.size) { "Keyform cell coordinate does not match its axes" }
				for (i in 0 until cell.coordinate.size) out.u16(cell.coordinate[i])
				form(cell.form)
			}
		}

		private fun channels(channels: Channels) {
			out.u8(channels.size)
			for ((channel, grid) in channels.entries.sortedBy { it.key.ordinal }) {
				out.u8(channel.ordinal)
				val kind = when (grid.cells.firstOrNull()?.form) { is ChannelValue.Color -> 1; is ChannelValue.Flag -> 2; else -> 0 }
				out.u8(kind)
				grid(grid) { value ->
					when (value) {
						is ChannelValue.Scalar -> { check(kind == 0); out.f32(value.value) }
						is ChannelValue.Color -> { check(kind == 1); out.rgb(value.color) }
						is ChannelValue.Flag -> { check(kind == 2); out.bool(value.value) }
					}
				}
			}
		}

		private fun <S> bindings(bindings: List<BlendBinding<S>>, shape: (S & Any) -> Unit) {
			out.u16(bindings.size)
			for (binding in bindings) {
				out.u32(parameter(binding.parameter)); out.floats(binding.keys); out.u32(binding.neutralIndex)
				require(binding.shapes.size == binding.keys.size) { "Blend shapes must match their keys" }
				for (s in binding.shapes) { out.bool(s != null); if (s != null) shape(s) }
				out.u16(binding.limits.size)
				for (limit in binding.limits) {
					out.u32(parameter(limit.parameter)); out.u16(limit.points.size)
					for (point in limit.points) { out.f32(point.value); out.f32(point.weight) }
				}
			}
		}

		/** A deformer record; [parent] is its parent's index, given apart for a virtual bone. */
		private fun deformer(d: Deformer, parent: Int = deformer(d.parent)) {
			out.u8(if (d is Deformer.Warp) 0 else 1); out.str(d.id); out.i32(parent); out.i32(part(d.part))
			val flags = (if (d.visible) 1 else 0) or (if (d.enabled) 2 else 0) or
				(if (d is Deformer.Rotation && d.flipX) 4 else 0) or (if (d is Deformer.Rotation && d.flipY) 8 else 0) or
				(if (d is Deformer.Warp && d.bilinear) 16 else 0)
			out.u8(flags); out.f32(d.opacity); out.rgb(d.multiply); out.rgb(d.screen)
			when (d) {
				is Deformer.Warp -> {
					out.u32(d.columns); out.u32(d.rows)
					grid(d.lattice) { out.floatsF16(it.points) }
					channels(d.channels)
					bindings(d.shapes) { s -> out.floatsF16(s.points); out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen) }
				}
				is Deformer.Rotation -> {
					out.f32(d.baseAngle)
					grid(d.pivot) { out.f32(it.x); out.f32(it.y); out.f32(it.angle); out.f32(it.scale) }
					channels(d.channels)
					bindings(d.shapes) { s -> out.f32(s.x); out.f32(s.y); out.f32(s.angle); out.f32(s.scale); out.bool(s.flipX); out.bool(s.flipY)
						out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen) }
				}
			}
		}

		private fun nativeBone(b: Bone) {
			out.str(b.id); name(b.name); out.i32(deformer(b.parent)); out.i32(part(b.part))
			val flags = (if (b.visible) 1 else 0) or (if (b.enabled) 2 else 0) or (if (b.flipX) 4 else 0) or (if (b.flipY) 8 else 0)
			out.u8(flags)
			out.f32(b.restX); out.f32(b.restY); out.f32(b.restAngle); out.f32(b.length)
			grid(b.pivot) { out.f32(it.x); out.f32(it.y); out.f32(it.angle); out.f32(it.scale) }
			bindings(b.shapes) { s ->
				out.f32(s.x); out.f32(s.y); out.f32(s.angle); out.f32(s.scale); out.bool(s.flipX); out.bool(s.flipY)
				out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen)
			}
		}

		private fun influence(meshIdx: Int, inf: DeformInfluence) {
			out.u32(meshIdx)
			when (val src = inf.source) {
				is InfluenceSource.Bone -> { out.u8(0); out.i32(boneOnly(src.boneId)) }
				is InfluenceSource.DeformerChain -> { out.u8(1); out.i32(deformer(src.deformerId)) }
			}
			out.u8(inf.blendMode.ordinal)
			val hasIndices = inf.vertexIndices.size > 0
			val hasRest = inf.sourceRestPositions != null
			val hasOffsets = inf.localOffsets != null
			val hasShapes = inf.localShapes.isNotEmpty()
			val hasModulators = inf.intensityModulators.isNotEmpty()
			val flags = (if (hasIndices) 1 else 0) or (if (hasRest) 2 else 0) or (if (hasOffsets) 4 else 0) or (if (hasShapes) 8 else 0) or (if (hasModulators) 16 else 0)
			out.u8(flags)
			out.f32(inf.intensity)
			out.floats(inf.weights)
			if (hasIndices) out.indices(inf.vertexIndices)
			out.u16(inf.intensityChannels.size)
			for (track in inf.intensityChannels) {
				grid(track) { v -> out.f32((v as? ChannelValue.Scalar)?.value ?: 1f) }
			}
			if (hasRest) out.floatsF16(inf.sourceRestPositions!!)
			if (hasOffsets) grid(inf.localOffsets) { out.floatsF16(it.deltas) }
			if (hasShapes) bindings(inf.localShapes) { s ->
				out.floatsF16(s.deltas); out.f32(s.drawOrder); out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen)
			}
			if (hasModulators) {
				out.u16(inf.intensityModulators.size)
				for (mod in inf.intensityModulators) {
					out.f32(mod.base)
					grid(mod.track) { v -> out.f32((v as? ChannelValue.Scalar)?.value ?: 1f) }
					bindings(mod.shapes) { s -> out.f32(s) }
				}
			}
		}

		private fun surfaceSlice(s: SurfaceSlice) {
			out.str(s.id); name(s.name); out.u32(mesh(s.meshId))
			out.u8(s.blend.ordinal); out.u8(s.alphaBlend.ordinal)
			out.u32(s.maskedBy.size); s.maskedBy.forEach { out.u32(drawable(it)) }
			val hasUvs = s.uvs != null
			val flags = (if (s.invertMask) 1 else 0) or (if (s.culling) 2 else 0) or (if (s.visible) 4 else 0) or (if (hasUvs) 8 else 0)
			out.u8(flags)
			val slicePage = (ir.textures.bindings[s.id] ?: s.page).let { page ->
				if (page >= 0) page else ir.meshes.firstOrNull { it.id == s.meshId }?.let { host ->
					ir.textures.bindings[host.id] ?: host.page
				} ?: page
			}
			out.i32(slicePage)
			out.triangleIndices(s.indices)
			if (hasUvs) out.floatsUnorm16(s.uvs!!)
			channels(s.channels)
			out.f32(s.drawOrder); out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen)
			bindings(s.shapes) { sh -> out.f32(sh.drawOrder); out.f32(sh.opacity); out.rgb(sh.multiply); out.rgb(sh.screen) }
		}

		private fun child(ref: ChildRef) = when (ref) {
			is ChildRef.PartRef -> { out.u8(0); out.u32(part(ref.id)) }
			is ChildRef.MeshRef -> { out.u8(1); out.u32(drawable(ref.id)) }
		}

		private fun composite(c: Composite) {
			out.u8(c.blend.ordinal); out.u8(c.alphaBlend.ordinal)
			val masks = if (v1Mode) c.maskedBy.filter { it in meshIndex } else c.maskedBy
			out.u32(masks.size); masks.forEach { out.u32(drawable(it)) }
			out.u32(c.maskedByParts.size); c.maskedByParts.forEach { out.u32(part(it)) }
			out.bool(c.invertMask); out.f32(c.opacity); out.rgb(c.multiply); out.rgb(c.screen)
		}

		private fun part(p: Part) {
			out.str(p.id); name(p.name)
			out.u8((if (p.visible) 1 else 0) or (if (p.sketch) 2 else 0)); out.u8(p.groupMode.ordinal); out.i32(p.drawOrder)
			val children = if (v1Mode) p.children.filter { it !is ChildRef.MeshRef || it.id in meshIndex } else p.children
			out.u32(children.size); children.forEach(::child)
			channels(p.channels); composite(p.composite)
			bindings(p.shapes) { s -> out.f32(s.drawOrder); out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen) }
		}

		private fun isAllZero(v: Floats): Boolean {
			for (i in 0 until v.size) if (v[i] != 0f) return false
			return true
		}

		/**
		 * Omits all-zero delta cells from [Mesh.offsets] so untouched keyforms cost zero storage.
		 * When every cell is zero on a keyed grid, preserves `axes` with one empty-delta cell so
		 * `grid_in_range` visibility gating and `Grid::new`'s non-empty-cell invariant stay intact.
		 */
		private fun compactMeshOffsets(grid: KeyGrid<MeshOffsets>?): KeyGrid<MeshOffsets>? {
			if (grid == null) return null
			val nonZero = grid.cells.filter { !isAllZero(it.form.deltas) }
			return when {
				nonZero.size == grid.cells.size -> grid
				nonZero.isNotEmpty() -> grid.copy(cells = nonZero)
				grid.axes.isEmpty() -> null
				else -> {
					val firstCoord = grid.cells.firstOrNull()?.coordinate ?: Ints.wrap(IntArray(grid.axes.size))
					grid.copy(cells = listOf(KeyCell(firstCoord, MeshOffsets(Floats.Empty))))
				}
			}
		}

		private fun mesh(m: Mesh) {
			out.str(m.id); name(m.name); out.i32(deformer(m.parent)); out.u8(m.blend.ordinal); out.u8(m.alphaBlend.ordinal)
			val masks = if (v1Mode) m.maskedBy.filter { it in meshIndex } else m.maskedBy
			out.u32(masks.size); masks.forEach { out.u32(drawable(it)) }
			out.u8((if (m.invertMask) 1 else 0) or (if (m.culling) 2 else 0) or (if (m.visible) 4 else 0) or (if (m.geometry != null) 8 else 0))
			out.i32(ir.textures.bindings[m.id] ?: m.page)
			m.geometry?.let { g ->
				out.floatsF16(g.positions); out.floatsUnorm16(g.uvs); out.triangleIndices(g.indices)
			}
			grid(compactMeshOffsets(m.offsets)) { out.floatsF16(it.deltas) }
			channels(m.channels)
			out.f32(m.drawOrder); out.f32(m.opacity); out.rgb(m.multiply); out.rgb(m.screen)
			bindings(m.shapes) { s -> out.floatsF16(s.deltas); out.f32(s.drawOrder); out.f32(s.opacity); out.rgb(s.multiply); out.rgb(s.screen) }
		}

		private fun glue(g: Glue) {
			out.str(g.id ?: ""); out.u32(mesh(g.meshA)); out.u32(mesh(g.meshB)); out.f32(g.intensity)
			out.u32(g.pairs.size); for (p in g.pairs) { out.u32(p.a); out.u32(p.b); out.f32(p.weightA); out.f32(p.weightB) }
			channels(g.channels)
		}

		private fun group(g: RenderGroup) {
			out.i32(part(g.part)); out.i32(g.drawOrder); channels(g.channels)
			out.bool(g.composite != null); g.composite?.let(::composite)
			val children = if (v1Mode) g.children.filter { it !is RenderMesh || it.id in meshIndex } else g.children
			out.u32(children.size)
			for (child in children) when (child) {
				is RenderMesh -> { out.u8(1); out.u32(drawable(child.id)) }
				is RenderGroup -> { out.u8(0); group(child) }
			}
		}

		private fun physics(g: PhysicsGroup) {
			out.str(g.id); name(g.name)
			val inputs = g.inputs.filter { it.parameter in parameterIndex && (vertical || it.source != PhysicsSource.Y) }
			val outputs = g.outputs.filter { it.parameter in parameterIndex && (vertical || it.source != PhysicsSource.Y) }
			out.u32(inputs.size); for (i in inputs) { out.u32(parameter(i.parameter)); out.f32(i.weight); out.u8(i.source.ordinal); out.bool(i.reflect) }
			out.u32(outputs.size); for (o in outputs) { out.u32(parameter(o.parameter)); out.u32(o.vertex); out.f32(o.scale); out.f32(o.weight); out.u8(o.source.ordinal); out.bool(o.reflect) }
			out.u32(g.segments.size); for (s in g.segments) { out.f32(s.length); out.f32(s.mobility); out.f32(s.delay); out.f32(s.acceleration) }
			with(g.normalization) { out.f32(positionMin); out.f32(positionDefault); out.f32(positionMax); out.f32(angleMin); out.f32(angleDefault); out.f32(angleMax) }
		}

		private fun clip(c: Clip) {
			out.str(c.id); name(c.name); out.str(c.group); out.f32(c.duration); out.f32(c.fps); out.bool(c.loop)
			out.f32(c.fadeIn ?: -1f); out.f32(c.fadeOut ?: -1f)
			val curves = c.curves.filter { it.parameter in parameterIndex }
			out.u32(curves.size)
			for (curve in curves) {
				out.u32(parameter(curve.parameter)); points(curve.startTime, curve.startValue, curve.segments)
			}
		}

		/** A curve's start point and segments, as CLIP and CEXT store them. */
		private fun points(startTime: Float, startValue: Float, segments: List<CurveSegment>) {
			out.f32(startTime); out.f32(startValue); out.u32(segments.size)
			for (s in segments) {
				when (s) {
					is CurveSegment.Linear -> out.u8(0)
					is CurveSegment.Bezier -> { out.u8(1); out.f32(s.c1Time); out.f32(s.c1Value); out.f32(s.c2Time); out.f32(s.c2Value) }
					is CurveSegment.Stepped -> out.u8(2)
					is CurveSegment.InverseStepped -> out.u8(3)
				}
				out.f32(s.time); out.f32(s.value)
			}
		}

		/** Clip [extra.index]'s CEXT record: its events, its curves on other targets and its own curves' fades. */
		private fun clipExtras(extra: ClipExtra) {
			out.u32(extra.index)
			out.u32(extra.events.size); extra.events.forEach { out.f32(it.time); out.str(it.value) }
			out.u32(extra.targets.size)
			for (t in extra.targets) {
				when (val target = t.target) {
					is CurveTarget.PartOpacity -> { out.u8(1); out.i32(part(target.part)) }
					CurveTarget.ModelOpacity -> { out.u8(2); out.i32(-1) }
					CurveTarget.EyeBlink -> { out.u8(3); out.i32(-1) }
					CurveTarget.LipSync -> { out.u8(4); out.i32(-1) }
				}
				out.f32(t.fadeIn ?: -1f); out.f32(t.fadeOut ?: -1f)
				points(t.startTime, t.startValue, t.segments)
			}
			// Fades refer to the curves as CLIP wrote them: those on parameters the rig has.
			out.u32(extra.faded.size)
			for ((i, k) in extra.faded) { out.u32(i); out.f32(k.fadeIn ?: -1f); out.f32(k.fadeOut ?: -1f) }
		}

		private companion object {
			fun parentsFirst(deformers: List<Deformer>): List<Deformer> {
				val byId = deformers.associateBy { it.id }
				val ordered = LinkedHashMap<String, Deformer>()
				fun visit(d: Deformer, path: Set<String>) {
					if (d.id in ordered) return
					require(d.id !in path) { "Deformer parents form a cycle at ${d.id}" }
					d.parent?.let { byId[it] }?.let { visit(it, path + d.id) }
					ordered[d.id] = d
				}
				deformers.forEach { visit(it, emptySet()) }
				return ordered.values.toList()
			}
			fun bonesParentsFirst(bones: List<Bone>): List<Bone> {
				val byId = bones.associateBy { it.id }
				val ordered = LinkedHashMap<String, Bone>()
				fun visit(b: Bone, path: Set<String>) {
					if (b.id in ordered) return
					require(b.id !in path) { "Bone parents form a cycle at ${b.id}" }
					b.parent?.let { byId[it] }?.let { visit(it, path + b.id) }
					ordered[b.id] = b
				}
				bones.forEach { visit(it, emptySet()) }
				return ordered.values.toList()
			}
		}
	}
}

/** The compiled runtime rig as an export target. */
public object P2lrtTarget : ExportTarget {
	override val id: String = "p2lrt"
	override val family: TargetFamily = TargetFamily.RIG
	override val description: String = "PSD2Live runtime rig (.p2lrt)"
	override val capabilities: CapabilityProfile = CapabilityProfile(
		bones = true, skinning = true, warpLattice = true, parameterGrid = 8, blendShapes = true, timeline = true,
		physics = PhysicsSupport.PARAMETER_PENDULUM, blendModes = ColorBlend.entries.toSet(), masks = MaskSupport.TEXTURE_ALPHA,
		keyedDrawOrder = true, glue = false, hitAreas = true,
	)

	/**
	 * `v1` writes version 1 for players that predate version 2; `compress` (deflate, or zstd with `zstd`),
	 * `strip_names` and `advanced` (the data the runtime's advanced mode reads) apply to version 2.
	 */
	override val settings: List<TargetSetting> = listOf(
		TargetSetting.Flag("v1", false), TargetSetting.Flag("compress", false), TargetSetting.Flag("zstd", false),
		TargetSetting.Flag("strip_names", false), TargetSetting.Flag("compact_floats", false),
		TargetSetting.Text("pose_groups", "PartArmA|PartArmB; PartHatA|PartHatB"),
		TargetSetting.Flag("advanced", true),
		TargetSetting.Flag("hidden_parts", true), TargetSetting.Flag("hidden_meshes", true), TargetSetting.Flag("guide_parts", false),
	)

	/**
	 * Pose groups written as `part|part; part|part`: each group's parts by id, one shown at a time, half-second fades.
	 * A part followed by `+linked` carries that part along (`PartArmA+PartHandA|PartArmB+PartHandB`).
	 */
	public fun poseGroups(text: String): PoseIR? {
		val groups = text.split(';').map { group ->
			group.split('|').map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
				val parts = entry.split('+').map { it.trim() }.filter { it.isNotEmpty() }
				PoseEntry(parts.first(), parts.drop(1))
			}
		}.filter { it.size > 1 }
		return if (groups.isEmpty()) null else PoseIR(0.5f, groups)
	}

	/** Applies optional pose groups and shared runtime visibility pruning before encoding `.p2lrt`. */
	public fun prepareIr(ir: RigIR, options: ExportOptions): RigIR {
		val posed = options.setting("pose_groups")?.let(::poseGroups)
		val withPose = if (posed == null) ir else ir.copy(advanced = ir.advanced.copy(pose = posed))
		return RigIrVisibility.filter(withPose, RigIrVisibility.optionsFrom(options)).ir
	}

	override fun plan(ir: RigIR, options: ExportOptions): LoweredExport {
		val prepared = prepareIr(ir, options)
		val v1 = options.flag("v1", false)
		val bytes = P2lrt.write(prepared, P2lrt.Options(
			version = if (v1) 1 else 2,
			compression = when {
				!options.flag("compress", false) -> P2lrt.Compression.NONE
				options.flag("zstd", false) -> P2lrt.Compression.ZSTD
				else -> P2lrt.Compression.DEFLATE
			},
			stripNames = options.flag("strip_names", false),
			advanced = options.flag("advanced", true),
			compactFloats = options.flag("compact_floats", false),
		))
		return object : LoweredExport {
			override val losses: List<LossEntry> = CapabilityScan.scan(prepared, capabilities, options) + if (v1) P2lrt.version1Losses(prepared) else emptyList()
			override fun write(sink: OutputSink) = sink.write("${options.baseName}.p2lrt", bytes)
		}
	}
}
