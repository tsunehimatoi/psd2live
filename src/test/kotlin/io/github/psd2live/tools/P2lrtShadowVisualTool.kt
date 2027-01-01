/**
 * Opt-in OpenGL pixel regression suite verifying mask coverage, blending, and generated shadows for p2lrt exports.
 */
package io.github.psd2live.tools

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceShadowEdits
import io.github.psd2live.application.shadowPortrait
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.model.*
import io.github.psd2live.render.GpuTarget
import io.github.psd2live.render.NativeP2lrtRenderer
import io.github.psd2live.render.TargetQuality
import io.github.psd2live.targets.runtime.P2lrt
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.jetbrains.skia.DirectContext
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL13
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test

/**
 * OpenGL pixel regressions for the exported rig. Build the native runtime, then run
 * PSD2LIVE_TOOLS=1 ./gradlew :test --tests '*P2lrtShadowVisualTool' --rerun.
 */
class P2lrtShadowVisualTool {
    @Test
    fun maskCoverage() = withRenderer { renderer ->
        val width = 40
        val height = 24
        val alphas = listOf(0, 64, 128, 192, 255)
        val mask = image(width, height) { x -> alphas[x / 8] shl 24 }
        val second = image(width, height) { 128 shl 24 }
        val shadow = image(width, height) { 0xff000000.toInt() }
        val white = image(width, height) { 0xffffffff.toInt() }
        val geometry = MeshGeometry(
            Floats.values(0f, 0f, width.toFloat(), 0f, 0f, height.toFloat(), width.toFloat(), height.toFloat()),
            Floats.values(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), Ints.values(0, 2, 1, 1, 2, 3),
        )
        val masks = listOf("feather", "half")
        val firstMask = Mesh(masks[0], masks[0], null, geometry = geometry, offsets = null, page = 0, opacity = 0f)
        val secondMask = firstMask.copy(id = masks[1], name = masks[1], page = 1, culling = true)
        val backFace = secondMask.copy(geometry = geometry.copy(indices = Ints.values(0, 1, 2, 1, 3, 2)))
        val shadowMesh = Mesh("shadow", "shadow", null, geometry = geometry, offsets = null, page = 2)
        val backdrop = shadowMesh.copy(
            id = "white", name = "white", page = 3, drawOrder = 100f,
            geometry = geometry.copy(positions = Floats.values(0f, 12f, 40f, 12f, 0f, 24f, 40f, 24f)),
        )
        val renderedBackdrop = RenderMesh(backdrop.id)
        val renderedShadow = RenderMesh(shadowMesh.id)
        val textures = Textures(pages = List(4) { TexturePage(width, height) })
        val pages = listOf(mask, second, shadow, white)
        val base = RigIR(Canvas(width.toFloat(), height.toFloat()), emptyList(), textures = textures)
        val ungrouped = base.copy(renderRoot = base.renderRoot.copy(children = listOf(renderedBackdrop, renderedShadow)))
        for (inverted in listOf(false, true)) {
            val masked = shadowMesh.copy(maskedBy = masks, invertMask = inverted, opacity = 0.6f)
            val composite = Composite(blend = ColorBlend.MULTIPLY, maskedBy = masks, invertMask = inverted, opacity = 0.6f)
            val group = Part("shadow-group", "shadow-group", listOf(ChildRef.MeshRef(shadowMesh.id)),
                groupMode = GroupMode.ISOLATED, composite = composite)
            val inGroup = RenderGroup(group.id, group.drawOrder, listOf(renderedShadow), composite = composite)
            for ((name, rig) in listOf(
                "normal" to ungrouped.copy(meshes = listOf(firstMask, secondMask, backdrop, masked)),
                "multiply" to ungrouped.copy(meshes = listOf(firstMask, secondMask, backdrop, masked.copy(blend = ColorBlend.MULTIPLY))),
                "culled mask" to ungrouped.copy(meshes = listOf(firstMask, backFace, backdrop, masked)),
                "isolated multiply" to base.copy(parts = listOf(group),
                    rootChildren = listOf(ChildRef.MeshRef(backdrop.id), ChildRef.PartRef(group.id)),
                    meshes = listOf(firstMask, secondMask, backdrop, shadowMesh),
                    renderRoot = base.renderRoot.copy(children = listOf(renderedBackdrop, inGroup))),
            )) {
                for (samples in listOf(0, 4)) {
                    val pixels = renderer.draw(rig, pages, TargetQuality(samples = samples))
                    alphas.forEachIndexed { i, alpha ->
                        val first = alpha / 255f
                        val coverage = if (name == "culled mask") first else first + (1f - first) * (128f / 255f)
                        val expected = (0.6f * (if (inverted) 1f - coverage else coverage) * 255f).roundToInt()
                        val x = i * 8 + 4
                        val transparentAlpha = pixels.channel(x, 6, 3)
                        val whiteDarkening = 255 - pixels.channel(x, 18, 0)
                        check(abs(expected - transparentAlpha) <= 2 && abs(expected - whiteDarkening) <= 2) {
                            "$name at mask alpha $alpha (inverted=$inverted, samples=$samples): expected $expected, got alpha $transparentAlpha and darkening $whiteDarkening"
                        }
                    }
                }
            }
        }
        val halfPixelEdge = firstMask.copy(page = 3, geometry = geometry.copy(
            positions = Floats.values(20.5f, 0f, 40f, 0f, 20.5f, 24f, 40f, 24f),
        ))
        val edgeScene = base.copy(
            meshes = listOf(halfPixelEdge, shadowMesh.copy(maskedBy = listOf(halfPixelEdge.id))),
            renderRoot = base.renderRoot.copy(children = listOf(renderedShadow)),
        )
        val edge = renderer.draw(edgeScene, pages, TargetQuality(samples = 4))
        check(edge.channel(19, 12, 3) == 0 && edge.channel(21, 12, 3) == 255)
        check(edge.channel(20, 12, 3) in 126..129) { "A half-pixel mask edge lost MSAA coverage" }

        val additive = backdrop.copy(blend = ColorBlend.ADD_PREMULTIPLIED)
        val multiply = shadowMesh.copy(blend = ColorBlend.MULTIPLY, maskedBy = listOf(firstMask.id))
        val additiveScene = ungrouped.copy(meshes = listOf(firstMask, additive, multiply))
        val glow = renderer.draw(additiveScene, pages, TargetQuality(samples = 4))
        check(glow.channel(4, 18, 0) == 255 && glow.channel(4, 18, 3) == 0) {
            "A layer with zero mask coverage erased the additive color underneath"
        }
        check(glow.channel(36, 18, 0) == 0 && glow.channel(36, 18, 3) == 255)
    }

