/** Imports MOC3 blend shape records into RigIR blend bindings for meshes, deformers, parts, and glues. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.flagAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.rotationFormAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.targets.cubism.moc3.PointSpace
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShape as MocBlendShape
import io.github.psd2live.targets.cubism.moc3.format.model.Rgb as MocRgb

internal fun meshBlendShapesOf(
	context: Moc3ImportContext,
	drawable: Mesh,
	space: PointSpace,
	records: List<MocBlendShape>,
): List<BlendBinding<MeshShape>> {
	val defaultValue: (String) -> Float = context::defaultValueOf
	val referenceDeltas = meshGridDefaultDeltas(drawable, defaultValue) ?: FloatArray(0)
	val referenceDrawOrder =
		drawable.channels.scalarAt(Channel.DRAW_ORDER, drawable.drawOrder, defaultValue)
	val referenceOpacity = drawable.channels.scalarAt(Channel.OPACITY, drawable.opacity, defaultValue)
	val referenceMultiply =
		drawable.channels.colorAt(Channel.MULTIPLY_COLOR, drawable.multiply, defaultValue)
	val referenceScreen =
		drawable.channels.colorAt(Channel.SCREEN_COLOR, drawable.screen, defaultValue)
	val applyBlendChannels = context.mocDocument.version >= MocVersion.V50
	return records.mapNotNull { record ->
		val payloads =
			record.keyforms.map { keyform ->
				(keyform as? BlendShapeKeyform.Mesh)?.form ?: return@mapNotNull null
			}
		if (payloads.size != record.keyPositions.size) {
			return@mapNotNull null
		}
		bindingOfRecord(context, record) { keyIndex ->
			MeshShape(
				deltas =
					Floats.wrap(
						addReference(
							referenceDeltas,
							context.convertDeltas(space, payloads[keyIndex].vertexPositions),
						),
					),
				// Pre-v5.0 Cubism runtimes ignore draw-order and opacity deltas on ArtMesh blend shapes.
				drawOrder = if (applyBlendChannels) referenceDrawOrder + payloads[keyIndex].drawOrder else referenceDrawOrder,
				opacity = if (applyBlendChannels) referenceOpacity + payloads[keyIndex].opacity else referenceOpacity,
				multiply = addColorDelta(referenceMultiply, payloads[keyIndex].multiplyColor),
				screen = addColorDelta(referenceScreen, payloads[keyIndex].screenColor),
			)
		}
	}
}

internal fun warpBlendShapesOf(
	context: Moc3ImportContext,
	warp: Deformer.Warp,
	space: PointSpace,
	records: List<MocBlendShape>,
): List<BlendBinding<LatticeShape>> {
	val defaultValue: (String) -> Float = context::defaultValueOf
	val reference = warpControlPointsAt(warp.lattice, defaultValue) ?: FloatArray(0)
	val referenceOpacity = warp.channels.scalarAt(Channel.OPACITY, warp.opacity, defaultValue)
	val referenceMultiply =
		warp.channels.colorAt(Channel.MULTIPLY_COLOR, warp.multiply, defaultValue)
	val referenceScreen = warp.channels.colorAt(Channel.SCREEN_COLOR, warp.screen, defaultValue)
	val applyBlendChannels = context.mocDocument.version >= MocVersion.V50
	return records.mapNotNull { record ->
		val payloads =
			record.keyforms.map { keyform ->
				(keyform as? BlendShapeKeyform.Warp)?.form ?: return@mapNotNull null
			}
		if (payloads.size != record.keyPositions.size) {
			return@mapNotNull null
		}
		bindingOfRecord(context, record) { keyIndex ->
			LatticeShape(
				points = Floats.wrap(addReference(reference, context.convertDeltas(space, payloads[keyIndex].controlPoints))),
				// Pre-v5.0 runtimes ignore opacity deltas on deformer blend shapes.
				opacity = if (applyBlendChannels) referenceOpacity + payloads[keyIndex].opacity else referenceOpacity,
				multiply = addColorDelta(referenceMultiply, payloads[keyIndex].multiplyColor),
				screen = addColorDelta(referenceScreen, payloads[keyIndex].screenColor),
			)
		}
	}
}

internal fun rotationBlendShapesOf(
	context: Moc3ImportContext,
	rotation: Deformer.Rotation,
	space: PointSpace,
	scaleFactor: Float,
	records: List<MocBlendShape>,
): List<BlendBinding<PivotShape>> {
	val defaultValue: (String) -> Float = context::defaultValueOf
	val reference =
		rotationFormAt(rotation.pivot, defaultValue)
			?: Pivot(0f, 0f, 0f, 1f)
	val referenceOpacity = rotation.channels.scalarAt(Channel.OPACITY, rotation.opacity, defaultValue)
	val referenceMultiply =
		rotation.channels.colorAt(Channel.MULTIPLY_COLOR, rotation.multiply, defaultValue)
	val referenceScreen =
		rotation.channels.colorAt(Channel.SCREEN_COLOR, rotation.screen, defaultValue)
	val applyBlendChannels = context.mocDocument.version >= MocVersion.V50
	return records.mapNotNull { record ->
		val payloads =
			record.keyforms.map { keyform ->
				(keyform as? BlendShapeKeyform.Rotation)?.form ?: return@mapNotNull null
			}
		if (payloads.size != record.keyPositions.size) {
			return@mapNotNull null
		}
		bindingOfRecord(context, record) { keyIndex ->
			val originDelta =
				context.convertDeltas(space, floatArrayOf(payloads[keyIndex].originX, payloads[keyIndex].originY))
			PivotShape(
				x = reference.x + originDelta[0],
				y = reference.y + originDelta[1],
				angle = reference.angle + payloads[keyIndex].angle,
				scale = reference.scale + payloads[keyIndex].scale * scaleFactor,
				flipX = rotation.channels.flagAt(Channel.FLIP_X, rotation.flipX, defaultValue),
				flipY = rotation.channels.flagAt(Channel.FLIP_Y, rotation.flipY, defaultValue),
				// Pre-v5.0 runtimes ignore opacity deltas on deformer blend shapes.
				opacity = if (applyBlendChannels) referenceOpacity + payloads[keyIndex].opacity else referenceOpacity,
				multiply = addColorDelta(referenceMultiply, payloads[keyIndex].multiplyColor),
				screen = addColorDelta(referenceScreen, payloads[keyIndex].screenColor),
			)
		}
	}
}

internal fun partBlendShapesOf(
	context: Moc3ImportContext,
	staticOrder: Float,
	channelGrids: Channels,
	records: List<MocBlendShape>,
): List<BlendBinding<PartShape>> {
	val defaultValue: (String) -> Float = context::defaultValueOf
	val referenceDrawOrder = channelGrids.scalarAt(Channel.DRAW_ORDER, staticOrder, defaultValue)
	return records.mapNotNull { record ->
		val payloads =
			record.keyforms.map { keyform ->
				(keyform as? BlendShapeKeyform.Part)?.drawOrderDelta ?: return@mapNotNull null
			}
		if (payloads.size != record.keyPositions.size) {
			return@mapNotNull null
		}
		bindingOfRecord(context, record) { keyIndex ->
			PartShape(
				drawOrder = referenceDrawOrder + payloads[keyIndex],
				opacity = 1f,
				multiply = Rgb.White,
				screen = Rgb.Black,
			)
		}
	}
}

internal fun glueBlendShapesOf(
	context: Moc3ImportContext,
	staticIntensity: Float,
	channelGrids: Channels,
	records: List<MocBlendShape>,
): List<BlendBinding<Float>> {
	if (records.isEmpty() || context.mocDocument.version < MocVersion.V50) {
		return emptyList()
	}
	val defaultValue: (String) -> Float = context::defaultValueOf
	val referenceIntensity = channelGrids.scalarAt(Channel.GLUE_INTENSITY, staticIntensity, defaultValue)
	return records.mapNotNull { record ->
		val payloads =
			record.keyforms.map { keyform ->
				(keyform as? BlendShapeKeyform.Glue)?.intensityDelta ?: return@mapNotNull null
			}
		if (payloads.size != record.keyPositions.size) {
			return@mapNotNull null
		}
		bindingOfRecord(context, record) { keyIndex ->
			referenceIntensity + payloads[keyIndex]
		}
	}
}

private fun <TForm : Any> bindingOfRecord(
	context: Moc3ImportContext,
	record: MocBlendShape,
	formAt: (keyIndex: Int) -> TForm?,
): BlendBinding<TForm> =
	BlendBinding(
		parameter = context.parameterIds.getOrElse(record.parameterIndex) { "" },
		keys = Floats.wrap(record.keyPositions.copyOf()),
		neutralIndex = record.neutralKeyIndex,
		shapes =
			record.keyPositions.indices.map { keyIndex ->
				if (keyIndex == record.neutralKeyIndex) null else formAt(keyIndex)
			},
		limits = blendLimitsOf(context, record),
	)

private fun blendLimitsOf(
	context: Moc3ImportContext,
	record: MocBlendShape,
): List<BlendLimit> =
	record.limits.map { limit ->
		BlendLimit(
			parameter = context.parameterIds.getOrElse(limit.parameterIndex) { "" },
			points =
				limit.keyPositions.indices.map { pointIndex ->
					BlendLimitPoint(limit.keyPositions[pointIndex], limit.weights[pointIndex])
				},
		)
	}

private fun addReference(
	reference: FloatArray,
	deltas: FloatArray,
): FloatArray =
	FloatArray(deltas.size) { componentIndex ->
		deltas[componentIndex] + (reference.getOrNull(componentIndex) ?: 0f)
	}

private fun addColorDelta(
	reference: Rgb,
	delta: MocRgb?,
): Rgb =
	if (delta == null) {
		reference
	} else {
		Rgb(reference.red + delta.r, reference.green + delta.g, reference.blue + delta.b)
	}
