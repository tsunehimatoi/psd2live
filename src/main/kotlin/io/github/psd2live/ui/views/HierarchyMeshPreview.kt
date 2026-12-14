package io.github.psd2live.ui.views

import io.github.psd2live.ui.utils.toImageBitmapFast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.rig.model.Drawable

// Only hierarchy rows and relation traces publish here; hovering the main canvas must not open this preview.
internal sealed class HierarchyHoverPreview {
    abstract val centerYInRoot: Float

    data class Mesh(val drawableId: String, override val centerYInRoot: Float) : HierarchyHoverPreview()
    data class Relation(
        val hover: GutterHoverPreview,
        val relations: HierarchyRelationIndex,
        override val centerYInRoot: Float,
    ) : HierarchyHoverPreview()
}

internal val LocalHierarchyHoverPreview = staticCompositionLocalOf<MutableState<HierarchyHoverPreview?>?> { null }

/** Pure thumbnail content for an ArtMesh hover preview, meant to be hosted inside [io.github.psd2live.ui.components.PanelHoverCallout]. */
@Composable
internal fun HierarchyMeshPreviewContent(
    model: RigPreviewModel,
    drawableId: String,
    side: Dp = 180.dp,
) {
    val drawable = model.rig.puppet.drawables.firstOrNull { it.id.raw == drawableId } ?: return
    val source = rememberMeshThumbnail(model, drawable) ?: return
    val colors = LocalToolColors.current
    Canvas(Modifier.size(side)) {
        drawRect(colors.checkerDark)
        val scale = (size.minDimension - 16.dp.toPx()).coerceAtLeast(1f) / maxOf(source.width, source.height)
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        drawImage(
            source,
            dstOffset = IntOffset(((size.width - width) / 2f).roundToInt(), ((size.height - height) / 2f).roundToInt()),
            dstSize = IntSize(width, height),
        )
    }
}

/** The atlas region a drawable's mesh samples, or null when it has no textured mesh. */
@Composable
internal fun rememberMeshThumbnail(model: RigPreviewModel, drawable: Drawable): ImageBitmap? {
    val mesh = drawable.mesh ?: return null
    val layerId = model.rig.layerIdByDrawableId[drawable.id.raw]
    val packed = model.atlas.placementByLayerId[layerId]
    // A turned tile's upright rectangle is not what it covers; its texture coordinates' box is.
    val placement = packed?.takeIf { it.rotation == 0f }
    val pageIndex = packed?.page ?: model.rig.pageByDrawableId[drawable.id.raw] ?: drawable.texturePage
    val page = model.atlas.pages.getOrNull(pageIndex) ?: return null
    // Imported models may have UVs but no source-layer atlas placement.
    return remember(page, placement, mesh) {
        if (mesh.uvs.isEmpty()) return@remember null
        val left = (placement?.x ?: floor(mesh.uvs.filterIndexed { i, _ -> i % 2 == 0 }.min() * page.image.width).toInt()).coerceIn(0, page.image.width)
        val top = (placement?.y ?: floor(mesh.uvs.filterIndexed { i, _ -> i % 2 == 1 }.min() * page.image.height).toInt()).coerceIn(0, page.image.height)
        val right = (placement?.let { it.x + it.width } ?: ceil(mesh.uvs.filterIndexed { i, _ -> i % 2 == 0 }.max() * page.image.width).toInt()).coerceIn(left, page.image.width)
        val bottom = (placement?.let { it.y + it.height } ?: ceil(mesh.uvs.filterIndexed { i, _ -> i % 2 == 1 }.max() * page.image.height).toInt()).coerceIn(top, page.image.height)
        if (right == left || bottom == top) null
        else page.image.getSubimage(left, top, right - left, bottom - top).toImageBitmapFast()
    }
}
