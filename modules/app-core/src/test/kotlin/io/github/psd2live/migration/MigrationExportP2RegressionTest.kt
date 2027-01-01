/** Regression tests for legacy migration solidification, CMO3 conversion, archive validation, and CLI Bezier export. */
package io.github.psd2live.migration

import io.github.psd2live.ExportCli
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.interior.InteriorMeshStamp
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.interior.InteriorMotionSettings
import io.github.psd2live.document.interior.InteriorSurfaceSettings
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.InMemoryV3ObjectStore
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.MaterializedRigStore
import io.github.psd2live.project.PackObjectEncoding
import io.github.psd2live.project.PackObjectType
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRefsState
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDeformerSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerBezierExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression tests for Migration & Export P2 batch (P2-6 through P2-10):
 * - P2-6: Path A fallback does not double-apply interiorEffects or normal-mode simEdits on reopen
 * - P2-7: Legacy CMO3 conversion preserves layerVisibility and evaluates/reads materialized modifierStack
 * - P2-8: ProjectRepository.open throws IO/invalid-archive exceptions for missing/corrupt/non-PSD2Live files
 * - P2-9: LegacyProjectConverter.convertRawSnapshot rebinds MODIFIER_DERIVED rasters overriding existing source layers
 * - P2-10: ExportCli forwards per-warp Bezier divisions to ExportService.registry for CMO3 export
 */