    @Test
    fun generatedShadows() = runBlocking<Unit> {
        requireTools()
        val builder = WorkspacePreviewBuilder()
        val document = shadowPortrait()
        val source = builder.build(document)
        fun operation(name: String, request: JsonObject = buildJsonObject {}) = WorkspaceDocumentOperation(name, request)
        val generated = WorkspaceShadowEdits.apply(operation("shadow_auto_generate"), document, source)
        val auto = builder.build(generated)
        val merged = builder.build(WorkspaceShadowEdits.apply(operation("shadow_world_set", buildJsonObject {
            put("composite_mode", "compat_merged")
        }), generated, auto))
        val light = WorkspaceShadowEdits.apply(operation("shadow_world_set", buildJsonObject { put("azimuth", 90) }), document, source)
        val body = source.rig.puppet.drawables.single { it.name == "Body" }.id.raw
        val forms = listOf(0.3f, 0.6f).map { opacity ->
            builder.build(WorkspaceShadowEdits.apply(operation("shadow_put", buildJsonObject {
                put("kind", "form")
                put("targets", JsonArray(listOf(JsonPrimitive(body))))
                put("proxy", "sphere")
                put("coverage", 0.5f)
                put("opacity_override", opacity)
                put("softness_override", 10)
                put("color_override", "#000000")
            }), light, source))
        }
        val out = output("p2lrt-shadows")
        for ((name, model) in listOf("source" to source, "auto" to auto, "merged" to merged, "sphere" to forms.last())) {
            val folder = out.resolve(name).apply { mkdirs() }
            for (asset in model.runtimeBundle.assets) {
                folder.resolve(asset.path).apply { parentFile.mkdirs() }.writeBytes(asset.bytes)
            }
            folder.resolve("rig.p2lrt").writeBytes(P2lrt.write(RigIrCompiler.compile(model)))
        }
        withRenderer { renderer ->
            val plain = renderer.draw(source)
            fun darkening(image: Pixels, x: Int, y: Int): Int = plain.channel(x, y, 1) - image.channel(x, y, 1)
            for (model in listOf(auto, merged)) {
                val image = renderer.draw(model)
                check(darkening(image, 77, 102) > 5 && darkening(image, 160, 98) > 5) { "Both bangs should cast shadows" }
                check(darkening(image, 120, 185) > 8) { "The neck should receive the chin shadow" }
                check(darkening(image, 120, 127) == 0) { "The clear face was darkened" }
            }
            val (faint, strong) = forms.map(renderer::draw)
            val faintBand = (51..99).map { x -> darkening(faint, x, 241) }
            val strongBand = (51..99).map { x -> darkening(strong, x, 241) }
            val peak = strongBand.max()
            check(peak > 50 && strongBand.last() == 0) { "Sphere shadow does not leave a clear side: $strongBand" }
            check(strongBand.zip(faintBand).all { (high, low) -> abs(high - 2 * low) <= 2 }) { "Sphere opacity is not proportional" }
            check(strongBand.filter { it in 5..(peak - 5) }.distinct().size >= 8) { "Sphere feather became a hard edge: $strongBand" }
        }
    }

