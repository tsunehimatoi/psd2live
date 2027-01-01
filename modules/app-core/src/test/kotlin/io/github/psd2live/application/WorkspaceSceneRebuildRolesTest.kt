/**
 * Integration tests verifying PSD layers recognized by name retain their inferred
 * highlight and blush parameter tracks when rebuilt from the scene until reclassified.
 */
package io.github.psd2live.application

import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A PSD whose layers are known by name alone keeps their roles when the project is rebuilt from its scene. */
@Tag("integration")
class WorkspaceSceneRebuildRolesTest {
	@TempDir lateinit var directory: Path
	private val builder = WorkspacePreviewBuilder()

	/** The eyed figure under names the import recognizes, with a light in each eye, a blush, a nose and a mouth. */
	private fun namedFace(): SourceArt {
		val parts = mapOf("iris" to "irides", "white" to "eyewhite", "lash" to "eyelash", "close" to "eye close")
		val eyes = Characters.eyed().source
		fun copy(layer: SourceLayer, id: String, name: String, order: Int = layer.order, raster: LayerRaster = layer.raster) =
			WorkspaceSourceLayer(LayerId(id), name, layer.groupPath, layer.kind, layer.visible, order, layer.bounds, layer.opacity,
				layer.clipped, layer.blend, layer.channelMask, raster, null, null, false)
		fun box(id: String, name: String, order: Int, x0: Int, y0: Int, x1: Int, y1: Int): SourceLayer {
			val canvas = eyes.layers.first()
			val rgba = ByteArray(canvas.raster.rgba.size)
			for (y in y0 until y1) rgba.fill(-1, (y * canvas.raster.width + x0) * 4, (y * canvas.raster.width + x1) * 4)
			return copy(canvas, id, name, order, LayerRaster(canvas.raster.width, canvas.raster.height, rgba))
		}
		val named = eyes.layers.map { layer ->
			val id = layer.id.raw
			copy(layer, id, parts[id.substringBefore('_')]?.let { "${it}_${id.substringAfter('_')}" }
				?: if (id == "top") "topwear" else layer.name.replace('_', ' '))
		}
		val added = listOf(box("light_r", "ハイライト_r", 9, 192, 58, 195, 61), box("light_l", "ハイライト_l", 9, 224, 58, 227, 61),
			box("blush", "blush", 16, 184, 82, 236, 90), box("nose", "nose", 16, 206, 76, 214, 82), box("mouth", "mouth", 16, 198, 94, 222, 104))
		return WorkspaceSourceArt(eyes.widthPx, eyes.heightPx, (added + named).sortedBy { it.order }, eyes.groups)
	}

	/** The parameters every channel of the lights and the blush follows after a rebuild of [document]. */
	private fun followed(document: WorkspaceDocument): Map<String, Set<String>> = runBlocking {
		val model = builder.build(document)
		assertTrue(requireNotNull(model.modifierEvaluation).entries.all { it.status == ModifierStatus.ACTIVE })
		val layers = model.rig.layerIdByDrawableId
		RigIrCompiler.compile(model).meshes.filter { layers[it.id] in setOf("light_r", "light_l", "blush") }.associate { mesh ->
			layers.getValue(mesh.id) to mesh.channels.values.flatMap { channel -> channel.axes.map { it.parameter } }.toSet()
		}
	}

	@Test
	fun lightsAndBlushKeepTheirTracksUntilTheUserClassifiesThem() {
		val document = runBlocking {
			val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
			WorkspaceSourceImporter(runtime, readPsd = { namedFace() }).importPsd(
				Files.createFile(directory.resolve("face.psd")).toAbsolutePath(), null, runtime.state.value.state,
				initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED).capture.document
		}
		val stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		// The recommended stack moves meshes before the highlight and the moods run; the short one leaves them as imported.
		val still = setOf("rig.scaffold", "eye/fitted", "face", "body/legacy", "eye.highlight", "expression.cheek", "expression.gloom")
		val short = stack.copy(instances = stack.instances.filter { it.type in still }, organization = null)
		assertEquals(still, short.instances.mapTo(HashSet()) { it.type })
		val chosen = mapOf(
			"light_r" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.RIGHT, role = PartRole.PLAIN),
			"light_l" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, Side.RIGHT),
			"blush" to LayerClassificationOverride(LayerType.PRESET, SemanticTag.FACE_DETAIL, Side.NONE, role = PartRole.PLAIN))
		val inferred = mapOf("light_r" to setOf("ParamEyeROpen", "ParamGloom"), "light_l" to setOf("ParamEyeLOpen", "ParamGloom"),
			"blush" to setOf("ParamCheek", "ParamGloom"))
		for ((name, modifiers) in listOf("recommended" to stack, "short" to short)) {
			val project = document.copy(rigEdits = document.rigEdits.copy(modifierStack = modifiers.toJson()))
			assertEquals(inferred, followed(project), name)
			assertEquals(mapOf("light_r" to emptySet(), "light_l" to setOf("ParamEyeROpen", "ParamGloom"), "blush" to setOf("ParamGloom")),
				followed(project.copy(layerOverrides = chosen)), "$name, classified by the user")
		}
	}
}
