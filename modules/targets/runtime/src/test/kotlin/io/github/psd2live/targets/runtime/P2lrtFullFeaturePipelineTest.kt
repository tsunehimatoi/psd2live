/**
 * End-to-end feature-matrix tests verifying RigIR to .p2lrt to native runtime rendering and deformation parity.
 */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.compile.render.IrColors
import io.github.psd2live.format.compile.render.SoftwareRasterizer
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unified, error-amplifying end-to-end `.p2lrt` feature-matrix CI test.
 *
 * Covers the complete `RigIR -> P2lrt.write -> P2lRuntime (eval + CPU render + GPU SoftwareBackend render)`
 * pipeline across all standard and extended `.p2lrt` features in two cohesive cases:
 * 1. [fullRenderAndInteractiveFeatureMatrix]: all 18 [ColorBlend] x 5 [AlphaBlend] modes, premultiplied
 *    `ADD_PREMULTIPLIED` glow over `alpha = 0`, disjoint/overlapping/culled masks & `invertMask`, front/back
 *    `culling` + reversed GPU CCW winding, `SurfaceSlice` standalone / slice-only isolated group / slice+plain
 *    isolated group / nested 2-level masked isolated groups (`maskedBy` + `maskedByParts` + animated channels),
 *    `SoftwareRasterizer == p2l_render (CPU) == p2l_gpu_draw_rig (GPU)` across 4 viewports (`fit`, `zoom_tl`,
 *    `zoom_mid`, `mask_corner`), plus `HITA`, `TOCH`, `GRPH`, `MCOL` + wide 64-bit `MCSM`, `WALL`, `SURF`,
 *    `COLL`, `UDAT`, and `PHYS` v3 chunks.
 * 2. [fullDeformationAndEvaluatorParityMatrix]: Kotlin `:format-eval` == Rust `p2l_runtime` across `Bone`
 *    chains, overweight `SKIN_DQS`, `SKIN_LBS`, `WEIGHTED_SUM` + `IntensityModulator` out-of-range fallback &
 *    clamping, `repeat` wrap (including negative / >max / `NaN`), part gating + cross-part bone gating,
 *    collapsed warp + inherited rotation + duplicate `BlendLimit` knots, blend-clamped vs unclamped opacity,
 *    deformer opacity >1 chains, zero-opacity isolated group culling, and legacy `Glue` lifting.
 * 3. [v1CompatibilityLossGuardsAndPruningContracts]: v1 losses & safe load + reversed winding, legacy glue
 *    term-cap fail-fast, and simulation collider pruning.
 */
class P2lrtFullFeaturePipelineTest {

	private fun loadRuntime(): P2lRuntime {
		val requireNative = System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1"
		val rt = runCatching { P2lRuntime.load(nativeRuntimeLibrary()) }.getOrNull() ?: P2lRuntime.load()
		if (rt == null) {
			check(!requireNative) { "Native p2l_runtime is required" }
			assumeTrue(false, "Native p2l_runtime unavailable")
		}
		return checkNotNull(rt)
	}

