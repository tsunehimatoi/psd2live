/**
 * Sealed hierarchy for warp and rotation deformers with shared render channel accessors.
 */
package io.github.psd2live.rig.model

import io.github.psd2live.document.scene.SceneBezierControls

sealed interface Deformer {
	val id: DeformerId
	val name: String
	val parent: DeformerId?
	val partId: PartId?
	val channelGrids: ChannelGrids
	val isSelectable: Boolean
	val isVisible: Boolean
	val isEnabled: Boolean

	data class Warp(
		override val id: DeformerId,
		override val name: String,
		override val parent: DeformerId?,
		override val partId: PartId?,
		val rows: Int,
		val columns: Int,
		val isQuadTransform: Boolean,
		val geometryGrid: KeyformGrid<WarpLatticeForm>?,
		override val channelGrids: ChannelGrids = ChannelGrids.Empty,
		val opacity: Float = 1f,
		val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
		val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
		override val isSelectable: Boolean = true,
		override val isVisible: Boolean = true,
		override val isEnabled: Boolean = true,
		val blendShapes: List<BlendShapeBinding<WarpForm>> = emptyList(),
		val bezierRows: Int = 2,
		val bezierColumns: Int = 2,
		val bezierControlsByKey: Map<String, SceneBezierControls> = emptyMap(),
	) : Deformer

	data class Rotation(
		override val id: DeformerId,
		override val name: String,
		override val parent: DeformerId?,
		override val partId: PartId?,
		val baseAngle: Float,
		val geometryGrid: KeyformGrid<RotationPivotForm>?,
		override val channelGrids: ChannelGrids = ChannelGrids.Empty,
		val opacity: Float = 1f,
		val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
		val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
		val flipX: Boolean = false,
		val flipY: Boolean = false,
		override val isSelectable: Boolean = true,
		override val isVisible: Boolean = true,
		override val isEnabled: Boolean = true,
		val blendShapes: List<BlendShapeBinding<RotationForm>> = emptyList(),
		val handleLength: Float? = null,
	) : Deformer
}

val Deformer.opacity: Float
	get() = when (this) {
		is Deformer.Warp -> opacity
		is Deformer.Rotation -> opacity
	}

val Deformer.multiplyColor: ColorRgb
	get() = when (this) {
		is Deformer.Warp -> multiplyColor
		is Deformer.Rotation -> multiplyColor
	}

val Deformer.screenColor: ColorRgb
	get() = when (this) {
		is Deformer.Warp -> screenColor
		is Deformer.Rotation -> screenColor
	}
