/**
 * Shared fixture builders and archive helpers for explicit legacy conversion integration tests.
 */
package io.github.psd2live.migration

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.IrFrameRenderer
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.atlas.AtlasBuildOutput
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.interior.InteriorMotionSettings
import io.github.psd2live.document.interior.InteriorSurfaceSettings
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.FrameSpec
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
import io.github.psd2live.project.PackObjectEncoding
import io.github.psd2live.project.PackObjectType
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRefsState
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3GraphIndex
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal object ExplicitLegacyTestFixtures {
	data class Cmo3KeyEditFixture(
		val cmo3Base64: String,
		val meshId: String,
		val key: Map<String, Float>,
		val wanted: FloatArray,
		val keyformSetEdits: JsonArray,
	)

	data class PreRefactorRigFixture(
		val stack: RigModifierStack,
		val rigEntries: Map<String, JsonElement>,
		val generatorOverride: JsonObject,
	)

	fun createHost(temp: Path, name: String): WorkspaceHost<HeadlessPresentation.View> {
		val presentation = HeadlessPresentation()
		return WorkspaceHost(presentation, storeRoot = temp.resolve("host-$name")).also {
			presentation.attach(it)
		}
	}

	fun buildLegacySourceJson(base: WorkspaceDocument): JsonObject = buildJsonObject {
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

	fun buildLegacyCustomSourceJson(base: WorkspaceDocument): JsonObject = buildJsonObject {
		put("canvasWidth", base.source.widthPx)
		put("canvasHeight", base.source.heightPx)
		putJsonArray("groups") {}
		putJsonArray("layers") {
			for ((idx, layer) in base.source.layers.withIndex()) {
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
					put("channelRed", true)
					put("channelGreen", idx != 0)
					put("channelBlue", true)
					put("channelAlpha", true)
					put("rasterWidth", layer.raster.width)
					put("rasterHeight", layer.raster.height)
					put("rgbaBlob", WorkspaceRevisions.rasterDigest(layer.raster.rgba))
					if (idx == 0) {
						putJsonArray("rect") {
							add(JsonPrimitive(layer.bounds.left + 0.25f))
							add(JsonPrimitive(layer.bounds.top + 0.25f))
							add(JsonPrimitive((layer.bounds.width - 0.5f).coerceAtLeast(0.5f)))
							add(JsonPrimitive((layer.bounds.height - 0.5f).coerceAtLeast(0.5f)))
						}
					}
				}
			}
		}
	}

	fun buildLegacyLayerOverridesJson(base: WorkspaceDocument): JsonObject = buildJsonObject {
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

	fun buildLegacyMaterialsEntry(id: String, layer: SourceLayer): JsonObject = buildJsonObject {
		putJsonObject("materials") {
			putJsonArray("folders") {}
			putJsonArray("items") {
				addJsonObject {
					put("id", id)
					put("name", layer.name)
					put("kind", "BITMAP")
					put("rasterWidth", layer.raster.width)
					put("rasterHeight", layer.raster.height)
					put("rgbaBlob", WorkspaceRevisions.rasterDigest(layer.raster.rgba))
					put("origin", "legacy.psd#${layer.name}")
				}
			}
		}
	}

	fun buildLegacyTasksJson(): JsonObject = buildJsonObject {
		put("version", 1)
		putJsonArray("tasks") {
			addJsonObject {
				put("id", "task-legacy-1")
				put("objective", "Preserve tasks across migration")
				putJsonArray("plan") {}
				put("status", "DONE")
				put("progress", 1.0)
				put("inputRevisionId", "rev-0")
				put("inputHistoryHeadNodeId", "head-0")
				put("createdAt", Instant.EPOCH.toString())
				put("updatedAt", Instant.EPOCH.toString())
				putJsonArray("artifactIds") {}
				putJsonArray("events") {}
			}
		}
	}

	fun buildSyntheticModifierCheckpoint(
		basePreview: RigPreviewModel,
		modW: Int,
		modH: Int,
	): Pair<JsonObject, LinkedHashMap<String, ByteArray>> {
		val modRgba = ByteArray(modW * modH * 4) { i ->
			when (i % 4) {
				0 -> 210.toByte()
				1 -> 80.toByte()
				2 -> 140.toByte()
				else -> 255.toByte()
			}
		}
		// Dedicated modifier tile ID keeps unmodified basePreview visually comparable
		// while verifying checkpoint modifier_rasters ingestion into AssetPool as MODIFIER_DERIVED.
		val modTileArt = TileArt("mod_synthetic_tile", modW, modH, Bytes.wrap(modRgba))
		val rigWithModRaster = basePreview.rig.copy(modifierRasterAssets = listOf(modTileArt))
		val encodedRig = MaterializedRigCodec.encode(
			authored = AuthoredRig(rigWithModRaster, basePreview.authored.visibilityTargets),
			bindingKey = "legacy-binding",
		)
		val rigObjectEntries = LinkedHashMap<String, ByteArray>()
		fun storeRigObj(bytes: ByteArray): String {
			val hash = WorkspaceRevisions.sha256(bytes)
			rigObjectEntries["${ProjectArchive.RIG_OBJECTS}/$hash.bin"] = bytes
			return hash
		}
		val checkpointIndex = buildJsonObject {
			put("header", encodedRig.header)
			put("frame", storeRigObj(encodedRig.objects.frame))
			putJsonArray("deformers") { encodedRig.objects.deformers.forEach { add(JsonPrimitive(storeRigObj(it))) } }
			putJsonArray("meshes") { encodedRig.objects.meshes.forEach { add(JsonPrimitive(storeRigObj(it))) } }
		}
		val checkpointCmd = buildJsonObject {
			put("op", "rig_checkpoint")
			put("authored", checkpointIndex)
		}
		return checkpointCmd to rigObjectEntries
	}

	fun buildCmo3KeyEditFixture(base: WorkspaceDocument): Cmo3KeyEditFixture {
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = true)
		val cmo3 = Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model
		val mesh = ir.meshes.first { mesh -> mesh.parent != null && mesh.offsets?.axes?.isNotEmpty() == true }
		val source = Cmo3GraphIndex(cmo3.root as CModelSource).drawableByIdStr.getValue(mesh.id)
		val canvasBase = source.positions as FloatArray
		val defaults = ir.parameters.associate { it.id to it.default }
		val key = mesh.offsets!!.axes.associate { it.parameter to defaults.getValue(it.parameter) } +
			mesh.offsets!!.axes.first().let { it.parameter to it.keys[0] }
		val wanted = FloatArray(canvasBase.size) { mesh.geometry!!.positions[it] + 0.01f }
		val keyformSetEdits = buildJsonArray {
			addJsonObject {
				putJsonObject("target") { put("kind", "ART_MESH"); put("id", mesh.id) }
				putJsonObject("coordinate") { key.forEach { (parameter, value) -> put(parameter, value) } }
				putJsonObject("geometry") {
					putJsonArray("positionDeltas") { for (i in wanted.indices) add(JsonPrimitive(wanted[i] - canvasBase[i])) }
				}
			}
		}
		return Cmo3KeyEditFixture(
			cmo3Base64 = Base64.getEncoder().encodeToString(Cmo3.write(cmo3)),
			meshId = mesh.id,
			key = key,
			wanted = wanted,
			keyformSetEdits = keyformSetEdits,
		)
	}

	fun buildPreRefactorRigFixture(firstLayerId: String): PreRefactorRigFixture {
		val stack = RigModifierStack().add("physics", 1, listOf(ModifierTarget("mesh", "body")), id = "mod-keep")
		val bake = SimBakeResult(
			"fp-mig",
			mapOf("mesh" to 2),
			emptyList(),
			listOf(
				SimBakedMode(
					SimBakedAxis(
						"ParamSimMig",
						floatArrayOf(-1f, 0f, 1f),
						mapOf("mesh" to listOf(floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(1f, 2f, 3f, 4f))),
					),
					8f,
					0.5f,
				),
			),
		)
		val sim = RigSimEdit("sim-mig", "Ribbon", SimKind.CLOTH, listOf("mesh"), bake = bake)
		val effect = NativeInteriorEffect(
			id = "fx-mig",
			target = firstLayerId,
			name = "Gloss",
			enabled = true,
			settings = InteriorSurfaceSettings(),
			motion = InteriorMotionSettings(),
			sources = listOf(
				IrParameter("ParamSrcX", "Src X", -1f, 1f, 0f),
				IrParameter("ParamSrcY", "Src Y", -1f, 1f, 0f),
			),
			created = emptySet(),
			generated = emptyList(),
			bindings = listOf(
				BlendBinding(
					parameter = "ParamSrcX",
					keys = Floats.values(-1f, 0f, 1f),
					neutralIndex = 1,
					shapes = listOf(
						MeshShape(deltas = Floats.values(0f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
						MeshShape(deltas = Floats.values(0f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
						MeshShape(deltas = Floats.values(1f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
					),
				),
			),
			groups = emptyList(),
			meshStamp = "stamp-1",
			guides = emptyList(),
			errorPixels = 0.0,
			tolerancePixels = 1.0,
		)
		val swing = RigSwingEdit(
			id = "swing-mig",
			name = "Strand",
			targets = listOf(firstLayerId),
			motions = listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamSwing1"))),
		)
		val genOverride = buildJsonObject {
			put("op", "generated_override")
			put("target", "mesh:$firstLayerId")
			putJsonObject("key") { put("ParamAngleX", 30.0f) }
			putJsonArray("base") { add(JsonPrimitive(0f)); add(JsonPrimitive(0f)) }
			putJsonArray("points") { add(JsonPrimitive(1f)); add(JsonPrimitive(0f)) }
		}
		val rigEntries = mapOf(
			"modifierStack" to stack.toJson(),
			"simulations" to JsonArray(listOf(sim.toJson())),
			"interiorEffects" to JsonArray(listOf(effect.toJson())),
			"swings" to JsonArray(listOf(swing.toJson())),
			"warps" to JsonArray(emptyList()),
			"keyformSetEdits" to JsonArray(emptyList()),
			"extensions" to buildJsonObject {
				putJsonArray("generatorOverrides") { add(genOverride) }
			},
		)
		return PreRefactorRigFixture(stack, rigEntries, genOverride)
	}

	fun swingJson(id: String, name: String, targets: List<String>, paramId: String): JsonObject =
		RigSwingEdit(id, name, targets, listOf(SwingMotion(SwingKind.LATERAL, listOf(paramId)))).toJson()

	fun checkpoint(rig: BuiltRig, objects: MutableMap<String, ByteArray>): JsonObject {
		val encoded = MaterializedRigCodec.encode(AuthoredRig(rig, emptyList()), "legacy-binding")
		fun store(bytes: ByteArray) = JsonPrimitive(WorkspaceRevisions.sha256(bytes)).also {
			objects["${ProjectArchive.RIG_OBJECTS}/${it.content}.bin"] = bytes
		}
		return buildJsonObject {
			put("op", "rig_checkpoint")
			putJsonObject("authored") {
				put("header", encoded.header)
				put("frame", store(encoded.objects.frame))
				put("deformers", JsonArray(encoded.objects.deformers.map(::store)))
				put("meshes", JsonArray(encoded.objects.meshes.map(::store)))
			}
		}
	}

	fun encodePng(width: Int, height: Int, fillByte: Byte): ByteArray =
		PngCodec.write(RasterImage(width, height, ByteArray(width * height * 4) { fillByte }))

	fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

	fun compileCmo3Bytes(base: WorkspaceDocument, tileArt: Boolean = true): ByteArray {
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = tileArt)
		return Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)
	}

	fun handEdited(
		temp: Path,
		name: String,
		journal: JsonArray,
		stack: RigModifierStack = RigModifierStack(),
		core: JsonObject = JsonObject(emptyMap()),
		entries: Map<String, ByteArray> = emptyMap(),
	): Path = temp.resolve("$name.psd2live").also { archive ->
		writeLegacyV3Archive(
			archive,
			name,
			Characters.head(physics = false),
			journalChunks = listOf(journal),
			extraZipEntries = entries,
			extraRigEntries = mapOf("core" to core, "modifierStack" to stack.toJson()),
		)
	}

	fun oldProject(
		temp: Path,
		name: String,
		base: WorkspaceDocument,
		journal: JsonArray = journal(),
		stack: RigModifierStack? = RigModifierStack(),
		today: SourceArt = base.source,
		layers: JsonObject = JsonObject(emptyMap()),
		settings: JsonObject = JsonObject(emptyMap()),
		rig: Map<String, JsonElement> = emptyMap(),
		objects: Map<String, ByteArray> = emptyMap(),
		cmo3: ByteArray? = null,
	): Path = temp.resolve("$name.psd2live").also { archive ->
		val frozen = if (today === base.source) emptyMap() else mapOf("generation-source" to buildJsonObject { put("generationSource", buildLegacySourceJson(base)) })
		writeLegacyV3Archive(
			archive, name, base.copy(source = today), journalChunks = listOf(journal),
			importedCmo3Base64 = cmo3?.let(Base64.getEncoder()::encodeToString),
			extraRootEntries = frozen + mapOf(
				"layers" to JsonObject(mapOf("layerOverrides" to buildLegacyLayerOverridesJson(base)) + layers),
				"settings" to buildJsonObject { put("settings", JsonObject(base.settings + settings)) },
			),
			extraRigEntries = rig + listOfNotNull(stack?.let { "modifierStack" to it.toJson() }),
			extraZipEntries = objects + base.source.layers.associate { layer ->
				val key = WorkspaceRevisions.sha256(WorkspaceRevisions.rasterDigest(layer.raster.rgba).encodeToByteArray())
				"assets/$key-${layer.raster.width}x${layer.raster.height}.png" to PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			},
		)
	}

	suspend fun converted(archive: Path, path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY): PuppetModel {
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, path = path, repository = repo).converted)
		return repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { SceneStateMapper.toPuppetModel(it.history.head().snapshot.scene) }
	}

	suspend fun opened(archive: Path, path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY): WorkspaceDocument {
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, path = path, repository = repo).converted)
		return repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { it.history.head().snapshot }
	}

	suspend fun shown(document: WorkspaceDocument): BuiltRig = WorkspacePreviewBuilder().build(document).rig

	fun controlPoints(puppet: PuppetModel, warp: String): FloatArray =
		(puppet.deformers.single { it.id.raw == warp } as Deformer.Warp).geometryGrid!!.cells.single().form.controlPoints

	fun generatedHead(): RigPreviewModel = Characters.head(physics = false).let { head ->
		PSD2LivePipeline().buildPreview(head.source, head.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) })
	}

	fun plainFigure(): RigPreviewModel = Characters.figure().let { figure ->
		PSD2LivePipeline().buildPreview(figure.source, figure.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) })
	}

	fun importedHead(visible: Boolean = true): Pair<ByteArray, WorkspaceDocument> {
		val head = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(head.source, head.config().copy(generateDeformers = false)), tileArt = true)
			.let { model -> model.copy(meshes = model.meshes.map { it.copy(visible = visible) }) }
		val cmo3 = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)
		val layers = Cmo3ModelImport.read(cmo3).puppet.drawables.map { drawable ->
			val mesh = drawable.mesh!!
			val xs = mesh.positions.filterIndexed { i, _ -> i % 2 == 0 }
			val ys = mesh.positions.filterIndexed { i, _ -> i % 2 == 1 }
			val bounds = LayerBounds(floor(xs.min()).toInt(), floor(ys.min()).toInt(), ceil(xs.max()).toInt() - floor(xs.min()).toInt(), ceil(ys.max()).toInt() - floor(ys.min()).toInt())
			WorkspaceSourceLayer.of(head.source.layers.first()).copy(
				id = LayerId(drawable.id.raw), name = drawable.name, bounds = bounds,
				raster = LayerRaster(bounds.width, bounds.height, ByteArray(bounds.width * bounds.height * 4)),
			)
		}
		return cmo3 to head.copy(source = WorkspaceSourceArt(head.source.widthPx, head.source.heightPx, layers, emptyList()))
	}

	fun repainted(source: SourceArt, layer: String, bounds: LayerBounds, colour: Int): SourceArt {
		val rgba = ByteArray(bounds.width * bounds.height * 4) { (colour ushr (24 - 8 * (it % 4))).toByte() }
		return WorkspaceSourceArt(
			source.widthPx,
			source.heightPx,
			source.layers.map {
				if (it.id.raw != layer) it else WorkspaceSourceLayer.of(it).copy(bounds = bounds, raster = LayerRaster(bounds.width, bounds.height, rgba), rect = null)
			},
			source.groups,
		)
	}

	fun drag(warp: String, x: Int, values: Int = 18): String =
		"""{"op":"canvas_geometry","kind":"warp","id":"$warp","key":{},"v":2,"n":$values,"q":0,"i":[0],"d":[$x,0]}"""

	fun warpOver(id: String, mesh: String): String =
		"""{"op":"canvas_create_warp","id":"$id","name":"$id","meshes":["$mesh"],"rows":2,"columns":2}"""

	fun journal(vararg entries: String): JsonArray = JsonArray(entries.map(Json::parseToJsonElement))

	fun adjusted(warp: String, x: Int, values: Int = 18): RigModifierStack =
		ModifierAuthorEdits.append(RigModifierStack(), listOf(ModifierTarget("deformer", warp)))
			.let { it.withOverrides(it.instances.single().id, listOf(Json.parseToJsonElement(drag(warp, x, values)).jsonObject)) }

	fun on(vararg layers: Pair<String, Boolean>): JsonObject =
		buildJsonObject { putJsonObject("layerVisibility") { layers.forEach { (id, shown) -> put(id, shown) } } }

	fun visibility(mesh: String, shown: Boolean): String =
		"""{"op":"structure","edits":[{"action":"visibility","kind":"mesh","id":"$mesh","visible":$shown}]}"""

	fun renamed(kind: String, from: String, to: String): String =
		"""{"op":"convert_id","renames":[{"kind":"$kind","from":"$from","to":"$to"}]}"""

	fun pasted(mesh: String, copy: String): String =
		"""{"op":"object_paste","objects":[{"kind":"mesh","id":"$mesh","new_id":"$copy"}]}"""

	fun writeLegacyV3Archive(
		target: Path,
		projectId: String,
		base: WorkspaceDocument,
		extraRootEntries: Map<String, JsonObject> = emptyMap(),
		extraRigEntries: Map<String, JsonElement> = emptyMap(),
		journalChunks: List<JsonArray> = emptyList(),
		importedCmo3Base64: String? = null,
		extraZipEntries: Map<String, ByteArray> = emptyMap(),
		customSourceJson: JsonObject? = null,
		workspaceJson: JsonObject = JsonObject(emptyMap()),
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
		addBytes("workspace.json", workspaceJson.toString().encodeToByteArray())
		extraZipEntries.forEach { (k, v) -> addBytes(k, v) }

		val rootSubtrees = LinkedHashMap<String, String>()
		rootSubtrees["source"] = putLoose(PackObjectType.BLOB, customSourceJson ?: buildLegacySourceJson(base))
		rootSubtrees["layers"] = putLoose(
			PackObjectType.BLOB,
			buildJsonObject {
				putJsonObject("layerVisibility") {}
				put("layerOverrides", buildLegacyLayerOverridesJson(base))
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			},
		)
		rootSubtrees["settings"] = putLoose(
			PackObjectType.BLOB,
			extraRootEntries["settings"] ?: buildJsonObject { put("settings", base.settings) },
		)
		for ((k, v) in extraRootEntries) {
			if (k != "settings") rootSubtrees[k] = putLoose(PackObjectType.BLOB, v)
		}

		val rigEntries = LinkedHashMap<String, String>()
		rigEntries["core"] = putLoose(PackObjectType.BLOB, buildJsonObject {})
		for ((k, v) in extraRigEntries) {
			rigEntries[k] = putLoose(PackObjectType.BLOB, v)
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

	fun writeLegacyV1ArchiveWithMaterials(temp: Path, base: WorkspaceDocument, target: Path) {
		val staging = temp.resolve("v1-staging")
		val projectId = "legacy-v1-proj"
		val store = WorkspaceStore(staging.resolve("workspace"))
		val rev = WorkspaceRevisions.of(base)
		val tree = WorkspaceHistoryTree(base, rev, rev)
		store.persistHistory(projectId, tree.state())

		val snapKey = WorkspaceStore.snapshotKey(rev)
		val snapPath = staging.resolve("workspace/$projectId/history/snapshots/$snapKey.json")
		val rawSnap = Json.parseToJsonElement(Files.readString(snapPath)).jsonObject
		val firstLayer = base.source.layers.first()
		val blobHash = WorkspaceRevisions.rasterDigest(firstLayer.raster.rgba)
		val legacySrc = buildLegacySourceJson(base)
		val injected = buildJsonObject {
			rawSnap.forEach { (k, v) -> if (k != "scene" && k != "atlas" && k != "assets" && k != "layers") put(k, v) }
			put("layers", legacySrc.getValue("layers"))
			put("generationSource", legacySrc)
			putJsonArray("deletedLayerIds") { add(JsonPrimitive("ghost_v1_layer")) }
			putJsonObject("layout") {
				putJsonObject("layerMaterials") { put(firstLayer.id.raw, "mat_legacy_v1") }
			}
			putJsonObject("materials") {
				putJsonArray("folders") {}
				putJsonArray("items") {
					addJsonObject {
						put("id", "mat_legacy_v1")
						put("name", firstLayer.name)
						put("kind", "BITMAP")
						put("rasterWidth", firstLayer.raster.width)
						put("rasterHeight", firstLayer.raster.height)
						put("rgbaBlob", blobHash)
						put("origin", "legacy.psd#${firstLayer.name}")
					}
				}
			}
		}
		Files.writeString(snapPath, injected.toString())

		val blobsDir = staging.resolve("workspace/$projectId/blobs")
		Files.createDirectories(blobsDir)
		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			Files.write(blobsDir.resolve(fileName), PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba)))
		}

		Files.createDirectories(staging.resolve("source"))
		Files.write(staging.resolve("source/original.psd"), PsdWriter.write(base.source))
		ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
		ProjectArchive.write(staging, target, projectId, version = 1)
	}

	fun writeLegacyV2Archive(temp: Path, base: WorkspaceDocument, target: Path) {
		val staging = temp.resolve("v2-staging")
		val projectId = "legacy-v2-proj"
		val firstLayerId = base.source.layers.first().id.raw
		val headId = "v2-head-1"
		val snapHash = "v2-snap-1"
		val snapKey = WorkspaceStore.snapshotKey(snapHash)
		val headNodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())

		val nodeHashes = LinkedHashMap<String, String>()
		fun writeNode(kind: String, value: JsonObject) {
			val wrapped = buildJsonObject { put("value", value) }
			val encoded = ProjectArchive.json.encodeToString(JsonElement.serializer(), wrapped)
			val hash = WorkspaceRevisions.sha256(encoded.encodeToByteArray())
			val nodePath = staging.resolve("document/nodes/$kind/$hash.json")
			Files.createDirectories(nodePath.parent)
			Files.writeString(nodePath, encoded)
			nodeHashes[kind] = hash
		}

		writeNode("source", buildLegacySourceJson(base))
		writeNode("generation-source", buildJsonObject { put("generationSource", buildLegacySourceJson(base)) })
		writeNode(
			"document",
			buildJsonObject {
				putJsonArray("deletedLayerIds") { add(JsonPrimitive("ghost_v2_layer")) }
				putJsonObject("textureOverrides") {
					putJsonObject(firstLayerId) {
						put("density", 1.0)
						put("lock", true)
						putJsonObject("pin") {
							put("page", 0)
							put("x", 4)
							put("y", 4)
						}
					}
				}
			},
		)
		writeNode(
			"layers",
			buildJsonObject {
				putJsonObject("layerVisibility") {}
				put("layerOverrides", buildLegacyLayerOverridesJson(base))
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			},
		)
		writeNode(
			"settings",
			buildJsonObject {
				putJsonObject("settings") {
					base.settings.forEach { (k, v) -> put(k, v) }
					putJsonObject("atlasArrangement") {
						put("version", 1)
						put("pageSize", 256)
						putJsonArray("pages") {}
					}
				}
			},
		)
		writeNode("rig", buildJsonObject { putJsonObject("rigEdits") {} })

		ProjectArchive.writeJson(
			staging.resolve("history/HEAD.json"),
			buildJsonObject { put("headNodeId", headId) },
		)
		ProjectArchive.writeJson(
			staging.resolve("history/nodes/$headNodeKey.json"),
			buildJsonObject {
				put("id", headId)
				put("snapshotHash", snapHash)
			},
		)
		ProjectArchive.writeJson(
			staging.resolve("history/revisions/$snapKey.json"),
			buildJsonObject {
				putJsonObject("nodes") { nodeHashes.forEach { (k, h) -> put(k, h) } }
				putJsonArray("payloads") {}
				putJsonArray("bakes") {}
			},
		)

		val assetsDir = staging.resolve("assets")
		Files.createDirectories(assetsDir)
		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			Files.write(assetsDir.resolve(fileName), PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba)))
		}
		Files.createDirectories(staging.resolve("source"))
		Files.write(staging.resolve("source/original.psd"), PsdWriter.write(base.source))
		ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
		ProjectArchive.write(staging, target, projectId, version = ProjectArchive.LEGACY_V2_VERSION)
	}

	fun renderLegacy(model: RigPreviewModel, width: Int, height: Int): IntArray =
		IrFrameRenderer.open(RigIrCompiler.compile(model), false).use { renderer ->
			renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb
		}

	fun renderScene(
		doc: WorkspaceDocument,
		atlasOutput: AtlasBuildOutput,
		width: Int,
		height: Int,
	): IntArray = IrFrameRenderer.open(
		RigIrCompiler.compileScene(doc.assets, doc.scene, atlasOutput, doc.rigEdits, doc.config()),
		false,
	).use { renderer ->
		renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb
	}

	fun assertPixelEquivalence(label: String, beforeRgba: IntArray, afterRgba: IntArray, width: Int, height: Int) {
		assertEquals(beforeRgba.size, afterRgba.size, "$label frame buffer size mismatch")
		var totalChannelDiff = 0L
		var sigDiffPixels = 0
		val pixelCount = width * height
		for (p in 0 until pixelCount) {
			val a0 = (beforeRgba[p] ushr 24) and 0xFF
			val a1 = (afterRgba[p] ushr 24) and 0xFF
			val da = abs(a0 - a1)
			val dr = abs((((beforeRgba[p] ushr 16) and 0xFF) * a0) / 255 - (((afterRgba[p] ushr 16) and 0xFF) * a1) / 255)
			val dg = abs((((beforeRgba[p] ushr 8) and 0xFF) * a0) / 255 - (((afterRgba[p] ushr 8) and 0xFF) * a1) / 255)
			val db = abs(((beforeRgba[p] and 0xFF) * a0) / 255 - ((afterRgba[p] and 0xFF) * a1) / 255)
			totalChannelDiff += (da + dr + dg + db)
			if (maxOf(da, dr, dg, db) > 4) sigDiffPixels++
		}
		val meanChannelError = totalChannelDiff.toDouble() / (pixelCount * 4.0)
		val sigDiffRatio = sigDiffPixels.toDouble() / pixelCount.toDouble()
		assertTrue(
			meanChannelError < 0.5,
			"$label mean channel error $meanChannelError exceeded 0.5/255 threshold (sig=$sigDiffPixels/$pixelCount)",
		)
		assertTrue(
			sigDiffRatio < 0.001,
			"$label significantly differing pixel ratio $sigDiffRatio exceeded 0.1% threshold (mean=$meanChannelError, sig=$sigDiffPixels/$pixelCount)",
		)
	}
}
