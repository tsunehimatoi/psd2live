/**
 * Validates generated preview moc3 bundles against the official Cubism Core consistency check, and asks the Core what
 * the visibility flag of a deformer hides.
 */
package io.github.psd2live.tools

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Hands the preview bundle's moc3 of each bundled sample (tml, ds) to the official Cubism Core's consistency check
 * (csmHasMocConsistency). MocDefaultColorsTest checks small fresh models the same way.
 *
 * [hiddenDeformer] backs PSD2LiveState.isDeformerVisible: the Core draws the meshes below a deformer its file hides,
 * while those of a hidden part are gone.
 *
 * PSD2LIVE_TOOLS=1 PSD2LIVE_TEST_CUBISM_CORE=<path to the Core library> ./gradlew test --tests '*CubismCoreCheckTool'
 * Skipped without PSD2LIVE_TEST_CUBISM_CORE. Writes nothing; a sample the Core rejects fails the run.
 */
class CubismCoreCheckTool {
	private val core by lazy {
		requireTools()
		val corePath = System.getenv("PSD2LIVE_TEST_CUBISM_CORE")
		assumeTrue(!corePath.isNullOrBlank(), "Set PSD2LIVE_TEST_CUBISM_CORE to the official Core library")
		SymbolLookup.libraryLookup(Path.of(corePath!!), Arena.global())
	}

	/** The Core function [name], returning [result] (nothing when null). */
	private fun function(name: String, result: MemoryLayout?, vararg arguments: MemoryLayout): MethodHandle = Linker.nativeLinker().downcallHandle(
		core.find(name).orElseThrow(), if (result == null) FunctionDescriptor.ofVoid(*arguments) else FunctionDescriptor.of(result, *arguments))

	@Test fun hiddenDeformer() {
		assertEquals(mapOf("Alone" to true, "Below" to true), shownByTheCore(), "nothing hidden")
		assertEquals(mapOf("Alone" to true, "Below" to true), shownByTheCore(deformer = false), "the deformer hidden")
		assertEquals(mapOf("Alone" to true, "Below" to false), shownByTheCore(part = false), "the part hidden")
		println("The Core draws the mesh below a hidden deformer")
	}

	/** Two meshes, one below a rotation and in a part, with the flags given: whether the Core shows each at the default pose. */
	private fun shownByTheCore(deformer: Boolean = true, part: Boolean = true): Map<String, Boolean> {
		val head = DeformerId("Head")
		fun quad(id: String, parent: DeformerId?) = Drawable(DrawableId(id), id, parent, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(0f, 8f, 16f, 8f, 16f, 24f, 0f, 24f), floatArrayOf(.1f, .1f, .3f, .1f, .3f, .3f, .1f, .3f), intArrayOf(0, 1, 2, 0, 2, 3)),
			null, texturePage = 0)
		val below = Part(PartId("Part"), "Part", listOf(OrgChild.Drawable(DrawableId("Below"))), isVisible = part)
		val puppet = PuppetModel(
			parameters = emptyList(), parts = listOf(below),
			deformers = listOf(Deformer.Rotation(head, "Head", null, null, 0f,
				KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(8f, 8f, 0f, 1f)))), isVisible = deformer)),
			drawables = listOf(quad("Alone", null), quad("Below", head)),
			rootChildren = listOf(OrgChild.Drawable(DrawableId("Alone")), OrgChild.Part(below.id)), rootPartId = null, canvasWidth = 64f, canvasHeight = 64f,
		)
		val bytes = Moc3Target.bundle(RigIrMapper.toIr(puppet), ExportOptions("check")).files.single { it.name.endsWith(".moc3") }.bytes
		assertEquals(deformer, Moc3.read(bytes).deformers.single().isVisible, "the flag in the file")
		val address = ValueLayout.ADDRESS
		val int = ValueLayout.JAVA_INT
		return Arena.ofConfined().use { arena ->
			val file = arena.allocate(bytes.size.toLong(), 64L)
			MemorySegment.copy(bytes, 0, file, ValueLayout.JAVA_BYTE, 0, bytes.size)
			assertEquals(1, function("csmHasMocConsistency", int, address, int).invokeWithArguments(file, bytes.size), "accepted by the Core")
			val moc = function("csmReviveMocInPlace", address, address, int).invokeWithArguments(file, bytes.size) as MemorySegment
			val size = function("csmGetSizeofModel", int, address).invokeWithArguments(moc) as Int
			val model = function("csmInitializeModelInPlace", address, address, address, int)
				.invokeWithArguments(moc, arena.allocate(size.toLong(), 16L), size) as MemorySegment
			function("csmUpdateModel", null, address).invokeWithArguments(model)
			val count = function("csmGetDrawableCount", int, address).invokeWithArguments(model) as Int
			fun array(name: String, width: Long) = (function(name, address, address).invokeWithArguments(model) as MemorySegment).reinterpret(count * width)
			val ids = array("csmGetDrawableIds", address.byteSize())
			val flags = array("csmGetDrawableDynamicFlags", 1)
			// csmIsVisible is the first bit.
			(0 until count).associate { ids.getAtIndex(address, it.toLong()).reinterpret(64).getString(0) to (flags.get(ValueLayout.JAVA_BYTE, it.toLong()).toInt() and 1 == 1) }
		}
	}

	@Test fun previewBundles() {
		val consistency = function("csmHasMocConsistency", ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
		for (sample in listOf("tml", "ds")) {
			val preview = PSD2LivePipeline().buildPreview(Path.of("examples/$sample/psd-input/$sample.psd"))
			val bytes = preview.runtimeBundle.assets.single { it.path.endsWith(".moc3") }.bytes
			// The Core reads a moc aligned to 64 bytes.
			Arena.ofConfined().use { arena ->
				val aligned = arena.allocate(bytes.size.toLong(), 64L)
				MemorySegment.copy(bytes, 0, aligned, ValueLayout.JAVA_BYTE, 0, bytes.size)
				assertEquals(1, consistency.invokeExact(aligned, bytes.size) as Int, "$sample preview rejected by Core")
			}
			println("$sample: the Core accepts the preview moc3 (${bytes.size} bytes)")
		}
	}
}
