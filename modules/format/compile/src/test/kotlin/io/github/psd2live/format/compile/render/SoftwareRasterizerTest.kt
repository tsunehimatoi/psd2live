/** Verifies software rasterizer texture page and binding inheritance for surface slices. */
package io.github.psd2live.format.compile.render

import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.PngEncoder
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals

class SoftwareRasterizerTest {
	private fun solidPage(argb: Int): TexturePage =
		TexturePage(2, 2, Bytes.wrap(PngEncoder.encode(2, 2, intArrayOf(argb, argb, argb, argb))))

	private fun quadPositions(): FloatArray = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f)

	private fun quadGeometry(): MeshGeometry = MeshGeometry(
		positions = Floats.values(*quadPositions()),
		uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
		indices = Ints.values(0, 1, 2, 0, 2, 3),
	)

	@Test fun surfaceSliceFallsBackToHostPageAndHostBinding() {
		val red = 0xFFFF0000.toInt()
		val green = 0xFF00FF00.toInt()
		val blue = 0xFF0000FF.toInt()
		val hostWithPage = Mesh("host_page", "HostPage", null, geometry = quadGeometry(), offsets = null, visible = false, page = 0)
		val hostWithBinding = Mesh("host_bind", "HostBind", null, geometry = quadGeometry(), offsets = null, visible = false, page = -1)
		val sliceFromHostPage = SurfaceSlice("slice_page", "SlicePage", meshId = "host_page", indices = Ints.values(0, 1, 2, 0, 2, 3), page = -1)
		val sliceFromHostBinding = SurfaceSlice("slice_bind", "SliceBind", meshId = "host_bind", indices = Ints.values(0, 1, 2, 0, 2, 3), page = -1)
		val sliceOverride = SurfaceSlice("slice_override", "SliceOverride", meshId = "host_page", indices = Ints.values(0, 1, 2, 0, 2, 3), page = 2)

		val ir = RigIR(
			canvas = Canvas(16f, 16f),
			parameters = emptyList(),
			meshes = listOf(hostWithPage, hostWithBinding),
			surfaceSlices = listOf(sliceFromHostPage, sliceFromHostBinding, sliceOverride),
			renderRoot = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh("slice_page"), RenderMesh("slice_bind"), RenderMesh("slice_override"))),
			textures = Textures(
				pages = listOf(solidPage(red), solidPage(green), solidPage(blue)),
				bindings = mapOf("host_bind" to 1),
			),
		)

		val rasterizer = SoftwareRasterizer(ir)
		val pose = PoseGeometry(
			positions = mapOf("host_page" to quadPositions(), "host_bind" to quadPositions()),
			opacity = mapOf("slice_page" to 1f, "slice_bind" to 1f, "slice_override" to 1f),
			drawOrder = mapOf("slice_page" to 500f, "slice_bind" to 500f, "slice_override" to 500f),
		)
		val frame = FrameSpec(left = 0f, top = 0f, width = 16f, height = 16f, outputWidth = 16, outputHeight = 16)

		val imgHostPage = rasterizer.render(pose, emptyMap(), frame, only = setOf("slice_page"))
		assertEquals(red, imgHostPage.argb[8 * 16 + 8], "Slice with page=-1 must inherit host.page")

		val imgHostBinding = rasterizer.render(pose, emptyMap(), frame, only = setOf("slice_bind"))
		assertEquals(green, imgHostBinding.argb[8 * 16 + 8], "Slice with page=-1 must inherit host binding")

		val imgOverride = rasterizer.render(pose, emptyMap(), frame, only = setOf("slice_override"))
		assertEquals(blue, imgOverride.argb[8 * 16 + 8], "Slice with explicit page must override host page")
	}
}
