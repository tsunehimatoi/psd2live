/**
 * Applies [RigEditOverlay] keyform set/copy/delete edits, mesh ID alias lookups,
 * and grid replacement helpers onto [PuppetModel] and [BuiltRig].
 */
package io.github.psd2live.core

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigKeyformChannelsEdit
import io.github.psd2live.document.RigKeyformCopyEdit
import io.github.psd2live.document.RigKeyformDeleteEdit
import io.github.psd2live.document.RigKeyformGeometryEdit
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigParameterEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.rig.edit.Pose
import io.github.psd2live.rig.edit.blendParametersIn
import io.github.psd2live.rig.edit.channelValueAt
import io.github.psd2live.rig.edit.collapseSliceValue
import io.github.psd2live.rig.edit.geometryGridOf
import io.github.psd2live.rig.edit.gridCoordinateOf
import io.github.psd2live.rig.edit.pruneBezierControlsForRemovedKey
import io.github.psd2live.rig.edit.remapBezierControlsOnAxisCollapse
import io.github.psd2live.rig.edit.removeBlendBinding
import io.github.psd2live.rig.edit.removeBlendKey
import io.github.psd2live.rig.edit.withBlendShapeCaptured
import io.github.psd2live.rig.edit.withChannelAxesUnbound
import io.github.psd2live.rig.edit.withChannelKeyCaptured
import io.github.psd2live.rig.edit.withChannelKeyRemovedAt
import io.github.psd2live.rig.edit.withGeometryAxisUnbound
import io.github.psd2live.rig.edit.withGeometryKeyRemoved
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyableTarget
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.KeyformOwner
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshDeltaInterpolator
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.RotationPivotInterpolator
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.WarpLatticeInterpolator
import io.github.psd2live.rig.model.axisIndexOf
import io.github.psd2live.rig.model.channelGridsOf
import io.github.psd2live.rig.model.keyIndexAt
import io.github.psd2live.rig.model.withAxisSeeded
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.rig.model.withFormCaptured

fun RigParameterEdit.asParameter(): Parameter = Parameter(ParameterId(id), name.trim(), min, max, default, kind, repeat)

fun RigTargetRef.asKeyformOwner(): KeyformOwner = when (kind) {
	RigTargetKind.ART_MESH -> KeyformOwner.Drawable(DrawableId(id))
	RigTargetKind.WARP_DEFORMER, RigTargetKind.ROTATION_DEFORMER -> KeyformOwner.Deformer(DeformerId(id))
	RigTargetKind.PART -> KeyformOwner.Part(PartId(id))
	RigTargetKind.GLUE -> KeyformOwner.Glue(DrawableId(id), DrawableId(secondaryId ?: id), glueId)
}

/** Authored rig snapshot with optional per-drawable layer visibility bindings. */
data class AuthoredRig(val rig: BuiltRig, val visibilityTargets: List<Pair<String, String>> = emptyList())

fun BuiltRig.withRigEdits(
	overlay: RigEditOverlay,
	layerVisibility: Map<String, Boolean> = emptyMap(),
	drawOrderOverrides: Map<String, Float> = emptyMap(),
	seeThrough: SeeThroughLayers.Settings = SeeThroughLayers.Settings.OFF,
): BuiltRig = AuthoredRig(this, emptyList()).finished(overlay, layerVisibility, drawOrderOverrides, seeThrough)

fun AuthoredRig.finished(
	overlay: RigEditOverlay,
	layerVisibility: Map<String, Boolean> = emptyMap(),
	drawOrderOverrides: Map<String, Float> = emptyMap(),
	seeThrough: SeeThroughLayers.Settings = SeeThroughLayers.Settings.OFF,
): BuiltRig {
	if (overlay == RigEditOverlay.Empty && layerVisibility.isEmpty()) return rig.withDrawOrderOverrides(drawOrderOverrides).withSeeThrough(seeThrough)
	var model = DocumentGenerators.generate(rig.puppet, overlay)
	val issues = ArrayList<GeneratedOverrideIssue>()
	for (override in overlay.generatorOverrides) {
		val outcome = GeneratedOverrides.apply(model, override)
		model = outcome.model
		issues += outcome.issues
	}
	for ((id, layer) in visibilityTargets) {
		val visible = layerVisibility[layer] ?: continue
		model = model.copy(
			drawables = model.drawables.map { if (it.id.raw == id) it.copy(isVisible = visible) else it },
			surfaceSlices = model.surfaceSlices.map { if (it.id.raw == id) it.copy(isVisible = visible) else it },
		)
	}
	return rig.copy(puppet = model, overrideIssues = issues)
		.withDrawOrderOverrides(drawOrderOverrides)
		.withSeeThrough(seeThrough)
}

