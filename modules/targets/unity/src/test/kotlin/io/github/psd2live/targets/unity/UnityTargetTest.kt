/**
 * Verifies Unity export including token sanitization, prefab folder structure,
 * native bones with skin weights, surface slice sub-meshes, and >4-bone skinning loss reporting.
 */
package io.github.psd2live.targets.unity

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.compile.PngEncoder
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Curve
import io.github.psd2live.format.model.CurveSegment
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.targets.spine.MiniJson
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A textured quad whose one parameter slides it, exported as a Unity folder. */
class UnityTargetTest {
	private val rest = floatArrayOf(10f, 10f, 90f, 10f, 90f, 90f, 10f, 90f)

	@Test fun shapeNamesAreSafeTokens() {
		assertEquals("ParamX_1", unityShapeName("ParamX", 1f))
		assertEquals("ParamAngleX_n30", unityShapeName("ParamAngleX", -30f))
		assertEquals("Param_0p5", unityShapeName("Param", 0.5f))
		assertEquals("Param_Eye_1", unityShapeName("Param.Eye", 1f))
	}

	@Test fun exportsAPrefabFolderUnityCanImport() {
		val first = export()
		val second = export()
		assertEquals(first.keys, second.keys)
		for ((path, bytes) in first) assertContentEquals(bytes.toList(), second.getValue(path).toList())

		val document = MiniJson(first.getValue("Hero.p2lunity").decodeToString()).value().obj()
		assertEquals(1.0, document["version"].num())
		assertEquals("Hero", document["name"].str())
		assertEquals(100.0, document["pixelsPerUnit"].num())
		assertEquals("Textures/page_00.png", document["textures"].arr().single().obj()["file"].str())

		val mesh = document["meshes"].arr().single().obj()
		assertEquals("box", mesh["id"].str())
		val vertices = mesh["vertices"].arr().map { it.num() }
		assertClose(-0.4, vertices[0]); assertClose(0.9, vertices[1]); assertClose(0.0, vertices[2])
		val uvs = mesh["uvs"].arr().map { it.num() }
		assertClose(0.0, uvs[0]); assertClose(1.0, uvs[1])
		val shape = mesh["blendShapes"].arr().single().obj()
		assertEquals("ParamX_1", shape["name"].str())
		val delta = shape["delta"].arr().map { it.num() }
		assertClose(0.2, delta[0]); assertClose(0.0, delta[1]); assertClose(0.0, delta[2])

		val clip = document["clips"].arr().single().obj()
		assertEquals("Idle", clip["name"].str())
		assertEquals(true, clip["loop"])
		val track = clip["tracks"].arr().single().obj()
		val times = track["times"].arr().map { it.num() }
		val values = track["values"].arr().map { it.num() }
		val at = times.indexOfLast { it <= 0.5 }.coerceAtLeast(0)
		val next = (at + 1).coerceAtMost(times.lastIndex)
		val span = times[next] - times[at]
		val weight = if (span == 0.0) values[at] else values[at] + (values[next] - values[at]) * ((0.5 - times[at]) / span)
		assertClose(50.0, weight)
		assertEquals("param_ParamX", document["poses"].arr().single().obj()["name"].str())

		assertContentEquals(listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()), first.getValue("Textures/page_00.png").take(4))
		val script = first.keys.single { it.endsWith("Psd2LiveUnityImporter.cs.txt") }
		val scriptSource = first.getValue(script).decodeToString()
		assertTrue("ScriptedImporter" in scriptSource)
		assertTrue("psd2live-importer 9" in scriptSource)
		assertTrue("document.bones" in scriptSource)
		assertTrue("SkinQuality.Bone4" in scriptSource)
		assertTrue("ExpandSubMeshes" in scriptSource)
		val setup = first.keys.single { "Psd2LiveUnitySetup_" in it && it.endsWith(".cs") }
		val setupId = setup.substringAfter("Psd2LiveUnitySetup_").removeSuffix(".cs")
		val setupSource = first.getValue(setup).decodeToString()
		assertTrue("class Psd2LiveUnitySetup_$setupId" in setupSource)
		assertTrue("class Psd2LiveUnityImporter" !in setupSource)
		assertTrue("Hero.p2lunity" in first.getValue("README.txt").decodeToString())

