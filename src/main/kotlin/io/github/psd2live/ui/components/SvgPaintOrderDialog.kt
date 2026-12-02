package io.github.psd2live.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.HdLayerFrame
import io.github.psd2live.application.WorkspaceMaterialPixels
import io.github.psd2live.application.WorkspaceSvgPaintOrder
import io.github.psd2live.application.WorkspaceVectorDrawing
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.DrawingKit
import io.github.psd2live.project.LayerCanvasRect
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.umamo.format.art.LayerRaster
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToInt

@Composable
internal fun SvgPaintOrderDialog(name: String, svg: String?, original: LayerRaster?, rect: LayerCanvasRect?,
                                kit: DrawingKit?, onDismiss: () -> Unit) {
    val colors = io.github.psd2live.ui.theme.LocalToolColors.current
    var rawFile by remember { mutableStateOf<String?>(null) }
    var matte by remember { mutableStateOf("") }
    var sequence by remember(svg, rawFile, matte, original, rect, kit) { mutableStateOf<WorkspaceSvgPaintOrder?>(null) }
    var size by remember { mutableStateOf(1 to 1) }
    var index by remember { mutableStateOf(0) }
    var error by remember(svg, rawFile, matte, index) { mutableStateOf<String?>(null) }
    LaunchedEffect(svg, rawFile, matte, original, rect, kit) {
        try {
            val drawing = withContext(Dispatchers.Default) {
                val raw = rawFile?.let { path ->
                    requireNotNull(original)
                    requireNotNull(rect)
                    val file = Path.of(path)
                    Files.newInputStream(file).use { stream ->
                        val bytes = stream.readNBytes(WorkspaceVectorDrawing.MAX_LENGTH + 1)
                        require(bytes.size <= WorkspaceVectorDrawing.MAX_LENGTH) { tr("svg.order.tooLarge") }
                        val frame = requireNotNull(HdLayerFrame.frame(original)) { tr("svg.order.empty") }
                        val color = if (matte.isBlank()) frame.matte else {
                            require(Regex("#[0-9a-fA-F]{6}").matches(matte)) { tr("svg.order.color") }
                            matte.substring(1).toInt(16)
                        }
                        val aligned = frame.align(bytes.decodeToString(throwOnInvalidSequence = true), color, rect)
                        require(aligned.ambiguousIds.isEmpty()) { tr("svg.order.ambiguous") }
                        aligned.svg
                    }
                } ?: svg ?: return@withContext null
                val box = rect ?: WorkspaceVectorDrawing.viewBox(raw)
                val factor = 512f / maxOf(box.width, box.height)
                WorkspaceSvgPaintOrder(raw, kit) to ((box.width*factor).roundToInt().coerceAtLeast(1) to
                    (box.height*factor).roundToInt().coerceAtLeast(1))
            }
            if (drawing != null) {
                size = drawing.second
                index = drawing.first.count
                sequence = drawing.first
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
    }
    val order = sequence
    var reference by remember(order, original) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var prefix by remember(order, index) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(order, original) {
        if (order != null) try {
            reference = withContext(Dispatchers.Default) {
                WorkspaceMaterialPixels.image(original ?: order.render(order.count, size.first, size.second)).toImageBitmapFast()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
    }
    LaunchedEffect(order, index) {
        if (order != null) try {
            prefix = withContext(Dispatchers.Default) {
                WorkspaceMaterialPixels.image(order.render(index, size.first, size.second)).toImageBitmapFast()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
    }
    ModalDialogFrame(title = tr("svg.order.title"), subtitle = name, width = 760.dp, onDismiss = onDismiss,
        footer = { CompactButton(tr("dialog.close"), onClick = onDismiss) }) {
        if (original != null && rect != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactButton(tr("svg.order.openRaw"), onClick = { NativeFilePicker.chooseModelSvg()?.let { rawFile = it } })
                if (rawFile != null) {
                    Text(tr("svg.order.matte"), color = colors.textPrimary)
                    CompactTextField(matte, { matte = it.trim() }, Modifier.width(95.dp), placeholder = "#RRGGBB")
                }
            }
            rawFile?.let { Text(Path.of(it).fileName.toString(), color = colors.textMuted) }
        }
        if (order != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactButton("−", onClick = { index-- }, enabled = index > 0)
                Text(tr("svg.order.step", index, order.count), color = colors.textPrimary)
                CompactButton("+", onClick = { index++ }, enabled = index < order.count)
            }
            if (order.count > 0) CompactSlider(index.toFloat(), { index = it.roundToInt().coerceIn(0, order.count) },
                modifier = Modifier.fillMaxWidth(), valueRange = 0f..order.count.toFloat())
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(tr(if (original == null) "svg.order.full" else "layers.hd.original") to reference,
                    tr("svg.order.prefix") to prefix).forEach { (label, image) ->
                    Column(Modifier.weight(1f)) {
                        Text(label, color = colors.textPrimary)
                        BoxWithConstraints(Modifier.fillMaxWidth().height(240.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            val aspect = size.first.toFloat() / size.second
                            val width = minOf(maxWidth, maxHeight * aspect)
                            Box(Modifier.size(width, width / aspect)) {
                                CheckerboardBackground(Modifier.matchParentSize())
                                if (image != null) Image(image, label, Modifier.fillMaxSize(),
                                    contentScale = androidx.compose.ui.layout.ContentScale.FillBounds)
                            }
                        }
                    }
                }
            }
        }
        if (error != null) Text(error!!, color = colors.error)
        else if (order == null) Text(tr(if (svg == null && rawFile == null) "svg.order.hint" else "layers.hd.rendering"), color = colors.textMuted)
    }
}
