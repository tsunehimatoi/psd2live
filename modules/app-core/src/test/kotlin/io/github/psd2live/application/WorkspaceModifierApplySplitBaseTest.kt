package io.github.psd2live.application

import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.full.memberProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The recommended modifiers of a character whose eye and mouth modules cannot be folded into their bases: applying the
 * base leaves its modules in the stack, and they keep their result.
 */
@Tag("integration")
class WorkspaceModifierApplySplitBaseTest {
	private data class Project(val document: WorkspaceDocument, val model: RigPreviewModel) {
		val stack get() = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
		val types get() = stack.instances.map { it.type }
	}

	companion object {
		private val sharedBuilder = WorkspacePreviewBuilder()

		/** [Characters.eyed] under names the classifier reads, with lights in the eyes, a blush, a nose and a mouth. */
		private fun buildCharacter(): SourceArt {
			val source = Characters.eyed().source
			val names = mapOf("iris" to "irides", "white" to "eyewhite", "lash" to "eyelash", "close" to "eye close",
				"front_hair" to "front hair", "back_hair" to "back hair", "top" to "topwear")
			fun copy(layer: SourceLayer, id: String, name: String, order: Int = layer.order, opacity: Float = layer.opacity, raster: LayerRaster = layer.raster) =
				WorkspaceSourceLayer(LayerId(id), name, layer.groupPath, layer.kind, layer.visible, order, layer.bounds, opacity,
					layer.clipped, layer.blend, layer.channelMask, raster, null, null, false)
			fun box(name: String, order: Int, left: Int, top: Int, right: Int, bottom: Int, opacity: Float = 1f): SourceLayer {
				val rgba = ByteArray(source.widthPx * source.heightPx * 4)
				for (y in top until bottom) for (x in left until right) {
					val o = (y * source.widthPx + x) * 4
					rgba[o] = (120 + x % 100).toByte(); rgba[o + 1] = (60 + y % 100).toByte(); rgba[o + 2] = 90; rgba[o + 3] = -1
				}
				return copy(source.layers.first(), name, name, order, opacity, LayerRaster(source.widthPx, source.heightPx, rgba))
			}
			val layers = source.layers.map { layer ->
				val id = layer.id.raw
				copy(layer, id, names[id] ?: names[id.substringBefore('_')]?.let { "${it}_${id.substringAfter('_')}" } ?: layer.name)
			}
			return WorkspaceSourceArt(source.widthPx, source.heightPx, layers + listOf(
				box("ハイライト_r", 9, 192, 58, 195, 61), box("ハイライト_l", 9, 224, 58, 227, 61),
				box("blush", 16, 184, 82, 236, 90, opacity = 0.5f), box("nose", 16, 206, 76, 214, 82),
				box("mouth", 16, 198, 94, 222, 104), box("mouth highlight", 15, 204, 96, 212, 98)), source.groups)
		}

		private val importedBase: WorkspaceDocument by lazy {
			runBlocking {
				val tmp = Files.createTempFile("p2l-split-base-", ".psd")
				try {
					val runtime = WorkspaceRuntime<RigPreviewModel>({ sharedBuilder.build(it) })
					WorkspaceSourceImporter(runtime, readPsd = { buildCharacter() }).importPsd(
						tmp.toAbsolutePath(), null, runtime.state.value.state,
						initialConfig = PipelineConfig(atlasSize = 512), modifiers = WorkspaceInitialModifiers.RECOMMENDED,
					).capture.document
				} finally {
					Files.deleteIfExists(tmp)
				}
			}
		}

		private val cachedProjects = ConcurrentHashMap<Set<String>, Project>()
	}

	private val builder get() = sharedBuilder

	/** Imports [buildCharacter] with the recommended modifiers except [left]. The copies over the bangs are left out: applying them is another matter. */
	private fun import(left: Set<String> = emptySet()): Project = cachedProjects.computeIfAbsent(left) { excluded ->
		runBlocking {
			val imported = importedBase
			val stack = RigModifierStack.fromJson(requireNotNull(imported.rigEdits.modifierStack))
			val kept = stack.instances.filterNot { it.type in excluded || it.type.endsWith(".see-through") }
			val document = imported.copy(rigEdits = imported.rigEdits.copy(
				modifierStack = stack.copy(instances = kept, organization = null).toJson()))
			Project(document, builder.build(document)).also { it.assertEveryModifierRuns() }
		}
	}

	private fun Project.assertEveryModifierRuns() = assertEquals(emptyList(),
		requireNotNull(model.modifierEvaluation).entries.filter { it.status != ModifierStatus.ACTIVE }.map { "${it.instance.type}: ${it.error}" })

