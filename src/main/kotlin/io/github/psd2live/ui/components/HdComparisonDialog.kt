/** Modal dialog for side-by-side HD candidate comparison against the current layer at a frozen pose. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.ParameterId
import javax.imageio.ImageIO

@Composable
internal fun HdComparisonDialog(id: String, pose: Map<ParameterId, Float>, canPreview: Boolean, vm: PSD2LiveViewModel) {
    // A comparison freezes the pose on opening. Playback must not change one side of the pair.
    val colors = io.github.psd2live.ui.theme.LocalToolColors.current
    val fixedPose = remember(id) { pose.toMap() }
    var scale by remember(id) { mutableStateOf(1) }
    var origin by remember(id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var x by remember(id) { mutableStateOf("") }
    var y by remember(id) { mutableStateOf("") }
    var images by remember(id, scale, origin) { mutableStateOf(emptyList<androidx.compose.ui.graphics.ImageBitmap>()) }
    var error by remember(id, scale, origin) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, scale, origin) {
        try {
            val result = withContext(Dispatchers.Default) { vm.compareHd(id, scale, origin, fixedPose) }
            val rect = result.metadata.getValue("rect").jsonArray
            x = rect[0].jsonPrimitive.content
            y = rect[1].jsonPrimitive.content
            images = withContext(Dispatchers.Default) { result.images.map { ImageIO.read(it.inputStream()).toImageBitmapFast() } }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
    }
    ModalDialogFrame(title = tr("layers.hd.compare"), width = 740.dp, onDismiss = { vm.showHdComparison(null) },
        footer = {
            CompactButton(tr("action.cancel"), onClick = { vm.showHdComparison(null) })
            if (canPreview) CompactButton(tr("layers.hd.tryPose"), onClick = { vm.previewHd(id) }, enabled = images.size == 2)
            CompactButton(tr("layers.hd.adopt"), onClick = { vm.adoptHd(id) }, enabled = images.size == 2, isPrimary = true)
        }) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (level in listOf(1, 2, 4)) CompactButton("${level}×", onClick = { scale = level }, isPrimary = level == scale)
            Text("X", color = colors.textPrimary); CompactTextField(x, { x = it }, Modifier.width(64.dp))
            Text("Y", color = colors.textPrimary); CompactTextField(y, { y = it }, Modifier.width(64.dp))
            CompactButton(tr("layers.hd.region"), enabled = x.toIntOrNull() != null && y.toIntOrNull() != null,
                onClick = { origin = x.toInt() to y.toInt() })
        }
        if (images.isEmpty()) Text(error ?: tr("layers.hd.rendering"), color = if (error == null) colors.textMuted else colors.error)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            images.forEachIndexed { index, bitmap ->
                val label = tr(if (index == 0) "layers.hd.original" else "layers.hd.candidate")
                Column {
                    Text(label, color = colors.textPrimary)
                    Image(bitmap, label, Modifier.size(with(LocalDensity.current) { bitmap.width.toDp() }))
                }
            }
        }
    }
}