		val fixture = Path.of("build/unity-fixture")
		fixture.toFile().deleteRecursively()
		for ((path, bytes) in first) {
			val file = fixture.resolve(path)
			Files.createDirectories(file.parent)
			Files.write(file, bytes)
		}
	}

	@Test fun exportsNativeBonesSkinWeightsAndSurfaceSliceSubMeshes() {
		val png = PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt()))
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamX", "X", 0f, 1f, 0f)),
			bones = listOf(
				io.github.psd2live.format.model.Bone(id = "bone_root", name = "RootBone", restX = 50f, restY = 50f, restAngle = 0f, length = 30f),
				io.github.psd2live.format.model.Bone(id = "bone_tip", name = "TipBone", parent = "bone_root", restX = 30f, restY = 0f, restAngle = 0f, length = 20f),
			),
			meshes = listOf(
				Mesh(
					id = "hair_host", name = "Hair", parent = null,
					geometry = MeshGeometry(
						Floats.values(*rest),
						Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
						Ints.values(0, 1, 2, 0, 2, 3),
					),
					offsets = null,
					page = 0,
					influences = listOf(
						io.github.psd2live.format.model.DeformInfluence(
							source = io.github.psd2live.format.model.InfluenceSource.Bone("bone_root"),
							weights = Floats.values(1f, 0.5f, 0.5f, 1f),
							blendMode = io.github.psd2live.format.model.InfluenceBlendMode.SKIN_LBS,
						),
						io.github.psd2live.format.model.DeformInfluence(
							source = io.github.psd2live.format.model.InfluenceSource.Bone("bone_tip"),
							weights = Floats.values(0f, 0.5f, 0.5f, 0f),
							blendMode = io.github.psd2live.format.model.InfluenceBlendMode.SKIN_LBS,
						),
					),
				),
			),
			surfaceSlices = listOf(
				io.github.psd2live.format.model.SurfaceSlice(
					id = "hair_back", name = "Back", meshId = "hair_host",
					indices = Ints.values(0, 1, 2), drawOrder = 300f, opacity = 0.8f, page = 0,
				),
				io.github.psd2live.format.model.SurfaceSlice(
					id = "hair_front", name = "Front", meshId = "hair_host",
					indices = Ints.values(0, 2, 3), drawOrder = 700f, opacity = 0.9f, page = 0,
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, Bytes.wrap(png)))),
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
		Compiler.export(UnityTarget(eval), ir, ExportOptions("Skinned", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = MiniJson(files.getValue("Skinned.p2lunity").decodeToString()).value().obj()

		val bones = doc["bones"].arr().map { it.obj() }
		assertEquals(listOf("bone_root", "bone_tip"), bones.map { it["id"].str() })
		assertEquals("bone_root", bones[1]["parent"].str())
		assertEquals(16, bones[0]["bindpose"].arr().size)
		// bone_root at canvas (50, 50) -> Unity (0, 0.5) -> inverse translation (0, -0.5)
		assertClose(0.0, bones[0]["bindpose"].arr()[3].num())
		assertClose(-0.5, bones[0]["bindpose"].arr()[7].num())

		val mesh = doc["meshes"].arr().single().obj()
		assertEquals("hair_host", mesh["id"].str())
		val boneIndices = mesh["boneIndices"].arr().map { it.num().toInt() }
		val boneWeights = mesh["boneWeights"].arr().map { it.num() }
		assertEquals(16, boneIndices.size)
		assertEquals(1, boneIndices[0]) // vertex 0 -> bone_root (index 1)
		assertClose(1.0, boneWeights[0])
		assertClose(0.5, boneWeights[4]) // vertex 1 -> 0.5 + 0.5
		assertClose(0.5, boneWeights[5])

		val subMeshes = mesh["subMeshes"].arr().map { it.obj() }
		assertEquals(listOf("hair_back", "hair_front"), subMeshes.map { it["id"].str() })
		assertEquals(listOf(0.0, 1.0, 2.0), subMeshes[0]["triangles"].arr())
		assertEquals(listOf(0.0, 2.0, 3.0), subMeshes[1]["triangles"].arr())
		assertClose(0.8, subMeshes[0]["tint"].obj()["a"].num())
		assertClose(0.9, subMeshes[1]["tint"].obj()["a"].num())
	}

	@Test fun evaluatesDeformerParentedAndPivotedBonesAndFiltersUnboundSlices() {
		val png = PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt()))
		val rotDef = io.github.psd2live.format.model.Deformer.Rotation(
			id = "rot_def", name = "RotDef", parent = null, part = null,
			baseAngle = 90f,
			pivot = KeyGrid.single(io.github.psd2live.format.model.Pivot(100f, 50f, 0f, 2f)),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("P", "P", 0f, 1f, 0f)),
			deformers = listOf(rotDef),
			bones = listOf(
				io.github.psd2live.format.model.Bone(id = "b_def", name = "UnderDef", parent = "rot_def", restX = 10f, restY = 0f, restAngle = 0f, length = 20f),
				io.github.psd2live.format.model.Bone(
					id = "b_piv", name = "Pivoted", parent = "b_def", restX = 0f, restY = 0f, restAngle = 0f, length = 15f,
					pivot = KeyGrid(
						listOf(KeyAxis("P", Floats.values(0f, 1f))),
						listOf(
							KeyCell(Ints.values(0), io.github.psd2live.format.model.Pivot(20f, 5f, 15f, 1.5f)),
							KeyCell(Ints.values(1), io.github.psd2live.format.model.Pivot(20f, 5f, 45f, 1.5f)),
						),
					),
				),
			),
			meshes = listOf(
				Mesh(
					id = "host", name = "Host", parent = null,
					geometry = MeshGeometry(Floats.values(*rest), Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = null, page = -1,
					influences = listOf(
						io.github.psd2live.format.model.DeformInfluence(
							source = io.github.psd2live.format.model.InfluenceSource.Bone("b_def"),
							weights = Floats.values(1f, 1f, 1f, 1f),
							blendMode = io.github.psd2live.format.model.InfluenceBlendMode.SKIN_LBS,
						),
					),
				),
			),
			surfaceSlices = listOf(
				io.github.psd2live.format.model.SurfaceSlice(id = "slice_ok", name = "Ok", meshId = "host", indices = Ints.values(0, 1, 2), drawOrder = 300f, page = 0),
				io.github.psd2live.format.model.SurfaceSlice(id = "slice_bad", name = "Bad", meshId = "host", indices = Ints.values(0, 2, 3), drawOrder = 700f, page = -1),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, Bytes.wrap(png)))),
		)
		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("host" to rest, "slice_ok" to rest, "slice_bad" to rest),
					opacity = mapOf("host" to 1f, "slice_ok" to 1f, "slice_bad" to 1f),
					drawOrder = mapOf("host" to 500f, "slice_ok" to 300f, "slice_bad" to 700f),
				)
				override fun close() {}
			}
		}
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(UnityTarget(eval), ir, ExportOptions("Complex", settings = mapOf("sample_pairs" to "0"))) { p, b -> files[p] = b }
		val doc = MiniJson(files.getValue("Complex.p2lunity").decodeToString()).value().obj()

		// Unbound slice must be filtered out rather than throwing NoSuchElementException
		val subMeshes = doc["meshes"].arr().single().obj()["subMeshes"].arr().map { it.obj() }
		assertEquals(listOf("slice_ok"), subMeshes.map { it["id"].str() })
		assertEquals(0.0, subMeshes.single()["texture"].num())

		// Bones evaluated through rot_def and bone.pivot
		val bones = doc["bones"].arr().map { it.obj() }
		val bDef = bones.first { it["id"].str() == "b_def" }
		val bPiv = bones.first { it["id"].str() == "b_piv" }
		// Canvas (100, 70) on 200x200 at 100 ppu -> Unity (0.0, 1.3), rot -90, scale 2
		assertClose(0.0, bDef["x"].num())
		assertClose(1.3, bDef["y"].num())
		assertClose(-90.0, bDef["rotation"].num())
		assertClose(2.0, bDef["scaleX"].num())
		assertClose(2.0, bDef["scaleY"].num())
		// Row-major bindpose inverts world origin (0, 1.3) -> (0, 0)
		val bp = bDef["bindpose"].arr().map { it.num() }
		assertClose(0.0, bp[0] * 0.0 + bp[1] * 1.3 + bp[3])
		assertClose(0.0, bp[4] * 0.0 + bp[5] * 1.3 + bp[7])
		assertClose(0.1, bp[0] * 0.0 + bp[1] * 1.1 + bp[3])
		assertClose(0.0, bp[4] * 0.0 + bp[5] * 1.1 + bp[7])

		// Child b_piv local transform relative to b_def: (0.2, -0.05), rot -15, scale 1.5
		assertEquals("b_def", bPiv["parent"].str())
		assertClose(0.2, bPiv["x"].num())
		assertClose(-0.05, bPiv["y"].num())
		assertClose(-15.0, bPiv["rotation"].num())
		assertClose(1.5, bPiv["scaleX"].num())
		assertClose(1.5, bPiv["scaleY"].num())
	}

	@Test fun recordsSkinningLossWhenVertexExceedsFourBoneWeights() {
		val png = PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt()))
		val bones = (0 until 5).map { i ->
			io.github.psd2live.format.model.Bone(id = "bone_$i", name = "Bone$i", restX = 50f, restY = 50f, length = 10f)
		}
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			bones = bones,
			meshes = listOf(
				Mesh(
					id = "multi_bone_mesh", name = "MultiBone", parent = null,
					geometry = MeshGeometry(
						Floats.values(*rest),
						Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
						Ints.values(0, 1, 2, 0, 2, 3),
					),
					offsets = null,
					page = 0,
					influences = bones.map { b ->
						io.github.psd2live.format.model.DeformInfluence(
							source = io.github.psd2live.format.model.InfluenceSource.Bone(b.id),
							weights = Floats.values(0.2f, 0.2f, 0.2f, 0.2f),
							blendMode = io.github.psd2live.format.model.InfluenceBlendMode.SKIN_LBS,
						)
					},
				),
			),
			textures = Textures(pages = listOf(TexturePage(2, 2, Bytes.wrap(png)))),
		)
		val eval = object : GeometryEvaluator {
			override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
				override fun evaluate(parameters: Map<String, Float>) = PoseGeometry(
					positions = mapOf("multi_bone_mesh" to rest),
					opacity = mapOf("multi_bone_mesh" to 1f),
					drawOrder = mapOf("multi_bone_mesh" to 500f),
				)
				override fun close() {}
			}
		}
		val report = Compiler.export(UnityTarget(eval), ir, ExportOptions("FiveBones", settings = mapOf("sample_pairs" to "0"))) { _, _ -> }
		val skinLoss = report.losses.firstOrNull {
			it.objectId == "multi_bone_mesh" && it.feature == Feature.SKINNING && it.handling == Handling.APPROXIMATED
		}
		assertTrue(skinLoss != null, "Expected APPROXIMATED skinning loss when >4 bone weights exist: ${report.losses}")
		assertTrue("multi_bone_mesh" in skinLoss.note && "5" in skinLoss.note, "Loss note must name mesh and max bone count: ${skinLoss.note}")
	}

	private fun export(): Map<String, ByteArray> {
		val png = PngEncoder.encode(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFFFF0000.toInt(), 0xFF0000FF.toInt(), 0xFF0000FF.toInt()))
		val ir = RigIR(
			Canvas(100f, 100f),
			listOf(Parameter("ParamX", "X", 0f, 1f, 0f)),
			meshes = listOf(Mesh(
				id = "box", name = "Box", parent = null,
				geometry = MeshGeometry(
					Floats.values(*rest),
					Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
					Ints.values(0, 1, 2, 0, 2, 3),
				),
				offsets = KeyGrid(
					listOf(KeyAxis("ParamX", Floats.values(0f, 1f))),
					listOf(
						KeyCell(Ints.values(0), MeshOffsets(Floats.of(FloatArray(rest.size)))),
						KeyCell(Ints.values(1), MeshOffsets(Floats.values(20f, 0f, 20f, 0f, 20f, 0f, 20f, 0f))),
					),
				),
				page = 0,
			)),
			textures = Textures(pages = listOf(TexturePage(2, 2, Bytes.wrap(png)))),
			clips = listOf(Clip(
				id = "idle", name = "Idle", group = "Idle", file = "idle",
				duration = 1f, fps = 30f, loop = true,
				curves = listOf(Curve("ParamX", 0f, 0f, listOf(CurveSegment.Linear(1f, 1f)))),
			)),
		)
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(UnityTarget(evaluator()), ir, ExportOptions("Hero", settings = mapOf("sample_pairs" to "0"))) { path, bytes ->
			files[path] = bytes
		}
		return files
	}

	private fun evaluator() = object : GeometryEvaluator {
		override fun open(ir: RigIR): GeometrySession = object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val slide = parameters["ParamX"] ?: 0f
				val posed = FloatArray(rest.size) { if (it % 2 == 0) rest[it] + 20f * slide else rest[it] }
				return PoseGeometry(mapOf("box" to posed), mapOf("box" to 1f), mapOf("box" to 500f))
			}
			override fun close() {}
		}
	}

	private fun assertClose(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-4, "$actual is not $expected")
	private fun Any?.num() = this as Double
	private fun Any?.str() = this as String
	@Suppress("UNCHECKED_CAST") private fun Any?.obj() = this as Map<String, Any?>
	@Suppress("UNCHECKED_CAST") private fun Any?.arr() = this as List<Any?>
}
