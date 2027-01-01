/** Hover preview state and ArtMesh thumbnail content for hierarchy rows and relation traces. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.ui.components.ArtMeshPreview
import io.github.psd2live.ui.components.ArtMeshPreviewBackdrop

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
	ArtMeshPreview(
		model = model,
		drawableId = drawableId,
		size = side,
		backdrop = ArtMeshPreviewBackdrop.Checkerboard,
		contentPadding = 8.dp,
		shape = RoundedCornerShape(3.dp),
	)
}