/**
 * The channel a keyform command names, in any case, camel or snake (`drawOrder`, `draw_order`, `DRAW_ORDER`);
 * null for `geometry`.
 */
fun keyformChannelOf(name: String): FormChannel? {
	if (name.equals("geometry", ignoreCase = true)) return null
	val canonical = when (name.lowercase()) {
		"draworder" -> "DRAW_ORDER"
		"multiplycolor" -> "MULTIPLY_COLOR"
		"screencolor" -> "SCREEN_COLOR"
		"glueintensity" -> "GLUE_INTENSITY"
		"flipx" -> "FLIP_X"
		"flipy" -> "FLIP_Y"
		else -> name.uppercase()
	}
	return FormChannel.entries.firstOrNull { it.name == canonical }
		?: throw IllegalArgumentException("Unknown keyform channel: $name")
}

fun applyKeyformDelete(model: PuppetModel, delete: RigKeyformDeleteEdit): PuppetModel {
	val requestedChannel = delete.channel?.let(::keyformChannelOf)
	val paramId = ParameterId(delete.parameterId)
	val param = model.parameters.firstOrNull { it.id == paramId } ?: return model
	val owner = delete.target.asKeyformOwner()
	if (param.kind == ParameterKind.BLEND_SHAPE) {
		return if (delete.keyValue == null) model.removeBlendBinding(owner, paramId)
		else model.removeBlendKey(owner, paramId, delete.keyValue)
	}
	var current = model
	val deleteGeometry = delete.channel == null || delete.channel.equals("geometry", ignoreCase = true)
	if (deleteGeometry) {
		val grid = current.geometryGridOf(owner)
		if (grid != null && grid.axisIndexOf(paramId) >= 0) {
			if (delete.keyValue != null) {
				val keyIndex = grid.keyIndexAt(paramId, delete.keyValue)
				if (keyIndex >= 0) {
					val axisIndex = grid.axisIndexOf(paramId)
					val oldKeys = grid.axes[axisIndex].keys
					val deletedKeyVal = oldKeys[keyIndex]
					current = current.withGeometryKeyRemoved(owner, param, keyIndex)
					if (delete.target.kind == RigTargetKind.WARP_DEFORMER) {
						val afterGrid = current.geometryGridOf(owner)
						val axisCollapsed = afterGrid == null || afterGrid.axisIndexOf(paramId) < 0
						val survivingVal = if (axisCollapsed) {
							val survivingIdx = if (keyIndex == 0) minOf(1, oldKeys.size - 1) else keyIndex - 1
							oldKeys[survivingIdx]
						} else 0f
						current = current.copy(
							deformers = current.deformers.map { d ->
								if (d is Deformer.Warp && d.id.raw == delete.target.id && d.bezierControlsByKey.isNotEmpty()) {
									val updatedBezier = if (axisCollapsed) {
										remapBezierControlsOnAxisCollapse(d.bezierControlsByKey, param.id.raw, survivingVal)
									} else {
										pruneBezierControlsForRemovedKey(d.bezierControlsByKey, param.id.raw, deletedKeyVal)
									}
									if (updatedBezier === d.bezierControlsByKey) d else d.copy(bezierControlsByKey = updatedBezier)
								} else d
							},
						)
					}
				}
			} else {
				val sliceValue = grid.collapseSliceValue(paramId, param.default)
				current = current.withGeometryAxisUnbound(owner, param)
				if (delete.target.kind == RigTargetKind.WARP_DEFORMER) {
					current = current.copy(
						deformers = current.deformers.map { d ->
							if (d is Deformer.Warp && d.id.raw == delete.target.id && d.bezierControlsByKey.isNotEmpty()) {
								val remapped = remapBezierControlsOnAxisCollapse(d.bezierControlsByKey, param.id.raw, sliceValue)
								if (remapped === d.bezierControlsByKey) d else d.copy(bezierControlsByKey = remapped)
							} else d
						},
					)
				}
			}
		}
	}
	val deleteChannels = delete.channel == null || !delete.channel.equals("geometry", ignoreCase = true)
	if (deleteChannels) {
		val targetCh = requestedChannel
		val channelFilter: (FormChannel) -> Boolean = { ch -> targetCh == null || ch == targetCh }
		if (delete.keyValue != null) {
			val grids = current.channelGridsOf(owner)
			if (grids != null) {
				for ((channel, track) in grids.gridsByChannel) {
					if (channelFilter(channel) && track.axisIndexOf(paramId) >= 0) {
						val keyIndex = track.keyIndexAt(paramId, delete.keyValue)
						if (keyIndex >= 0) {
							current = current.withChannelKeyRemovedAt(KeyableTarget(owner, channel), param, keyIndex)
						}
					}
				}
			}
		} else {
			current = current.withChannelAxesUnbound(owner, param, channelFilter)
		}
	}
	return current
}

