package io.github.psd2live.application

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
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `modifier_apply` with `scope=prefix` on a character whose eyes show through the bangs. */
class WorkspaceModifierApplySeeThroughTest {
	@TempDir lateinit var directory: Path

	/** Eyes under the bangs, named as artists name them, and a mouth whose lip outline makes the modifiers repack the atlas. */
	private fun eyesUnderBangs(): SourceArt {
		val names = mapOf("iris" to "irides", "white" to "eyewhite", "lash" to "eyelash", "close" to "eye close", "top" to "topwear")
		val eyes = Characters.eyed().source
		val layers = eyes.layers.map { layer ->
			val part = layer.id.raw.substringBefore('_')
			val name = names[part]?.let { layer.id.raw.replaceFirst(part, it) } ?: layer.id.raw.replace('_', ' ')
			WorkspaceSourceLayer(layer.id, name, layer.groupPath, layer.kind, layer.visible, layer.order, layer.bounds, layer.opacity,
				layer.clipped, layer.blend, layer.channelMask, layer.raster, null, null, false)
		}
		val mouth = WorkspaceSourceLayer(LayerId("mouth"), "mouth", "", SourceLayerKind.Raster, true, 16, LayerBounds(198, 94, 24, 10), 1f, false,
			LayerBlend.Normal, ChannelMask.ALL, LayerRaster(24, 10, ByteArray(24 * 10 * 4) { if (it % 4 == 3) -1 else 90 }), null, null, false)
		return WorkspaceSourceArt(eyes.widthPx, eyes.heightPx, layers + mouth, eyes.groups)
	}

	@Test
	fun copiesOverTheBangsKeepTheirSourceUvsSoAPrefixApplies() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		val source = eyesUnderBangs()
		val capture = WorkspaceSourceImporter(runtime, readPsd = { source }).importPsd(
			Files.createTempFile(directory, "source", ".psd").toAbsolutePath(), null, runtime.state.value.state,
			initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED).capture
		val document = capture.document; val model = capture.model
		assertNotEquals(model.modifierAuthorAtlas?.plan, model.atlas.plan, "The modifiers must repack the atlas")

		val meshes = RigIrCompiler.compile(model).meshes.associateBy { it.id }
		val copies = meshes.values.filter { it.id.startsWith("ArtSeeThrough_") }
		assertTrue(copies.any { it.textureSource == "ArtMeshFrontHair" }, copies.map { it.textureSource }.toString())
		for (copy in copies) assertEquals(meshes.getValue(requireNotNull(copy.textureSource)).geometry?.uvs, copy.geometry?.uvs, copy.name)

		val stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		for (type in listOf("rig.scaffold", "physics")) {
			val id = stack.instances.single { it.type == type }.id
			// Rejects a prefix whose rebuilt model is not the current one.
			val applied = WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_apply", buildJsonObject {
				put("id", id); put("scope", "prefix")
			}), document, model)
			val left = RigModifierStack.fromJson(requireNotNull(applied.rigEdits.modifierStack)).instances.map { it.id }
			assertEquals(stack.instances.drop(stack.index(id) + 1).map { it.id }, left)
		}
	}
}
