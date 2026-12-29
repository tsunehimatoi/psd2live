package io.github.psd2live.rig.edit

import io.github.psd2live.rig.model.*

typealias Pose = Map<ParameterId, Float>

private fun PuppetModel.staticValueOf(owner: KeyformOwner, channel: FormChannel): ChannelValue? =
	when (owner) {
		is KeyformOwner.Drawable ->
			drawables.firstOrNull { it.id == owner.id }?.let { drawable ->
				when (channel) {
					FormChannel.DRAW_ORDER -> ChannelValue.Scalar(drawable.drawOrder)
					FormChannel.OPACITY -> ChannelValue.Scalar(drawable.opacity)
					FormChannel.MULTIPLY_COLOR -> ChannelValue.Color(drawable.multiplyColor)
					FormChannel.SCREEN_COLOR -> ChannelValue.Color(drawable.screenColor)
					else -> null
				}
			}

		is KeyformOwner.Part ->
			parts.firstOrNull { it.id == owner.id }?.let { part ->
				when (channel) {
					FormChannel.DRAW_ORDER -> ChannelValue.Scalar(part.drawOrder.toFloat())
					FormChannel.OPACITY -> ChannelValue.Scalar(part.composite.opacity)
					FormChannel.MULTIPLY_COLOR -> ChannelValue.Color(part.composite.multiplyColor)
					FormChannel.SCREEN_COLOR -> ChannelValue.Color(part.composite.screenColor)
					else -> null
				}
			}

		is KeyformOwner.Deformer ->
			deformers.firstOrNull { it.id == owner.id }?.let { deformer ->
				when (deformer) {
					is Deformer.Warp ->
						when (channel) {
							FormChannel.OPACITY -> ChannelValue.Scalar(deformer.opacity)
							FormChannel.MULTIPLY_COLOR -> ChannelValue.Color(deformer.multiplyColor)
							FormChannel.SCREEN_COLOR -> ChannelValue.Color(deformer.screenColor)
							else -> null
						}

					is Deformer.Rotation ->
						when (channel) {
							FormChannel.OPACITY -> ChannelValue.Scalar(deformer.opacity)
							FormChannel.MULTIPLY_COLOR -> ChannelValue.Color(deformer.multiplyColor)
							FormChannel.SCREEN_COLOR -> ChannelValue.Color(deformer.screenColor)
							FormChannel.FLIP_X -> ChannelValue.Flag(deformer.flipX)
							FormChannel.FLIP_Y -> ChannelValue.Flag(deformer.flipY)
							else -> null
						}
				}
			}

		is KeyformOwner.Glue ->
			glues.firstOrNull { owner.matches(it) }?.let { glue ->
				if (channel == FormChannel.GLUE_INTENSITY) ChannelValue.Scalar(glue.intensity) else null
			}
	}

private fun PuppetModel.withChannelGrids(owner: KeyformOwner, channelGrids: ChannelGrids): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(drawables = drawables.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it })

		is KeyformOwner.Part ->
			copy(parts = parts.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it })
				.withDerivedRenderRoot()

		is KeyformOwner.Deformer ->
			copy(
				deformers =
					deformers.map { deformer ->
						if (deformer.id != owner.id) {
							deformer
						} else {
							when (deformer) {
								is Deformer.Warp -> deformer.copy(channelGrids = channelGrids)
								is Deformer.Rotation -> deformer.copy(channelGrids = channelGrids)
							}
						}
					},
			)

		is KeyformOwner.Glue ->
			copy(
				glues =
					glues.map { glue ->
						if (owner.matches(glue)) {
							glue.copy(channelGrids = channelGrids)
						} else {
							glue
						}
					},
			)
	}

private fun FormChannel.accepts(value: ChannelValue): Boolean = valueKind == value.valueKind

