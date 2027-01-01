package io.github.psd2live.application

import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.reflect.full.memberProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `modifier_apply` with `scope=prefix` on a PSD imported with the recommended modifiers: every apply keeps the result. */
@Tag("integration")
class WorkspaceModifierApplyPrefixTest {
	@TempDir lateinit var directory: Path
	private val builder get() = sharedBuilder

	private data class Project(val document: WorkspaceDocument, val model: RigPreviewModel) {
		val stack get() = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		fun id(type: String) = stack.instances.single { it.type == type }.id
	}

	companion object {
		private val sharedBuilder = WorkspacePreviewBuilder()

		/** A head with an open mouth. The layer keeps color under its transparent pixels, as PSD exports do. */
		private fun buildMouthedHead(): SourceArt {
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

		private val mouthedHeadProject: Project by lazy {
			runBlocking {
				val tmp = Files.createTempFile("p2l-prefix-head-", ".psd")
				try {
					val runtime = WorkspaceRuntime<RigPreviewModel>({ sharedBuilder.build(it) })
					val capture = WorkspaceSourceImporter(runtime, readPsd = { buildMouthedHead() }).importPsd(
						tmp.toAbsolutePath(), null, runtime.state.value.state,
						initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED,
					).capture
					Project(capture.document, capture.model)
				} finally {
					Files.deleteIfExists(tmp)
				}
			}
		}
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

	@Test
	fun applyingARemeshedMouthKeepsTheAtlasPagesWithoutALipOutline() {
		val source = mouthedHeadProject
		for (bleed in listOf(true, false)) {
			val atlas = source.document.atlas
			val project = source.copy(document = source.document.copy(atlas = atlas.copy(config = atlas.config.copy(bleedEdgeColors = bleed))))
				.withLipOutline(false)
			project.applyThrough(project.id("mouth"))
			project.applyThrough(project.stack.instances.last { it.enabled }.id)
		}
	}

	@Test
	fun applyingOneMoodKeepsTheOtherThatStillFollows() {
		val source = mouthedHeadProject
		for (outline in listOf(false, true)) {
			val project = source.withLipOutline(outline)
			val applied = project.applyThrough(project.id("expression.cheek"))
			assertEquals(setOf(Channel.MULTIPLY_COLOR), applied.stack.appliedChannels["ArtMeshFace"])
			// The gloom still follows after the next apply, and a stack without modifiers keeps no records.
			val clean = applied.applyThrough(applied.id("expression.gloom")).let { it.applyThrough(it.stack.instances.last().id) }
			assertEquals(RigModifierStack(nextId = clean.stack.nextId), clean.stack)
		}
		val reversed = source.restack { stack ->
			val cheek = stack.instances.single { it.type == "expression.cheek" }
			stack.move(cheek.id, stack.index(source.id("expression.gloom")))
		}
		reversed.applyThrough(reversed.id("expression.gloom"))
	}

	@Test
	fun aTrackTheArtistDrewStaysWithoutMoodsAfterApplyingOne() {
		val source = mouthedHeadProject
		val scene = source.document.scene
		val tint = listOf(0f to 1f, 1f to 0.5f).map { (key, green) ->
			SceneKeyformEntry(SceneKeyformTargetKind.MESH, "ArtMeshFace", mapOf("ParamTint" to key), multiplyColor = floatArrayOf(1f, green, 1f))
		}
		val drawn = source.copy(document = source.document.withScene(scene.copy(keyforms = scene.keyforms + tint,
			parameters = scene.parameters + SceneParameterNode("ParamTint", "Tint", 0f, 1f, 0f)))).restack { it }
		val applied = drawn.applyThrough(drawn.id("expression.cheek"))
		assertTrue(Channel.MULTIPLY_COLOR !in applied.stack.appliedChannels["ArtMeshFace"].orEmpty())
		assertEquals(listOf("ParamTint"), RigIrCompiler.compile(applied.model).meshes.single { it.id == "ArtMeshFace" }
			.channels.getValue(Channel.MULTIPLY_COLOR).axes.map { it.parameter })
	}

	@Test
	fun gloomStillDimsAHighlightWhoseEyeFadeWasApplied() {
		val names = mapOf("iris" to "irides", "white" to "eyewhite", "lash" to "eyelash", "close" to "eye close")
		fun copy(layer: SourceLayer, id: String, name: String, raster: LayerRaster = layer.raster) = WorkspaceSourceLayer(LayerId(id), name,
			layer.groupPath, layer.kind, layer.visible, layer.order, layer.bounds, layer.opacity, layer.clipped, layer.blend,
			layer.channelMask, raster, null, null, false)
		val eyes = Characters.eyed().source
		val layers = eyes.layers.flatMap { layer ->
			val (part, side) = layer.id.raw.split('_').let { it.first() to it.last() }
			val named = copy(layer, layer.id.raw, names[part]?.let { "${it}_$side" } ?: layer.name.replace('_', ' '))
			if (part != "iris") return@flatMap listOf(named)
			// A small light in the upper part of the iris.
			val left = if (side == "r") 192 else 224
			val rgba = ByteArray(layer.raster.rgba.size)
			for (y in 58 until 61) for (x in left until left + 3) rgba.fill(-1, (y * layer.raster.width + x) * 4, (y * layer.raster.width + x) * 4 + 4)
			listOf(copy(layer, "light_$side", "ハイライト_$side", LayerRaster(layer.raster.width, layer.raster.height, rgba)), named)
		}
		val source = import(WorkspaceSourceArt(eyes.widthPx, eyes.heightPx, layers, eyes.groups))
		val roles = mapOf("light_r" to Side.RIGHT, "light_l" to Side.LEFT).mapValues { (_, side) ->
			LayerClassificationOverride(LayerType.PRESET, SemanticTag.IRIDES, side, role = PartRole.HIGHLIGHT)
		}
		val kept = setOf("rig.scaffold", "face", "eye/fitted", "eye.highlight", "expression.gloom")
		val project = source.copy(document = source.document.copy(layerOverrides = roles)).restack { stack ->
			stack.copy(instances = stack.instances.filter { it.type in kept }, organization = null)
		}
		val applied = project.applyThrough(project.id("eye.highlight"))
		val lights = RigIrCompiler.compile(applied.model).meshes.mapNotNull { it.channels[Channel.OPACITY]?.axes?.map { axis -> axis.parameter } }
		assertEquals(2, lights.count { "ParamGloom" in it && it.any { id -> id.startsWith("ParamEye") } }, lights.toString())
	}

	@Test
	fun appliedTracksFollowTheirMeshAndLeaveStacksWithoutThemUnchanged() {
		assertTrue("appliedChannels" !in RigModifierStack().toJson())
		val stack = RigModifierStack(appliedChannels = mapOf("face" to setOf(Channel.MULTIPLY_COLOR), "eye" to setOf(Channel.OPACITY)))
		assertEquals(stack, RigModifierStack.fromJson(stack.toJson()))
		val face = ModifierTarget("mesh", "face")
		val split = stack.retarget(mapOf(face to listOf(ModifierTarget("mesh", "left"), ModifierTarget("mesh", "right"))))
		assertEquals(mapOf("left" to setOf(Channel.MULTIPLY_COLOR), "right" to setOf(Channel.MULTIPLY_COLOR), "eye" to setOf(Channel.OPACITY)),
			split.appliedChannels)
	}

	@Test
	fun simulationPrefixAndPresetValidationRespectAppliedChannelsSourceBoundsAndLayers() {
		val base = RigModifierStack().add("rig.scaffold", 1, listOf(ModifierTarget("mesh", "face")), id = "m1")
		val withChannels = base.copy(appliedChannels = mapOf("face" to setOf(Channel.MULTIPLY_COLOR)))
		val withBounds = base.copy(appliedSourceBounds = mapOf("face" to ModifierSourceBounds(0f, 0f, 10f, 10f)))
		val withLayers = base.copy(appliedLayers = setOf("ribbon"))
		assertEquals(1, WorkspaceModifierSimulation.unchangedPrefix(base, base))
		assertEquals(0, WorkspaceModifierSimulation.unchangedPrefix(base, withChannels))
		assertEquals(0, WorkspaceModifierSimulation.unchangedPrefix(base, withBounds))
		assertEquals(0, WorkspaceModifierSimulation.unchangedPrefix(base, withLayers))

		val node = Preferences.userRoot().node("io.github.psd2live.tests/presets-applied-${UUID.randomUUID()}")
		try {
			val library = WorkspaceModelPresetLibrary(node)
			val json = Json { encodeDefaults = true }
			for (dirty in listOf(withChannels, withBounds, withLayers)) {
				val entry = WorkspaceModelPresetEntry(id = "dirty", name = "Dirty", stack = dirty.toJson())
				assertFailsWith<IllegalArgumentException> {
					library.importJson(json.encodeToString(WorkspaceModelPresetEntry.serializer(), entry))
				}
			}
		} finally {
			node.removeNode()
			Preferences.userRoot().flush()
		}
	}
}
