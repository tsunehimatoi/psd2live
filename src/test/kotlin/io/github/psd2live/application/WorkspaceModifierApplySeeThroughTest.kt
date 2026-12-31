package io.github.psd2live.application

import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `modifier_apply` with `scope=prefix` on a character whose eyes or brows show through the bangs. */
class WorkspaceModifierApplySeeThroughTest {
	@TempDir lateinit var directory: Path

	/** [character] with layers named as artists name them, and a mouth whose lip outline makes the modifiers repack the atlas. */
	private fun namedWithMouth(character: SourceArt): SourceArt {
		val names = mapOf("iris" to "irides", "white" to "eyewhite", "lash" to "eyelash", "close" to "eye close", "top" to "topwear", "brow" to "eyebrow")
		val layers = character.layers.map { layer ->
			val part = layer.id.raw.substringBefore('_')
			val name = names[part]?.let { layer.id.raw.replaceFirst(part, it) } ?: layer.id.raw.replace('_', ' ')
			WorkspaceSourceLayer(layer.id, name, layer.groupPath, layer.kind, layer.visible, layer.order, layer.bounds, layer.opacity,
				layer.clipped, layer.blend, layer.channelMask, layer.raster, null, null, false)
		}
		val mouth = WorkspaceSourceLayer(LayerId("mouth"), "mouth", "", SourceLayerKind.Raster, true, 16, LayerBounds(198, 94, 24, 10), 1f, false,
			LayerBlend.Normal, ChannelMask.ALL, LayerRaster(24, 10, ByteArray(24 * 10 * 4) { if (it % 4 == 3) -1 else 90 }), null, null, false)
		return WorkspaceSourceArt(character.widthPx, character.heightPx, layers + mouth, character.groups)
	}

	private suspend fun import(builder: WorkspacePreviewBuilder, source: SourceArt): WorkspaceCapture<RigPreviewModel> {
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		return WorkspaceSourceImporter(runtime, readPsd = { source }).importPsd(
			Files.createTempFile(directory, "source", ".psd").toAbsolutePath(), null, runtime.state.value.state,
			initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED,
			displayName = "character.psd").capture
	}

