/** Helpers for converting depth-split front drawables into native SurfaceSlice entries. */
package io.github.psd2live.core

import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.partByDrawable
import io.github.psd2live.rig.model.withDerivedRenderRoot

/** Helpers for native [SurfaceSlice] depth splits sharing a host drawable's deformed vertex buffer. */
object DepthSplit {
	const val OP = "canvas_depth_split"
	const val WELD_PREFIX = "DepthSliceWeld:"

	fun frontLayerIds(config: PipelineConfig): Set<String> = emptySet()

	fun frontLayerIds(overlay: RigEditOverlay): Set<String> = emptySet()

	fun isFrontLayer(preview: RigPreviewModel?, layerId: String?): Boolean =
		layerId != null && preview != null &&
			preview.rig.puppet.surfaceSlices.any { preview.rig.layerIdByDrawableId[it.id.raw] == layerId }

	/** Converts a front slice drawable into a native [SurfaceSlice] sharing [host]'s deformed vertex buffer. */
	fun toSurfaceSlice(model: PuppetModel, host: Drawable, front: Drawable): SurfaceSlice {
		val frontMesh = requireNotNull(front.mesh)
		return SurfaceSlice(
			id = front.id,
			name = front.name,
			meshId = host.id,
			indices = frontMesh.indices.copyOf(),
			uvs = frontMesh.uvs.copyOf(),
			partId = model.partByDrawable()[host.id],
			blendMode = front.blendMode,
			alphaBlendMode = front.alphaBlendMode,
			maskedBy = front.maskedBy,
			invertMask = front.invertMask,
			channelGrids = ChannelGrids(front.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
			drawOrder = front.drawOrder,
			opacity = front.opacity,
			multiplyColor = front.multiplyColor,
			screenColor = front.screenColor,
			culling = front.culling,
			isVisible = front.isVisible,
			isSelectable = front.isSelectable,
			textureSourceId = front.textureSourceId,
			texturePage = front.texturePage,
			atlasTileId = front.atlasTileId,
			userData = front.userData,
		)
	}

	/**
	 * Promotes a depth-split front drawable + one-way follower [Glue] (identified by [glueId]) into a
	 * native [SurfaceSlice] sharing the rear drawable's deformed vertex buffer.
	 */
	fun promoteFollowerGlueToSurfaceSlice(model: PuppetModel, glueId: String): PuppetModel {
		val weld = model.glues.firstOrNull { it.id == glueId } ?: return model
		val back = model.drawables.firstOrNull { it.id == weld.meshA } ?: return model
		val front = model.drawables.firstOrNull { it.id == weld.meshB } ?: return model
		if (back.mesh == null || front.mesh == null) return model
		if (back.mesh.vertexCount != front.mesh.vertexCount) return model
		val slice = toSurfaceSlice(model, back, front)
		fun prune(children: List<OrgChild>): List<OrgChild> =
			children.filterNot { it is OrgChild.Drawable && it.id == front.id }
		return model.copy(
			drawables = model.drawables.filterNot { it.id == front.id },
			parts = model.parts.map { it.copy(children = prune(it.children)) },
			rootChildren = prune(model.rootChildren),
			surfaceSlices = model.surfaceSlices.filterNot { it.id == front.id } + slice,
			glues = model.glues.filterNot { it.id == glueId },
			deformPaths = model.deformPaths.filterNot { it.drawableId == front.id },
			vertexGroups = model.vertexGroups.filterNot { it.drawableId == front.id },
		).withDerivedRenderRoot()
	}

	fun alignFrontParents(model: PuppetModel, overlay: RigEditOverlay): PuppetModel {
		val welds = model.glues.mapNotNull { it.id?.takeIf { id -> id.startsWith(WELD_PREFIX) } }
		if (welds.isEmpty()) return model
		return welds.fold(model) { current, weldId -> promoteFollowerGlueToSurfaceSlice(current, weldId) }
	}
}