fun PuppetModel.withChannelKeyCaptured(
	target: KeyableTarget,
	parameter: Parameter,
	pose: Pose,
	value: ChannelValue,
): PuppetModel {
	if (!target.channel.accepts(value)) {
		return this
	}
	val grids = channelGridsOf(target.owner) ?: return this
	val staticValue = staticValueOf(target.owner, target.channel) ?: return this
	val defaults = parameters.associate { it.id to it.default }
	val poseValue: (ParameterId) -> Float = { id -> pose[id] ?: defaults[id] ?: 0f }

	val existing = grids[target.channel]
	val bound: KeyformGrid<ChannelValue> =
		if (existing == null || existing.axisIndexOf(parameter.id) < 0) {
			existing.withAxisSeeded(parameter, staticValue) ?: return this
		} else {
			existing
		}
	val captured = bound.withFormCaptured(poseValue, value, ChannelValueInterpolator)
	if (captured === bound) {
		return this
	}
	return withChannelGrids(target.owner, ChannelGrids(grids.gridsByChannel + (target.channel to captured)))
}

fun PuppetModel.withChannelKeyRemoved(target: KeyableTarget, parameter: Parameter, pose: Pose): PuppetModel {
	val track = channelGridsOf(target.owner)?.get(target.channel) ?: return this
	val scrubValue = pose[parameter.id] ?: parameters.firstOrNull { it.id == parameter.id }?.default ?: 0f
	val keyIndex = track.keyIndexAt(parameter.id, scrubValue)
	if (keyIndex < 0) {
		return this
	}
	return withChannelKeyRemovedAt(target, parameter, keyIndex)
}

fun PuppetModel.channelValueAt(target: KeyableTarget, pose: Pose): ChannelValue? {
	val grids = channelGridsOf(target.owner) ?: return null
	val staticValue = staticValueOf(target.owner, target.channel) ?: return null
	val poseValue: (ParameterId) -> Float = { id -> pose[id] ?: parameters.firstOrNull { it.id == id }?.default ?: 0f }
	return when (staticValue) {
		is ChannelValue.Scalar -> ChannelValue.Scalar(grids.scalarAt(target.channel, staticValue.value, poseValue))
		is ChannelValue.Color -> ChannelValue.Color(grids.colorAt(target.channel, staticValue.color, poseValue))
		is ChannelValue.Flag -> ChannelValue.Flag(grids.flagAt(target.channel, staticValue.flag, poseValue))
	}
}

fun PuppetModel.withChannelKeyMoved(
	target: KeyableTarget,
	parameter: Parameter,
	keyIndex: Int,
	toValue: Float,
): PuppetModel {
	val grids = channelGridsOf(target.owner) ?: return this
	val track = grids[target.channel] ?: return this
	val moved = track.withKeyMoved(parameter.id, keyIndex, toValue)
	if (moved === track) {
		return this
	}
	return withChannelGrids(target.owner, ChannelGrids(grids.gridsByChannel + (target.channel to moved)))
}

fun PuppetModel.withChannelKeyRemovedAt(target: KeyableTarget, parameter: Parameter, keyIndex: Int): PuppetModel {
	val grids = channelGridsOf(target.owner) ?: return this
	val track = grids[target.channel] ?: return this
	val reduced = track.withKeyRemoved(parameter.id, keyIndex, retainConstant = true) ?: return this
	if (reduced === track) {
		return this
	}
	if (reduced.axes.isEmpty()) {
		val lifted = reduced.cells.firstOrNull()?.form?.let { mapOf(target.channel to it) }.orEmpty()
		return withCollapsedChannels(
			target.owner,
			CollapsedChannels(ChannelGrids(grids.gridsByChannel - target.channel), lifted),
		)
	}
	return withChannelGrids(target.owner, ChannelGrids(grids.gridsByChannel + (target.channel to reduced)))
}

fun PuppetModel.withChannelAxesUnbound(
	owner: KeyformOwner,
	parameter: Parameter,
	channelFilter: (FormChannel) -> Boolean = { true },
): PuppetModel {
	val grids = channelGridsOf(owner) ?: return this
	val scrubbed = grids.withAxisCollapsedLifting(parameter.id, parameter.default, channelFilter)
	if (scrubbed.channelGrids === grids) {
		return this
	}
	return withCollapsedChannels(owner, scrubbed)
}

