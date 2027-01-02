/**
 * Checks that the runtime's renderers and the reference rasterizer clip by the same masks when some are out of effect.
 */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.PngEncoder
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.compile.render.IrColors
import io.github.psd2live.format.compile.render.SoftwareRasterizer
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.NativeGeometryEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

/** A body over the whole canvas masked by a hidden mesh on its left half, posed below every key of parameter T. */
class MaskEffectParityTest {
	private val side = 16

	private class Case(
		val name: String, val covers: Boolean, val mask: Mesh.() -> Mesh = { this }, val part: Part.() -> Part = { this },
		val deformers: List<Deformer> = emptyList(), val bones: List<Bone> = emptyList(),
	)

	private fun <F> aboveDefault(form: F): KeyGrid<F> =
		KeyGrid(listOf(KeyAxis("T", Floats.values(0.5f, 1f))), listOf(KeyCell(Ints.values(0), form), KeyCell(Ints.values(1), form)))

	private val cases = listOf(
		Case("hidden", true),
		Case("transparent", true, mask = { copy(opacity = 0f) }),
		Case("in a hidden part", true, part = { copy(visible = false) }),
		Case("outside its keys", false, mask = { copy(offsets = aboveDefault(MeshOffsets(Floats.values(*FloatArray(8))))) }),
		Case("outside its deformer's keys", false, mask = { copy(parent = "D") },
			deformers = listOf(Deformer.Rotation("D", "D", null, null, 0f, aboveDefault(Pivot(0f, 0f, 0f, 1f))))),
		Case("outside its part's keys", false, part = { copy(channels = mapOf(Channel.OPACITY to aboveDefault(ChannelValue.Scalar(1f)))) }),
		Case("under a disabled bone", false, mask = { copy(parent = "B") }, bones = listOf(Bone("B", "B", length = 4f, enabled = false))),
	)

	private fun quad(x1: Float) = MeshGeometry(Floats.values(0f, 0f, x1, 0f, x1, 16f, 0f, 16f),
		Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), Ints.values(0, 1, 2, 0, 2, 3))

	private fun rig(case: Case, inverted: Boolean): RigIR {
		val mask = Mesh("mask", "mask", null, geometry = quad(8f), offsets = null, page = 0, visible = false)
		val body = Mesh("body", "body", null, geometry = quad(16f), offsets = null, page = 0, maskedBy = listOf("mask"), invertMask = inverted)
		val holder = Part("holder", "holder", listOf(ChildRef.MeshRef("mask")))
		return RigIR(
			canvas = Canvas(side.toFloat(), side.toFloat()), parameters = listOf(Parameter("T", "T", 0f, 1f, 0f)),
			deformers = case.deformers, bones = case.bones, parts = listOf(case.part(holder)), meshes = listOf(case.mask(mask), body),
			textures = Textures(pages = listOf(TexturePage(2, 2, Bytes.wrap(PngEncoder.encode(2, 2, IntArray(4) { -1 }))))),
		).withDerivedRenderRoot()
	}

	/** Whether the body shows at a pixel over the mask and at one beside it. */
	private fun shown(alpha: (Int) -> Int): Pair<Boolean, Boolean> = (alpha(8 * side + 4) > 200) to (alpha(8 * side + 12) > 200)

	private fun forEachRig(check: (String, RigIR, Pair<Boolean, Boolean>) -> Unit) {
		for (case in cases) for (inverted in listOf(false, true)) {
			check("mask ${case.name}, inverted: $inverted", rig(case, inverted), if (inverted) !case.covers to true else case.covers to false)
		}
	}

	private fun reference(ir: RigIR, pose: PoseGeometry): Pair<Boolean, Boolean> {
		val colors = IrColors(ir)
		val frame = FrameSpec(0f, 0f, side.toFloat(), side.toFloat(), side, side)
		val argb = SoftwareRasterizer(ir).render(pose, colors.at(emptyMap()), frame, parts = colors.parts(emptyMap())).argb
		return shown { argb[it] ushr 24 }
	}

	@Test fun referenceRasterizerClipsByTheMasksInEffect() = forEachRig { what, ir, expected ->
		assertEquals(expected, reference(ir, IrDeformationEvaluator.open(ir).use { it.evaluate(emptyMap()) }), what)
	}

	@Test fun runtimeRenderersClipAsTheReferenceDoes() {
		val runtime = P2lRuntime.load(nativeRuntimeLibrary())
		if (runtime == null) {
			check(System.getenv("PSD2LIVE_NATIVE_REQUIRED") != "1") { "Native p2l_runtime is required" }
			assumeTrue(false, "Native p2l_runtime unavailable")
		}
		checkNotNull(runtime).createSoftwareGpu().use { gpu ->
			val page = gpu.uploadTexture(ByteArray(2 * 2 * 4) { -1 }, 2, 2, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT, mipmaps = false, filtering = P2lRuntime.GPU_FILTER_BILINEAR)
			gpu.createTarget().use { target ->
				checkNotNull(target.ensure(side, side, samples = 0, scale = 1))
				forEachRig { what, ir, expected ->
					runtime.load(P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))).use { rig ->
						rig.evaluate()
						val cpu = ByteArray(side * side * 4)
						check(rig.render(cpu, side, side, transform = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f), straight = false))
						assertEquals(expected, shown { cpu[it * 4 + 3].toInt() and 0xff }, "p2l_render, $what")
						check(gpu.drawRig(target, rig, intArrayOf(page), side, side, 1f, 0f, 0f))
						val drawn = checkNotNull(target.readPixels(side, side))
						assertEquals(expected, shown { drawn[it * 4 + 3].toInt() and 0xff }, "p2l_gpu_draw_rig, $what")
					}
					val posed = NativeGeometryEvaluator(runtime).open(ir).use { it.evaluate(emptyMap()) }
					assertEquals(expected, reference(ir, posed), "reference with the runtime's pose, $what")
				}
			}
		}
	}
}