fun applyKeyformSet(model: PuppetModel, set: RigKeyformSetEdit, capturePose: Map<String, Float>? = null): PuppetModel {
	val blendTargets = model.blendParametersIn(set.coordinate)
	if (blendTargets.isNotEmpty()) {
		val owner = set.target.asKeyformOwner()
		val geo = set.geometry
		return model.withBlendShapeCaptured(
			owner,
			set.coordinate,
			observedMesh = geo?.positionDeltas?.toFloatArray(),
			observedWarp = geo?.controlPoints?.toFloatArray(),
			observedRotation = if (geo?.originX != null && geo.originY != null && geo.angle != null) {
				RotationPivotForm(geo.originX, geo.originY, geo.angle, geo.scale ?: 1f)
			} else null,
			channels = set.channels,
			poseCoordinate = capturePose ?: set.coordinate,
		)
	}
	val gridCoordinate = model.gridCoordinateOf(set.coordinate)
	val gridSet = if (gridCoordinate.size == set.coordinate.size) set else set.copy(coordinate = gridCoordinate)
	if (gridSet.coordinate.isEmpty()) return model
	var current = model
	val owner = gridSet.target.asKeyformOwner()
	val poseFn: (ParameterId) -> Float = { id ->
		gridSet.coordinate[id.raw] ?: (current.parameters.firstOrNull { it.id == id }?.default ?: 0f)
	}
	val poseMap: Pose = gridSet.coordinate.mapKeys { ParameterId(it.key) }

	val geo = set.geometry
	if (geo != null) {
		when (set.target.kind) {
			RigTargetKind.WARP_DEFORMER -> {
				val deformer = current.deformers.firstOrNull { it.id.raw == set.target.id } as? Deformer.Warp
				if (deformer != null && geo.controlPoints != null) {
					val expectedSize = (deformer.rows + 1) * (deformer.columns + 1) * 2
					require(geo.controlPoints.size == expectedSize) {
						"Warp ${set.target.id} control points size mismatch: expected $expectedSize, got ${geo.controlPoints.size}"
					}
					val form = WarpLatticeForm(geo.controlPoints.toFloatArray())
					val identity = FloatArray(expectedSize)
					for (r in 0..deformer.rows) for (c in 0..deformer.columns) {
						val i = (r * (deformer.columns + 1) + c) * 2
						identity[i] = c.toFloat() / deformer.columns
						identity[i + 1] = r.toFloat() / deformer.rows
					}
					var grid: KeyformGrid<WarpLatticeForm>? = deformer.geometryGrid
						?: KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(identity))))
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, form)
								?: throw IllegalStateException("Cannot seed warp axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, WarpLatticeInterpolator)
						current = current.copy(
							deformers = current.deformers.map {
								if (it.id == deformer.id && it is Deformer.Warp) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.ROTATION_DEFORMER -> {
				val deformer = current.deformers.firstOrNull { it.id.raw == set.target.id } as? Deformer.Rotation
				if (deformer != null && geo.angle != null && geo.originX != null && geo.originY != null) {
					val form = RotationPivotForm(geo.originX, geo.originY, geo.angle, geo.scale ?: 1f)
					var grid: KeyformGrid<RotationPivotForm>? = deformer.geometryGrid
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, form)
								?: throw IllegalStateException("Cannot seed rotation axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, RotationPivotInterpolator)
						current = current.copy(
							deformers = current.deformers.map {
								if (it.id == deformer.id && it is Deformer.Rotation) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.ART_MESH -> {
				val drawable = current.findDrawable(set.target.id)
				if (drawable != null && geo.positionDeltas != null) {
					val expectedDeltas = (drawable.mesh?.positions?.size ?: geo.positionDeltas.size)
					require(geo.positionDeltas.size == expectedDeltas) {
						"Mesh ${set.target.id} position deltas size mismatch: expected $expectedDeltas, got ${geo.positionDeltas.size}"
					}
					val form = MeshDeltaForm(geo.positionDeltas.toFloatArray())
					val neutralForm = MeshDeltaForm(FloatArray(expectedDeltas))
					var grid: KeyformGrid<MeshDeltaForm>? = drawable.geometryGrid
						?: KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), neutralForm)))
					for ((paramName, _) in gridSet.coordinate) {
						val param = current.parameters.firstOrNull { it.id.raw == paramName }
							?: throw IllegalArgumentException("Parameter not found: $paramName")
						if (grid == null || grid.axisIndexOf(param.id) < 0) {
							grid = grid.withAxisSeeded(param, neutralForm)
								?: throw IllegalStateException("Cannot seed drawable axis: $paramName")
						}
					}
					if (grid != null) {
						grid = grid.withFormCaptured(poseFn, form, MeshDeltaInterpolator)
						current = current.copy(
							drawables = current.drawables.map {
								if (it.id == drawable.id) it.copy(geometryGrid = grid) else it
							},
						)
					}
				}
			}
			RigTargetKind.PART, RigTargetKind.GLUE -> {}
		}
	}

	val ch = set.channels
	if (ch != null) {
		val channelEntries = buildList<Pair<FormChannel, ChannelValue>> {
			ch.opacity?.let { add(FormChannel.OPACITY to ChannelValue.Scalar(it.coerceIn(0f, 1f))) }
			ch.drawOrder?.let { add(FormChannel.DRAW_ORDER to ChannelValue.Scalar(it.coerceIn(0f, 1000f))) }
			ch.multiplyColor?.let { add(FormChannel.MULTIPLY_COLOR to ChannelValue.Color(ColorRgb(it[0].coerceIn(0f, 1f), it[1].coerceIn(0f, 1f), it[2].coerceIn(0f, 1f)))) }
			ch.screenColor?.let { add(FormChannel.SCREEN_COLOR to ChannelValue.Color(ColorRgb(it[0].coerceIn(0f, 1f), it[1].coerceIn(0f, 1f), it[2].coerceIn(0f, 1f)))) }
			ch.glueIntensity?.let { add(FormChannel.GLUE_INTENSITY to ChannelValue.Scalar(it.coerceIn(0f, 1f))) }
			ch.flipX?.let { add(FormChannel.FLIP_X to ChannelValue.Flag(it)) }
			ch.flipY?.let { add(FormChannel.FLIP_Y to ChannelValue.Flag(it)) }
		}
		for ((channel, value) in channelEntries) {
			for ((paramName, _) in gridSet.coordinate) {
				val param = current.parameters.firstOrNull { it.id.raw == paramName } ?: continue
				current = current.withChannelKeyCaptured(KeyableTarget(owner, channel), param, poseMap, value)
			}
		}
	}
	return current
}

fun applyKeyformCopy(model: PuppetModel, copy: RigKeyformCopyEdit): PuppetModel {
	val sourceOwner = copy.sourceTarget.asKeyformOwner()
	val sourcePose: Pose = copy.sourceCoordinate.mapKeys { ParameterId(it.key) }

	var extractedGeo: RigKeyformGeometryEdit? = null
	val copyGeometry = copy.channels == null || copy.channels.any { it.equals("geometry", ignoreCase = true) }
	if (copyGeometry) {
		when (copy.sourceTarget.kind) {
			RigTargetKind.WARP_DEFORMER -> {
				val warp = model.deformers.firstOrNull { it.id.raw == copy.sourceTarget.id } as? Deformer.Warp
				val grid = warp?.geometryGrid
				if (grid != null) {
					findCellAtCoordinate(grid, copy.sourceCoordinate)?.let { cell ->
						extractedGeo = RigKeyformGeometryEdit(controlPoints = cell.form.controlPoints.toList())
					}
				}
			}
			RigTargetKind.ROTATION_DEFORMER -> {
				val rot = model.deformers.firstOrNull { it.id.raw == copy.sourceTarget.id } as? Deformer.Rotation
				val grid = rot?.geometryGrid
				if (grid != null) {
					findCellAtCoordinate(grid, copy.sourceCoordinate)?.let { cell ->
						extractedGeo = RigKeyformGeometryEdit(
							originX = cell.form.originX,
							originY = cell.form.originY,
							angle = cell.form.angle,
							scale = cell.form.scale,
						)
					}
				}
			}
			RigTargetKind.ART_MESH -> {
				val drawable = model.findDrawable(copy.sourceTarget.id)
				val grid = drawable?.geometryGrid
				if (grid != null) {
					findCellAtCoordinate(grid, copy.sourceCoordinate)?.let { cell ->
						extractedGeo = RigKeyformGeometryEdit(positionDeltas = cell.form.positionDeltas.toList())
					}
				}
			}
			RigTargetKind.PART, RigTargetKind.GLUE -> {}
		}
	}

	val channelsEdit: RigKeyformChannelsEdit? = run {
		var opacity: Float? = null
		var drawOrder: Float? = null
		var multiplyColor: List<Float>? = null
		var screenColor: List<Float>? = null
		var glueIntensity: Float? = null
		var flipX: Boolean? = null
		var flipY: Boolean? = null
		var foundAny = false

		fun shouldCopy(name: String): Boolean =
			copy.channels == null || copy.channels.any { it.equals(name, ignoreCase = true) }

		if (shouldCopy("opacity")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.OPACITY), sourcePose) as? ChannelValue.Scalar)?.let {
				opacity = it.value; foundAny = true
			}
		}
		if (shouldCopy("draw_order") || shouldCopy("drawOrder")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.DRAW_ORDER), sourcePose) as? ChannelValue.Scalar)?.let {
				drawOrder = it.value; foundAny = true
			}
		}
		if (shouldCopy("multiply_color") || shouldCopy("multiplyColor")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.MULTIPLY_COLOR), sourcePose) as? ChannelValue.Color)?.let {
				multiplyColor = listOf(it.color.red, it.color.green, it.color.blue); foundAny = true
			}
		}
		if (shouldCopy("screen_color") || shouldCopy("screenColor")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.SCREEN_COLOR), sourcePose) as? ChannelValue.Color)?.let {
				screenColor = listOf(it.color.red, it.color.green, it.color.blue); foundAny = true
			}
		}
		if (shouldCopy("glue_intensity") || shouldCopy("glueIntensity")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.GLUE_INTENSITY), sourcePose) as? ChannelValue.Scalar)?.let {
				glueIntensity = it.value; foundAny = true
			}
		}
		if (shouldCopy("flip_x") || shouldCopy("flipX")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.FLIP_X), sourcePose) as? ChannelValue.Flag)?.let {
				flipX = it.flag; foundAny = true
			}
		}
		if (shouldCopy("flip_y") || shouldCopy("flipY")) {
			(model.channelValueAt(KeyableTarget(sourceOwner, FormChannel.FLIP_Y), sourcePose) as? ChannelValue.Flag)?.let {
				flipY = it.flag; foundAny = true
			}
		}
		if (foundAny) {
			RigKeyformChannelsEdit(opacity, drawOrder, multiplyColor, screenColor, glueIntensity, flipX, flipY)
		} else null
	}

	if (extractedGeo == null && channelsEdit == null) return model
	return applyKeyformSet(
		model,
		RigKeyformSetEdit(copy.destinationTarget, copy.destinationCoordinate, extractedGeo, channelsEdit),
	)
}

