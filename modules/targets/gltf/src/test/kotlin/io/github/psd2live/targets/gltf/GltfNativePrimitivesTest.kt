/**
 * Verifies glTF/GLB export of bones, skinning weights, surface slice primitives, depth ordering, and overflow guards.
 */
package io.github.psd2live.targets.gltf

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.spine.MiniJson
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GltfNativePrimitivesTest {
	private fun png() = Bytes.wrap(
		PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())),
	)

	private fun parseGlbJson(glb: ByteArray): Map<String, Any?> {
		val buf = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN)
		assertEquals(0x46546C67, buf.int) // glTF magic
		assertEquals(2, buf.int) // version 2
		buf.int // total length
		val jsonLen = buf.int
		assertEquals(0x4E4F534A, buf.int) // JSON chunk
		val jsonBytes = ByteArray(jsonLen)
		buf.get(jsonBytes)
		@Suppress("UNCHECKED_CAST")
		return MiniJson(jsonBytes.decodeToString().trimEnd()).value() as Map<String, Any?>
	}

	@Test fun exportsBonesAsSkinJointsInfluencesAsJointsWeightsAndSlicesAsSharedPrimitives() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val frontUvs = floatArrayOf(0.25f, 0f, 1f, 0f, 1f, 1f, 0.25f, 1f)

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamA", "A", 0f, 1f, 0f)),
			bones = listOf(
				Bone(id = "bone_a", name = "A", parent = null, restX = 50f, restY = 50f, restAngle = 0f, length = 30f),
				Bone(id = "bone_b", name = "B", parent = "bone_a", restX = 30f, restY = 0f, restAngle = 0f, length = 20f),
			),
			meshes = listOf(
				Mesh(
					id = "hair_host", name = "Hair", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone("bone_a"), Floats.values(1f, 0.5f, 0.5f, 1f), InfluenceBlendMode.SKIN_LBS),
						DeformInfluence(InfluenceSource.Bone("bone_b"), Floats.values(0f, 0.5f, 0.5f, 0f), InfluenceBlendMode.SKIN_LBS),
					),
				),
			),
			surfaceSlices = listOf(
				SurfaceSlice(
					id = "hair_back", name = "Back", meshId = "hair_host",
					indices = Ints.values(0, 1, 2), uvs = null, drawOrder = 300f, opacity = 0.8f, page = 0,
				),
				SurfaceSlice(
					id = "hair_front", name = "Front", meshId = "hair_host",
					indices = Ints.values(0, 2, 3), uvs = Floats.values(*frontUvs), drawOrder = 700f, opacity = 0.9f, page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)

		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>): PoseGeometry = PoseGeometry(
					positions = mapOf("hair_host" to rest, "hair_back" to rest, "hair_front" to rest),
					opacity = mapOf("hair_host" to 1f, "hair_back" to 0.8f, "hair_front" to 0.9f),
					drawOrder = mapOf("hair_host" to 500f, "hair_back" to 300f, "hair_front" to 700f),
				)
				override fun close() {}
			}
		}

		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(GltfTarget(eval), ir, ExportOptions("hero", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = parseGlbJson(files.getValue("hero.glb"))

		// Skins & joints
		val skins = doc["skins"].arr()
		assertEquals(1, skins.size)
		val skin = skins[0].obj()
		assertEquals(2, skin["joints"].arr().size)
		assertNotNull(skin["inverseBindMatrices"])

		// Nodes: [0]=hair_host (with skin=0), [1]=bone_a (child 2), [2]=bone_b, [3]=rig (children [0, 1])
		val nodes = doc["nodes"].arr().map { it.obj() }
		assertEquals("hair_host", nodes[0]["name"].str())
		assertEquals(0.0, nodes[0]["skin"].num())
		assertEquals("bone_a", nodes[1]["name"].str())
		assertEquals(listOf(2.0), nodes[1]["children"].arr())
		assertEquals("bone_b", nodes[2]["name"].str())

		// Mesh primitives share JOINTS_0 and WEIGHTS_0 while getting distinct POSITION Z layers
		val mesh = doc["meshes"].arr().single().obj()
		val primitives = mesh["primitives"].arr().map { it.obj() }
		assertEquals(2, primitives.size)
		val attrs0 = primitives[0]["attributes"].obj()
		val attrs1 = primitives[1]["attributes"].obj()
		assertTrue(attrs0["POSITION"] != attrs1["POSITION"], "Each slice must have its own Z position buffer")
		val accessors = doc["accessors"].arr().map { it.obj() }
		val z0 = accessors[attrs0["POSITION"].num().toInt()]["min"].arr()[2].num()
		val z1 = accessors[attrs1["POSITION"].num().toInt()]["min"].arr()[2].num()
		assertTrue(z0 < z1, "hair_back Z ($z0) must be behind hair_front Z ($z1)")
		assertEquals(attrs0["JOINTS_0"], attrs1["JOINTS_0"])
		assertEquals(attrs0["WEIGHTS_0"], attrs1["WEIGHTS_0"])
		assertNotNull(attrs0["JOINTS_0"])
		assertNotNull(attrs0["WEIGHTS_0"])
		// hair_front has custom UVs, so TEXCOORD_0 differs from hair_back
		assertTrue(attrs0["TEXCOORD_0"] != attrs1["TEXCOORD_0"])
		// Separate materials for hair_back and hair_front
		val materials = doc["materials"].arr().map { it.obj() }
		assertEquals(listOf("hair_back", "hair_front"), materials.map { it["name"].str() })
	}

	@Test fun preservesLegacyExportWithoutBonesOrSlices() {
		val rest = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			meshes = listOf(
				Mesh(
					id = "quad", name = "Quad", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)
		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(mapOf("quad" to rest), mapOf("quad" to 1f), mapOf("quad" to 500f))
				override fun close() {}
			}
		}
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(GltfTarget(eval), ir, ExportOptions("plain", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = parseGlbJson(files.getValue("plain.glb"))
		assertNull(doc["skins"])
		val prim = doc["meshes"].arr().single().obj()["primitives"].arr().single().obj()
		assertNull(prim["attributes"].obj()["JOINTS_0"])
		assertTrue(abs(doc["nodes"].arr().size - 2) == 0)
	}

	@Test fun routesUnboundAndPartialVertexResidualWeightsToStaticRootJoint() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			bones = listOf(
				Bone(id = "bone_a", name = "A", parent = null, restX = 50f, restY = 50f, restAngle = 0f, length = 30f),
			),
			meshes = listOf(
				Mesh(
					id = "partial_mesh", name = "Partial", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
					influences = listOf(
						// v0: 100% bone_a, v1: 40% bone_a + 60% static, v2: 0% bone_a (100% static), v3: 0% bone_a
						DeformInfluence(InfluenceSource.Bone("bone_a"), Floats.values(1f, 0.4f, 0f, 0f), InfluenceBlendMode.SKIN_LBS),
					),
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)
		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("partial_mesh" to rest),
					opacity = mapOf("partial_mesh" to 1f),
					drawOrder = mapOf("partial_mesh" to 500f),
				)
				override fun close() {}
			}
		}
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(GltfTarget(eval), ir, ExportOptions("partial", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val glb = files.getValue("partial.glb")
		val doc = parseGlbJson(glb)

		val skin = doc["skins"].arr().single().obj()
		// Joint 0 = bone_a, Joint 1 = static_root
		assertEquals(2, skin["joints"].arr().size)
		val nodes = doc["nodes"].arr().map { it.obj() }
		assertEquals("bone_a", nodes[1]["name"].str())
		assertEquals("static_root", nodes[2]["name"].str())

		// Read JOINTS_0 and WEIGHTS_0 from GLB binary chunk to verify v2 gets 100% joint 1 (static_root) and v1 gets 0.6/0.4.
		val buf = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN)
		buf.position(12)
		val jsonLen = buf.int
		buf.position(12 + 8 + jsonLen)
		val binLen = buf.int
		assertEquals(0x004E4942, buf.int) // BIN chunk
		val binStart = buf.position()
		assertTrue(binLen > 0)

		val attrs = doc["meshes"].arr().single().obj()["primitives"].arr().single().obj()["attributes"].obj()
		val accessors = doc["accessors"].arr().map { it.obj() }
		val bufferViews = doc["bufferViews"].arr().map { it.obj() }
		val jAcc = accessors[attrs["JOINTS_0"].num().toInt()]
		val wAcc = accessors[attrs["WEIGHTS_0"].num().toInt()]
		val jBv = bufferViews[jAcc["bufferView"].num().toInt()]
		val wBv = bufferViews[wAcc["bufferView"].num().toInt()]
		val jOff = binStart + jBv["byteOffset"].num().toInt()
		val wOff = binStart + wBv["byteOffset"].num().toInt()

		// v0: joint 0 weight 1.0
		assertEquals(0, buf.getShort(jOff + 0).toInt())
		assertEquals(1f, buf.getFloat(wOff + 0), 1e-5f)
		// v1: top weight is static_root (joint 1, 0.6), second is bone_a (joint 0, 0.4)
		assertEquals(1, buf.getShort(jOff + 8).toInt())
		assertEquals(0.6f, buf.getFloat(wOff + 16), 1e-5f)
		assertEquals(0, buf.getShort(jOff + 10).toInt())
		assertEquals(0.4f, buf.getFloat(wOff + 20), 1e-5f)
		// v2: unbound -> joint 1 (static_root) with weight 1.0, NOT bone_a (joint 0)
		assertEquals(1, buf.getShort(jOff + 16).toInt())
		assertEquals(1f, buf.getFloat(wOff + 32), 1e-5f)
	}

	@Test fun evaluatesDeformerParentedAndPivotedBonesFiltersInvalidSlicesAndInterleavesSliceDepth() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val rotDef = Deformer.Rotation(
			id = "rot_def", name = "RotDef", parent = null, part = null,
			baseAngle = 90f,
			pivot = KeyGrid.single(Pivot(100f, 50f, 0f, 2f)),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("P", "P", 0f, 1f, 0f)),
			deformers = listOf(rotDef),
			bones = listOf(
				// Parented to rot_def (90 deg, scale 2 around (100, 50)): local (10, 0) -> canvas (100, 70), angle 90, scale 2
				Bone(id = "b_under_def", name = "UnderDef", parent = "rot_def", restX = 10f, restY = 0f, restAngle = 0f, length = 20f),
				// Child of b_under_def with non-trivial rest pivot: local (20, 5), angle +15, scale 1.5
				Bone(
					id = "b_pivoted", name = "Pivoted", parent = "b_under_def",
					restX = 0f, restY = 0f, restAngle = 0f, length = 15f,
					pivot = KeyGrid(
						listOf(KeyAxis("P", Floats.values(0f, 1f))),
						listOf(
							KeyCell(Ints.values(0), Pivot(20f, 5f, 15f, 1.5f)),
							KeyCell(Ints.values(1), Pivot(20f, 5f, 45f, 1.5f)),
						),
					),
				),
			),
			meshes = listOf(
				Mesh(
					id = "hair_host", name = "Hair", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = -1,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone("b_under_def"), Floats.values(1f, 1f, 1f, 1f), InfluenceBlendMode.SKIN_LBS),
					),
				),
				Mesh(
					id = "face", name = "Face", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, drawOrder = 500f, page = 0,
				),
			),
			surfaceSlices = listOf(
				SurfaceSlice(id = "hair_back", name = "Back", meshId = "hair_host", indices = Ints.values(0, 1, 2), drawOrder = 300f, page = 0),
				SurfaceSlice(id = "hair_unbound", name = "Unbound", meshId = "hair_host", indices = Ints.values(0, 1, 2), drawOrder = 400f, page = -1),
				SurfaceSlice(id = "hair_front", name = "Front", meshId = "hair_host", indices = Ints.values(0, 2, 3), drawOrder = 700f, page = 0),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)

		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("hair_host" to rest, "face" to rest, "hair_back" to rest, "hair_unbound" to rest, "hair_front" to rest),
					opacity = mapOf("hair_host" to 1f, "face" to 1f, "hair_back" to 1f, "hair_unbound" to 1f, "hair_front" to 1f),
					drawOrder = mapOf("hair_host" to 500f, "face" to 500f, "hair_back" to 300f, "hair_unbound" to 400f, "hair_front" to 700f),
				)
				override fun close() {}
			}
		}

		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(GltfTarget(eval), ir, ExportOptions("complex", settings = mapOf("sample_pairs" to "0", "pixels_per_meter" to "100"))) { p, b -> files[p] = b }
		val glb = files.getValue("complex.glb")
		val doc = parseGlbJson(glb)

		// 1) Invalid slicePage=-1 slice is filtered out and never produces baseColorTexture.index == -1
		val materials = doc["materials"].arr().map { it.obj() }
		assertEquals(listOf("hair_back", "hair_front", "face"), materials.map { it["name"].str() })
		for (mat in materials) {
			val texIdx = mat["pbrMetallicRoughness"].obj()["baseColorTexture"].obj()["index"].num().toInt()
			assertTrue(texIdx >= 0, "Material ${mat["name"]} must not reference texture index $texIdx")
		}

		// 2) Slices interleave with intermediate face mesh along Z: hair_back (0) < face (0.0005) < hair_front (0.001)
		val gltfMeshes = doc["meshes"].arr().map { it.obj() }
		val accessors = doc["accessors"].arr().map { it.obj() }
		val hairMesh = gltfMeshes.first { it["name"].str() == "hair_host" }
		val faceMesh = gltfMeshes.first { it["name"].str() == "face" }
		val hairPrims = hairMesh["primitives"].arr().map { it.obj() }
		assertEquals(2, hairPrims.size)
		val zBack = accessors[hairPrims[0]["attributes"].obj()["POSITION"].num().toInt()]["min"].arr()[2].num()
		val zFront = accessors[hairPrims[1]["attributes"].obj()["POSITION"].num().toInt()]["min"].arr()[2].num()
		val zFace = accessors[faceMesh["primitives"].arr().single().obj()["attributes"].obj()["POSITION"].num().toInt()]["min"].arr()[2].num()
		assertEquals(0.0, zBack, 1e-6)
		assertEquals(0.0005, zFace, 1e-6)
		assertEquals(0.001, zFront, 1e-6)

		// 3) Deformer-parented bone and pivoted child bone transforms + IBM
		val nodes = doc["nodes"].arr().map { it.obj() }
		val bUnderDef = nodes.first { it["name"].str() == "b_under_def" }
		val bPivoted = nodes.first { it["name"].str() == "b_pivoted" }
		// Canvas (100, 70) on 200x200 at 100 ppm -> glTF ((100-100)/100, (200-70)/100) = (0.0, 1.3)
		val t0 = bUnderDef["translation"].arr().map { it.num() }
		assertEquals(0.0, t0[0], 1e-4)
		assertEquals(1.3, t0[1], 1e-4)
		val s0 = bUnderDef["scale"].arr().map { it.num() }
		assertEquals(2.0, s0[0], 1e-4)
		assertEquals(2.0, s0[1], 1e-4)
		// Rotation: -90 deg around Z -> sin(-45)=-0.7071, cos(-45)=0.7071
		val r0 = bUnderDef["rotation"].arr().map { it.num() }
		assertEquals(-kotlin.math.sin(Math.PI / 4), r0[2], 1e-4)
		assertEquals(kotlin.math.cos(Math.PI / 4), r0[3], 1e-4)

		// Child b_pivoted local transform relative to b_under_def: (20, -5)/100 = (0.2, -0.05), scale 1.5, rot -15 deg
		val t1 = bPivoted["translation"].arr().map { it.num() }
		assertEquals(0.2, t1[0], 1e-4)
		assertEquals(-0.05, t1[1], 1e-4)
		val s1 = bPivoted["scale"].arr().map { it.num() }
		assertEquals(1.5, s1[0], 1e-4)
		assertEquals(1.5, s1[1], 1e-4)

		// Verify IBM of b_under_def inverts world (0, 1.3), rot -90, scale 2: IBM * (0, 1.3, 0, 1) == (0, 0, 0, 1)
		val buf = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN)
		buf.position(12)
		val jsonLen = buf.int
		buf.position(12 + 8 + jsonLen)
		buf.int // binLen
		buf.int // BIN magic
		val binStart = buf.position()
		val ibmAccIdx = doc["skins"].arr().single().obj()["inverseBindMatrices"].num().toInt()
		val bufferViews = doc["bufferViews"].arr().map { it.obj() }
		val ibmOff = binStart + bufferViews[accessors[ibmAccIdx]["bufferView"].num().toInt()]["byteOffset"].num().toInt()
		val ia = buf.getFloat(ibmOff + 0 * 4)
		val ic = buf.getFloat(ibmOff + 1 * 4)
		val ib = buf.getFloat(ibmOff + 4 * 4)
		val id = buf.getFloat(ibmOff + 5 * 4)
		val itx = buf.getFloat(ibmOff + 12 * 4)
		val ity = buf.getFloat(ibmOff + 13 * 4)
		// Apply IBM to bone world origin (0, 1.3) -> (0, 0)
		assertEquals(0f, ia * 0f + ib * 1.3f + itx, 1e-4f)
		assertEquals(0f, ic * 0f + id * 1.3f + ity, 1e-4f)
		// Apply IBM to world point (0, 1.3 - 0.2) = (0, 1.1) which is local +X = (0.1, 0) -> (0.1, 0)
		assertEquals(0.1f, ia * 0f + ib * 1.1f + itx, 1e-4f)
		assertEquals(0f, ic * 0f + id * 1.1f + ity, 1e-4f)
	}

	@Test fun recordsSkinningLossWhenVertexExceedsFourBoneWeightsAndGuardsJointIndexOverflow() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val bones = (0 until 5).map { i ->
			Bone(id = "bone_$i", name = "B$i", restX = 50f, restY = 50f, length = 10f)
		}
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			bones = bones,
			meshes = listOf(
				Mesh(
					id = "five_bone_mesh", name = "FiveBone", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
					influences = bones.mapIndexed { idx, b ->
						val w = if (idx == 0) 0.4f else 0.15f
						DeformInfluence(InfluenceSource.Bone(b.id), Floats.values(w, 0.2f, 0.2f, 0.2f), InfluenceBlendMode.SKIN_LBS)
					},
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)
		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("five_bone_mesh" to rest),
					opacity = mapOf("five_bone_mesh" to 1f),
					drawOrder = mapOf("five_bone_mesh" to 500f),
				)
				override fun close() {}
			}
		}
		val report = Compiler.export(GltfTarget(eval), ir, ExportOptions("five", settings = mapOf("sample_pairs" to "0"))) { _, _ -> }
		val skinLoss = report.losses.firstOrNull { it.objectId == "five_bone_mesh" && it.feature == Feature.SKINNING && it.handling == Handling.APPROXIMATED }
		assertNotNull(skinLoss, "Expected APPROXIMATED skinning loss when >4 bone weights exist: ${report.losses}")
		assertTrue("five_bone_mesh" in skinLoss.note && "5" in skinLoss.note, "Loss note should name mesh and max bone count: ${skinLoss.note}")

		// Guard joint index > 0xFFFF (65535) instead of silently truncating via toShort().
		val overflowBones = (0..0xFFFF).map { i -> Bone(id = "b$i", name = "b$i", restX = 0f, restY = 0f, length = 1f) }
		val overflowIr = ir.copy(
			bones = overflowBones,
			meshes = listOf(
				Mesh(
					id = "overflow_mesh", name = "Overflow", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
					// Partial weight triggers staticJointIndex = 65536 (> 0xFFFF).
					influences = listOf(DeformInfluence(InfluenceSource.Bone("b0"), Floats.values(0.5f, 0.5f, 0.5f, 0.5f), InfluenceBlendMode.SKIN_LBS)),
				),
			),
		)
		val overflowEval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("overflow_mesh" to rest),
					opacity = mapOf("overflow_mesh" to 1f),
					drawOrder = mapOf("overflow_mesh" to 500f),
				)
				override fun close() {}
			}
		}
		val ex = assertFailsWith<IllegalArgumentException> {
			Compiler.export(GltfTarget(overflowEval), overflowIr, ExportOptions("overflow", settings = mapOf("sample_pairs" to "0"))) { _, _ -> }
		}
		assertTrue("65536" in ex.message.orEmpty() || "UNSIGNED_SHORT" in ex.message.orEmpty(), "Unexpected message: ${ex.message}")
	}

	private fun Any?.num() = (this as Number).toDouble()
	private fun Any?.str() = this as String
	@Suppress("UNCHECKED_CAST") private fun Any?.obj() = this as Map<String, Any?>
	@Suppress("UNCHECKED_CAST") private fun Any?.arr() = this as List<Any?>
}
