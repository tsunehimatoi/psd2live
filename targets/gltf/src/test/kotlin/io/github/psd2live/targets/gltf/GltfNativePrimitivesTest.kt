package io.github.psd2live.targets.gltf

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.spine.MiniJson
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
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

		// Mesh primitives share POSITION, JOINTS_0, WEIGHTS_0
		val mesh = doc["meshes"].arr().single().obj()
		val primitives = mesh["primitives"].arr().map { it.obj() }
		assertEquals(2, primitives.size)
		val attrs0 = primitives[0]["attributes"].obj()
		val attrs1 = primitives[1]["attributes"].obj()
		assertEquals(attrs0["POSITION"], attrs1["POSITION"])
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

	private fun Any?.num() = (this as Number).toDouble()
	private fun Any?.str() = this as String
	@Suppress("UNCHECKED_CAST") private fun Any?.obj() = this as Map<String, Any?>
	@Suppress("UNCHECKED_CAST") private fun Any?.arr() = this as List<Any?>
}
