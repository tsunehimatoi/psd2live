package io.github.psd2live.application

import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierStatus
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
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.full.memberProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `modifier_apply` with `scope=prefix` on a PSD imported with the recommended modifiers: every apply keeps the result. */
class WorkspaceModifierApplyPrefixTest {
	@TempDir lateinit var directory: Path
	private val builder = WorkspacePreviewBuilder()

	private data class Project(val document: WorkspaceDocument, val model: RigPreviewModel) {
		val stack get() = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		fun id(type: String) = stack.instances.single { it.type == type }.id
	}

	private fun import(source: SourceArt): Project = runBlocking {
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		val capture = WorkspaceSourceImporter(runtime, readPsd = { source }).importPsd(
			Files.createTempFile(directory, "source", ".psd").toAbsolutePath(), null, runtime.state.value.state,
			initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED).capture
		Project(capture.document, capture.model)
	}

	/** Rebuilds the project with another stack; every modifier in it must run. */
	private fun Project.restack(change: (RigModifierStack) -> RigModifierStack): Project = runBlocking {
		val next = document.copy(rigEdits = document.rigEdits.copy(modifierStack = change(stack).toJson()))
		val model = builder.build(next)
		assertTrue(requireNotNull(model.modifierEvaluation).entries.none { it.instance.enabled && it.status != ModifierStatus.ACTIVE })
		Project(next, model)
	}

	private fun Project.withLipOutline(enabled: Boolean) = restack { stack ->
		stack.copy(instances = stack.instances.map {
			if (it.type == "mouth") it.copy(config = JsonObject(it.config + ("outline" to JsonPrimitive(enabled)))) else it
		})
	}

	/** Applies through [id] and rebuilds the result, as reopening the project would. */
	private fun Project.applyThrough(id: String): Project = runBlocking {
		val applied = WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_apply", buildJsonObject {
			put("id", id); put("scope", "prefix")
		}), document, model)
		val next = Project(applied, builder.build(applied))
		assertTrue(next.stack.instances.none { it.id == id })
		val expected = RigIrCompiler.compile(model, tileArt = true); val actual = RigIrCompiler.compile(next.model, tileArt = true)
		val changed = RigIR::class.memberProperties.filter { it.get(expected) != it.get(actual) }.map { it.name }
		assertEquals(emptyList(), changed, "Applying $id changed the model")
		next
	}

	/** A head with an open mouth. The layer keeps color under its transparent pixels, as PSD exports do. */
	private fun mouthedHead(): SourceArt {
		val head = Characters.head(physics = true).source
		val width = 120; val height = 80
		val rgba = ByteArray(width * height * 4)
		for (y in 0 until height) for (x in 0 until width) {
			val dx = (x - width / 2f) / (width * 0.42f); val dy = (y - height / 2f) / (height * 0.38f)
			val o = (y * width + x) * 4
			rgba[o] = (160 + x * 40 / width).toByte(); rgba[o + 1] = (50 + y * 30 / height).toByte(); rgba[o + 2] = 70
			rgba[o + 3] = if (dx * dx + dy * dy <= 1f) -1 else 0
		}
		val mouth = WorkspaceSourceLayer(LayerId("mouth_open"), "mouth open", "Face", SourceLayerKind.Raster, true, 99,
			LayerBounds(head.widthPx / 2 - width / 2, head.heightPx / 2 + 40, width, height), 1f, false, LayerBlend.Normal,
			ChannelMask.ALL, LayerRaster(width, height, rgba), null, null, false)
		return WorkspaceSourceArt(head.widthPx, head.heightPx, head.layers + mouth, head.groups)
	}

	@Test
	fun applyingARemeshedMouthKeepsTheAtlasPagesWithoutALipOutline() {
		val source = import(mouthedHead())
		for (bleed in listOf(true, false)) {
			val atlas = source.document.atlas
			val project = source.copy(document = source.document.copy(atlas = atlas.copy(config = atlas.config.copy(bleedEdgeColors = bleed))))
				.withLipOutline(false)
			project.applyThrough(project.id("mouth"))
			project.applyThrough(project.stack.instances.last { it.enabled }.id)
		}
	}
}