    private fun withRenderer(block: (FrameRenderer) -> Unit) {
        requireTools()
        val runtime = checkNotNull(P2lRuntime.load()) { "Build the native runtime before running this test" }
        check(glfwInit()) { "GLFW could not initialize" }
        try {
            glfwDefaultWindowHints()
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3)
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3)
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE)
            val window = glfwCreateWindow(40, 24, "p2lrt shadow test", 0, 0)
            check(window != 0L) { "OpenGL 3.3 context unavailable" }
            try {
                glfwMakeContextCurrent(window)
                GL.createCapabilities()
                GL11.glDisable(GL11.GL_DITHER)
                GL11.glEnable(GL13.GL_MULTISAMPLE)
                DirectContext.makeGL().use { skia ->
                    runtime.createOpenGlGpu(isGles = false).use { gpu ->
                        NativeP2lrtRenderer(gpu).use { renderer ->
                            val target = GpuTarget(coreProfile = true, nativeDevice = gpu)
                            try { block(FrameRenderer(runtime, skia, renderer, target)) }
                            finally { target.dispose() }
                        }
                    }
                }
            } finally { glfwDestroyWindow(window); GL.setCapabilities(null) }
        } finally { glfwTerminate() }
    }

    private class Pixels(private val width: Int, private val rgba: ByteArray) {
        fun channel(x: Int, y: Int, channel: Int): Int = rgba[(y * width + x) * 4 + channel].toInt() and 255
    }

    private class FrameRenderer(
        private val runtime: P2lRuntime, private val skia: DirectContext,
        private val renderer: NativeP2lrtRenderer, private val target: GpuTarget,
    ) {
        fun draw(model: RigPreviewModel): Pixels = draw(RigIrCompiler.compile(model), model.atlas.pages.map { it.image })

        fun draw(ir: RigIR, pages: List<BufferedImage>, quality: TargetQuality = TargetQuality.NONE): Pixels {
            val width = ir.canvas.width.toInt()
            val height = ir.canvas.height.toInt()
            runtime.load(ir).use { rig ->
                rig.evaluate()
                renderer.setRig(rig, pages)
                checkNotNull(target.render(skia, width, height, bottomUp = false, wanted = quality) { frame ->
                    renderer.draw(rig, width, height, 1f, 0f, 0f, frame.nativeTarget)
                })
            }
            val (_, _, rgba) = checkNotNull(target.pixels())
            check(GL11.glGetError() == GL11.GL_NO_ERROR) { "OpenGL reported an error" }
            return Pixels(width, rgba)
        }
    }

    private fun image(width: Int, height: Int, argb: (Int) -> Int): BufferedImage =
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
            val row = IntArray(width, argb)
            for (y in 0 until height) setRGB(0, y, width, 1, row, 0, width)
        }
}
