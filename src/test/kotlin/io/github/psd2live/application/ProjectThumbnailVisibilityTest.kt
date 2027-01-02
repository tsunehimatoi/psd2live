/** Verifies that the thumbnail a project is saved with shows what the project shows, without the layers its file hides. */
package io.github.psd2live.application

import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectThumbnail
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ProjectThumbnailVisibilityTest {
	@TempDir lateinit var temp: Path

	@Test
	fun theThumbnailLeavesOutALayerThePsdHides() = runBlocking {
		val psd = Characters.headPsd(temp)
		val art = PsdReader.read(Files.readAllBytes(psd))
		val hidden = art.layers.last().id
		Files.write(psd, PsdWriter.write(art.widthPx, art.heightPx, art.layers.map { layer ->
			if (layer.id != hidden) layer else (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(visible = false)
		}, art.groups))
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				onEdt { vm.attachWorkspace(workspace) }
				workspace.importPsd(psd.toString(), true)
				val all = vm.state.value.previewModel!!.rig.layerIdByDrawableId.values.toSet()
				val shown = vm.state.value.effectiveVisibleLayerIds.intersect(all)
				assertEquals(all - hidden.raw, shown, "what the canvas shows")
				val withoutIt = workspace.rendered(shown)
				assertFalse(withoutIt.contentEquals(workspace.rendered(all)), "the hidden layer makes no difference here")
				val saved = temp.resolve("saved.psd2live")
				workspace.save(saved)
				val thumbnail = ZipFile(saved.toFile()).use { zip -> zip.getInputStream(zip.getEntry(ProjectThumbnail.ENTRY)).use(ImageIO::read) }
				assertContentEquals(withoutIt, thumbnail.pixels())
			}
		}
	}

	/** The whole canvas as a thumbnail shows it, with the layers [ids]. */
	private suspend fun DesktopWorkspace.rendered(ids: Set<String>): IntArray = WorkspaceOperations(host).use { operations ->
		val canvas = host.snapshot()
		val image = operations.registry.invoke("view_render_model", buildJsonObject {
			putJsonObject("viewport") { put("mode", "canvas_rect"); put("left", 0); put("top", 0); put("width", canvas.canvasWidth); put("height", canvas.canvasHeight) }
			putJsonArray("include_layer_ids") { ids.forEach { add(it) } }
			put("target_long_edge", ProjectThumbnail.LONG_EDGE); put("background", "transparent")
		}, WorkspaceOperationContext(MutationAuthor.AGENT)).images.single()
		ImageIO.read(image.inputStream()).pixels()
	}

	private fun BufferedImage.pixels(): IntArray = getRGB(0, 0, width, height, null, 0, width)
}
