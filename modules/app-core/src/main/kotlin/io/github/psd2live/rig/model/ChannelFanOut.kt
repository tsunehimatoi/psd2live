/**
 * Splits combined warp, rotation, and mesh keyform grids into separate geometry and channel tracks.
 */
package io.github.psd2live.rig.model

fun <TForm> KeyformGrid<TForm>.asChannelTrack(valueOf: (TForm) -> ChannelValue): KeyformGrid<ChannelValue> =
	KeyformGrid(axes, cells.map { cell -> KeyformCell(cell.coordinate, valueOf(cell.form)) })

fun <TForm, TGeometry> KeyformGrid<TForm>.asGeometryGrid(geometryOf: (TForm) -> TGeometry): KeyformGrid<TGeometry> =
	KeyformGrid(axes, cells.map { cell -> KeyformCell(cell.coordinate, geometryOf(cell.form)) })

fun channelGridsOf(vararg tracks: Pair<FormChannel, KeyformGrid<ChannelValue>?>): ChannelGrids {
	val present = LinkedHashMap<FormChannel, KeyformGrid<ChannelValue>>(tracks.size)
	for ((channel, grid) in tracks) {
		if (grid != null) {
			present[channel] = grid
		}
	}
	return if (present.isEmpty()) ChannelGrids.Empty else ChannelGrids(present)
}

class FannedDeformer<TGeometry>(
	val geometry: KeyformGrid<TGeometry>,
	val channels: ChannelGrids,
)

fun KeyformGrid<WarpForm>.fanOutWarp(): FannedDeformer<WarpLatticeForm> =
	FannedDeformer(
		asGeometryGrid { form -> WarpLatticeForm(form.controlPoints) },
		channelGridsOf(
			FormChannel.OPACITY to asChannelTrack { form -> ChannelValue.Scalar(form.opacity) },
			FormChannel.MULTIPLY_COLOR to asChannelTrack { form -> ChannelValue.Color(form.multiplyColor) },
			FormChannel.SCREEN_COLOR to asChannelTrack { form -> ChannelValue.Color(form.screenColor) },
		),
	)

fun KeyformGrid<RotationForm>.fanOutRotation(): FannedDeformer<RotationPivotForm> =
	FannedDeformer(
		asGeometryGrid { form -> RotationPivotForm(form.originX, form.originY, form.angle, form.scale) },
		channelGridsOf(
			FormChannel.OPACITY to asChannelTrack { form -> ChannelValue.Scalar(form.opacity) },
			FormChannel.MULTIPLY_COLOR to asChannelTrack { form -> ChannelValue.Color(form.multiplyColor) },
			FormChannel.SCREEN_COLOR to asChannelTrack { form -> ChannelValue.Color(form.screenColor) },
			FormChannel.FLIP_X to asChannelTrack { form -> ChannelValue.Flag(form.flipX) },
			FormChannel.FLIP_Y to asChannelTrack { form -> ChannelValue.Flag(form.flipY) },
		),
	)

fun KeyformGrid<MeshForm>.fanOutMesh(): FannedDeformer<MeshDeltaForm> =
	FannedDeformer(
		asGeometryGrid { form -> MeshDeltaForm(form.positionDeltas) },
		channelGridsOf(
			FormChannel.DRAW_ORDER to asChannelTrack { form -> ChannelValue.Scalar(form.drawOrder) },
			FormChannel.OPACITY to asChannelTrack { form -> ChannelValue.Scalar(form.opacity) },
			FormChannel.MULTIPLY_COLOR to asChannelTrack { form -> ChannelValue.Color(form.multiplyColor) },
			FormChannel.SCREEN_COLOR to asChannelTrack { form -> ChannelValue.Color(form.screenColor) },
		),
	)