fun PuppetModel.withCollapsedChannels(owner: KeyformOwner, collapsed: CollapsedChannels): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(
				drawables =
					drawables.map { drawable ->
						if (drawable.id != owner.id) {
							drawable
						} else {
							drawable.copy(
								channelGrids = collapsed.channelGrids,
								drawOrder = collapsed.lifted.scalarOr(FormChannel.DRAW_ORDER, drawable.drawOrder),
								opacity = collapsed.lifted.scalarOr(FormChannel.OPACITY, drawable.opacity),
								multiplyColor = collapsed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, drawable.multiplyColor),
								screenColor = collapsed.lifted.colorOr(FormChannel.SCREEN_COLOR, drawable.screenColor),
							)
						}
					},
			)

		is KeyformOwner.Part -> {
			val kept = collapsed.withFractionalDrawOrderKept()
			copy(
				parts =
					parts.map { part ->
						if (part.id != owner.id) {
							part
						} else {
							part.copy(
								channelGrids = kept.channelGrids,
								drawOrder = kept.lifted.integralDrawOrderOrNull() ?: part.drawOrder,
								composite =
									part.composite.copy(
										opacity = kept.lifted.scalarOr(FormChannel.OPACITY, part.composite.opacity),
										multiplyColor = kept.lifted.colorOr(FormChannel.MULTIPLY_COLOR, part.composite.multiplyColor),
										screenColor = kept.lifted.colorOr(FormChannel.SCREEN_COLOR, part.composite.screenColor),
									),
							)
						}
					},
			).withDerivedRenderRoot()
		}

		is KeyformOwner.Deformer ->
			copy(
				deformers =
					deformers.map { deformer ->
						if (deformer.id != owner.id) {
							deformer
						} else {
							when (deformer) {
								is Deformer.Warp ->
									deformer.copy(
										channelGrids = collapsed.channelGrids,
										opacity = collapsed.lifted.scalarOr(FormChannel.OPACITY, deformer.opacity),
										multiplyColor = collapsed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, deformer.multiplyColor),
										screenColor = collapsed.lifted.colorOr(FormChannel.SCREEN_COLOR, deformer.screenColor),
									)

								is Deformer.Rotation ->
									deformer.copy(
										channelGrids = collapsed.channelGrids,
										opacity = collapsed.lifted.scalarOr(FormChannel.OPACITY, deformer.opacity),
										multiplyColor = collapsed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, deformer.multiplyColor),
										screenColor = collapsed.lifted.colorOr(FormChannel.SCREEN_COLOR, deformer.screenColor),
										flipX = collapsed.lifted.flagOr(FormChannel.FLIP_X, deformer.flipX),
										flipY = collapsed.lifted.flagOr(FormChannel.FLIP_Y, deformer.flipY),
									)
							}
						}
					},
			)

		is KeyformOwner.Glue ->
			copy(
				glues =
					glues.map { glue ->
						if (!owner.matches(glue)) {
							glue
						} else {
							glue.copy(
								channelGrids = collapsed.channelGrids,
								intensity = collapsed.lifted.scalarOr(FormChannel.GLUE_INTENSITY, glue.intensity),
							)
						}
					},
			)
	}

internal fun CollapsedChannels.withFractionalDrawOrderKept(): CollapsedChannels {
	if (!lifted.hasFractionalDrawOrder()) {
		return this
	}
	val constantTrack = KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), lifted[FormChannel.DRAW_ORDER]!!)))
	return CollapsedChannels(
		ChannelGrids(channelGrids.gridsByChannel + (FormChannel.DRAW_ORDER to constantTrack)),
		lifted,
	)
}

fun PuppetModel.isChannelKeyedOn(target: KeyableTarget, parameterId: ParameterId): Boolean {
	val track = channelGridsOf(target.owner)?.get(target.channel) ?: return false
	return track.axisIndexOf(parameterId) >= 0
}

fun PuppetModel.isGeometryKeyedOn(owner: KeyformOwner, parameterId: ParameterId): Boolean =
	(geometryGridOf(owner)?.axisIndexOf(parameterId) ?: -1) >= 0