	/** Applies through the [type] modifier and rebuilds the result, as reopening the project would. */
	private fun Project.applyThrough(type: String): Project = runBlocking {
		val end = stack.instances.indexOfLast { it.type == type }
		val applied = WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_apply", buildJsonObject {
			put("id", stack.instances[end].id); put("scope", "prefix")
		}), document, model)
		val next = Project(applied, builder.build(applied))
		assertEquals(types.drop(end + 1), next.types)
		if (next.types.isNotEmpty()) next.assertEveryModifierRuns()
		val expected = RigIrCompiler.compile(model, tileArt = true); val actual = RigIrCompiler.compile(next.model, tileArt = true)
		val changed = RigIR::class.memberProperties.filter { it.get(expected) != it.get(actual) }.map { it.name }
		assertEquals(emptyList(), changed, "Applying $type changed the model")
		next
	}

	@Test
	fun applyingTheEyeBaseKeepsTheModulesThatFollowIt() {
		val project = import()
		assertTrue(project.types.containsAll(listOf("eye/fitted", "eye.smile", "eye.wide", "mouth.cheek-lid")), project.types.toString())
		// The lid modules still find the base when it was applied earlier than the prefix.
		project.applyThrough("eye/fitted").applyThrough("hair")
	}

	// These prefixes consume `eye.highlight`, which the gloom reacts to on its own, so the stacks leave the gloom out.
	@Test
	fun applyingTheMouthBaseKeepsTheModulesThatFollowIt() {
		val project = import(left = setOf("expression.gloom"))
		assertTrue(project.types.containsAll(listOf("mouth/fitted", "mouth.outline", "mouth.vowel", "mouth.capture", "mouth.jaw", "mouth.spring")),
			project.types.toString())
		project.applyThrough("mouth/fitted").applyThrough("eye.aftershock")
	}

	@Test
	fun theModulesOfAnAppliedMouthBaseCanBeAppliedOneAfterAnother() {
		listOf("mouth/fitted", "mouth.vowel", "mouth.jaw", "mouth.spring")
			.fold(import(left = setOf("mouth.outline", "expression.gloom"))) { project, type -> project.applyThrough(type) }
	}

	// The outline draws its ribbons as artwork of their own, which becomes source layers of the document.
	@Test
	fun theRemainingModifiersDoNotMeasureTheRibbonsOfAnAppliedOutline() {
		val project = import(left = setOf("body.bust"))
		val applied = project.applyThrough("mouth.capture")
		val ribbons = applied.document.source.layers.map { it.id.raw } - project.document.source.layers.map { it.id.raw }.toSet()
		assertEquals(2, ribbons.size, ribbons.toString())
		assertEquals(ribbons.toSet(), applied.stack.appliedLayers)
		val rest = applied.applyThrough("mouth.spring")
		assertEquals(ribbons.toSet(), rest.stack.appliedLayers)
		// With the whole stack applied, the ribbons are ordinary artwork.
		assertEquals(emptySet(), rest.applyThrough(rest.types.last()).stack.appliedLayers)
	}

	@Test
	fun generatingLaterLayersLeavesTheRibbonsOfAnAppliedOutlineAlone() = runBlocking {
		val applied = import(left = setOf("body.bust")).applyThrough("mouth.capture")
		val classified = WorkspaceDocumentEdits.apply(WorkspaceDocumentOperation("layer_classify", buildJsonObject {
			put("layer_id", "nose"); put("role", "objects")
		}), applied.document, applied.model)
		val generated = WorkspaceGenerationEdits.generate(classified, applied.model, null)
		val next = Project(generated, builder.build(generated))
		assertEquals(applied.types, next.types)
		next.assertEveryModifierRuns()
	}

	@Test
	fun applyingTheMouthOutlineKeepsTheModulesThatFollowIt() {
		listOf("mouth.outline", "mouth.vowel", "mouth.capture", "mouth.jaw", "mouth.spring")
			.fold(import(left = setOf("body.bust"))) { project, type -> project.applyThrough(type) }
	}

	@Test
	fun applyingTheMouthOutlineKeepsTheChestThatFollowsIt() {
		val project = import()
		assertTrue(project.types.indexOf("body.bust") > project.types.indexOf("mouth.spring"), project.types.toString())
		for (type in listOf("mouth.outline", "mouth.vowel", "mouth.capture", "mouth.jaw", "mouth.spring")) project.applyThrough(type)
	}

	@Test
	fun boundsFromBeforeAnApplyFollowARenamedMeshAndEndWithASplitOne() {
		assertTrue(setOf("appliedSourceBounds", "appliedLayers").none { it in RigModifierStack().toJson() })
		val bounds = ModifierSourceBounds(1f, 2f, 3f, 4f)
		val stack = RigModifierStack(appliedSourceBounds = mapOf("mouth" to bounds, "eye" to bounds))
		assertEquals(stack, RigModifierStack.fromJson(stack.toJson()))
		fun replaced(vararg meshes: String) = stack.retarget(mapOf(ModifierTarget("mesh", "mouth") to meshes.map { ModifierTarget("mesh", it) }))
		assertEquals(mapOf("lips" to bounds, "eye" to bounds), replaced("lips").appliedSourceBounds)
		assertEquals(mapOf("eye" to bounds), replaced("left", "right").appliedSourceBounds)
	}
}
