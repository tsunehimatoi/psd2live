package io.github.psd2live.ui.views

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.ui.components.SvgPaintOrderDialog
import io.github.psd2live.ui.components.SvgSplitDialog
import io.github.psd2live.ui.theme.CompactToolTheme
import kotlinx.coroutines.*
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
@org.junit.jupiter.api.Tag("integration")
class SvgCraftDialogsTest {
    private val svg = """<svg viewBox="0 0 20 20"><g id="Base"><rect width="16" height="14"/></g>
        <g id="Ink"><circle cx="12" cy="9" r="4" fill="red"/></g></svg>"""

    private suspend fun screen(content: @Composable () -> Unit, check: suspend (ImageComposeScene) -> Unit) =
        withContext(Dispatchers.Main) {
            val scene = ImageComposeScene(900, 840, density = Density(1f), coroutineContext = currentCoroutineContext()) {
                CompactToolTheme { content() }
            }
            try {
                frame(scene)
                check(scene)
            } finally { scene.close() }
        }

    private suspend fun frame(scene: ImageComposeScene) {
        yield()
        scene.render(System.nanoTime()).close()
    }

    private fun evidence(scene: ImageComposeScene, name: String) {
        val folder = System.getenv("PSD2LIVE_PAINT_ORDER_EVIDENCE")?.let(java.nio.file.Path::of) ?: return
        java.nio.file.Files.createDirectories(folder)
        scene.render(System.nanoTime()).use { image ->
            image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.use { data ->
                java.nio.file.Files.write(folder.resolve("$name.png"), data.bytes)
            }
        }
    }

    private fun label(scene: ImageComposeScene, text: String): SemanticsNode? {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return scene.semanticsOwners.firstNotNullOfOrNull { find(it.unmergedRootSemanticsNode) }
    }

    private suspend fun click(scene: ImageComposeScene, text: String) {
        val point = assertNotNull(label(scene, text), text).boundsInRoot.center
        scene.sendPointerEvent(PointerEventType.Press, point, buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary)
        scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        frame(scene)
    }

    @Test fun hierarchyMenuOpensPaintOrderOnTheClickedPsdLayer(@org.junit.jupiter.api.io.TempDir tmp: java.nio.file.Path) = runBlocking {
        io.github.psd2live.ui.state.PSD2LiveViewModel().use { vm ->
            io.github.psd2live.ui.state.DesktopWorkspace(vm, tmp.resolve("store")).use { workspace ->
                vm.attachWorkspace(workspace)
                val psd = io.github.psd2live.scenario.Characters.headPsd(tmp)
                workspace.importPsd(psd.toAbsolutePath().toString(), true)
                val state = vm.state.value
                val rig = assertNotNull(state.previewModel).rig
                val mesh = rig.puppet.drawables.first { rig.layerOf(it.id.raw) != null && it.id.raw !in rig.copiedDrawableIds }
                val id = assertNotNull(rig.layerOf(mesh.id.raw))
                val revision = vm.currentWorkspaceState()
                screen({ ArtMeshMenu(mesh,id,null,state,vm,close = {}) }) { scene ->
                    assertNotNull(label(scene,tr("layers.hd.upgrade")))
                    assertNotNull(label(scene,tr("svg.order.title")))
                    click(scene,tr("svg.order.title"))
                    assertEquals(id,vm.state.value.svgOrderRequest?.layerId)
                    assertEquals(revision,vm.currentWorkspaceState())
                }
            }
        }
    }

    @Test fun groupExtractionRequiresAnExplicitSelectionAndConfirmation() = runBlocking {
        val requests = mutableListOf<Pair<List<String>, Boolean>>()
        screen({ SvgSplitDialog("Author SVG", svg, 2f, onDismiss = {},
            onConfirm = { groups, _, place -> requests += groups.map { it.name } to place }) }) { scene ->
            click(scene, tr("svg.split.confirm"))
            assertTrue(requests.isEmpty())
            click(scene, "Ink")
            click(scene, tr("svg.split.confirm"))
            assertTrue(requests.isEmpty())
            click(scene, tr("svg.split.artistConfirmed"))
            evidence(scene,"split-dialog-test")
            click(scene, tr("svg.split.confirm"))
            assertEquals(listOf(listOf("Ink") to false), requests)
        }
    }

    @Test fun readOnlyOrderShowsSourceAndChangesOnlyThePrefix() = runBlocking {
        val original = io.github.psd2live.application.WorkspaceVectorDrawing.render(svg, null, 20, 20)
        val saved = original.rgba.copyOf()
        screen({ SvgPaintOrderDialog("Original", svg, original, LayerCanvasRect(0f,0f,20f,20f), null) {} }) { scene ->
            withTimeout(10000) {
                while (label(scene,tr("svg.order.step",2,2)) == null) {
                    delay(20)
                    frame(scene)
                }
            }
            assertNotNull(label(scene,tr("layers.hd.original")))
            click(scene,"−")
            assertNotNull(label(scene,tr("svg.order.step",1,2)))
            frame(scene)
            evidence(scene,"order-dialog-test")
            click(scene,"−")
            assertNotNull(label(scene,tr("svg.order.step",0,2)))
            assertContentEquals(saved,original.rgba)
        }
    }
}