fun PuppetModel.geometryGridOf(owner: KeyformOwner): KeyformGrid<*>? =
	when (owner) {
		is KeyformOwner.Drawable -> drawableGeometry(owner)
		is KeyformOwner.Deformer ->
			when (val deformer = deformers.firstOrNull { candidate -> candidate.id == owner.id }) {
				is Deformer.Warp -> deformer.geometryGrid
				is Deformer.Rotation -> deformer.geometryGrid
				null -> null
			}
		is KeyformOwner.Part, is KeyformOwner.Glue -> null
	}

fun PuppetModel.withGeometryKeyMoved(
	owner: KeyformOwner,
	parameter: Parameter,
	keyIndex: Int,
	toValue: Float,
): PuppetModel = rewriteGeometry(owner) { grid -> grid.withKeyMoved(parameter.id, keyIndex, toValue) }

fun PuppetModel.withGeometryKeyInserted(owner: KeyformOwner, parameter: Parameter, position: Float): PuppetModel =
	rewriteGeometry(owner) { grid, interpolator -> grid.withKeyInserted(parameter.id, position, interpolator) }

fun PuppetModel.withGeometryKeyRemoved(owner: KeyformOwner, parameter: Parameter, keyIndex: Int): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			replaceDrawableGeometry(owner) { grid: KeyformGrid<MeshDeltaForm> ->
				val next = grid.withKeyRemoved(parameter.id, keyIndex, retainConstant = true)
				if (next === grid) grid else next?.nullIfZeroConstant()
			}

		is KeyformOwner.Deformer ->
			replaceTypedDeformerGeometry(
				owner = owner,
				onWarp = { grid -> grid.withKeyRemoved(parameter.id, keyIndex, retainConstant = true) },
				onRotation = { grid -> grid.withKeyRemoved(parameter.id, keyIndex, retainConstant = true) },
			)

		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}

fun PuppetModel.withGeometryAxisUnbound(owner: KeyformOwner, parameter: Parameter): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			replaceDrawableGeometry(owner) { grid: KeyformGrid<MeshDeltaForm> ->
				val next = grid.withAxisCollapsedRetainingConstant(parameter.id, parameter.default, MeshDeltaInterpolator)
				if (next === grid) grid else next.nullIfZeroConstant()
			}

		is KeyformOwner.Deformer ->
			replaceTypedDeformerGeometry(
				owner = owner,
				onWarp = { grid -> grid.withAxisCollapsedRetainingConstant(parameter.id, parameter.default, WarpLatticeInterpolator) },
				onRotation = { grid -> grid.withAxisCollapsedRetainingConstant(parameter.id, parameter.default, RotationPivotInterpolator) },
			)

		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}

private fun PuppetModel.rewriteGeometry(
	owner: KeyformOwner,
	rewrite: (KeyformGrid<Nothing>) -> KeyformGrid<Nothing>,
): PuppetModel = rewriteGeometryNullable(owner) { grid -> rewrite(grid) }

private fun PuppetModel.rewriteGeometry(
	owner: KeyformOwner,
	rewrite: (KeyformGrid<Nothing>, FormInterpolator<Nothing>) -> KeyformGrid<Nothing>,
): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			replaceDrawableGeometry(owner) { grid -> rewrite(grid.asNothing(), MeshDeltaInterpolator.asNothing()) }

		is KeyformOwner.Deformer ->
			replaceDeformerGeometry(
				owner = owner,
				onWarp = { grid -> rewrite(grid.asNothing(), WarpLatticeInterpolator.asNothing()) },
				onRotation = { grid -> rewrite(grid.asNothing(), RotationPivotInterpolator.asNothing()) },
			)

		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}

private fun PuppetModel.rewriteGeometryNullable(
	owner: KeyformOwner,
	rewrite: (KeyformGrid<Nothing>) -> KeyformGrid<Nothing>?,
): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable -> replaceDrawableGeometry(owner) { grid -> rewrite(grid.asNothing()) }
		is KeyformOwner.Deformer ->
			replaceDeformerGeometry(
				owner = owner,
				onWarp = { grid -> rewrite(grid.asNothing()) },
				onRotation = { grid -> rewrite(grid.asNothing()) },
			)

		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}