fun <TForm> findCellAtCoordinate(
	grid: KeyformGrid<TForm>,
	coordinate: Map<String, Float>,
): KeyformCell<TForm>? {
	val indices = IntArray(grid.axes.size)
	for (axisIndex in grid.axes.indices) {
		val axis = grid.axes[axisIndex]
		val requestedValue = coordinate[axis.parameterId.raw] ?: return null
		val keyIndex = grid.keyIndexAt(axis.parameterId, requestedValue)
		if (keyIndex < 0) return null
		indices[axisIndex] = keyIndex
	}
	return grid.cellsByLinearIndex[grid.linearIndexOf(indices)]
}

/** Shared resolver for `artmesh_` mesh ID aliases. */
object MeshIdAliasLookup {
	const val PREFIX = "artmesh_"

	fun aliasOf(id: String): String? {
		if (id.isEmpty()) return null
		return if (id.startsWith(PREFIX)) id.removePrefix(PREFIX).takeIf { it.isNotEmpty() } else "$PREFIX$id"
	}

	fun findDrawable(drawables: List<Drawable>, id: String): Drawable? {
		drawables.firstOrNull { it.id.raw == id }?.let { return it }
		val alias = aliasOf(id) ?: return null
		var match: Drawable? = null
		for (drawable in drawables) {
			if (drawable.id.raw == alias) {
				if (match != null) return null
				match = drawable
			}
		}
		return match
	}

