/**
 * Verifies Spine export of native bones, weighted skinning (JSON and binary),
 * and surface slices with independent draw order, blend mode, UVs, and clipping masks.
 */
package io.github.psd2live.targets.spine

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PngEncoder
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpineNativePrimitivesTest {
	private fun png() = Bytes.wrap(
		PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())),
	)

	@Test fun exportsNativeBonesAndWeightedSkinningJsonAndBinary() {
		val rest = floatArrayOf(50f, 50f, 90f, 50f, 90f, 70f, 50f, 70f)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamBend", "Bend", 0f, 90f, 0f)),
			bones = listOf(
				Bone(id = "bone_upper", name = "Upper", parent = null, restX = 50f, restY = 50f, restAngle = 0f, length = 20f),
				Bone(
					id = "bone_lower", name = "Lower", parent = "bone_upper",
					restX = 20f, restY = 0f, restAngle = 0f, length = 20f,
					pivot = KeyGrid(
						listOf(KeyAxis("ParamBend", Floats.values(0f, 90f))),
						listOf(
							KeyCell(Ints.values(0), Pivot(20f, 0f, 0f, 1f)),
							KeyCell(Ints.values(1), Pivot(20f, 0f, 90f, 1f)),
						),
					),
				),
			),
			meshes = listOf(
				Mesh(
					id = "limb", name = "Limb", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*uvs), Ints.values(*indices)),
					offsets = null, page = 0,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone("bone_upper"), Floats.values(1f, 0f, 0f, 1f), InfluenceBlendMode.SKIN_LBS),
						DeformInfluence(InfluenceSource.Bone("bone_lower"), Floats.values(0f, 1f, 1f, 0f), InfluenceBlendMode.SKIN_LBS),
					),
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)

		val evaluator = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
					val angleDeg = parameters["ParamBend"] ?: 0f
					val rad = Math.toRadians(angleDeg.toDouble())
					val c = cos(rad).toFloat(); val s = sin(rad).toFloat()
					val out = rest.copyOf()
					// Vertices 1 and 2 rotate around lower bone pivot (70, 50)
					for (v in listOf(1, 2)) {
						val dx = rest[v * 2] - 70f
						val dy = rest[v * 2 + 1] - 50f
						out[v * 2] = 70f + dx * c - dy * s
						out[v * 2 + 1] = 50f + dx * s + dy * c
					}
					return PoseGeometry(mapOf("limb" to out), mapOf("limb" to 1f), mapOf("limb" to 500f))
				}
				override fun close() {}
			}
		}

		// JSON export
		val jsonFiles = LinkedHashMap<String, ByteArray>()
		Compiler.export(SpineTarget(evaluator), ir, ExportOptions("char", settings = mapOf("binary" to "false", "sample_pairs" to "0"))) { p, b ->
			jsonFiles[p] = b
		}
		val jsonDoc = MiniJson(jsonFiles.getValue("char.json").decodeToString()).value().obj()
		val bones = jsonDoc["bones"].arr().map { it.obj() }
		assertEquals(listOf("root", "bone_upper", "bone_lower"), bones.map { it["name"].str() })
		assertEquals("bone_upper", bones[2]["parent"].str())
		assertClose(20.0, bones[1]["length"].num())
		assertClose(20.0, bones[2]["length"].num())

		val limbAtt = jsonDoc["skins"].arr().single().obj()["attachments"].obj()["limb"].obj()["limb"].obj()
		val vertices = limbAtt["vertices"].arr()
		val attUvs = limbAtt["uvs"].arr()
		assertTrue(vertices.size > attUvs.size, "Expected weighted mesh vertices (len=${vertices.size}) > uvs (len=${attUvs.size})")

		// Verify SpinePlayer matches evaluated LBS pose at 90 degrees!
		val posedJson = SpinePlayer(jsonDoc).pose(listOf("param/ParamBend" to 1.0)).getValue("limb")
		// Vertex 1: (90, 50) rotated 90 deg CW around (70, 50) in canvas (y-down) -> (70, 70) -> Spine (20, 30)
		assertClose(20.0, posedJson[2])
		assertClose(30.0, posedJson[3])

		// Binary (.skel) export & round-trip via MiniSkel + SpinePlayer
		val binFiles = LinkedHashMap<String, ByteArray>()
		Compiler.export(SpineTarget(evaluator), ir, ExportOptions("char", settings = mapOf("binary" to "true", "sample_pairs" to "0"))) { p, b ->
			binFiles[p] = b
		}
		val binDoc = MiniSkel(binFiles.getValue("char.skel")).read()
		val posedBin = SpinePlayer(binDoc).pose(listOf("param/ParamBend" to 1.0)).getValue("limb")
		assertClose(20.0, posedBin[2])
		assertClose(30.0, posedBin[3])
	}

	@Test fun exportsSurfaceSlicesWithIndependentOrderBlendUvsAndMask() {
		val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)
		val hostUvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val sliceFrontUvs = floatArrayOf(0.5f, 0f, 1f, 0f, 1f, 1f, 0.5f, 1f)
		val maskRest = floatArrayOf(20f, 20f, 80f, 20f, 80f, 80f, 20f, 80f)

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			meshes = listOf(
				Mesh(
					id = "mask_mesh", name = "Mask", parent = null,
					geometry = MeshGeometry(Floats.values(*maskRest), Floats.values(*hostUvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0, drawOrder = 100f,
				),
				Mesh(
					id = "hair_host", name = "Hair Host", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(*hostUvs), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = 0,
				),
			),
			surfaceSlices = listOf(
				SurfaceSlice(
					id = "hair_front", name = "Hair Front", meshId = "hair_host",
					indices = Ints.values(0, 2, 3), uvs = Floats.values(*sliceFrontUvs),
					drawOrder = 700f, blend = ColorBlend.ADD, opacity = 0.75f,
					maskedBy = listOf("mask_mesh"), page = 0,
				),
				SurfaceSlice(
					id = "hair_back", name = "Hair Back", meshId = "hair_host",
					indices = Ints.values(0, 1, 2), uvs = null,
					drawOrder = 300f, blend = ColorBlend.MULTIPLY, opacity = 0.5f,
					page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, png()))),
		)

		val evaluator = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>): PoseGeometry = PoseGeometry(
					positions = mapOf("mask_mesh" to maskRest, "hair_host" to rest, "hair_back" to rest, "hair_front" to rest),
					opacity = mapOf("mask_mesh" to 1f, "hair_back" to 0.5f, "hair_front" to 0.75f),
					drawOrder = mapOf("mask_mesh" to 100f, "hair_back" to 300f, "hair_front" to 700f),
				)
				override fun close() {}
			}
		}

		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(SpineTarget(evaluator), ir, ExportOptions("slices", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = MiniJson(files.getValue("slices.json").decodeToString()).value().obj()
		val slots = doc["slots"].arr().map { it.obj() }
		// Draw order: mask_mesh (100), hair_back (300), clip/hair_front + hair_front (700); hair_host not duplicated!
		assertEquals(listOf("mask_mesh", "hair_back", "clip/hair_front", "hair_front"), slots.map { it["name"].str() })
		assertEquals("multiply", slots[1]["blend"].str())
		assertEquals("additive", slots[3]["blend"].str())

		val attachments = doc["skins"].arr().single().obj()["attachments"].obj()
		val frontAtt = attachments["hair_front"].obj()["hair_front"].obj()
		val backAtt = attachments["hair_back"].obj()["hair_back"].obj()
		assertEquals(listOf(0.0, 2.0, 3.0), frontAtt["triangles"].arr())
		assertEquals(listOf(0.0, 1.0, 2.0), backAtt["triangles"].arr())
		assertClose(0.5, frontAtt["uvs"].arr()[0].num())
		assertClose(0.0, backAtt["uvs"].arr()[0].num())
		assertNotNull(attachments["clip/hair_front"])
	}

	private fun assertClose(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-2, "$actual is not $expected")
	private fun Any?.num() = (this as Number).toDouble()
	private fun Any?.str() = this as String
	@Suppress("UNCHECKED_CAST") private fun Any?.obj() = this as Map<String, Any?>
	@Suppress("UNCHECKED_CAST") private fun Any?.arr() = this as List<Any?>
}