private fun PuppetModel.drawableGeometry(owner: KeyformOwner.Drawable) =
	drawables.firstOrNull { candidate -> candidate.id == owner.id }?.geometryGrid

private fun <TForm> PuppetModel.replaceDrawableGeometry(
	owner: KeyformOwner.Drawable,
	rewrite: (KeyformGrid<TForm>) -> KeyformGrid<TForm>?,
): PuppetModel {
	@Suppress("UNCHECKED_CAST")
	val grid = (drawableGeometry(owner) as KeyformGrid<TForm>?) ?: return this
	val rewritten = rewrite(grid)
	if (rewritten === grid) {
		return this
	}
	@Suppress("UNCHECKED_CAST")
	return copy(
		drawables =
			drawables.map { candidate ->
				if (candidate.id == owner.id) {
					candidate.copy(geometryGrid = rewritten as KeyformGrid<MeshDeltaForm>?)
				} else {
					candidate
				}
			},
	)
}

private fun <TForm> PuppetModel.replaceDeformerGeometry(
	owner: KeyformOwner.Deformer,
	onWarp: (KeyformGrid<TForm>) -> KeyformGrid<TForm>?,
	onRotation: (KeyformGrid<TForm>) -> KeyformGrid<TForm>?,
): PuppetModel {
	val deformer = deformers.firstOrNull { candidate -> candidate.id == owner.id } ?: return this

	@Suppress("UNCHECKED_CAST")
	val grid =
		when (deformer) {
			is Deformer.Warp -> deformer.geometryGrid as KeyformGrid<TForm>?
			is Deformer.Rotation -> deformer.geometryGrid as KeyformGrid<TForm>?
		} ?: return this
	val rewritten =
		when (deformer) {
			is Deformer.Warp -> onWarp(grid)
			is Deformer.Rotation -> onRotation(grid)
		}
	if (rewritten === grid) {
		return this
	}
	@Suppress("UNCHECKED_CAST")
	return copy(
		deformers =
			deformers.map { candidate ->
				when {
					candidate.id != owner.id -> candidate
					candidate is Deformer.Warp ->
						candidate.copy(geometryGrid = rewritten as KeyformGrid<WarpLatticeForm>?)

					candidate is Deformer.Rotation ->
						candidate.copy(geometryGrid = rewritten as KeyformGrid<RotationPivotForm>?)

					else -> candidate
				}
			},
	)
}

private fun PuppetModel.replaceTypedDeformerGeometry(
	owner: KeyformOwner.Deformer,
	onWarp: (KeyformGrid<WarpLatticeForm>) -> KeyformGrid<WarpLatticeForm>?,
	onRotation: (KeyformGrid<RotationPivotForm>) -> KeyformGrid<RotationPivotForm>?,
): PuppetModel {
	val deformer = deformers.firstOrNull { candidate -> candidate.id == owner.id } ?: return this
	val updated: Deformer =
		when (deformer) {
			is Deformer.Warp -> {
				val grid = deformer.geometryGrid ?: return this
				val rewritten = onWarp(grid)
				if (rewritten === grid) return this
				deformer.copy(geometryGrid = rewritten)
			}

			is Deformer.Rotation -> {
				val grid = deformer.geometryGrid ?: return this
				val rewritten = onRotation(grid)
				if (rewritten === grid) return this
				deformer.copy(geometryGrid = rewritten)
			}
		}
	return copy(deformers = deformers.map { candidate -> if (candidate.id == owner.id) updated else candidate })
}

@Suppress("UNCHECKED_CAST")
private fun <TForm> KeyformGrid<TForm>.asNothing(): KeyformGrid<Nothing> = this as KeyformGrid<Nothing>

@Suppress("UNCHECKED_CAST")
private fun <TForm> FormInterpolator<TForm>.asNothing(): FormInterpolator<Nothing> = this as FormInterpolator<Nothing>