class MigrationExportP2RegressionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun pathAFallbackDoesNotDoubleApplyInteriorEffectsOrNormalModeSimEditsOnReopen() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val targetDrawable = assertNotNull(
			basePreview.rig.puppet.drawables.firstOrNull { (it.mesh?.vertexCount ?: 0) > 0 },
			"Expected a drawable with a mesh",
		)
		val targetId = targetDrawable.id.raw
		val targetMesh = assertNotNull(targetDrawable.mesh)
		val vertexCount = targetMesh.vertexCount
		val deltaLen = vertexCount * 2
		val meshStamp = InteriorMeshStamp.of(targetMesh)

		// Valid NativeInteriorEffect matching the real target drawable and meshStamp.
		val zeroDeltas = FloatArray(deltaLen) { 0f }
		val interiorPosDeltas = FloatArray(deltaLen) { idx -> if (idx % 2 == 0) 1.5f else -0.75f }
		val interiorEffect = NativeInteriorEffect(
			id = "fx-p2-6",
			target = targetId,
			name = "P2 Interior",
			enabled = true,
			settings = InteriorSurfaceSettings(),
			motion = InteriorMotionSettings(),
			sources = listOf(
				IrParameter("ParamInteriorP2SrcX", "Src X", -1f, 1f, 0f),
				IrParameter("ParamInteriorP2SrcY", "Src Y", -1f, 1f, 0f),
			),
			created = setOf("ParamInteriorP2SrcX", "ParamInteriorP2SrcY"),
			generated = listOf(
				IrParameter("ParamInteriorP2Blend", "Blend", -1f, 1f, 0f, blend = true),
			),
			bindings = listOf(
				BlendBinding(
					parameter = "ParamInteriorP2Blend",
					keys = Floats.values(-1f, 0f, 1f),
					neutralIndex = 1,
					shapes = listOf(
						MeshShape(Floats.wrap(zeroDeltas.copyOf()), 0f, 1f, Rgb(1f, 1f, 1f), Rgb(0f, 0f, 0f)),
						null,
						MeshShape(Floats.wrap(interiorPosDeltas.copyOf()), 0f, 1f, Rgb(1f, 1f, 1f), Rgb(0f, 0f, 0f)),
					),
				),
			),
			groups = emptyList(),
			meshStamp = meshStamp,
			guides = emptyList(),
			errorPixels = 0.0,
			tolerancePixels = 1.0,
		)

		// Valid normal-mode RigSimEdit (blendShapes = false) with known non-zero delta +2.5f at +30f.
		val simNegDeltas = FloatArray(deltaLen) { idx -> if (idx % 2 == 0) -2.5f else 0f }
		val simPosDeltas = FloatArray(deltaLen) { idx -> if (idx % 2 == 0) 2.5f else 0f }
		val simBake = SimBakeResult(
			fingerprint = "fp-p2-6",
			vertexCounts = mapOf(targetId to vertexCount),
			statics = emptyList(),
			modes = listOf(
				SimBakedMode(
					axis = SimBakedAxis(
						parameter = "ParamSimP2_1",
						keys = floatArrayOf(-30f, 0f, 30f),
						offsets = mapOf(targetId to listOf(simNegDeltas, zeroDeltas, simPosDeltas)),
						normalWeight = 1f,
					),
					amplitude = 8f,
					energy = 0.5f,
				),
			),
		)
		val simEdit = RigSimEdit(
			id = "sim-p2-6",
			name = "P2 Normal Sim",
			kind = SimKind.CLOTH,
			targets = listOf(targetId),
			blendShapes = false,
			exaggeration = 1.0f,
			bake = simBake,
		)

		// Write legacy v3 archive WITHOUT checkpoint and WITHOUT materialized rig (Path A fallback).
		val archive = temp.resolve("p2-6-fallback-generators.psd2live")
		writeLegacyV3Archive(
			target = archive,
			projectId = "p2-6-fallback",
			base = base,
			extraRigEntries = mapOf(
				"interiorEffects" to JsonArray(listOf(interiorEffect.toJson())),
				"simulations" to JsonArray(listOf(simEdit.toJson())),
			),
		)

		val repo = ProjectRepository(writeHeadCache = false)
		val converted = ProjectMigrationGateway.convertLegacyArchive(
			source = archive,
			keepBackup = false,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			repository = repo,
		)
		assertTrue(converted.converted)

		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertEquals(listOf("fx-p2-6"), head.rigEdits.interiorEffects.map { it.id })
			assertEquals(listOf("sim-p2-6"), head.rigEdits.simEdits.map { it.id })

			val reopenedPreview = pipeline.buildPreview(
				source = head.source,
				config = head.config(),
				scene = head.scene,
				assets = head.assets,
				atlasState = head.atlas,
			)
			val reopenedDrawable = assertNotNull(
				reopenedPreview.rig.puppet.drawables.singleOrNull { it.id.raw == targetId },
			)
			// Interior effect blend shape must appear exactly ONCE (never duplicated to 2).
			assertEquals(
				1,
				reopenedDrawable.blendShapes.count { it.parameterId.raw == "ParamInteriorP2Blend" },
				"Reopening Path A solidified scene must not duplicate NativeInteriorEffect blendShapes",
			)

			// Normal-mode simulation delta at ParamSimP2_1 = +30f must be 1x (+2.5f), NOT 2x (+5.0f).
			val grid = assertNotNull(reopenedDrawable.geometryGrid)
			val simAxisIdx = grid.axes.indexOfFirst { it.parameterId.raw == "ParamSimP2_1" }
			assertTrue(simAxisIdx >= 0, "Expected ParamSimP2_1 axis on reopened drawable geometryGrid")
			val defaults = reopenedPreview.rig.puppet.parameters.associate { it.id to it.default }
			val expectedCoord = IntArray(grid.axes.size) { idx ->
				val axis = grid.axes[idx]
				val wanted = if (idx == simAxisIdx) 30f else (defaults[axis.parameterId] ?: 0f)
				axis.keys.indexOfFirst { abs(it - wanted) <= 1e-3f }
			}
			val cell = assertNotNull(grid.cells.firstOrNull { it.coordinate.contentEquals(expectedCoord) })
			// Compare against neutral (ParamSimP2_1 = 0f) so any base grid offset cancels out cleanly.
			val neutralCoord = IntArray(grid.axes.size) { idx ->
				val axis = grid.axes[idx]
				val wanted = if (idx == simAxisIdx) 0f else (defaults[axis.parameterId] ?: 0f)
				axis.keys.indexOfFirst { abs(it - wanted) <= 1e-3f }
			}
			val neutralCell = assertNotNull(grid.cells.firstOrNull { it.coordinate.contentEquals(neutralCoord) })
			val appliedDeltaX = cell.form.positionDeltas[0] - neutralCell.form.positionDeltas[0]
			assertEquals(
				2.5f,
				appliedDeltaX,
				1e-3f,
				"Reopening Path A solidified scene must not double normal-mode SimGenerator deltas (got $appliedDeltaX)",
			)
		}
	}

	@Test
	fun legacyCmo3ConversionPreservesLayerVisibilityAndMaterializedOrEvaluatedModifierStack() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val ir = RigIrCompiler.compile(basePreview, tileArt = true)
		val cmo3Bytes = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("p2-7-cmo3")).model)
		val cmo3Base64 = Base64.getEncoder().encodeToString(cmo3Bytes)
		val lazyImport = Cmo3ModelImport.prepareLazyScene(cmo3Bytes, config = PipelineConfig())
		assertTrue(lazyImport.scene.meshes.size >= 2, "Expected at least 2 CMO3 meshes")
		val firstMeshId = lazyImport.scene.meshes[0].id
		val secondMeshId = lazyImport.scene.meshes[1].id

		// Case 1: Legacy CMO3 archive with non-empty modifierStack, stored materialized rig, and layerVisibility
		// (both direct mesh id and via importedLayerIds mapping).
		val cmo3Doc = Cmo3ModelImport.read(cmo3Bytes)
		val puppetWithMatParam = cmo3Doc.puppet.copy(
			parameters = cmo3Doc.puppet.parameters + Parameter(
				id = ParameterId("ParamCmo3MatMod"),
				name = "CMO3 Materialized Param",
				min = -1f,
				max = 1f,
				default = 0f,
				kind = ParameterKind.NORMAL,
			),
		)
		val matBuiltRig = io.github.psd2live.core.BuiltRig(
			puppet = puppetWithMatParam,
			pageByDrawableId = cmo3Doc.pages,
			sourceBoundsByDrawableId = emptyMap(),
			layerIdByDrawableId = puppetWithMatParam.drawables.associate { it.id.raw to it.id.raw },
			faceCenterX = lazyImport.scene.worldOriginX ?: (lazyImport.scene.canvasWidth / 2f),
			faceCenterY = lazyImport.scene.worldOriginY ?: (lazyImport.scene.canvasHeight / 2f),
			faceRadiusX = lazyImport.scene.canvasWidth.toFloat(),
			faceRadiusY = lazyImport.scene.canvasHeight.toFloat(),
			warnings = emptyList(),
		)
		val encodedMat = MaterializedRigCodec.encode(AuthoredRig(matBuiltRig, emptyList()), "legacy-cmo3-binding")
		val rigObjEntries = LinkedHashMap<String, ByteArray>()
		fun putRigObj(bytes: ByteArray): String {
			val hash = WorkspaceRevisions.sha256(bytes)
			rigObjEntries["${ProjectArchive.RIG_OBJECTS}/$hash.bin"] = bytes
			return hash
		}
		val matIndex = buildJsonObject {
			put("header", encodedMat.header)
			put("frame", putRigObj(encodedMat.objects.frame))
			putJsonArray("deformers") { encodedMat.objects.deformers.forEach { add(JsonPrimitive(putRigObj(it))) } }
			putJsonArray("meshes") { encodedMat.objects.meshes.forEach { add(JsonPrimitive(putRigObj(it))) } }
		}
		val nonEmptyStack = RigModifierStack().add(
			type = "physics",
			version = 1,
			targets = listOf(ModifierTarget("mesh", firstMeshId)),
			id = "cmo3-mat-mod",
		)

		val matCmo3Archive = temp.resolve("p2-7-cmo3-materialized.psd2live")
		writeLegacyV3Archive(
			target = matCmo3Archive,
			projectId = "p2-7-cmo3-mat",
			base = base,
			importedCmo3Base64 = cmo3Base64,
			layerVisibility = mapOf(
				firstMeshId to false,
				"legacy_cmo3_layer_2" to false,
			),
			extraRigEntries = mapOf(
				"core" to buildJsonObject {
					putJsonObject("importedLayerIds") {
						put(secondMeshId, "legacy_cmo3_layer_2")
					}
				},
				"modifierStack" to nonEmptyStack.toJson(),
			),
			extraZipEntries = rigObjEntries + mapOf(
				"${MaterializedRigStore.FOLDER}/revisions/rev-legacy-1.json" to matIndex.toString().encodeToByteArray(),
			),
		)

		val repo = ProjectRepository(writeHeadCache = false)
		val matConverted = ProjectMigrationGateway.convertLegacyArchive(
			source = matCmo3Archive,
			keepBackup = false,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			repository = repo,
		)
		assertTrue(matConverted.converted)

		repo.open(matCmo3Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertTrue(
				head.scene.parameters.any { it.id == "ParamCmo3MatMod" },
				"Legacy CMO3 conversion must read materialized rig instead of wiping modifierStack with un-evaluated geometry",
			)
			assertEquals(false, head.layerVisibility[firstMeshId], "Direct CMO3 layerVisibility entry must be preserved")
			assertEquals(false, head.layerVisibility[secondMeshId], "importedLayerIds-mapped CMO3 layerVisibility entry must be preserved")
			assertEquals(false, head.scene.mesh(firstMeshId)?.visible, "Hidden CMO3 mesh must keep visible=false in SceneState")
			assertEquals(false, head.scene.mesh(secondMeshId)?.visible, "Hidden mapped CMO3 mesh must keep visible=false in SceneState")
		}

		// Case 2: Legacy CMO3 archive with non-empty builtin modifierStack WITHOUT checkpoint or materialized rig
		// must evaluate the stack before solidifying to empty.
		val targetWarp = assertNotNull(
			cmo3Doc.puppet.deformers.firstOrNull { it is Deformer.Warp },
			"Expected at least one warp deformer in CMO3 fixture",
		)
		val swingEdit = RigSwingEdit(
			id = "cmo3-eval-swing",
			name = "CMO3 Eval Swing",
			targets = listOf(targetWarp.id.raw),
			motions = listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamCmo3EvalSwing"))),
		)
		val evalStack = RigModifierStack().add(
			type = "swing",
			version = 1,
			targets = listOf(ModifierTarget("deformer", targetWarp.id.raw)),
			config = swingEdit.toJson(),
			id = "cmo3-eval-swing-mod",
			plugin = BuiltinModifierPlugins.reference("swing", 1),
		)
		val expectedSwingParam = evalStack.instances.single().outputId("swing:lateral:0")
		assertTrue(
			lazyImport.scene.parameters.none { it.id == expectedSwingParam },
			"Base CMO3 scene must not already contain $expectedSwingParam before modifier evaluation",
		)
		val evalCmo3Archive = temp.resolve("p2-7-cmo3-eval-stack.psd2live")
		writeLegacyV3Archive(
			target = evalCmo3Archive,
			projectId = "p2-7-cmo3-eval",
			base = base,
			importedCmo3Base64 = cmo3Base64,
			layerVisibility = mapOf(firstMeshId to false),
			extraRigEntries = mapOf(
				"modifierStack" to evalStack.toJson(),
			),
		)

		val readOnlyRes = ProjectMigrationGateway.convertLegacyArchive(
			source = evalCmo3Archive,
			keepBackup = false,
			path = ProjectMigrationPath.READ_ONLY_INSPECT,
			repository = repo,
		)
		try {
			assertTrue(readOnlyRes.converted)
			repo.open(readOnlyRes.targetFile, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
				val head = opened.history.head().snapshot
				assertTrue(
					head.scene.parameters.any { it.id == expectedSwingParam },
					"Path D CMO3 solidification must evaluate non-empty modifierStack before solidifying (expected $expectedSwingParam in ${head.scene.parameters.map { it.id }})",
				)
				assertEquals(false, head.layerVisibility[firstMeshId])
				val solidifiedStack = RigModifierStack.fromJson(assertNotNull(head.rigEdits.modifierStack))
				assertEquals(emptyList(), solidifiedStack.instances)
			}
		} finally {
			readOnlyRes.targetFile.parent?.toFile()?.deleteRecursively()
		}
	}

	@Test
	fun repositoryOpenThrowsAppropriateExceptionsForMissingCorruptAndNonPsd2LiveFiles() = runBlocking<Unit> {
		val repo = ProjectRepository(writeHeadCache = false)

		// 1. Missing file -> NoSuchFileException (never LegacyProjectConversionRequiredException(0, ["container_v0"]))
		val missing = temp.resolve("does-not-exist.psd2live")
		assertFailsWith<NoSuchFileException> {
			repo.open(missing, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 2. Directory path -> IllegalArgumentException
		val dir = Files.createDirectories(temp.resolve("not-a-file.psd2live"))
		assertFailsWith<IllegalArgumentException> {
			repo.open(dir, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 3. Empty 0-byte file -> IOException (ZipException), NOT LegacyProjectConversionRequiredException
		val emptyFile = temp.resolve("empty.psd2live")
		Files.write(emptyFile, ByteArray(0))
		assertFailsWith<IOException> {
			repo.open(emptyFile, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 4. Corrupt non-ZIP garbage bytes -> IOException (ZipException)
		val garbage = temp.resolve("garbage.psd2live")
		Files.write(garbage, "not a zip archive at all".encodeToByteArray())
		assertFailsWith<IOException> {
			repo.open(garbage, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 5. Valid ZIP missing manifest.json -> IllegalArgumentException
		val plainZip = temp.resolve("plain.zip")
		ZipOutputStream(Files.newOutputStream(plainZip)).use { zos ->
			zos.putNextEntry(ZipEntry("hello.txt"))
			zos.write("hello".encodeToByteArray())
			zos.closeEntry()
		}
		assertFailsWith<IllegalArgumentException> {
			repo.open(plainZip, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 6. Valid ZIP with non-PSD2Live manifest -> IllegalArgumentException
		val foreignZip = temp.resolve("foreign.psd2live")
		ZipOutputStream(Files.newOutputStream(foreignZip)).use { zos ->
			zos.putNextEntry(ZipEntry(ProjectArchive.MANIFEST))
			zos.write("""{"format":"other-tool","version":1}""".encodeToByteArray())
			zos.closeEntry()
		}
		assertFailsWith<IllegalArgumentException> {
			repo.open(foreignZip, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// 7. Valid ZIP with invalid containerVersion = 0 -> IllegalArgumentException
		val v0Zip = temp.resolve("invalid-v0.psd2live")
		ZipOutputStream(Files.newOutputStream(v0Zip)).use { zos ->
			zos.putNextEntry(ZipEntry(ProjectArchive.MANIFEST))
			zos.write("""{"format":"psd2live-project","containerVersion":0}""".encodeToByteArray())
			zos.closeEntry()
		}
		assertFailsWith<IllegalArgumentException> {
			repo.open(v0Zip, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
	}

	@Test
	fun convertRawSnapshotRebindsModifierDerivedRasterOverridingExistingSourceLayer() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val targetDrawable = assertNotNull(
			basePreview.rig.puppet.drawables.firstOrNull { d ->
				d.atlasTileId != null && basePreview.rig.layerIdByDrawableId[d.id.raw] != null
			},
			"Expected a drawable backed by an existing source layer and atlas tile",
		)
		val targetTile = assertNotNull(
			basePreview.rig.puppet.atlas.tiles.firstOrNull { it.id == targetDrawable.atlasTileId },
		)
		val modW = targetTile.width
		val modH = targetTile.height
		val modRgba = ByteArray(modW * modH * 4) { i ->
			when (i % 4) {
				0 -> 12.toByte()
				1 -> 204.toByte()
				2 -> 188.toByte()
				else -> 255.toByte()
			}
		}
		val modTileArt = TileArt(targetTile.id.raw, modW, modH, Bytes.wrap(modRgba))
		val rigWithOverride = basePreview.rig.copy(modifierRasterAssets = listOf(modTileArt))
		val encoded = MaterializedRigCodec.encode(
			authored = AuthoredRig(rigWithOverride, basePreview.authored.visibilityTargets),
			bindingKey = "p2-9-binding",
		)
		val rigObjEntries = LinkedHashMap<String, ByteArray>()
		fun putRigObj(bytes: ByteArray): String {
			val hash = WorkspaceRevisions.sha256(bytes)
			rigObjEntries["${ProjectArchive.RIG_OBJECTS}/$hash.bin"] = bytes
			return hash
		}
		val cpIndex = buildJsonObject {
			put("header", encoded.header)
			put("frame", putRigObj(encoded.objects.frame))
			putJsonArray("deformers") { encoded.objects.deformers.forEach { add(JsonPrimitive(putRigObj(it))) } }
			putJsonArray("meshes") { encoded.objects.meshes.forEach { add(JsonPrimitive(putRigObj(it))) } }
		}
		val cpCmd = buildJsonObject {
			put("op", "rig_checkpoint")
			put("authored", cpIndex)
		}

		val archive = temp.resolve("p2-9-modifier-override.psd2live")
		writeLegacyV3Archive(
			target = archive,
			projectId = "p2-9-override",
			base = base,
			journalChunks = listOf(JsonArray(listOf(cpCmd))),
			extraZipEntries = rigObjEntries,
		)

		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(
			ProjectMigrationGateway.convertLegacyArchive(
				source = archive,
				keepBackup = false,
				path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
				repository = repo,
			).converted,
		)

		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			val modAssets = head.assets.modifierDerivedAssets()
			assertTrue(modAssets.isNotEmpty(), "Expected MODIFIER_DERIVED asset to be ingested into AssetPool")
			val mesh = assertNotNull(head.scene.mesh(targetDrawable.id.raw))
			val boundAsset = assertNotNull(head.assets.asset(mesh.assetId))
			assertEquals(
				AssetOrigin.MODIFIER_DERIVED,
				boundAsset.origin,
				"Mesh overriding an existing source layer with a MODIFIER_DERIVED raster must rebind mesh.assetId",
			)
			val decoded = boundAsset.pixels.decodeRaster()
			assertEquals(12.toByte(), decoded.rgba[0])
			assertEquals(204.toByte(), decoded.rgba[1])
			assertEquals(188.toByte(), decoded.rgba[2])
			assertEquals(255.toByte(), decoded.rgba[3])
		}
	}

	@Test
	fun exportCliPreservesPerWarpBezierDivisionsOnCmo3Export() = runBlocking<Unit> {
		val baseDoc = Characters.head(physics = false).withIngestedAssets()
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(baseDoc.source, baseDoc.config())
		val baseScene = SceneStateMapper.fromRig(basePreview.rig, baseDoc.source, baseDoc.assets, basePreview.atlas)
		val targetWarp = assertNotNull(
			baseScene.deformers.filterIsInstance<WarpDeformerNode>().firstOrNull(),
			"Expected at least one WarpDeformerNode in scene",
		)
		val customRows = 4
		val customCols = 5
		assertNotEquals(2, customRows)
		assertNotEquals(2, customCols)
		val editedScene = baseScene.copy(
			deformers = baseScene.deformers.map { def ->
				if (def is WarpDeformerNode && def.id == targetWarp.id) {
					def.copy(bezierRows = customRows, bezierColumns = customCols)
				} else def
			},
		)
		val doc = baseDoc.copy(scene = editedScene)
		val archive = temp.resolve("p2-10-cli-bezier.psd2live")
		val store = WorkspaceStore(temp.resolve("p2-10-store"))
		val repo = ProjectRepository(writeHeadCache = false)
		val rev = WorkspaceRevisions.of(doc)
		val tree = WorkspaceHistoryTree(doc, rev, rev)
		repo.save(
			ProjectSaveCapture("p2-10-cli", tree.state(), JsonObject(emptyMap()), null, store, persistFullHistory = true),
			archive,
		)

		val outDir = temp.resolve("p2-10-out")
		val exit = ExportCli.run(
			listOf("export", archive.toString(), "--target", "cmo3", "--output", outDir.toString(), "--name", "cli_bezier"),
		)
		assertEquals(0, exit, "ExportCli CMO3 export should succeed")

		val cmo3File = outDir.resolve("cli_bezier.cmo3")
		assertTrue(Files.isRegularFile(cmo3File), "Expected exported cli_bezier.cmo3")
		val modelRoot = Cmo3.read(Files.readAllBytes(cmo3File)).root as CModelSource
		val deformerSources = (modelRoot.deformerSourceSet as? CDeformerSourceSet)?._sources as? Iterable<*>
		val exportedWarp = assertNotNull(
			deformerSources?.filterIsInstance<CWarpDeformerSource>()
				?.firstOrNull { Cmo3Import.idStrOf(it.id) == targetWarp.id },
			"Expected warp ${targetWarp.id} in exported CMO3",
		)
		val bezierExt = assertNotNull(
			(exportedWarp._extensions as? Iterable<*>)?.filterIsInstance<CWarpDeformerBezierExtension>()?.firstOrNull(),
			"Expected CWarpDeformerBezierExtension on exported warp ${targetWarp.id}",
		)
		assertEquals(customRows, bezierExt.bezierRow, "ExportCli must preserve per-warp bezierRow")
		assertEquals(customCols, bezierExt.bezierCol, "ExportCli must preserve per-warp bezierCol")
	}

	private fun writeLegacyV3Archive(
		target: Path,
		projectId: String,
		base: WorkspaceDocument,
		layerVisibility: Map<String, Boolean> = emptyMap(),
		extraRigEntries: Map<String, JsonElement> = emptyMap(),
		journalChunks: List<JsonArray> = emptyList(),
		importedCmo3Base64: String? = null,
		extraZipEntries: Map<String, ByteArray> = emptyMap(),
		schemaRegistry: Map<String, Int> = ProjectSchemaRegistry.MAX_SUPPORTED,
	) {
		val entries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>()
		val seen = HashSet<String>()
		fun addBytes(name: String, data: ByteArray) {
			if (seen.add(name)) entries += ProjectFormatV3.ArchiveSourceEntry.Bytes(name, data)
		}
		fun putLoose(type: PackObjectType, elem: JsonElement): String {
			val payload = elem.toString().encodeToByteArray()
			val hash = InMemoryV3ObjectStore.computeObjectHash(type, PackObjectEncoding.CANONICAL_JSON, payload)
			val framed = ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
				.put(type.code)
				.put(PackObjectEncoding.CANONICAL_JSON.code)
				.putInt(payload.size)
				.put(payload)
				.array()
			addBytes("${ProjectFormatV3.OBJECTS_LOOSE_PREFIX}${hash.substring(0, 2)}/$hash.p2lo", framed)
			return hash
		}

		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			val pngBytes = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			addBytes("assets/$fileName", pngBytes)
		}
		addBytes("source/original.psd", PsdWriter.write(base.source))
		addBytes("workspace.json", "{}".encodeToByteArray())
		extraZipEntries.forEach { (k, v) -> addBytes(k, v) }

		val sourceJson = buildJsonObject {
			put("canvasWidth", base.source.widthPx)
			put("canvasHeight", base.source.heightPx)
			putJsonArray("groups") {}
			putJsonArray("layers") {
				for (layer in base.source.layers) {
					addJsonObject {
						put("id", layer.id.raw)
						put("name", layer.name)
						put("groupPath", layer.groupPath)
						put("kind", layer.kind.name)
						put("visible", layer.visible)
						put("order", layer.order)
						put("left", layer.bounds.left)
						put("top", layer.bounds.top)
						put("width", layer.bounds.width)
						put("height", layer.bounds.height)
						put("opacity", layer.opacity)
						put("clipped", layer.clipped)
						put("blend", layer.blend.name)
						put("rasterWidth", layer.raster.width)
						put("rasterHeight", layer.raster.height)
						put("rgbaBlob", WorkspaceRevisions.rasterDigest(layer.raster.rgba))
					}
				}
			}
		}

		val rootSubtrees = LinkedHashMap<String, String>()
		rootSubtrees["source"] = putLoose(PackObjectType.BLOB, sourceJson)
		rootSubtrees["layers"] = putLoose(
			PackObjectType.BLOB,
			buildJsonObject {
				putJsonObject("layerVisibility") {
					layerVisibility.forEach { (k, v) -> put(k, v) }
				}
				putJsonObject("layerOverrides") {
					for ((k, ov) in base.layerOverrides) {
						putJsonObject(k) {
							put("type", ov.type.name)
							put("tag", ov.tag.name)
							put("side", ov.side.name)
							if (ov.parameter.isNotEmpty()) put("parameter", ov.parameter)
							if (ov.switchId != 0) put("switchId", ov.switchId)
						}
					}
				}
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			},
		)
		rootSubtrees["settings"] = putLoose(
			PackObjectType.BLOB,
			buildJsonObject { put("settings", base.settings) },
		)

		val rigEntries = LinkedHashMap<String, String>()
		rigEntries["core"] = putLoose(PackObjectType.BLOB, extraRigEntries["core"] ?: buildJsonObject {})
		for ((k, v) in extraRigEntries) {
			if (k != "core") rigEntries[k] = putLoose(PackObjectType.BLOB, v)
		}
		if (journalChunks.isNotEmpty()) {
			val chunkHashes = journalChunks.map { chunk -> putLoose(PackObjectType.JOURNAL_CHUNK, chunk) }
			rigEntries["journal"] = putLoose(
				PackObjectType.TREE,
				buildJsonObject {
					putJsonArray("chunks") { chunkHashes.forEach { add(JsonPrimitive(it)) } }
				},
			)
		}
		if (importedCmo3Base64 != null) {
			rigEntries["importedCmo3"] = putLoose(PackObjectType.BLOB, JsonPrimitive(importedCmo3Base64))
		}
		rootSubtrees["rig"] = putLoose(
			PackObjectType.TREE,
			buildJsonObject {
				put("kind", "tree")
				putJsonObject("entries") { rigEntries.forEach { (k, h) -> put(k, h) } }
			},
		)

		val rootTreeHash = putLoose(
			PackObjectType.TREE,
			buildJsonObject {
				put("kind", "tree")
				putJsonObject("entries") { rootSubtrees.forEach { (k, h) -> put(k, h) } }
			},
		)
		val commit = ProjectFormatV3.CommitRecord(
			id = "legacy-head-1",
			parentId = null,
			revisionId = "rev-legacy-1",
			snapshotHash = "snap-legacy-1",
			treeHash = rootTreeHash,
			summary = "Legacy v3 snapshot",
			actor = "user",
			taskId = null,
			createdAt = Instant.EPOCH.toString(),
		)
		addBytes(ProjectFormatV3.HISTORY_INDEX, ProjectFormatV3.encodeHistoryIndex(listOf(commit)))
		val refs = ProjectRefsState(headNodeId = commit.id, currentBranch = "main", branches = mapOf("main" to commit.id))
		ProjectFormatV3.encodeRefsEntries(refs, listOf(commit.id)).forEach { addBytes(it.name, it.data) }

		ProjectFormatV3.writeStoredArchive(
			target = target,
			projectId = projectId,
			entries = entries,
			requiredCapabilities = emptySet(),
			optionalCapabilities = emptySet(),
			schemaRegistry = schemaRegistry,
		)
	}
}