	/** Rejects a prefix whose rebuilt model is not the current one. */
	private fun applyPrefix(document: WorkspaceDocument, model: RigPreviewModel, id: String): WorkspaceDocument =
		WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_apply", buildJsonObject {
			put("id", id); put("scope", "prefix")
		}), document, model)

	@Test
	fun copiesOverTheBangsKeepTheirSourceUvsSoAPrefixApplies() = runBlocking {
		val capture = import(WorkspacePreviewBuilder(), namedWithMouth(Characters.eyed().source))
		val document = capture.document; val model = capture.model
		assertNotEquals(model.modifierAuthorAtlas?.plan, model.atlas.plan, "The modifiers must repack the atlas")

		val meshes = RigIrCompiler.compile(model).meshes.associateBy { it.id }
		val copies = meshes.values.filter { it.id.startsWith("ArtSeeThrough_") }
		assertTrue(copies.any { it.textureSource == "ArtMeshFrontHair" }, copies.map { it.textureSource }.toString())
		for (copy in copies) assertEquals(meshes.getValue(requireNotNull(copy.textureSource)).geometry?.uvs, copy.geometry?.uvs, copy.name)

		val stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		for (type in listOf("rig.scaffold", "physics")) {
			val id = stack.instances.single { it.type == type }.id
			val applied = applyPrefix(document, model, id)
			val left = RigModifierStack.fromJson(requireNotNull(applied.rigEdits.modifierStack)).instances.map { it.id }
			assertEquals(stack.instances.drop(stack.index(id) + 1).map { it.id }, left)
		}
	}

	@Test
	fun applyingTheBrowCopiesKeepsLeftAndRightInTheirAtlasPlaces() =
		copiesKeepLeftAndRightInTheirAtlasPlaces("brow", Characters.browed().source, "ArtMeshEyebrow")

	@Test
	fun applyingTheEyeCopiesKeepsLeftAndRightInTheirAtlasPlaces() =
		copiesKeepLeftAndRightInTheirAtlasPlaces("eye", Characters.eyed().source, "ArtMeshEyelash")

	/** [character] with only the modifiers its [part] copies need, so that a prefix through the copies can apply. */
	private suspend fun withShortStack(builder: WorkspacePreviewBuilder, part: String, character: SourceArt): Pair<WorkspaceDocument, RigModifierStack> {
		val imported = import(builder, namedWithMouth(character)).document
		val types = setOf("rig.scaffold", "$part/fitted", "face", "body/legacy", "hair", "mouth/fitted", "$part.see-through", "mouth.outline", "body.bust")
		val recommended = RigModifierStack.fromJson(requireNotNull(imported.rigEdits.modifierStack))
		val stack = recommended.copy(instances = recommended.instances.filter { it.type in types }, organization = null)
		assertEquals(types, stack.instances.map { it.type }.toSet())
		return imported.copy(rigEdits = imported.rigEdits.copy(modifierStack = stack.toJson())) to stack
	}

	private fun copiesKeepLeftAndRightInTheirAtlasPlaces(part: String, character: SourceArt, side: String) = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val (document, stack) = withShortStack(builder, part, character)
		val model = builder.build(document)

		// Both sides are equally large, and their images are named in the other order than their meshes.
		fun place(model: RigPreviewModel, id: String) = requireNotNull(model.atlas.plan?.placementForMesh(id))
		val left = place(model, "${side}L"); val right = place(model, "${side}R")
		assertEquals(left.sourceWidth to left.sourceHeight, right.sourceWidth to right.sourceHeight)
		assertTrue(left.assetId.raw > right.assetId.raw, "Rename the imported file: its name decides the asset IDs")
		assertNotEquals(model.modifierAuthorAtlas?.plan, model.atlas.plan, "The modifiers must repack the atlas")

		val copies = stack.instances.single { it.type == "$part.see-through" }.id
		val applied = applyPrefix(document, model, copies)
		assertEquals(stack.instances.drop(stack.index(copies) + 1).map { it.id },
			RigModifierStack.fromJson(requireNotNull(applied.rigEdits.modifierStack)).instances.map { it.id })
		assertEquals(AtlasMode.AUTO, applied.atlas.mode)
		val rebuilt = builder.build(applied)
		for ((id, before) in mapOf("${side}L" to left, "${side}R" to right)) {
			val after = place(rebuilt, id)
			assertTrue(after.meshIds.size > 1, "The applied copy of $id must share its island: ${after.meshIds}")
			assertEquals(listOf(before.page, before.x, before.y), listOf(after.page, after.x, after.y), id)
		}
	}

	@Test
	fun appliedBrowCopiesKeepTheLowerDensityOfTheirSource() = copiesKeepTheLowerDensityOfTheirSource("brow", Characters.browed().source, "brow_l")

	@Test
	fun appliedEyeCopiesKeepTheLowerDensityOfTheirSource() = copiesKeepTheLowerDensityOfTheirSource("eye", Characters.eyed().source, "lash_l")

	private fun copiesKeepTheLowerDensityOfTheirSource(part: String, character: SourceArt, layer: String) = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val (imported, stack) = withShortStack(builder, part, character)
		val document = WorkspaceTextureEdits.apply(WorkspaceDocumentOperation("layer_set_pixel_density", buildJsonObject {
			putJsonArray("layer_ids") { add(layer) }; put("density", 0.5)
		}), imported, builder.build(imported))
		val model = builder.build(document)
		val source = document.scene.meshes.single { it.layerId == layer }.id

		val applied = applyPrefix(document, model, stack.instances.single { it.type == "$part.see-through" }.id)
		assertEquals(AtlasMode.AUTO, applied.atlas.mode)
		// Freezing pins the layout, so the density shows only once the atlas is packed automatically again.
		val frozen = WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_freeze_ir", buildJsonObject {}), document, model)
		for ((name, result) in mapOf("applied" to applied, "frozen" to frozen.copy(atlas = frozen.atlas.copy(mode = AtlasMode.AUTO, plan = null)))) {
			val island = requireNotNull(builder.build(result).atlas.plan?.placementForMesh(source))
			assertTrue(island.meshIds.size > 1, "$name: the copy of $source must share its island: ${island.meshIds}")
			assertEquals(0.5f, island.scaleX, name)
		}
	}
}