	fun <V> lookup(map: Map<String, V>, id: String, knownIds: Set<String> = emptySet()): V? {
		if (id in map) return map[id]
		val alias = aliasOf(id) ?: return null
		if (id in knownIds && alias in knownIds) return null
		return map[alias]
	}

	fun matches(targets: Set<String>, id: String, knownIds: Set<String> = emptySet()): Boolean {
		if (id in targets) return true
		val alias = aliasOf(id) ?: return false
		if (id in knownIds && alias in knownIds) return false
		return alias in targets
	}
}

fun PuppetModel.findDrawable(id: String): Drawable? =
	MeshIdAliasLookup.findDrawable(drawables, id)

fun PuppetModel.withReplacedChannelGrids(owner: KeyformOwner, channelGrids: ChannelGrids): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(drawables = drawables.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it })
		is KeyformOwner.Part ->
			copy(parts = parts.map { if (it.id == owner.id) it.copy(channelGrids = channelGrids) else it }).withDerivedRenderRoot()
		is KeyformOwner.Deformer ->
			copy(
				deformers = deformers.map { deformer ->
					if (deformer.id != owner.id) deformer else when (deformer) {
						is Deformer.Warp -> deformer.copy(channelGrids = channelGrids)
						is Deformer.Rotation -> deformer.copy(channelGrids = channelGrids)
					}
				},
			)
		is KeyformOwner.Glue ->
			copy(glues = glues.map { glue -> if (owner.matches(glue)) glue.copy(channelGrids = channelGrids) else glue })
	}

@Suppress("UNCHECKED_CAST")
fun PuppetModel.withReplacedGeometryGrid(owner: KeyformOwner, grid: KeyformGrid<*>?): PuppetModel =
	when (owner) {
		is KeyformOwner.Drawable ->
			copy(drawables = drawables.map { if (it.id == owner.id) it.copy(geometryGrid = grid as KeyformGrid<MeshDeltaForm>?) else it })
		is KeyformOwner.Deformer ->
			copy(
				deformers = deformers.map { deformer ->
					if (deformer.id != owner.id) deformer else when (deformer) {
						is Deformer.Warp -> deformer.copy(geometryGrid = grid as KeyformGrid<WarpLatticeForm>?)
						is Deformer.Rotation -> deformer.copy(geometryGrid = grid as KeyformGrid<RotationPivotForm>?)
					}
				},
			)
		is KeyformOwner.Part, is KeyformOwner.Glue -> this
	}
