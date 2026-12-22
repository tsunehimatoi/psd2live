package io.github.psd2live.targets.dragonbones

import io.github.psd2live.format.compile.*
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.spine.MiniJson
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DragonBonesNativePrimitivesTest {
	private fun png() = Bytes.wrap(
		PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())),
	)

	@Test fun exportsNativeBonesSkinWeightsAndSurfaceSlices() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val frontUvs = floatArrayOf(0.5f, 0f, 1f, 0f, 1f, 1f, 0.5f, 1f)

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			bones = listOf(
				Bone(id = "bone_a", name = "A", parent = null, restX = 50f, restY = 50f, restAngle = 15f, length = 30f),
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
					indices = Ints.values(0, 1, 2), uvs = null, drawOrder = 300f,
					blend = ColorBlend.MULTIPLY, opacity = 0.7f, page = 0,
				),
				SurfaceSlice(
					id = "hair_front", name = "Front", meshId = "hair_host",
					indices = Ints.values(0, 2, 3), uvs = Floats.values(*frontUvs), drawOrder = 700f,
					blend = ColorBlend.ADD, opacity = 0.9f, page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)

		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("hair_host" to rest, "hair_back" to rest, "hair_front" to rest),
					opacity = mapOf("hair_host" to 1f, "hair_back" to 0.7f, "hair_front" to 0.9f),
					drawOrder = mapOf("hair_host" to 500f, "hair_back" to 300f, "hair_front" to 700f),
				)
				override fun close() {}
			}
		}

		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(DragonBonesTarget(eval), ir, ExportOptions("hero", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = MiniJson(files.getValue("hero_ske.json").decodeToString()).value().obj()
		val armature = doc["armature"].arr().single().obj()

		// Bones: root, bone_a, bone_b
		val bones = armature["bone"].arr().map { it.obj() }
		assertEquals(listOf("root", "bone_a", "bone_b"), bones.map { it["name"].str() })
		assertEquals("root", bones[1]["parent"].str())
		assertEquals("bone_a", bones[2]["parent"].str())
		assertClose(30.0, bones[1]["length"].num())
		assertClose(15.0, bones[1]["transform"].obj()["skX"].num())

		// Slots: hair_back (300) then hair_front (700), hair_host not duplicated
		val slots = armature["slot"].arr().map { it.obj() }
		assertEquals(listOf("hair_back", "hair_front"), slots.map { it["name"].str() })
		assertEquals("multiply", slots[0]["blendMode"].str())
		assertEquals("add", slots[1]["blendMode"].str())

		// Skin displays carry weights, bonePose, slotPose and slice-specific triangles/UVs
		val skinSlots = armature["skin"].arr().single().obj()["slot"].arr().map { it.obj() }
		val backDisplay = skinSlots[0]["display"].arr().single().obj()
		val frontDisplay = skinSlots[1]["display"].arr().single().obj()
		assertEquals(listOf(0.0, 1.0, 2.0), backDisplay["triangles"].arr())
		assertEquals(listOf(0.0, 2.0, 3.0), frontDisplay["triangles"].arr())
		assertClose(0.0, backDisplay["uvs"].arr()[0].num())
		assertClose(0.5, frontDisplay["uvs"].arr()[0].num())
		assertNotNull(backDisplay["weights"])
		assertNotNull(backDisplay["bonePose"])
		assertNotNull(backDisplay["slotPose"])
		assertTrue(backDisplay["weights"].arr().isNotEmpty())
		assertEquals(14, backDisplay["bonePose"].arr().size) // 2 bones * (1 index + 6 matrix floats)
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
		Compiler.export(DragonBonesTarget(eval), ir, ExportOptions("plain", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = MiniJson(files.getValue("plain_ske.json").decodeToString()).value().obj()
		val armature = doc["armature"].arr().single().obj()
		assertEquals(1, armature["bone"].arr().size)
		val display = armature["skin"].arr().single().obj()["slot"].arr().single().obj()["display"].arr().single().obj()
		assertNull(display["weights"])
	}

	private fun assertClose(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-3, "$actual is not $expected")
	private fun Any?.num() = (this as Number).toDouble()
	private fun Any?.str() = this as String
	@Suppress("UNCHECKED_CAST") private fun Any?.obj() = this as Map<String, Any?>
	@Suppress("UNCHECKED_CAST") private fun Any?.arr() = this as List<Any?>
}
