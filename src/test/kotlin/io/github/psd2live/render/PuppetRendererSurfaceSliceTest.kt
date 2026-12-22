package io.github.psd2live.render

import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.render.device.*
import io.github.psd2live.rig.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PuppetRendererSurfaceSliceTest {

	private class FakeTexture(val tag: String) : GpuTexture
	private class FakeMesh(val spec: MeshSpec) : GpuMesh
	private class FakePipeline(val spec: RenderPipelineSpec) : RenderPipeline
	private class FakeTarget(override val sampledTexture: GpuTexture? = null) : RenderTarget

	private data class RecordedMeshDraw(val mesh: FakeMesh, val atlas: GpuTexture?)

	private class RecordingRenderDevice : RenderDevice {
		private var nextTexId = 0
		val createdAtlasTextures = ArrayList<FakeTexture>()
		val destroyedTextures = HashSet<GpuTexture>()
		val drawnMeshes = ArrayList<RecordedMeshDraw>()

		override fun createTexture(
			width: Int,
			height: Int,
			format: TextureFormat,
			filter: TextureFilter,
			pixels: ByteArray?,
			wrap: TextureWrap,
		): GpuTexture {
			val tex = FakeTexture("tex_${nextTexId++}")
			if (format == TextureFormat.Rgba8 && pixels != null) createdAtlasTextures += tex
			return tex
		}

		override fun createFloatTexture(width: Int, height: Int, filter: TextureFilter, texels: FloatArray): GpuTexture =
			FakeTexture("float_${nextTexId++}")

		override fun updateFloatTexture(texture: GpuTexture, width: Int, height: Int, texels: FloatArray) = Unit
		override fun createMesh(spec: MeshSpec): GpuMesh = FakeMesh(spec)
		override fun updateMeshPositions(mesh: GpuMesh, restPositions: FloatArray) = Unit
		override fun updateMeshUvs(mesh: GpuMesh, uvs: FloatArray) = Unit
		override fun createRenderTarget(spec: RenderTargetSpec): RenderTarget = FakeTarget(FakeTexture("rt_${nextTexId++}"))
		override fun createRenderPipeline(spec: RenderPipelineSpec): RenderPipeline = FakePipeline(spec)
		override fun destroyTexture(texture: GpuTexture) { destroyedTextures += texture }
		override fun destroyMesh(mesh: GpuMesh) = Unit
		override fun destroyRenderTarget(target: RenderTarget) = Unit

		override fun beginFrame(): FrameEncoder = object : FrameEncoder {
			override fun beginRenderPass(spec: RenderPassSpec): RenderPassEncoder = object : RenderPassEncoder {
				override fun setPipeline(pipeline: RenderPipeline) = Unit
				override fun setCamera(worldToNdc: WorldToNdc, screenTexWidth: Int, screenTexHeight: Int) = Unit
				override fun drawPuppetMesh(mesh: GpuMesh, deform: DeformUniforms, fragment: FragmentUniforms, textures: DrawTextures) {
					drawnMeshes += RecordedMeshDraw(mesh as FakeMesh, textures.atlas)
				}
				override fun drawAtlasPage(atlas: GpuTexture, pageWidth: Float, pageHeight: Float, fragment: FragmentUniforms) = Unit
				override fun drawGrid(uniforms: GridUniforms) = Unit
				override fun drawComposite(composite: CompositeUniforms, textures: DrawTextures) = Unit
				override fun drawAxisLine(uniforms: AxisLineUniforms) = Unit
				override fun end() = Unit
			}
			override fun endFrame() = Unit
		}

		override fun resolve(source: RenderTarget, destination: RenderTarget, region: ScissorRect?) = Unit
		override fun resolveUsed(
			source: RenderTarget,
			sourceUsedWidth: Int,
			sourceUsedHeight: Int,
			destination: RenderTarget,
			destinationUsedWidth: Int,
			destinationUsedHeight: Int,
			region: ScissorRect?,
		) = Unit
		override fun beginReadback(target: RenderTarget): ReadbackTicket = error("unused")
		override fun beginReadback(target: RenderTarget, usedWidth: Int, usedHeight: Int): ReadbackTicket = error("unused")
		override fun pollReadback(ticket: ReadbackTicket): RasterImage? = null
		override fun cancelReadback(ticket: ReadbackTicket) = Unit
		override fun readPixels(target: RenderTarget): RasterImage = error("unused")
		override fun readPixels(target: RenderTarget, usedWidth: Int, usedHeight: Int): RasterImage = error("unused")
		override fun describeBackend(): String = "recording-fake"
	}

	private fun dummyAtlasPage(): DecodedImage = DecodedImage(ByteArray(4 * 4 * 4) { 255.toByte() }, 4, 4)

	private fun flatModelWithSlice(): PuppetModel {
		val hostId = DrawableId("HostMesh")
		val sliceId = DrawableId("FrontSlice")
		val host = Drawable(
			id = hostId,
			name = "Host",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			),
			geometryGrid = null,
			drawOrder = 400f,
			texturePage = 0,
		)
		val slice = SurfaceSlice(
			id = sliceId,
			name = "Front Slice",
			meshId = hostId,
			indices = intArrayOf(0, 1, 2),
			drawOrder = 600f,
			texturePage = -1,
		)
		// Deliberately flat model (empty renderRoot.children) so baseOrder governs rendering.
		return PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(host),
			surfaceSlices = listOf(slice),
			rootChildren = listOf(OrgChild.Drawable(hostId), OrgChild.Drawable(sliceId)),
			rootPartId = null,
			renderRoot = RenderGroup(partId = null, drawOrder = DEFAULT_DRAW_ORDER, children = emptyList()),
			canvasWidth = 200f,
			canvasHeight = 200f,
		)
	}

	@Test
	fun initialBaseOrderIncludesSurfaceSlicesBeforeFirstUpdateModel() {
		val model = flatModelWithSlice()
		val textures = PuppetTextures(
			atlases = listOf(dummyAtlasPage()),
			atlasIndexByDrawableId = mapOf("HostMesh" to 0),
			premultipliedAlpha = false,
		)
		val device = RecordingRenderDevice()
		val renderer = PuppetRenderer(model, textures, device)
		renderer.initGl()
		renderer.setPose(emptyMap())

		assertEquals(
			listOf(DrawableId("HostMesh"), DrawableId("FrontSlice")),
			renderer.drawnOrder(),
			"Flat model must include surface slices in initial baseOrder before updateModel",
		)

		renderer.render(FakeTarget(), 200, 200)
		assertEquals(2, device.drawnMeshes.size, "Both host and surface slice must render")
		assertEquals(6, device.drawnMeshes[0].mesh.spec.indices.size)
		assertEquals(3, device.drawnMeshes[1].mesh.spec.indices.size)
		assertSame(device.createdAtlasTextures[0], device.drawnMeshes[1].atlas)
	}

	@Test
	fun setAtlasPagesRebindsSurfaceSlicesViaHostFallback() {
		val model = flatModelWithSlice()
		val initialTextures = PuppetTextures(
			atlases = listOf(dummyAtlasPage()),
			atlasIndexByDrawableId = mapOf("HostMesh" to 0),
			premultipliedAlpha = false,
		)
		val device = RecordingRenderDevice()
		val renderer = PuppetRenderer(model, initialTextures, device)
		renderer.initGl()
		renderer.setPose(emptyMap())

		val oldPage0 = device.createdAtlasTextures[0]
		// Repack moves HostMesh to page 1; FrontSlice has no explicit key in atlasIndexByDrawableId.
		val repackedTextures = PuppetTextures(
			atlases = listOf(dummyAtlasPage(), dummyAtlasPage()),
			atlasIndexByDrawableId = mapOf("HostMesh" to 1),
			premultipliedAlpha = false,
		)
		renderer.setAtlasPages(repackedTextures)
		assertTrue(oldPage0 in device.destroyedTextures)
		val newPage1 = device.createdAtlasTextures[2]

		device.drawnMeshes.clear()
		renderer.render(FakeTarget(), 200, 200)
		assertEquals(2, device.drawnMeshes.size)
		val sliceAtlas = device.drawnMeshes[1].atlas
		assertNotNull(sliceAtlas, "SurfaceSlice must not lose its atlasTexture after setAtlasPages repack")
		assertSame(newPage1, sliceAtlas, "SurfaceSlice must rebind to host drawable's new repacked atlas page")
	}
}
