/**
 * Lowers IR blend shapes for drawables, warp/rotation deformers, parts, and glues
 * into MOC3 BlendShape records relative to the default pose.
 */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.format.eval.OffsetSum
import io.github.psd2live.format.eval.cellsByLinearIndex
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.gridCorners
import io.github.psd2live.format.eval.rotationFormAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.MocCanvasMapping
import io.github.psd2live.targets.cubism.moc3.PointSpace
import io.github.psd2live.targets.cubism.moc3.convertDeltasToMoc
import io.github.psd2live.targets.cubism.moc3.format.model.ArtMeshKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShape
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeLimit
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget
import io.github.psd2live.targets.cubism.moc3.format.model.RotationKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.WarpKeyform
import io.github.psd2live.targets.cubism.moc3.format.model.Rgb as MocRgb

internal fun lowerBlendShapes(
	drawables: List<Mesh>,
	deformers: List<Deformer>,
	parts: List<Part>,
	parameters: List<Parameter>,
	plan: Moc3IndexPlan,
	canvas: MocCanvasMapping,
	spaceOfParent: (String?) -> PointSpace,
	scaleFactorOf: (Deformer.Rotation) -> Float,
	colorsEnabled: Boolean,
	noticeSink: Moc3ExportNotices,
	glues: List<CubismSeamRecord> = emptyList(),
	glueBlendShapesEnabled: Boolean = false,
): List<BlendShape> {
	val defaultByParameter = parameters.associate { parameter -> parameter.id to parameter.default }
	val defaultValue: (String) -> Float = { id -> defaultByParameter[id] ?: 0f }
	val records = ArrayList<BlendShape>()

	fun colorDelta(form: Rgb, reference: Rgb): MocRgb? =
		if (colorsEnabled) {
			MocRgb(form.red - reference.red, form.green - reference.green, form.blue - reference.blue)
		} else {
			null
		}

	fun <TForm : Any> addRecord(
		target: BlendShapeTarget,
		localIndex: Int,
		subject: String,
		binding: BlendBinding<TForm>,
		payloadOf: (TForm?) -> BlendShapeKeyform,
	) {
		val parameterIndex = plan.parameterIndex(binding.parameter)
		if (parameterIndex < 0) {
			return
		}
		if (!parameters[parameterIndex].blend) {
			val category =
				when (target) {
					BlendShapeTarget.ART_MESH -> ExportEntityCategory.Drawable
					BlendShapeTarget.WARP, BlendShapeTarget.ROTATION -> ExportEntityCategory.Deformer
					BlendShapeTarget.PART -> ExportEntityCategory.Part
					BlendShapeTarget.GLUE -> ExportEntityCategory.Glue
				}
			noticeSink.unsupported(category, subject, ExportNoticeReason.BlendShapeOnNormalParameter(binding.parameter))
		}
		records.add(
			BlendShape(
				target = target,
				targetIndex = localIndex,
				parameterIndex = parameterIndex,
				keyPositions = binding.keys.toArray(),
				neutralKeyIndex = binding.neutralIndex,
				recordBase = 0,
				limits =
					binding.limits.mapNotNull { limit ->
						val limitParameter = plan.parameterIndex(limit.parameter)
						if (limitParameter < 0) {
							return@mapNotNull null
						}
						BlendShapeLimit(
							parameterIndex = limitParameter,
							keyPositions = limit.points.map { point -> point.value }.toFloatArray(),
							weights = limit.points.map { point -> point.weight }.toFloatArray(),
						)
					},
				keyforms = binding.shapes.map(payloadOf),
			),
		)
	}

	// ---- drawables ----
	for (drawable in drawables) {
		if (drawable.shapes.isEmpty()) {
			continue
		}
		val localIndex = plan.drawableIndex(drawable.id)
		val space = spaceOfParent(drawable.parent)
		val referenceDrawOrder =
			drawable.channels.scalarAt(Channel.DRAW_ORDER, drawable.drawOrder, defaultValue)
		val referenceOpacity = drawable.channels.scalarAt(Channel.OPACITY, drawable.opacity, defaultValue)
		val referenceMultiply =
			drawable.channels.colorAt(Channel.MULTIPLY_COLOR, drawable.multiply, defaultValue)
		val referenceScreen =
			drawable.channels.colorAt(Channel.SCREEN_COLOR, drawable.screen, defaultValue)
		val vertexCount = drawable.geometry?.positions?.size ?: 0
		for (binding in drawable.shapes) {
			addRecord(BlendShapeTarget.ART_MESH, localIndex, drawable.id, binding) { form: MeshShape? ->
				BlendShapeKeyform.Mesh(
					ArtMeshKeyform(
						vertexPositions =
							if (form == null) {
								FloatArray(vertexCount)
							} else {
								convertDeltasToMoc(space, offsetsFromDefaultPose(drawable, form, defaultValue), canvas)
							},
						opacity = if (form == null) 0f else form.opacity - referenceOpacity,
						drawOrder = if (form == null) 0f else form.drawOrder - referenceDrawOrder,
						multiplyColor =
							if (form == null) {
								colorDelta(referenceMultiply, referenceMultiply)
							} else {
								colorDelta(form.multiply, referenceMultiply)
							},
						screenColor =
							if (form == null) {
								colorDelta(referenceScreen, referenceScreen)
							} else {
								colorDelta(form.screen, referenceScreen)
							},
					),
				)
			}
		}
	}

	// ---- deformers ----
	for (deformer in deformers) {
		when (deformer) {
			is Deformer.Warp -> {
				if (deformer.shapes.isEmpty()) {
					continue
				}
				val space = spaceOfParent(deformer.parent)
				val localIndex = plan.deformerIndex(deformer.id)
				val reference = warpControlPointsAt(deformer.lattice, defaultValue) ?: FloatArray(0)
				val referenceOpacity =
					deformer.channels.scalarAt(Channel.OPACITY, deformer.opacity, defaultValue)
				val referenceMultiply =
					deformer.channels.colorAt(Channel.MULTIPLY_COLOR, deformer.multiply, defaultValue)
				val referenceScreen =
					deformer.channels.colorAt(Channel.SCREEN_COLOR, deformer.screen, defaultValue)
				val pointCount = (deformer.rows + 1) * (deformer.columns + 1) * 2
				for (binding in deformer.shapes) {
					addRecord(BlendShapeTarget.WARP, localIndex, deformer.id, binding) { form: LatticeShape? ->
						val formPoints = form?.points?.shared()
						BlendShapeKeyform.Warp(
							WarpKeyform(
								controlPoints =
									if (form == null) {
										FloatArray(pointCount)
									} else {
										convertDeltasToMoc(
											space,
											FloatArray(pointCount) { component ->
												(if (formPoints != null && component < formPoints.size) formPoints[component] else 0f) -
													reference.getOrElse(component) { 0f }
											},
											canvas,
										)
									},
								opacity = if (form == null) 0f else form.opacity - referenceOpacity,
								multiplyColor =
									colorDelta(form?.multiply ?: referenceMultiply, referenceMultiply),
								screenColor = colorDelta(form?.screen ?: referenceScreen, referenceScreen),
							),
						)
					}
				}
			}
			is Deformer.Rotation -> {
				if (deformer.shapes.isEmpty()) {
					continue
				}
				val space = spaceOfParent(deformer.parent)
				val localIndex = plan.deformerIndex(deformer.id)
				val reference =
					rotationFormAt(deformer.pivot, defaultValue) ?: Pivot(0f, 0f, 0f, 1f)
				val referenceOpacity =
					deformer.channels.scalarAt(Channel.OPACITY, deformer.opacity, defaultValue)
				val referenceMultiply =
					deformer.channels.colorAt(Channel.MULTIPLY_COLOR, deformer.multiply, defaultValue)
				val referenceScreen =
					deformer.channels.colorAt(Channel.SCREEN_COLOR, deformer.screen, defaultValue)
				val scaleFactor = scaleFactorOf(deformer)
				for (binding in deformer.shapes) {
					addRecord(BlendShapeTarget.ROTATION, localIndex, deformer.id, binding) { form: PivotShape? ->
						val originDelta =
							if (form == null) {
								floatArrayOf(0f, 0f)
							} else {
								convertDeltasToMoc(
									space,
									floatArrayOf(
										form.x - reference.x,
										form.y - reference.y,
									),
									canvas,
								)
							}
						BlendShapeKeyform.Rotation(
							RotationKeyform(
								originX = originDelta[0],
								originY = originDelta[1],
								angle = if (form == null) 0f else form.angle - reference.angle,
								scale =
									if (form == null) {
										0f
									} else {
										(form.scale - reference.scale) / (if (scaleFactor != 0f) scaleFactor else 1f)
									},
								reflectX = false,
								reflectY = false,
								opacity = if (form == null) 0f else form.opacity - referenceOpacity,
								multiplyColor =
									colorDelta(form?.multiply ?: referenceMultiply, referenceMultiply),
								screenColor = colorDelta(form?.screen ?: referenceScreen, referenceScreen),
							),
						)
					}
				}
			}
		}
	}

	// ---- parts ----
	for (part in parts) {
		if (part.shapes.isEmpty()) {
			continue
		}
		val localIndex = plan.partIndex(part.id)
		val referenceDrawOrder =
			part.channels.scalarAt(Channel.DRAW_ORDER, part.drawOrder.toFloat(), defaultValue)
		for (binding in part.shapes) {
			addRecord(BlendShapeTarget.PART, localIndex, part.id, binding) { form: PartShape? ->
				BlendShapeKeyform.Part(if (form == null) 0f else form.drawOrder - referenceDrawOrder)
			}
		}
	}

	// ---- glues (MOC3 v5+ sections 149-151) ----
	if (glueBlendShapesEnabled) {
		glues.forEachIndexed { glueIndex, seam ->
			if (seam.shapes.isEmpty()) {
				return@forEachIndexed
			}
			val subject = seam.id ?: "${seam.meshA}+${seam.meshB}"
			val referenceIntensity =
				seam.channels.scalarAt(Channel.GLUE_INTENSITY, seam.intensity, defaultValue)
			for (binding in seam.shapes) {
				addRecord(BlendShapeTarget.GLUE, glueIndex, subject, binding) { form: Float? ->
					BlendShapeKeyform.Glue(if (form == null) 0f else form - referenceIntensity)
				}
			}
		}
	}
	return records
}

/**
 * Where [shape] puts the vertices of [mesh], as seen from the default pose. Both are offsets from the rest, and hold its
 * pixels where a mesh under a warp rests on the canvas: summed by [OffsetSum], these cancel before any is rounded.
 */
private fun offsetsFromDefaultPose(mesh: Mesh, shape: MeshShape, defaultValue: (String) -> Float): FloatArray {
	val offsets = FloatArray(mesh.geometry?.positions?.size ?: 0)
	val sum = OffsetSum().start(offsets)
	sum.add(null, 1f)
	sum.add(shape.deltas.shared(), 1f)
	val grid = mesh.offsets
	val corners = grid?.let { gridCorners(it, defaultValue) }
	if (corners == null) {
		sum.add(null, -1f)
	} else {
		val cells = cellsByLinearIndex(grid)
		for (corner in corners) sum.add(cells[corner.linearIndex]?.form?.deltas?.shared(), -corner.weight)
	}
	sum.finish()
	return offsets
}