	private fun makeGradientPage(): Pair<TexturePage, ByteArray> {
		val w = 32
		val h = 32
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val rgba = ByteArray(w * h * 4)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val a = if (x < 2 && y < 2) 0 else (64 + (x + y) * 3).coerceAtMost(255)
				val r = (20 + x * 7).coerceAtMost(255)
				val g = (30 + y * 7).coerceAtMost(255)
				val b = (240 - x * 6).coerceAtLeast(0)
				img.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
				val o = (y * w + x) * 4
				rgba[o] = r.toByte()
				rgba[o + 1] = g.toByte()
				rgba[o + 2] = b.toByte()
				rgba[o + 3] = a.toByte()
			}
		}
		val png = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
		return TexturePage(w, h, Bytes.of(png)) to rgba
	}

	private fun makeSolidPage(r: Int, g: Int, b: Int, a: Int = 255): Pair<TexturePage, ByteArray> {
		val w = 16
		val h = 16
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val rgba = ByteArray(w * h * 4)
		val argb = (a shl 24) or (r shl 16) or (g shl 8) or b
		for (y in 0 until h) {
			for (x in 0 until w) {
				img.setRGB(x, y, argb)
				val o = (y * w + x) * 4
				rgba[o] = r.toByte()
				rgba[o + 1] = g.toByte()
				rgba[o + 2] = b.toByte()
				rgba[o + 3] = a.toByte()
			}
		}
		val png = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
		return TexturePage(w, h, Bytes.of(png)) to rgba
	}

	/**
	 * RigIR canvas convention (y down): `(0, 1, 2)` has positive signed area (front-facing),
	 * `(0, 2, 1)` has negative signed area (back-facing when `culling = true`).
	 */
	private fun quad(
		id: String,
		x: Float,
		y: Float,
		w: Float,
		h: Float,
		order: Float,
		page: Int = 0,
		u0: Float = 0f,
		v0: Float = 0f,
		u1: Float = 1f,
		v1: Float = 1f,
		blend: ColorBlend = ColorBlend.NORMAL,
		alpha: AlphaBlend = AlphaBlend.OVER,
		backFacing: Boolean = false,
		culling: Boolean = false,
		maskedBy: List<String> = emptyList(),
		invert: Boolean = false,
		visible: Boolean = true,
		opacity: Float = 1f,
		channels: Channels = emptyMap(),
		userData: String = "",
	) = Mesh(
		id = id,
		name = id,
		parent = null,
		blend = blend,
		alphaBlend = alpha,
		maskedBy = maskedBy,
		invertMask = invert,
		culling = culling,
		visible = visible,
		drawOrder = order,
		opacity = opacity,
		page = page,
		channels = channels,
		offsets = null,
		userData = userData,
		geometry = MeshGeometry(
			Floats.values(x, y, x + w, y, x, y + h, x + w, y + h),
			Floats.values(u0, v0, u1, v0, u0, v1, u1, v1),
			if (backFacing) Ints.values(0, 2, 1, 1, 2, 3) else Ints.values(0, 1, 2, 1, 3, 2),
		),
	)

	private fun scalarTrack(parameter: String, low: Float, high: Float): KeyGrid<ChannelValue> =
		KeyGrid(
			listOf(KeyAxis(parameter, Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(low) as ChannelValue),
				KeyCell(Ints.values(1), ChannelValue.Scalar(high) as ChannelValue),
			),
		)

	private fun colorTrack(parameter: String, low: Rgb, high: Rgb): KeyGrid<ChannelValue> =
		KeyGrid(
			listOf(KeyAxis(parameter, Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Color(low) as ChannelValue),
				KeyCell(Ints.values(1), ChannelValue.Color(high) as ChannelValue),
			),
		)

	private fun readChunks(bytes: ByteArray): Map<String, Pair<Int, ByteArray>> {
		val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val chunkCount = buf.getInt(16)
		val out = LinkedHashMap<String, Pair<Int, ByteArray>>()
		var offset = 32
		repeat(chunkCount) {
			val tag = String(bytes, offset, 4, Charsets.US_ASCII)
			val version = buf.getShort(offset + 4).toInt() and 0xFFFF
			val dataOffset = buf.getLong(offset + 8).toInt()
			val dataLen = buf.getLong(offset + 16).toInt()
			out[tag] = version to bytes.copyOfRange(dataOffset, dataOffset + dataLen)
			offset += 40
		}
		return out
	}

	private fun readMeshIndicesViaAbi(bytes: ByteArray, meshIndices: List<Int>): Map<Int, IntArray> {
		val lookup = SymbolLookup.libraryLookup(nativeRuntimeLibrary().toPath(), Arena.global())
		val linker = Linker.nativeLinker()
		val rigLoad = linker.downcallHandle(
			lookup.find("p2l_rig_load").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
		)
		val rigFree = linker.downcallHandle(lookup.find("p2l_rig_free").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
		val meshIndicesFn = linker.downcallHandle(
			lookup.find("p2l_mesh_indices").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
		)
		return Arena.ofConfined().use { arena ->
			val data = arena.allocateFrom(ValueLayout.JAVA_BYTE, *bytes)
			val err = arena.allocate(256)
			val handle = rigLoad.invokeExact(data, bytes.size.toLong(), err, 256L) as MemorySegment
			assertTrue(handle != MemorySegment.NULL, "p2l_rig_load failed")
			try {
				val countOut = arena.allocate(ValueLayout.JAVA_INT)
				meshIndices.associateWith { idx ->
					val ptr = meshIndicesFn.invokeExact(handle, idx, countOut) as MemorySegment
					val count = countOut.get(ValueLayout.JAVA_INT, 0)
					ptr.reinterpret(count.toLong() * 4L).toArray(ValueLayout.JAVA_INT)
				}
			} finally {
				rigFree.invokeExact(handle)
			}
		}
	}

	@Test
	fun fullRenderAndInteractiveFeatureMatrix() {
		val runtime = loadRuntime()
		val canvasW = 240
		val canvasH = 160
		val (p0, rgba0) = makeGradientPage()
		val (p1, rgba1) = makeSolidPage(230, 50, 40)
		val (p2, rgba2) = makeSolidPage(40, 90, 235)
		val (p3, rgba3) = makeSolidPage(50, 200, 90)
		val (p4, rgba4) = makeSolidPage(255, 160, 40)
		val pageRgbas = listOf(Triple(32, 32, rgba0), Triple(16, 16, rgba1), Triple(16, 16, rgba2), Triple(16, 16, rgba3), Triple(16, 16, rgba4))

		val meshes = ArrayList<Mesh>()
		val slices = ArrayList<SurfaceSlice>()
		val parts = ArrayList<Part>()
		val root = ArrayList<RenderNode>()

		// Zone 1: All 18 ColorBlend x 5 AlphaBlend modes (90 cells)
		for (b in ColorBlend.entries) {
			for (a in AlphaBlend.entries) {
				val x = 2f + b.ordinal * 12f
				val y = 2f + a.ordinal * 9f
				val bg = quad("z1_bg_${b.ordinal}_${a.ordinal}", x, y, 10f, 7f, 100f, 0, 0.1f, 0.4f, 0.5f, 0.9f)
				val top = quad("z1_top_${b.ordinal}_${a.ordinal}", x + 1.3f, y + 1.2f, 8.1f, 5.6f, 110f, 0, 0.5f, 0.1f, 0.95f, 0.65f, blend = b, alpha = a)
				meshes += bg
				meshes += top
				root += RenderMesh(bg.id)
				root += RenderMesh(top.id)
			}
		}

		// Zone 2: Premultiplied AddPremultiplied glow directly over alpha=0 transparent canvas
		val glowMesh = quad("z2_add_glow", 4f, 54f, 16f, 18f, 200f, 4, blend = ColorBlend.ADD_PREMULTIPLIED, opacity = 0.85f)
		meshes += glowMesh
		root += RenderMesh(glowMesh.id)

		// Zone 3: Disjoint masks, back-facing culled mask, mask reuse, inverted mask, front/back culling
		val maskLeft = quad("z3_mask_left", 128f, 54f, 24f, 38f, 250f, 0, 0.3f, 0.3f, 0.9f, 0.9f, visible = false)
		val maskRight = quad("z3_mask_right", 174f, 54f, 24f, 38f, 250f, 0, 0.3f, 0.3f, 0.9f, 0.9f, visible = false)
		val maskCulled = quad("z3_mask_culled", 126f, 52f, 74f, 42f, 250f, 1, backFacing = true, culling = true, visible = false)
		meshes += listOf(maskLeft, maskRight, maskCulled)
		val mMaskedL1 = quad("z3_masked_l1", 126f, 52f, 32f, 42f, 260f, 1, maskedBy = listOf(maskLeft.id, maskCulled.id))
		val mMaskedL2 = quad("z3_masked_l2", 134f, 62f, 24f, 28f, 265f, 3, maskedBy = listOf(maskLeft.id, maskCulled.id), opacity = 0.7f)
		val mMaskedRInv = quad("z3_masked_r_inv", 166f, 52f, 36f, 42f, 270f, 2, maskedBy = listOf(maskRight.id, maskCulled.id), invert = true)
		val mCullFront = quad("z3_cull_front", 208f, 54f, 12f, 16f, 275f, 3, culling = true, userData = "front-udat")
		val mCullBack = quad("z3_cull_back", 222f, 54f, 12f, 16f, 275f, 1, backFacing = true, culling = true)
		val cullFrontMeshIdx = meshes.size + 3
		meshes += listOf(mMaskedL1, mMaskedL2, mMaskedRInv, mCullFront, mCullBack)
		listOf(mMaskedL1, mMaskedL2, mMaskedRInv, mCullFront, mCullBack).forEach { root += RenderMesh(it.id) }

		// Zone 4: SurfaceSlice x Isolated Group x Mask x Nested 2-level Isolated Groups
		// Hidden host mesh (opacity = 0) with 4 quads -> 4 distinct SurfaceSlices
		val hostQuads = listOf(
			floatArrayOf(4f, 84f, 22f, 24f),
			floatArrayOf(32f, 84f, 24f, 24f),
			floatArrayOf(62f, 84f, 24f, 24f),
			floatArrayOf(10f, 118f, 34f, 32f),
		)
		val hostPos = FloatArray(hostQuads.size * 8)
		val hostUv = FloatArray(hostQuads.size * 8)
		val hostIdx = IntArray(hostQuads.size * 6)
		for ((qi, q) in hostQuads.withIndex()) {
			val (qx, qy, qw, qh) = q
			val v = qi * 4
			hostPos[v * 2 + 0] = qx; hostPos[v * 2 + 1] = qy
			hostPos[v * 2 + 2] = qx + qw; hostPos[v * 2 + 3] = qy
			hostPos[v * 2 + 4] = qx; hostPos[v * 2 + 5] = qy + qh
			hostPos[v * 2 + 6] = qx + qw; hostPos[v * 2 + 7] = qy + qh
			hostUv[v * 2 + 0] = 0f; hostUv[v * 2 + 1] = 0f
			hostUv[v * 2 + 2] = 1f; hostUv[v * 2 + 3] = 0f
			hostUv[v * 2 + 4] = 0f; hostUv[v * 2 + 5] = 1f
			hostUv[v * 2 + 6] = 1f; hostUv[v * 2 + 7] = 1f
			hostIdx[qi * 6 + 0] = v; hostIdx[qi * 6 + 1] = v + 1; hostIdx[qi * 6 + 2] = v + 2
			hostIdx[qi * 6 + 3] = v + 1; hostIdx[qi * 6 + 4] = v + 3; hostIdx[qi * 6 + 5] = v + 2
		}
		val hostMesh = Mesh(
			id = "z4_host", name = "z4_host", parent = null,
			geometry = MeshGeometry(Floats.wrap(hostPos), Floats.wrap(hostUv), Ints.wrap(hostIdx)),
			offsets = null, drawOrder = 300f, opacity = 0f, page = 0,
		)
		meshes += hostMesh
		root += RenderMesh(hostMesh.id)

		fun sliceIndices(qi: Int): Ints {
			val b = qi * 4
			return Ints.values(b, b + 1, b + 2, b + 1, b + 3, b + 2)
		}
		val sliceStandalone = SurfaceSlice(
			id = "z4_slice_standalone", name = "z4_slice_standalone", meshId = hostMesh.id,
			indices = sliceIndices(0), culling = true, drawOrder = 310f, page = 1, userData = "slice-udat",
		)
		val sliceOnlyIso = SurfaceSlice(
			id = "z4_slice_only_iso", name = "z4_slice_only_iso", meshId = hostMesh.id,
			indices = sliceIndices(1), drawOrder = 320f, page = 2,
		)
		val sliceMixedIso = SurfaceSlice(
			id = "z4_slice_mixed_iso", name = "z4_slice_mixed_iso", meshId = hostMesh.id,
			indices = sliceIndices(2), drawOrder = 330f, page = 3,
		)
		val sliceNestedIso = SurfaceSlice(
			id = "z4_slice_nested_iso", name = "z4_slice_nested_iso", meshId = hostMesh.id,
			indices = sliceIndices(3), drawOrder = 350f, page = 1,
		)
		slices += listOf(sliceStandalone, sliceOnlyIso, sliceMixedIso, sliceNestedIso)
		root += RenderMesh(sliceStandalone.id)

		val compHalf = Composite(opacity = 0.5f)
		parts += Part("PartSliceOnly", "PartSliceOnly", listOf(ChildRef.MeshRef(sliceOnlyIso.id)), groupMode = GroupMode.ISOLATED, drawOrder = 320, composite = compHalf)
		root += RenderGroup("PartSliceOnly", 320, listOf(RenderMesh(sliceOnlyIso.id)), composite = compHalf)

		val plainDistant = quad("z4_plain_distant", 94f, 124f, 20f, 20f, 331f, 1)
		meshes += plainDistant
		parts += Part("PartSliceMixed", "PartSliceMixed", listOf(ChildRef.MeshRef(sliceMixedIso.id), ChildRef.MeshRef(plainDistant.id)), groupMode = GroupMode.ISOLATED, drawOrder = 330, composite = compHalf)
		root += RenderGroup("PartSliceMixed", 330, listOf(RenderMesh(sliceMixedIso.id), RenderMesh(plainDistant.id)), composite = compHalf)

		val z4Bg = quad("z4_nested_bg", 4f, 114f, 82f, 42f, 340f, 0, 0.1f, 0.1f, 0.9f, 0.9f)
		val z4Mask = quad("z4_nested_mask", 8f, 116f, 42f, 36f, 345f, 0, 0.2f, 0.2f, 0.9f, 0.9f, visible = false)
		val z4PartMaskMesh = quad("z4_part_mask_mesh", 26f, 126f, 18f, 22f, 346f, 4)
		val z4NestedLeaf = quad("z4_nested_leaf", 48f, 120f, 32f, 28f, 351f, 2, blend = ColorBlend.OVERLAY)
		meshes += listOf(z4Bg, z4Mask, z4PartMaskMesh, z4NestedLeaf)
		root += RenderMesh(z4Bg.id)

		val compMaskSrc = Composite(ColorBlend.SCREEN, AlphaBlend.OVER, opacity = 0.7f)
		val compInner = Composite(ColorBlend.MULTIPLY, AlphaBlend.OVER, maskedByParts = listOf("PartMaskSrc"), invertMask = true, opacity = 0.85f, multiply = Rgb(0.9f, 0.85f, 1f), screen = Rgb(0.05f, 0f, 0.1f))
		val compOuter = Composite(ColorBlend.OVERLAY, AlphaBlend.ATOP, maskedBy = listOf(z4Mask.id), opacity = 0.8f, multiply = Rgb(1f, 0.9f, 0.8f), screen = Rgb(0f, 0.05f, 0.1f))
		val outerChannels = mapOf(
			Channel.OPACITY to scalarTrack("ParamA", 0.45f, 0.95f),
			Channel.MULTIPLY_COLOR to colorTrack("ParamA", Rgb(1f, 0.9f, 0.8f), Rgb(0.6f, 1f, 0.9f)),
			Channel.SCREEN_COLOR to colorTrack("ParamA", Rgb.Black, Rgb(0.1f, 0.05f, 0.15f)),
		)
		parts += Part("PartMaskSrc", "PartMaskSrc", listOf(ChildRef.MeshRef(z4PartMaskMesh.id)), groupMode = GroupMode.ISOLATED, drawOrder = 346, composite = compMaskSrc)
		parts += Part("PartInnerIso", "PartInnerIso", listOf(ChildRef.MeshRef(sliceNestedIso.id)), groupMode = GroupMode.ISOLATED, drawOrder = 350, composite = compInner)
		parts += Part("PartOuterIso", "PartOuterIso", listOf(ChildRef.MeshRef(z4NestedLeaf.id), ChildRef.PartRef("PartInnerIso")), groupMode = GroupMode.ISOLATED, drawOrder = 355, channels = outerChannels, composite = compOuter)
		root += RenderGroup("PartMaskSrc", 346, listOf(RenderMesh(z4PartMaskMesh.id)), composite = compMaskSrc)
		root += RenderGroup(
			"PartOuterIso", 355,
			listOf(RenderMesh(z4NestedLeaf.id), RenderGroup("PartInnerIso", 350, listOf(RenderMesh(sliceNestedIso.id)), composite = compInner)),
			channels = outerChannels,
			composite = compOuter,
		)

		// Zone 5: Interactive hit area + occluder surface + mesh/wall/bone colliders + logic graph
		val hitFace = quad("z5_hit_face", 130f, 108f, 44f, 44f, 400f, 1)
		val phoneOcc = quad("z5_phone_occ", 132f, 110f, 20f, 40f, 410f, 2)
		meshes += listOf(hitFace, phoneOcc)
		root += RenderMesh(hitFace.id)
		root += RenderMesh(phoneOcc.id)

		val bone = Bone("B0", "Bone0", restX = 180f, restY = 120f, length = 20f)
		val ir = RigIR(
			canvas = Canvas(canvasW.toFloat(), canvasH.toFloat()),
			parameters = listOf(Parameter("ParamA", "ParamA", 0f, 1f, 0f)),
			parts = parts,
			bones = listOf(bone),
			meshes = meshes,
			surfaceSlices = slices,
			renderRoot = RenderGroup(null, 500, root),
			textures = Textures(pages = listOf(p0, p1, p2, p3, p4)),
			physics = Physics(fps = 60f, gravityX = 0.1f, gravityY = -0.9f, windX = 0.2f, windY = 0f),
			advanced = AdvancedIR(
				hitAreas = listOf(HitAreaIR("HitAreaFace", "Face", listOf(hitFace.id))),
				touchPolicies = mapOf(phoneOcc.id to 2),
				colliders = listOf(ColliderIR("bone_coll", capsule = false, deformer = "B0", ax = 10f, ay = 0f, bx = 10f, by = 0f, radiusA = 8f, radiusB = 8f)),
				meshColliders = listOf(
					MeshColliderIR(
						mesh = hitFace.id, friction = 0.25f, margin = 1.5f, mode = 0, extendTop = 18f,
						stiffness = 0.7f, restitution = 0.2f, normalAngle = 120f,
						simMask = (1L shl 0) or (1L shl 35), simIds = listOf("sim_0", "sim_35"),
						openEdges = listOf(0), inside = true,
					),
				),
				wallColliders = listOf(
					WallColliderIR(
						id = "desk_edge", mesh = hitFace.id, vertex = 0,
						points = Floats.values(0f, 0f, 40f, 0f, 60f, 10f),
						openSegments = listOf(1), twoSided = true, friction = 0.3f, stiffness = 0.85f, restitution = 0.1f,
					),
				),
				dynamicSurfaces = listOf(DynamicSurfaceIR("phone", phoneOcc.id, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)),
				logicGraph = LogicGraphIR(
					registerCount = 4, stateSlots = 0,
					inputs = listOf(GraphInputIR("stroke_speed", 0f)),
					ops = listOf(
						GraphOpIR.ReadInput(0, 0),
						GraphOpIR.Const(1, 0.5f),
						GraphOpIR.Mul(0, 1, 2),
						GraphOpIR.Const(3, 1f),
						GraphOpIR.WriteParam("ParamA", 2, 3, GraphWriteMode.ADD),
					),
					machines = listOf(
						StateMachineIR(
							id = "main", initialState = "idle",
							states = listOf(SmStateIR("idle"), SmStateIR("happy")),
							transitions = listOf(SmTransitionIR(from = "idle", to = "happy", condReg = 0, priority = 5)),
						),
					),
				),
			),
		)

		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = true))
		val chunks = readChunks(bytes)
		assertEquals(2, chunks["BONE"]?.first, "Expected BONE v2")
		assertEquals(1, chunks["SLCE"]?.first, "Expected SLCE v1")
		assertEquals(3, chunks["PHYS"]?.first, "Expected PHYS v3")
		for (tag in listOf("HITA", "TOCH", "GRPH", "MCOL", "MCSM", "WALL", "SURF", "COLL", "UDAT")) {
			assertTrue(tag in chunks, "Expected $tag chunk in v2 advanced .p2lrt, got ${chunks.keys}")
		}
		assertFalse("GLUE" in chunks || "SKIN" in chunks, "v2 must not emit legacy GLUE/SKIN chunks")
		// UDAT must carry both host mesh userData ("front-udat") and SurfaceSlice userData ("slice-udat")
		assertEquals(2, ByteBuffer.wrap(chunks.getValue("UDAT").second).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
		// 0xFFFFFFFFL (low 32 bits only, distinct from -1L) must also emit MCSM
		val low32Ir = ir.copy(advanced = ir.advanced.copy(meshColliders = listOf(ir.advanced.meshColliders.single().copy(simMask = 0xFFFFFFFFL, simIds = emptyList()))))
		assertTrue("MCSM" in readChunks(P2lrt.write(low32Ir, P2lrt.Options(version = 2, advanced = true))), "0xFFFFFFFFL simMask must emit MCSM")

		// Verify reversed GPU CCW winding via C ABI for both ordinary mesh and SurfaceSlice
		val sliceStandaloneIdx = meshes.size
		val abiIndices = readMeshIndicesViaAbi(bytes, listOf(cullFrontMeshIdx, sliceStandaloneIdx))
		assertContentEquals(intArrayOf(2, 1, 0, 2, 3, 1), abiIndices.getValue(cullFrontMeshIdx), "v2 mesh indices must reverse to GPU CCW")
		assertContentEquals(intArrayOf(2, 1, 0, 2, 3, 1), abiIndices.getValue(sliceStandaloneIdx), "v2 slice indices must reverse to GPU CCW")

		// Full render parity: SoftwareRasterizer == p2l_render (CPU) == p2l_gpu_draw_rig (Software GPU)
		runtime.load(bytes).use { rig ->
			runtime.createSoftwareGpu().use { gpu ->
				val texIds = pageRgbas.map { (pw, ph, rgba) ->
					gpu.uploadTexture(rgba, pw, ph, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT, mipmaps = false, filtering = P2lRuntime.GPU_FILTER_BILINEAR)
				}.toIntArray()
				gpu.createTarget().use { target ->
					val viewports = listOf(
						Triple("fit", canvasW to canvasH, floatArrayOf(1f, 0f, 0f)),
						Triple("zoom_tl", 160 to 120, floatArrayOf(1.5f, -4f, -4f)),
						Triple("zoom_mid", 160 to 120, floatArrayOf(1.6f, -90f, -65f)),
						Triple("mask_corner", 120 to 96, floatArrayOf(1.8f, -238f, -96f)),
					)
					for (paramA in listOf(0f, 0.55f, 1f)) {
						rig.set(mapOf("ParamA" to paramA))
						rig.evaluate()

						// 1. CPU p2l_render (straight) == Kotlin SoftwareRasterizer on full canvas
						val cpuStraight = ByteArray(canvasW * canvasH * 4)
						assertTrue(rig.render(cpuStraight, canvasW, canvasH, straight = true))
						val positions = ir.meshes.withIndex().associate { (i, m) -> m.id to rig.vertices(i) }
						val opacities = (ir.meshes.map { it.id } + ir.surfaceSlices.map { it.id }).withIndex().associate { (i, id) -> id to rig.opacity(i) }
						val orders = (ir.meshes.map { it.id } + ir.surfaceSlices.map { it.id }).withIndex().associate { (i, id) -> id to rig.drawOrder(i) }
						val colors = IrColors(ir)
						val vals = mapOf("ParamA" to paramA)
						val refArgb = SoftwareRasterizer(ir).render(
							PoseGeometry(positions, opacities, orders),
							colors.at(vals),
							FrameSpec(0f, 0f, canvasW.toFloat(), canvasH.toFloat(), canvasW, canvasH),
							parts = colors.parts(vals),
						).argb
						var worstCpuVsRef = 0
						var worstRefAt = ""
						for (i in refArgb.indices) {
							val want = refArgb[i]
							val gotA = cpuStraight[i * 4 + 3].toInt() and 0xFF
							val gotR = cpuStraight[i * 4].toInt() and 0xFF
							val gotG = cpuStraight[i * 4 + 1].toInt() and 0xFF
							val gotB = cpuStraight[i * 4 + 2].toInt() and 0xFF
							val d = maxOf(
								abs((want ushr 24 and 0xFF) - gotA),
								abs((want ushr 16 and 0xFF) - gotR),
								abs((want ushr 8 and 0xFF) - gotG),
								abs((want and 0xFF) - gotB),
							)
							if (d > worstCpuVsRef) {
								worstCpuVsRef = d
								val x = i % canvasW
								val y = i / canvasW
								worstRefAt = "($x,$y) ref=[${want ushr 16 and 0xFF},${want ushr 8 and 0xFF},${want and 0xFF},${want ushr 24 and 0xFF}] p2l=[$gotR,$gotG,$gotB,$gotA]"
							}
						}
						assertTrue(worstCpuVsRef <= 1, "p2l_render vs SoftwareRasterizer max delta=$worstCpuVsRef at ParamA=$paramA $worstRefAt")

						// 2. GPU p2l_gpu_draw_rig == CPU p2l_render (premul) across all 4 viewports
						for ((vpName, dims, vpParams) in viewports) {
							val (vw, vh) = dims
							val (scale, ox, oy) = vpParams
							val cpuPremul = ByteArray(vw * vh * 4)
							assertTrue(rig.render(cpuPremul, vw, vh, transform = floatArrayOf(scale, 0f, 0f, scale, ox, oy), straight = false))
							assertTrue(target.ensure(vw, vh, samples = 0, scale = 1) != null)
							assertTrue(gpu.drawRig(target, rig, texIds, vw, vh, scale, ox, oy))
							val gpuPremul = checkNotNull(target.readPixels(vw, vh))
							var maxDiff = 0
							var worstAt = ""
							for (y in 0 until vh) {
								for (x in 0 until vw) {
									val o = (y * vw + x) * 4
									for (c in 0 until 4) {
										val d = abs((cpuPremul[o + c].toInt() and 0xFF) - (gpuPremul[o + c].toInt() and 0xFF))
										if (d > maxDiff) {
											maxDiff = d
											worstAt = "($x,$y) ch=$c cpu=${cpuPremul[o + c].toInt() and 0xFF} gpu=${gpuPremul[o + c].toInt() and 0xFF}"
										}
									}
								}
							}
							assertTrue(maxDiff <= 2, "GPU vs CPU mismatch at ParamA=$paramA vp=$vpName: maxDiff=$maxDiff at $worstAt")

							if (vpName == "fit") {
								// Premultiplied AddPremultiplied over alpha=0 preserves RGB glow with alpha=0
								val go = (63 * vw + 11) * 4
								assertEquals(0, gpuPremul[go + 3].toInt() and 0xFF, "AddPremultiplied over alpha=0 must keep alpha=0")
								assertTrue((gpuPremul[go].toInt() and 0xFF) > 80, "AddPremultiplied over alpha=0 must keep RGB glow")
								// Front-facing culled mesh draws; back-facing culled mesh is empty
								assertEquals(255, gpuPremul[(62 * vw + 214) * 4 + 3].toInt() and 0xFF, "Front-facing culled mesh must draw")
								assertEquals(0, gpuPremul[(62 * vw + 228) * 4 + 3].toInt() and 0xFF, "Back-facing culled mesh must be culled")
								// PR #122: Slice-only isolated group & slice+plain isolated group both draw full interior
								assertTrue((gpuPremul[(96 * vw + 44) * 4 + 3].toInt() and 0xFF) > 100, "Slice-only isolated group must draw")
								assertTrue((gpuPremul[(96 * vw + 74) * 4 + 3].toInt() and 0xFF) > 100, "Mixed isolated group must not clip SurfaceSlice")
								assertTrue((gpuPremul[(134 * vw + 104) * 4 + 3].toInt() and 0xFF) > 100, "Mixed isolated group must draw plain mesh")
							}
						}
					}
				}
				texIds.forEach(gpu::freeTexture)
			}

			// 3. Interactive ABI 1.6 checks (GRPH + TOCH + HITA + SURF + occupiedRects + telemetry)
			assertEquals(listOf("stroke_speed"), rig.graphInputNames)
			assertTrue(rig.graphSetInput(0, 0.75f))
			rig.updateStages(1f / 60f, P2lRuntime.STAGE_GRAPH or P2lRuntime.STAGE_ALL)
			assertEquals("happy", rig.stateMachineStates()["main"])
			val occluded = rig.hitTestEx(140f, 130f, P2lRuntime.HIT_OCCLUDERS)
			assertTrue(occluded.occluded, "phone_occ OCCLUDER must block HitAreaFace at (140,130), got $occluded")
			val faceHit = rig.hitTestEx(162f, 130f, P2lRuntime.HIT_OCCLUDERS)
			assertTrue(faceHit.hit && !faceHit.occluded && faceHit.hitAreaId == "HitAreaFace", "Expected HitAreaFace at (162,130), got $faceHit")
			assertEquals(1, rig.surfaceCount)
			assertTrue(rig.occupiedRects(8).isNotEmpty())
			rig.frameTelemetry()
		}
	}

	@Test
	fun fullDeformationAndEvaluatorParityMatrix() {
		val runtime = loadRuntime()
		val pPose = Parameter("Pose", "Pose", 0f, 2f, 0f)
		val pTrack = Parameter("Track", "Track", -1f, 2f, 0f)
		val pBoost = Parameter("Boost", "Boost", -1f, 1f, 0f, blend = true)
		val pRepeat = Parameter("Rep", "Rep", 0f, 10f, 0f, repeat = true)
		val pGate = Parameter("Gate", "Gate", 0f, 2f, 0f)
		val pCollapse = Parameter("Collapse", "Collapse", 0f, 1f, 0f)
		val pBlend = Parameter("Blend", "Blend", 0f, 1f, 0f, blend = true)
		val pLimit = Parameter("Lim", "Lim", 0f, 1f, 0.5f)
		val pIsoOp = Parameter("IsoOp", "IsoOp", 0f, 1f, 0f)

		val b0 = Bone(
			"B0", "B0", restX = 50f, restY = 0f, length = 40f,
			pivot = KeyGrid(
				listOf(KeyAxis("Pose", Floats.values(0f, 1f, 2f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(50f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(55f, 10f, 60f, 1.4f)),
					KeyCell(Ints.values(2), Pivot(40f, -15f, -45f, 0.8f)),
				),
			),
		)
		val b1 = Bone(
			"B1", "B1", parent = "B0", restX = 40f, restY = 0f, length = 40f,
			pivot = KeyGrid(
				listOf(KeyAxis("Pose", Floats.values(0f, 1f, 2f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(40f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(40f, 0f, -45f, 1.1f)),
					KeyCell(Ints.values(2), Pivot(40f, 0f, 60f, 0.9f)),
				),
			),
		)
		val bGated = Bone(
			"B_Gated", "B_Gated", part = "P_Sub", restX = 0f, restY = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Rep", Floats.values(0f, 10f))),
				listOf(KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)), KeyCell(Ints.values(1), Pivot(20f, 0f, 0f, 1f))),
			),
		)

		val rMod = Deformer.Rotation(
			"R_Mod", "R_Mod", parent = null, part = null, baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Track", Floats.values(-1f, 2f))),
				listOf(KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)), KeyCell(Ints.values(1), Pivot(100f, 20f, 0f, 1f))),
			),
		)
		val rSub = Deformer.Rotation(
			"R_Sub", "R_Sub", parent = null, part = "P_Sub", baseAngle = 0f, opacity = 0.5f,
			pivot = KeyGrid(
				listOf(KeyAxis("Rep", Floats.values(0f, 10f))),
				listOf(KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)), KeyCell(Ints.values(1), Pivot(50f, 0f, 0f, 1f))),
			),
		)
		val wCollapse = Deformer.Warp(
			"W_Collapse", "W_Collapse", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid(
				listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
					KeyCell(Ints.values(1), LatticePoints(Floats.values(50f, 50f, 50f, 50f, 50f, 50f, 50f, 50f))),
				),
			),
		)
		val rCollapsedChild = Deformer.Rotation(
			"R_CollapseChild", "R_CollapseChild", parent = "W_Collapse", part = null, baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
				listOf(KeyCell(Ints.values(0), Pivot(0.5f, 0.5f, 0f, 1f)), KeyCell(Ints.values(1), Pivot(0.5f, 0.5f, 0f, 1f))),
			),
		)
		val rOpParent = Deformer.Rotation("R_OpParent", "R_OpParent", parent = null, part = null, baseAngle = 0f, opacity = 1.6f, pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)))
		val rOpChild = Deformer.Rotation("R_OpChild", "R_OpChild", parent = "R_OpParent", part = null, baseAngle = 0f, opacity = 0.5f, pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)))
		val rHalf = Deformer.Rotation("R_Half", "R_Half", parent = null, part = null, baseAngle = 0f, opacity = 0.5f, pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)))

		val tri = MeshGeometry(Floats.values(50f, -10f, 90f, 0f, 70f, 20f), Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f), Ints.values(0, 1, 2))
		val smallTri = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2))

		val mDqs = Mesh(
			"M_DQS", "M_DQS", parent = null, geometry = tri, offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.9f, 0.5f, 0.2f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(InfluenceSource.Bone("B1"), Floats.values(0.7f, 0.5f, 0.1f), InfluenceBlendMode.SKIN_DQS),
			),
		)
		val mLbs = Mesh(
			"M_LBS", "M_LBS", parent = null, geometry = tri, offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.6f, 0.4f, 0f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("B1"), Floats.values(0.4f, 0.2f, 0.5f), InfluenceBlendMode.SKIN_LBS),
			),
		)
		val mMod = Mesh(
			"M_Mod", "M_Mod", parent = null, geometry = smallTri, offsets = null,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("R_Mod"),
					weights = Floats.values(1f, 0.5f, 0f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					intensityModulators = listOf(
						IntensityModulator(
							base = 0.25f,
							track = KeyGrid(
								listOf(KeyAxis("Track", Floats.values(0f, 1f))),
								listOf(KeyCell(Ints.values(0), ChannelValue.Scalar(0.5f)), KeyCell(Ints.values(1), ChannelValue.Scalar(0.8f))),
							),
							shapes = listOf(BlendBinding("Boost", Floats.values(-1f, 0f, 1f), 1, listOf(-0.5f, null, 1.5f))),
						),
					),
				),
			),
		)
		val mGatedChild = Mesh("M_GatedChild", "M_GatedChild", parent = "R_Sub", geometry = smallTri, offsets = null, opacity = 2.0f)
		val mCrossBone = Mesh(
			"M_CrossBone", "M_CrossBone", parent = null, geometry = smallTri, offsets = null,
			influences = listOf(DeformInfluence(InfluenceSource.Bone("B_Gated"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_DQS)),
		)
		val mCollapseLimit = Mesh(
			"M_CollapseLimit", "M_CollapseLimit", parent = "R_CollapseChild", geometry = smallTri, offsets = null,
			shapes = listOf(
				BlendBinding(
					parameter = "Blend", keys = Floats.values(0f, 1f), neutralIndex = 0,
					shapes = listOf(null, MeshShape(Floats.values(0f, 0f, 20f, 0f, 0f, 20f), 500f, 1f, Rgb.White, Rgb.Black)),
					limits = listOf(
						BlendLimit("Lim", listOf(BlendLimitPoint(0f, 0f), BlendLimitPoint(0.5f, 0.25f), BlendLimitPoint(0.5f, 0.75f), BlendLimitPoint(1f, 1f))),
					),
				),
			),
		)
		val mBlendOp = Mesh(
			"M_BlendOp", "M_BlendOp", parent = "R_Half", geometry = smallTri, offsets = null, opacity = 0.6f,
			shapes = listOf(BlendBinding("Blend", Floats.values(0f, 1f), 0, listOf(null, MeshShape(Floats.values(0f, 0f, 0f, 0f, 0f, 0f), 500f, 1.6f, Rgb.White, Rgb.Black)))),
		)
		val mPlainOp = Mesh("M_PlainOp", "M_PlainOp", parent = "R_Half", geometry = smallTri, offsets = null, opacity = 1.6f)
		val mOpChain = Mesh("M_OpChain", "M_OpChain", parent = "R_OpChild", geometry = smallTri, offsets = null, opacity = 1f)
		val mIsoCull = Mesh("M_IsoCull", "M_IsoCull", parent = null, geometry = smallTri, offsets = null, opacity = 1f)

		// Legacy glue pair lifted into v2 INFL
		val mGlueA = Mesh(
			"M_GlueA", "M_GlueA", parent = null, geometry = smallTri,
			offsets = KeyGrid(
				listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(30f, 0f, 30f, 0f, 30f, 0f))),
				),
			),
		)
		val mGlueB = Mesh("M_GlueB", "M_GlueB", parent = null, geometry = smallTri, offsets = null)
		val legacyGlue = Glue(
			id = "G_Legacy", meshA = "M_GlueA", meshB = "M_GlueB",
			pairs = listOf(GluePair(0, 0, 0.5f, 0.5f)),
			channels = mapOf(Channel.GLUE_INTENSITY to scalarTrack("IsoOp", 0f, 1f)),
			intensity = 1f,
		)
		val sliceGated = SurfaceSlice("S_Gated", "S_Gated", meshId = "M_GatedChild", indices = Ints.values(0, 1, 2), opacity = 1.6f)

		val partGateGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("Gate", Floats.values(0f, 1f))),
			listOf(KeyCell(Ints.values(0), ChannelValue.Scalar(500f)), KeyCell(Ints.values(1), ChannelValue.Scalar(500f))),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pPose, pTrack, pBoost, pRepeat, pGate, pCollapse, pBlend, pLimit, pIsoOp),
			parts = listOf(
				Part("P_Root", "Root", listOf(ChildRef.PartRef("P_Sub")), channels = mapOf(Channel.DRAW_ORDER to partGateGrid)),
				Part("P_Sub", "Sub", listOf(ChildRef.MeshRef("M_GatedChild"), ChildRef.MeshRef("S_Gated"))),
				Part(
					"P_Main", "Main",
					listOf("M_DQS", "M_LBS", "M_Mod", "M_CrossBone", "M_CollapseLimit", "M_BlendOp", "M_PlainOp", "M_OpChain", "M_GlueA", "M_GlueB").map(ChildRef::MeshRef),
				),
				Part("P_IsoZero", "IsoZero", listOf(ChildRef.MeshRef("M_IsoCull")), groupMode = GroupMode.ISOLATED, channels = mapOf(Channel.OPACITY to scalarTrack("IsoOp", 0f, 1f))),
			),
			rootChildren = listOf(ChildRef.PartRef("P_Root"), ChildRef.PartRef("P_Main"), ChildRef.PartRef("P_IsoZero")),
			deformers = listOf(rMod, rSub, wCollapse, rCollapsedChild, rOpParent, rOpChild, rHalf),
			bones = listOf(b0, b1, bGated),
			meshes = listOf(mDqs, mLbs, mMod, mGatedChild, mCrossBone, mCollapseLimit, mBlendOp, mPlainOp, mOpChain, mIsoCull, mGlueA, mGlueB),
			surfaceSlices = listOf(sliceGated),
			glues = listOf(legacyGlue),
		).withDerivedRenderRoot()

		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))
		val chunks = readChunks(bytes)
		assertTrue("BONE" in chunks && "INFL" in chunks && "SLCE" in chunks)
		assertFalse("GLUE" in chunks || "SKIN" in chunks, "v2 standard mode must lift legacy glues to INFL and emit zero GLUE/SKIN")

		val poses = listOf(
			mapOf("Pose" to 0f, "Track" to -0.5f, "Boost" to 0f, "Rep" to 0f, "Gate" to 0.5f, "Collapse" to 0f, "Blend" to 0f, "Lim" to 0.25f, "IsoOp" to 0f),
			mapOf("Pose" to 0.65f, "Track" to 0.5f, "Boost" to -1f, "Rep" to 12.5f, "Gate" to 0.5f, "Collapse" to 0f, "Blend" to 1f, "Lim" to 0.5f, "IsoOp" to 0.5f),
			mapOf("Pose" to 1.6f, "Track" to 0.5f, "Boost" to 1f, "Rep" to -2.5f, "Gate" to 0.5f, "Collapse" to 0f, "Blend" to 1f, "Lim" to 0.75f, "IsoOp" to 1f),
			mapOf("Pose" to 2f, "Track" to 1.5f, "Boost" to 0.5f, "Rep" to Float.NaN, "Gate" to 1.5f, "Collapse" to 1f, "Blend" to 0.5f, "Lim" to 0.5f, "IsoOp" to 0f),
		)

		runtime.load(bytes).use { rig ->
			val idxById = rig.meshIds.withIndex().associate { it.value to it.index }
			for ((pi, pose) in poses.withIndex()) {
				rig.set(pose)
				rig.evaluate()
				val kotlinPose = IrDeformationEvaluator.evaluate(ir, pose)
				for ((meshId, rustIdx) in idxById) {
					val rOp = rig.opacity(rustIdx)
					val kOp = kotlinPose.opacity[meshId] ?: 0f
					assertTrue(abs(rOp - kOp) <= 1e-4f, "pose#$pi mesh=$meshId opacity rust=$rOp kotlin=$kOp")
					val kVerts = kotlinPose.worldPositions[meshId] ?: continue
					val rVerts = rig.vertices(rustIdx)
					assertEquals(kVerts.size, rVerts.size, "pose#$pi mesh=$meshId vertex count")
					for (v in 0 until kVerts.size / 2) {
						val kx = kVerts[v * 2]
						val ky = -kVerts[v * 2 + 1]
						assertTrue(
							abs(rVerts[v * 2] - kx) <= 1e-3f && abs(rVerts[v * 2 + 1] - ky) <= 1e-3f,
							"pose#$pi mesh=$meshId v=$v rust=(${rVerts[v * 2]},${rVerts[v * 2 + 1]}) kotlin=($kx,$ky)",
						)
					}
				}
				// Verify exact semantic invariants on specific poses
				if (pi == 0) {
					assertTrue(abs((kotlinPose.opacity["M_OpChain"] ?: 0f) - 0.8f) < 1e-4f)
					assertFalse("M_IsoCull" in rig.renderOrder().map { rig.meshIds[it] }, "Zero-opacity isolated group must be culled from renderOrder")
				}
				if (pi == 2) {
					assertTrue(abs((kotlinPose.opacity["M_BlendOp"] ?: 0f) - 0.5f) < 1e-4f, "BlendShape opacity clamps before parent multiply")
					assertTrue(abs((kotlinPose.opacity["M_PlainOp"] ?: 0f) - 0.8f) < 1e-4f, "Plain opacity multiplies parent before final clamp")
					assertTrue("M_IsoCull" in rig.renderOrder().map { rig.meshIds[it] })
				}
			}
		}
	}

	/**
	 * A mesh resting in canvas pixels under a large warp, as rigs imported from `.cmo3` do, with a shape and a glued
	 * mesh, beside meshes whose unmoved keys the file leaves out: both evaluators put every vertex in the same place.
	 */
	@Test
	fun canvasPixelRestAndOmittedKeysPoseAlike() {
		val runtime = loadRuntime()
		val rest = FloatArray(18) { if (it % 2 == 0) 2000.37f + 13.71f * (it / 2) else 4500.61f - 27.33f * (it / 2) }
		fun offsets(seed: Int) = Floats.wrap(FloatArray(rest.size) { k -> (0.1373f * (seed + 1) * (k + 3) + 0.0719f * k) % 1f - rest[k] })
		fun geometry(positions: FloatArray) = MeshGeometry(Floats.of(positions), Floats.wrap(FloatArray(positions.size)), Ints.values(0, 1, 2))
		fun shape(target: Floats) = BlendBinding("Shape", Floats.values(0f, 1f), 0, listOf(null, MeshShape(target, 500f, 1f, Rgb.White, Rgb.Black)))
		val turn = KeyAxis("Turn", Floats.values(-1f, 0f, 1f))
		val still = Floats.wrap(FloatArray(rest.size))
		val moved = Floats.wrap(FloatArray(rest.size) { 210.5f - 31.25f * it })
		val warp = Deformer.Warp(
			"W", "W", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(500f, 1200f, 3100f, 1200f, 500f, 4200f, 3100f, 4200f))),
		)
		val ir = RigIR(
			canvas = Canvas(5000f, 6000f),
			parameters = listOf(Parameter("Turn", "Turn", -1f, 1f, 0.37f), Parameter("Lift", "Lift", 0f, 1f, 0f), Parameter("Shape", "Shape", 0f, 1f, 0f, blend = true)),
			deformers = listOf(warp),
			meshes = listOf(
				Mesh(
					"Pixels", "Pixels", parent = "W", geometry = geometry(rest),
					offsets = KeyGrid(listOf(turn, KeyAxis("Lift", Floats.values(0f, 1f))), List(6) { KeyCell(Ints.values(it % 3, it / 3), MeshOffsets(offsets(it))) }),
					shapes = listOf(shape(offsets(40))),
				),
				Mesh("Glued", "Glued", parent = null, geometry = geometry(FloatArray(rest.size) { 100f }), offsets = null),
				Mesh(
					"OmittedKey", "OmittedKey", parent = null, geometry = geometry(rest),
					offsets = KeyGrid(listOf(turn), listOf(moved, still, moved).mapIndexed { i, d -> KeyCell(Ints.values(i), MeshOffsets(d)) }), shapes = listOf(shape(moved)),
				),
				Mesh(
					"NeverMoved", "NeverMoved", parent = null, geometry = geometry(rest),
					offsets = KeyGrid(listOf(turn), List(3) { KeyCell(Ints.values(it), MeshOffsets(still)) }), shapes = listOf(shape(moved)),
				),
			),
			glues = listOf(Glue("G", "Pixels", "Glued", List(rest.size / 2) { GluePair(it, it, 0f, 1f) }, intensity = 1f)),
		).withDerivedRenderRoot()

		runtime.load(P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))).use { rig ->
			for (turnAt in listOf(-1f, -0.71f, -0.25f, 0f, 0.37f, 0.6f)) for ((lift, shaped) in listOf(0f to 0f, 0.3f to 0f, 0.3f to 0.8f, 1f to 1f)) {
				val pose = mapOf("Turn" to turnAt, "Lift" to lift, "Shape" to shaped)
				rig.set(pose)
				rig.evaluate()
				val kotlin = IrDeformationEvaluator.evaluate(ir, pose).worldPositions
				for ((index, id) in rig.meshIds.withIndex()) {
					val points = rig.vertices(index)
					for (k in points.indices) {
						val want = if (k % 2 == 0) kotlin.getValue(id)[k] else -kotlin.getValue(id)[k]
						assertTrue(abs(points[k] - want) <= 0.005f, "$id at $pose: coordinate $k rust=${points[k]} kotlin=$want")
					}
				}
			}
		}
	}

	@Test
	fun v1CompatibilityLossGuardsAndPruningContracts() {
		val runtime = loadRuntime()
		val geo = MeshGeometry(Floats.values(0f, 0f, 20f, 0f, 0f, 20f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2))

		// 1. v1 loss reporting + safe load + v1 reversed GPU CCW winding
		val bone = Bone("B0", "Bone0", restX = 10f, restY = 20f, length = 30f)
		val v1Ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("P", "P", 0f, 1f, 0f)),
			deformers = listOf(Deformer.Rotation("R0", "Rot0", parent = "B0", part = null, baseAngle = 0f, pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)))),
			bones = listOf(bone),
			parts = listOf(Part("Part0", "Part0", listOf(ChildRef.MeshRef("M0"), ChildRef.MeshRef("S0")))),
			rootChildren = listOf(ChildRef.PartRef("Part0")),
			meshes = listOf(
				Mesh(
					"M0", "Mesh0", parent = "B0", geometry = geo, offsets = null, culling = true,
					influences = listOf(DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_DQS)),
					maskedBy = listOf("S0"),
				),
			),
			surfaceSlices = listOf(SurfaceSlice("S0", "Slice0", meshId = "M0", indices = Ints.values(0, 1, 2))),
			physics = Physics(fps = 60f, gravityX = 0.25f, gravityY = -1f),
		).withDerivedRenderRoot()
		val losses = P2lrt.version1Losses(v1Ir)
		assertTrue(losses.any { it.objectId == "B0" && it.feature == Feature.BONES && it.handling == Handling.DROPPED })
		assertTrue(losses.any { it.objectId == "M0" && it.feature == Feature.SKINNING && it.handling == Handling.DROPPED })
		assertTrue(losses.any { it.objectId == "S0" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED })
		assertTrue(losses.any { it.objectId == "*" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED && "forces" in it.note })
		val v1Bytes = P2lrt.write(v1Ir, P2lrt.Options(version = 1))
		assertContentEquals(intArrayOf(2, 1, 0), readMeshIndicesViaAbi(v1Bytes, listOf(0)).getValue(0), "v1 indices must reverse to GPU CCW")
		runtime.load(v1Bytes).use { rig ->
			rig.evaluate()
			assertEquals(1, rig.meshIds.size)
		}

		// 2. Chained dynamic glue lifting fails fast at term cap instead of exponential blowup
		val gateParams = (0 until 12).map { i -> Parameter("Gate$i", "Gate$i", 0f, 1f, 0f) }
		val glueBlowupIr = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = gateParams,
			meshes = listOf(Mesh("MA", "MA", null, geometry = geo, offsets = null), Mesh("MB", "MB", null, geometry = geo, offsets = null)),
			glues = gateParams.mapIndexed { i, p ->
				Glue("DynGlue$i", "MA", "MB", listOf(GluePair(0, 0, 0.5f, 0.5f)), mapOf(Channel.GLUE_INTENSITY to scalarTrack(p.id, 0f, 1f)), 1f)
			},
		).withDerivedRenderRoot()
		val ex = assertFailsWith<IllegalStateException> { P2lrt.liftLegacyGlues(glueBlowupIr) }
		assertTrue(P2lrt.MAX_LEGACY_LIFT_TERMS_PER_VERTEX.toString() in ex.message.orEmpty() && "MA" in ex.message.orEmpty())

		// 3. Collider filtering keeps standalone colliders with '#' and drops orphaned simulation colliders
		fun minimalSim(id: String, targetMesh: String, colliders: List<String>) = SimulationIR(
			id = id, fps = 60f, substeps = 2, gravityX = 0f, gravityY = -1f, windX = 0f, windY = 0f, pinCompliance = 0f,
			targets = listOf(SimTarget(targetMesh, 3)),
			particles = SimParticles(
				invMass = Floats.values(0f, 1f, 1f), damping = Floats.values(0.9f, 0.9f, 0.9f),
				windFactor = Floats.values(1f, 1f, 1f), pinWeight = Floats.values(1f, 0f, 0f),
				goalCompliance = Floats.values(0f, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
				goalOffsetX = Floats.values(0f, 0f, 0f), goalOffsetY = Floats.values(0f, 0f, 0f),
				anchorMesh = listOf("", "", ""), anchorVertex = Ints.values(0, 0, 0),
			),
			stretch = SimStretch(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			triangles = SimTriangles(Ints.Empty, Ints.Empty, Ints.Empty, Floats.Empty),
			bends = SimBends(Ints.Empty, Ints.Empty, Floats.Empty),
			welds = SimWelds(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			longRange = SimLongRange(Ints.Empty, Ints.Empty, Floats.Empty),
			parameters = emptyList(), physicsGroups = emptyList(), statics = emptyList(), colliders = colliders,
		)
		val collIr = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			meshes = listOf(Mesh("M_live", "Live", null, geometry = geo, offsets = null)),
			advanced = AdvancedIR(
				simulations = listOf(
					minimalSim("SimKeep", "M_live", listOf("SimKeep#0")),
					minimalSim("SimDrop", "M_missing", listOf("SimDrop#0", "SimDropPlain")),
				),
				colliders = listOf(
					ColliderIR("SimKeep#0", capsule = false, radiusA = 5f),
					ColliderIR("SimDrop#0", capsule = false, radiusA = 5f),
					ColliderIR("SimDropPlain", capsule = false, radiusA = 5f),
					ColliderIR("collar#1", capsule = false, radiusA = 5f),
				),
			),
		).withDerivedRenderRoot()
		val collChunks = readChunks(P2lrt.write(collIr, P2lrt.Options(version = 2, advanced = true)))
		val collCount = ByteBuffer.wrap(collChunks.getValue("COLL").second).order(ByteOrder.LITTLE_ENDIAN).getInt(24)
		assertEquals(2, collCount, "Expected SimKeep#0 and standalone collar#1 only")
	}
}
