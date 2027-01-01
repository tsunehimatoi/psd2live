/**
 * Renders the draw-order and depth-split modal dialogs in Chinese across themes and font scales for visual inspection.
 */
package io.github.psd2live.tools

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.project.WorkspaceProjectSnapshot
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.ui.components.DepthSplitDialog
import io.github.psd2live.ui.components.InlineDrawOrderInput
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.document.art.*
import java.io.File
import kotlin.test.Test

/**
 * The app's modal dialogs on the shared frame (ModalDialogFrame), in Chinese: PSD2LIVE_TOOLS=1 ./gradlew test --tests
 * '*ModalDialogTool'. [renderDialogs] writes the draw order dialog
 * in the dark theme to build/tools/modal-dialog/<dialog>.png; [depthSplit] the depth split dialog in the dark and light
 * themes and with large text to depth-split-{dark,light,large-text}.png.
 */
class ModalDialogTool {
	@Test fun renderDialogs() {
		requireTools()
		val directory = output("modal-dialog")
		keepingLanguage(AppLanguage.CHINESE) {
			renderPng(File(directory, "draw-order.png"), 200, 60) {
				InlineDrawOrderInput("layer", 500f, 480f, isOverridden = true, onApply = {}, onReset = {}, onDone = {}, onCancel = {}, autoFocus = false)
			}
		}
	}

	/** The depth split offer for a collar over a neck. */
	@Test fun depthSplit() {
		requireTools()
		val directory = output("modal-dialog")
		keepingLanguage(AppLanguage.CHINESE) {
			val bounds = LayerBounds(20, 20, 40, 40)
			fun layer(id: String, name: String, order: Int): WorkspaceSourceLayer = WorkspaceSourceLayer(
				LayerId(id), name, "", SourceLayerKind.Raster, true, order, bounds, 1f, false,
				LayerBlend.Normal, ChannelMask.ALL, LayerRaster(40, 40, ByteArray(40 * 40 * 4) { -1 }), null, null, false)
			val preview = PSD2LivePipeline().buildPreview(WorkspaceSourceArt(100, 100,
				listOf(layer("collar", "领子", 0), layer("neck", "脖子", 1)), emptyList()), PipelineConfig(atlasSize = 256))
			val ids = preview.rig.layerIdByDrawableId.entries.associate { it.value to it.key }
			val expected = WorkspaceProjectSnapshot("preview", "preview-revision", "preview-head", true,
				"preview", 100, 100, false, "ready", null, emptyList(), emptyList(), state = "preview-state")
			val offer = PSD2LiveViewModel.DepthSplitOffer(preview, ids.getValue("collar"), "preview", "preview", ids.getValue("neck"), expected)
			for ((name, colors, fontScale) in listOf(Triple("dark", ToolColors.Dark, 1f),
				Triple("light", ToolColors.Light, 1f), Triple("large-text", ToolColors.Dark, 1.35f))) {
				renderPng(File(directory, "depth-split-$name.png"), 720, 560, colors = colors, fontScale = fontScale) {
					DepthSplitDialog(offer, onConfirm = {}, onDismiss = {})
				}
			}
		}
	}
}
