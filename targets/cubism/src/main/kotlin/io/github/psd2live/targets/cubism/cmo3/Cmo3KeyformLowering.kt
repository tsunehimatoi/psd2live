package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.KeyformBundle
import io.github.psd2live.targets.cubism.KeyformBundleCell
import io.github.psd2live.targets.cubism.KeyformBundleResult
import io.github.psd2live.targets.cubism.OutOfSpanPolicy
import io.github.psd2live.targets.cubism.buildKeyformBundle
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CFloatColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CRotationDeformerForm
import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.CoordType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CRotationDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ExtendedInterpolationType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.InterpolationType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyFormMorphTarget
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyFormMorphTargetSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyOnParameter
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformBindingSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridAccessKey
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformOnGrid
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetBlendWeightConstraint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetBlendWeightConstraintSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetEditBaseParameterMap
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.internal.FormInterpolator
import io.github.psd2live.targets.cubism.internal.LatticePointsInterpolator
import io.github.psd2live.targets.cubism.internal.MeshOffsetsInterpolator
import io.github.psd2live.targets.cubism.internal.PivotInterpolator
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord

internal class Cmo3KeyformLowering(
	private val index: Cmo3GraphIndex,
	private val editor: Cmo3GraphEditor,
	private val baseline: RigIR,
	private val notices: MutableList<ExportNotice>,
) {
	private val parameterIdByUuid: Map<String, String> =
		buildMap {
			for (source in index.parameterSources) {
				val uuid = Cmo3Import.uuidOf(source.guid) ?: continue
				val idStr = Cmo3Import.idStrOf(source.id) ?: continue
				put(uuid, idStr)
			}
		}
	private val baselineDrawableById = baseline.meshes.associateBy(Mesh::id)

	private val coordTypes = HashMap<String, CoordType>()

	private fun formCoordType(hasParentDeformer: Boolean): CoordType =
		coordTypes.getOrPut(if (hasParentDeformer) "DeformerLocal" else "Canvas") {
			CoordType().apply {
				coordName = if (hasParentDeformer) "DeformerLocal" else "Canvas"
			}
		}

	private fun unsupported(
		category: ExportEntityCategory,
		subject: String?,
		reason: ExportNoticeReason,
	) {
		notices.add(ExportNotice.UnsupportedChange(category, subject, reason))
	}

	private fun <TGeometry> buildBundle(
		category: ExportEntityCategory,
		subject: String,
		geometryGrid: KeyGrid<TGeometry>?,
		geometryBlend: FormInterpolator<TGeometry>,
		channels: Channels,
		statics: Map<Channel, ChannelValue>,
		requireGeometry: Boolean,
		hasExistingForms: Boolean,
	): KeyformBundle? =
		when (
			val result =
				buildKeyformBundle(
					geometryGrid,
					geometryBlend,
					channels,
					statics,
					requireGeometry,
					OutOfSpanPolicy.RejectOwner,
				)
		) {
			is KeyformBundleResult.Bundled ->
				if (!requireGeometry && result.bundle.axes.isEmpty() && result.bundle.cells.isEmpty()) {
					KeyformBundle(emptyList(), listOf(KeyformBundleCell(IntArray(0), emptyMap(), null, statics)))
				} else {
					result.bundle
				}
			is KeyformBundleResult.Unrepresentable -> {
				unsupported(category, subject, ExportNoticeReason.KeyformCannotBundle(result.rejection))
				if (hasExistingForms) {
					null
				} else {
					when (
						val fallback =
							buildKeyformBundle(
								geometryGrid,
								geometryBlend,
								channels,
								statics,
								requireGeometry,
								OutOfSpanPolicy.DemoteChannel,
							)
					) {
						is KeyformBundleResult.Bundled ->
							if (!requireGeometry && fallback.bundle.axes.isEmpty() && fallback.bundle.cells.isEmpty()) {
								KeyformBundle(emptyList(), listOf(KeyformBundleCell(IntArray(0), emptyMap(), null, statics)))
							} else {
								fallback.bundle
							}
						is KeyformBundleResult.Unrepresentable -> null
					}
				}
			}
		}

	private fun existingFormsByValues(gridSourceField: Any?, formsField: Any?): Map<String, Any> {
		val gridSource = gridSourceField as? KeyformGridSource ?: return emptyMap()
		val bindings =
			Cmo3Import.elementsOf(gridSource.keyformBindings).filterIsInstance<KeyformBindingSource>()
		val keysByBinding =
			bindings.associateWith { binding ->
				Cmo3Import.elementsOf(binding.keys).mapNotNull { (it as? Number)?.toFloat() }
			}
		val parameterByBinding =
			bindings.associateWith { binding -> parameterIdByUuid[Cmo3Import.uuidOf(binding.parameterGuid)] }
		val formByUuid =
			Cmo3Import.elementsOf(formsField).filterIsInstance<ACForm>()
				.associateBy { form -> Cmo3Import.uuidOf(form.guid) }
		val byValues = HashMap<String, Any>()
		for (cell in Cmo3Import.elementsOf(gridSource.keyformsOnGrid).filterIsInstance<KeyformOnGrid>()) {
			val form = formByUuid[Cmo3Import.uuidOf(cell.keyformGuid)] ?: continue
			val values = HashMap<String, Float>()
			val keyList = (cell.accessKey as? KeyformGridAccessKey)?._keyOnParameterList
			var resolvable = true
			for (keyOnParameter in Cmo3Import.elementsOf(keyList).filterIsInstance<KeyOnParameter>()) {
				val binding = keyOnParameter.binding as? KeyformBindingSource ?: continue
				val parameterId = parameterByBinding[binding] ?: continue
				val keys = keysByBinding[binding] ?: continue
				val key = keys.getOrNull(keyOnParameter.keyIndex)
				if (key == null) {
					resolvable = false
					break
				}
				values[parameterId] = key
			}
			if (resolvable) {
				byValues[valueKey(values)] = form
			}
		}
		return byValues
	}

	private fun valueKey(values: Map<String, Float>): String =
		values.entries
			.sortedBy { entry -> entry.key }
			.joinToString("|") { entry -> "${entry.key}=${entry.value.toRawBits()}" }

	private fun freshGuidLike(template: Guid?): Guid =
		Guid(template?.kind ?: "CFormGuid").apply {
			uuid = java.util.UUID.randomUUID().toString()
			note = template?.note ?: "(no debug info)"
		}

	private inline fun <reified TFormClass : ACForm> templateForm(ownForms: Any?, fallbackPools: List<Any?>): TFormClass? {
		Cmo3Import.elementsOf(ownForms).filterIsInstance<TFormClass>().firstOrNull()?.let { return it }
		for (pool in fallbackPools) {
			Cmo3Import.elementsOf(pool).filterIsInstance<TFormClass>().firstOrNull()?.let { return it }
		}
		return null
	}

	private fun writeGridWeb(
		owner: Any,
		subject: String,
		currentGrid: Any?,
		assignGrid: (Any?) -> Unit,
		bundle: KeyformBundle,
		cellForms: List<ACForm>,
	): Boolean {
		if (bundle.cells.isEmpty()) {
			assignGrid(null)
			editor.ensureChildSlot(owner, "ACParameterControllableSource", "keyformGridSource", "keyformMorphTargetSet")
			return true
		}
		val gridSource =
			currentGrid as? KeyformGridSource
				?: KeyformGridSource().also {
					assignGrid(it)
					editor.ensureChildSlot(owner, "ACParameterControllableSource", "keyformGridSource", "keyformMorphTargetSet")
				}
		val existingBindings =
			Cmo3Import.elementsOf(gridSource.keyformBindings).filterIsInstance<KeyformBindingSource>()
				.associateBy { binding -> Cmo3Import.uuidOf(binding.parameterGuid) }
		val bindingPerAxis = ArrayList<KeyformBindingSource>(bundle.axes.size)
		for (axis in bundle.axes) {
			val parameterSource = index.parameterByIdStr[axis.parameter]
			if (parameterSource == null) {
				unsupported(ExportEntityCategory.Keyform, subject, ExportNoticeReason.AxisParameterHasNoSource(axis.parameter))
				return false
			}
			val binding =
				existingBindings[Cmo3Import.uuidOf(parameterSource.guid)]
					?: KeyformBindingSource().apply {
						_gridSource = gridSource
						parameterGuid = parameterSource.guid
						keys = ArrayList<Any?>()
						interpolationType = InterpolationType.LINEAR
						extendedInterpolationType = ExtendedInterpolationType.LINEAR
						insertPointCount = 1
						extendedInterpolationScale = 1f
						description = ""
					}
			val keysArray = axis.keys.shared()
			val keysList = mutableGraphListOf(binding.keys)
			if (keysList != null) {
				keysList.clear()
				keysArray.forEach { key -> keysList.add(key) }
			} else {
				binding.keys = ArrayList<Any?>(keysArray.map { it })
				editor.ensureChildSlot(binding, "KeyformBindingSource", "keys", "interpolationType")
			}
			bindingPerAxis.add(binding)
		}
		writeCollection(gridSource, "KeyformGridSource", "keyformBindings", "keyformsOnGrid", gridSource.keyformBindings, bindingPerAxis, { ArrayList() }) {
			gridSource.keyformBindings = it
		}
		val cellRecords = ArrayList<Any?>(bundle.cells.size)
		for (cellIndex in bundle.cells.indices) {
			val cell = bundle.cells[cellIndex]
			val record =
				KeyformOnGrid().apply {
					keyformGuid = cellForms[cellIndex].guid
					accessKey =
						KeyformGridAccessKey().apply {
							_keyOnParameterList =
								ArrayList<Any?>().apply {
									for (axisIndex in bundle.axes.indices) {
										add(
											KeyOnParameter().apply {
												binding = bindingPerAxis[axisIndex]
												keyIndex = cell.coordinate[axisIndex]
											},
										)
									}
								}
						}
				}
			cellRecords.add(record)
		}
		writeCollection(gridSource, "KeyformGridSource", "keyformsOnGrid", null, gridSource.keyformsOnGrid, cellRecords, { ArrayList() }) {
			gridSource.keyformsOnGrid = it
		}
		return true
	}

	private fun writeCollection(
		owner: Any,
		tag: String,
		property: String,
		beforeProperty: String?,
		current: Any?,
		newElements: List<Any?>,
		freshList: () -> MutableList<Any?>,
		assign: (MutableList<Any?>) -> Unit,
	) {
		val mutable = mutableGraphListOf(current)
		if (mutable != null) {
			mutable.clear()
			mutable.addAll(newElements)
			return
		}
		val fresh: MutableList<Any?> = freshList()
		fresh.addAll(newElements)
		assign(fresh)
		editor.ensureChildSlot(owner, tag, property, beforeProperty)
	}

	private fun writeFormColor(
		form: ACForm,
		formTag: String,
		property: String,
		beforeProperty: String?,
		current: Any?,
		assign: (Any?) -> Unit,
		color: Rgb,
		identity: Rgb,
	) {
		val existing = current as? CFloatColor
		if (existing != null) {
			existing.red = color.red
			existing.green = color.green
			existing.blue = color.blue
			return
		}
		if (color == identity) {
			return
		}
		assign(
			CFloatColor().apply {
				red = color.red
				green = color.green
				blue = color.blue
				alpha = 1f
			},
		)
		editor.ensureChildSlot(form, formTag, property, beforeProperty)
	}

	private fun scalarOf(value: ChannelValue?): Float? = (value as? ChannelValue.Scalar)?.value

	private fun colorOf(value: ChannelValue?): Rgb? = (value as? ChannelValue.Color)?.color

	private fun flagOf(value: ChannelValue?): Boolean? = (value as? ChannelValue.Flag)?.value

	private fun drawOrdersAreIntegral(bundle: KeyformBundle): Boolean =
		bundle.cells.all { cell ->
			val drawOrder = scalarOf(cell.channels[Channel.DRAW_ORDER]) ?: return@all true
			drawOrder == drawOrder.toInt().toFloat()
		}

	fun lowerDrawable(
		source: CArtMeshSource,
		editedDrawable: Mesh,
		rebuildGrid: Boolean,
		rebuildMorphs: Boolean,
		alsoWriteBase: Boolean,
	) {
		val subject = editedDrawable.id
		val editedBase = editedDrawable.geometry?.positions?.shared()
		if (editedBase == null) {
			unsupported(ExportEntityCategory.Drawable, subject, ExportNoticeReason.KeyformsWithoutBaseMesh)
			return
		}
		val baselineBase = baselineDrawableById[editedDrawable.id]?.geometry?.positions?.shared()
		val statics =
			mapOf<Channel, ChannelValue>(
				Channel.DRAW_ORDER to ChannelValue.Scalar(editedDrawable.drawOrder),
				Channel.OPACITY to ChannelValue.Scalar(editedDrawable.opacity),
				Channel.MULTIPLY_COLOR to ChannelValue.Color(editedDrawable.multiply),
				Channel.SCREEN_COLOR to ChannelValue.Color(editedDrawable.screen),
			)
		val bundle =
			buildBundle(
				ExportEntityCategory.Drawable,
				subject,
				editedDrawable.offsets,
				MeshOffsetsInterpolator,
				editedDrawable.channels,
				statics,
				requireGeometry = false,
				hasExistingForms = Cmo3Import.elementsOf(source.keyforms).isNotEmpty(),
			) ?: return
		if (!drawOrdersAreIntegral(bundle)) {
			unsupported(ExportEntityCategory.Drawable, subject, ExportNoticeReason.FractionalDrawOrderNotStorable)
			return
		}
		val existingForms = existingFormsByValues(source.keyformGridSource, source.keyforms)
		val template =
			templateForm<CArtMeshForm>(source.keyforms, index.drawableSources.map { it.keyforms })

		fun writeMeshForm(existing: CArtMeshForm?, deltas: FloatArray?, channels: Map<Channel, ChannelValue>): CArtMeshForm {
			val form =
				existing
					?: CArtMeshForm().apply {
						guid = freshGuidLike((template?.guid ?: existingForms.values.firstOrNull()?.let { (it as ACForm).guid }) as? Guid)
						isAnimatedForm = template?.isAnimatedForm ?: false
						isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
						_source = source
						notes = template?.notes ?: ""
						multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
						screenColor = Cmo3SkeletonBuilder.identityScreenColor()
						coordType = template?.coordType ?: formCoordType(editedDrawable.parent != null)
					}
			val origAbsolute = (existing?.positions as? FloatArray)?.takeIf { it.size == editedBase.size }
			val absolute =
				FloatArray(editedBase.size) { component ->
					val delta = deltas?.getOrNull(component) ?: 0f
					val reusable =
						origAbsolute != null &&
							baselineBase != null &&
							baselineBase.size == editedBase.size &&
							editedBase[component].toRawBits() == baselineBase[component].toRawBits() &&
							delta.toRawBits() == (origAbsolute[component] - baselineBase[component]).toRawBits()
					if (reusable) origAbsolute[component] else editedBase[component] + delta
				}
			form.positions = absolute
			editor.ensureChildSlot(form, "CArtMeshForm", "positions")
			scalarOf(channels[Channel.DRAW_ORDER])?.let { drawOrder ->
				form.drawOrder = drawOrder.toInt().coerceIn(0, 1000)
				editor.ensureChildSlot(form, "ACDrawableForm", "drawOrder", "opacity")
			}
			scalarOf(channels[Channel.OPACITY])?.let { opacity ->
				form.opacity = opacity
				editor.ensureChildSlot(form, "ACDrawableForm", "opacity", "multiplyColor")
			}
			colorOf(channels[Channel.MULTIPLY_COLOR])?.let { color ->
				writeFormColor(form, "ACDrawableForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, color, Rgb.White)
			}
			colorOf(channels[Channel.SCREEN_COLOR])?.let { color ->
				writeFormColor(form, "ACDrawableForm", "screenColor", "coordType", form.screenColor, { form.screenColor = it }, color, Rgb.Black)
			}
			return form
		}

		val gridForms = ArrayList<ACForm>(bundle.cells.size)
		if (rebuildGrid) {
			for (cell in bundle.cells) {
				val existing = existingForms[valueKey(cell.values)] as? CArtMeshForm
				gridForms.add(writeMeshForm(existing, (cell.geometry as? MeshOffsets)?.deltas?.shared(), cell.channels))
			}
			if (alsoWriteBase) {
				val origBase = source.positions as? FloatArray
				if (!rebuildMorphs && origBase != null && origBase.size == editedBase.size) {
					val rewrittenGridForms = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
					gridForms.forEach { gridForm -> rewrittenGridForms.add(gridForm) }
					for (morphForm in existingMorphForms(source.keyformMorphTargetSet, source.keyforms)) {
						if (morphForm in rewrittenGridForms || morphForm !is CArtMeshForm) {
							continue
						}
						val origAbsolute = morphForm.positions as? FloatArray
						if (origAbsolute == null || origAbsolute.size != editedBase.size) {
							continue
						}
						morphForm.positions =
							FloatArray(origAbsolute.size) { component ->
								if (editedBase[component].toRawBits() == origBase[component].toRawBits()) {
									origAbsolute[component]
								} else {
									editedBase[component] + (origAbsolute[component] - origBase[component])
								}
							}
						editor.ensureChildSlot(morphForm, "CArtMeshForm", "positions")
					}
				}
				source.positions = editedBase.copyOf()
				editor.ensureChildSlot(source, "CArtMeshSource", "positions", "uvs")
				val editableMesh = Cmo3Import.editableMeshOf(source)
				val pointArray = editableMesh?.point as? FloatArray
				if (editableMesh != null && (pointArray == null || pointArray.size == editedBase.size)) {
					editableMesh.point = editedBase.copyOf()
					editor.ensureChildSlot(editableMesh, "GEditableMesh2", "point", "pointPriority")
				}
			}
			if (!writeGridWeb(source, subject, source.keyformGridSource, { source.keyformGridSource = it }, bundle, gridForms)) {
				return
			}
		} else {
			val gridGuids = gridFormGuids(source.keyformGridSource)
			Cmo3Import.elementsOf(source.keyforms).filterIsInstance<ACForm>()
				.filterTo(gridForms) { form -> Cmo3Import.uuidOf(form.guid) in gridGuids }
		}

		val morphForms =
			if (rebuildMorphs) {
				rebuildMorphTargets(
					ownerSource = source,
					subject = subject,
					currentSet = source.keyformMorphTargetSet,
					assignSet = { source.keyformMorphTargetSet = it },
					formsField = source.keyforms,
					bindings = editedDrawable.shapes,
				) { existing, payload: MeshShape ->
					writeMeshForm(
						existing as? CArtMeshForm,
						payload.deltas.shared(),
						mapOf(
							Channel.DRAW_ORDER to ChannelValue.Scalar(payload.drawOrder),
							Channel.OPACITY to ChannelValue.Scalar(payload.opacity),
							Channel.MULTIPLY_COLOR to ChannelValue.Color(payload.multiply),
							Channel.SCREEN_COLOR to ChannelValue.Color(payload.screen),
						),
					)
				} ?: existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			} else {
				existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			}
		writePool(source, "CArtMeshSource", "keyforms", "positions", source.keyforms, gridForms, morphForms) {
			source.keyforms = it
		}
	}

	fun lowerWarp(source: CWarpDeformerSource, editedWarp: Deformer.Warp, rebuildGrid: Boolean, rebuildMorphs: Boolean) {
		val subject = editedWarp.id
		val statics =
			mapOf<Channel, ChannelValue>(
				Channel.OPACITY to ChannelValue.Scalar(editedWarp.opacity),
				Channel.MULTIPLY_COLOR to ChannelValue.Color(editedWarp.multiply),
				Channel.SCREEN_COLOR to ChannelValue.Color(editedWarp.screen),
			)
		val bundle =
			buildBundle(
				ExportEntityCategory.Deformer,
				subject,
				editedWarp.lattice,
				LatticePointsInterpolator,
				editedWarp.channels,
				statics,
				requireGeometry = true,
				hasExistingForms = Cmo3Import.elementsOf(source.keyforms).isNotEmpty(),
			) ?: return
		val existingForms = existingFormsByValues(source.keyformGridSource, source.keyforms)
		val template = templateForm<CWarpDeformerForm>(source.keyforms, index.deformerSources.filterIsInstance<CWarpDeformerSource>().map { it.keyforms })

		fun writeWarpForm(existing: CWarpDeformerForm?, payload: LatticePoints?, channels: Map<Channel, ChannelValue>): CWarpDeformerForm {
			val form =
				existing
					?: CWarpDeformerForm().apply {
						guid = freshGuidLike(template?.guid as? Guid)
						isAnimatedForm = template?.isAnimatedForm ?: false
						isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
						_source = source
						notes = template?.notes ?: ""
						multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
						screenColor = Cmo3SkeletonBuilder.identityScreenColor()
						coordType = template?.coordType ?: formCoordType(editedWarp.parent != null)
					}
			val newPoints = payload?.points?.shared()
			if (newPoints != null) {
				val origPoints = existing?.positions as? FloatArray
				form.positions = if (origPoints != null && origPoints.contentEquals(newPoints)) origPoints else newPoints.copyOf()
				editor.ensureChildSlot(form, "CWarpDeformerForm", "positions")
			}
			scalarOf(channels[Channel.OPACITY])?.let { opacity ->
				form.opacity = opacity
				editor.ensureChildSlot(form, "ACDeformerForm", "opacity", "multiplyColor")
			}
			colorOf(channels[Channel.MULTIPLY_COLOR])?.let { color ->
				writeFormColor(form, "ACDeformerForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, color, Rgb.White)
			}
			colorOf(channels[Channel.SCREEN_COLOR])?.let { color ->
				writeFormColor(form, "ACDeformerForm", "screenColor", "coordType", form.screenColor, { form.screenColor = it }, color, Rgb.Black)
			}
			return form
		}

		val gridForms = ArrayList<ACForm>(bundle.cells.size)
		if (rebuildGrid) {
			for (cell in bundle.cells) {
				gridForms.add(writeWarpForm(existingForms[valueKey(cell.values)] as? CWarpDeformerForm, cell.geometry as? LatticePoints, cell.channels))
			}
			if (!writeGridWeb(source, subject, source.keyformGridSource, { source.keyformGridSource = it }, bundle, gridForms)) {
				return
			}
		} else {
			val gridGuids = gridFormGuids(source.keyformGridSource)
			Cmo3Import.elementsOf(source.keyforms).filterIsInstance<ACForm>()
				.filterTo(gridForms) { form -> Cmo3Import.uuidOf(form.guid) in gridGuids }
		}
		val morphForms =
			if (rebuildMorphs) {
				rebuildMorphTargets(source, subject, source.keyformMorphTargetSet, { source.keyformMorphTargetSet = it }, source.keyforms, editedWarp.shapes) { existing, payload: LatticeShape ->
					writeWarpForm(
						existing as? CWarpDeformerForm,
						LatticePoints(payload.points),
						mapOf(
							Channel.OPACITY to ChannelValue.Scalar(payload.opacity),
							Channel.MULTIPLY_COLOR to ChannelValue.Color(payload.multiply),
							Channel.SCREEN_COLOR to ChannelValue.Color(payload.screen),
						),
					)
				} ?: existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			} else {
				existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			}
		writePool(source, "CWarpDeformerSource", "keyforms", null, source.keyforms, gridForms, morphForms) {
			source.keyforms = it
		}
	}

	fun lowerRotation(source: CRotationDeformerSource, editedRotation: Deformer.Rotation, rebuildGrid: Boolean, rebuildMorphs: Boolean) {
		val subject = editedRotation.id
		val statics =
			mapOf<Channel, ChannelValue>(
				Channel.OPACITY to ChannelValue.Scalar(editedRotation.opacity),
				Channel.MULTIPLY_COLOR to ChannelValue.Color(editedRotation.multiply),
				Channel.SCREEN_COLOR to ChannelValue.Color(editedRotation.screen),
				Channel.FLIP_X to ChannelValue.Flag(editedRotation.flipX),
				Channel.FLIP_Y to ChannelValue.Flag(editedRotation.flipY),
			)
		val bundle =
			buildBundle(
				ExportEntityCategory.Deformer,
				subject,
				editedRotation.pivot,
				PivotInterpolator,
				editedRotation.channels,
				statics,
				requireGeometry = true,
				hasExistingForms = Cmo3Import.elementsOf(source.keyforms).isNotEmpty(),
			) ?: return
		val existingForms = existingFormsByValues(source.keyformGridSource, source.keyforms)
		val template = templateForm<CRotationDeformerForm>(source.keyforms, index.deformerSources.filterIsInstance<CRotationDeformerSource>().map { it.keyforms })

		fun writeRotationForm(existing: CRotationDeformerForm?, payload: Pivot?, channels: Map<Channel, ChannelValue>): CRotationDeformerForm {
			val form =
				existing
					?: CRotationDeformerForm().apply {
						guid = freshGuidLike(template?.guid as? Guid)
						isAnimatedForm = template?.isAnimatedForm ?: false
						isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
						_source = source
						notes = template?.notes ?: ""
						multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
						screenColor = Cmo3SkeletonBuilder.identityScreenColor()
						coordType = template?.coordType ?: formCoordType(editedRotation.parent != null)
					}
			if (payload != null) {
				form.originX = payload.x
				form.originY = payload.y
				form.angle = payload.angle
				form.scale = payload.scale
				for (attr in listOf("originX", "originY", "angle", "scale")) {
					editor.ensurePresentAttr(form, "CRotationDeformerForm", attr)
				}
			}
			flagOf(channels[Channel.FLIP_X])?.let { flip ->
				form.isReflectX = flip
				editor.ensurePresentAttr(form, "CRotationDeformerForm", "isReflectX")
			}
			flagOf(channels[Channel.FLIP_Y])?.let { flip ->
				form.isReflectY = flip
				editor.ensurePresentAttr(form, "CRotationDeformerForm", "isReflectY")
			}
			scalarOf(channels[Channel.OPACITY])?.let { opacity ->
				form.opacity = opacity
				editor.ensureChildSlot(form, "ACDeformerForm", "opacity", "multiplyColor")
			}
			colorOf(channels[Channel.MULTIPLY_COLOR])?.let { color ->
				writeFormColor(form, "ACDeformerForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, color, Rgb.White)
			}
			colorOf(channels[Channel.SCREEN_COLOR])?.let { color ->
				writeFormColor(form, "ACDeformerForm", "screenColor", "coordType", form.screenColor, { form.screenColor = it }, color, Rgb.Black)
			}
			return form
		}

		val gridForms = ArrayList<ACForm>(bundle.cells.size)
		if (rebuildGrid) {
			for (cell in bundle.cells) {
				gridForms.add(writeRotationForm(existingForms[valueKey(cell.values)] as? CRotationDeformerForm, cell.geometry as? Pivot, cell.channels))
			}
			if (!writeGridWeb(source, subject, source.keyformGridSource, { source.keyformGridSource = it }, bundle, gridForms)) {
				return
			}
		} else {
			val gridGuids = gridFormGuids(source.keyformGridSource)
			Cmo3Import.elementsOf(source.keyforms).filterIsInstance<ACForm>()
				.filterTo(gridForms) { form -> Cmo3Import.uuidOf(form.guid) in gridGuids }
		}
		val morphForms =
			if (rebuildMorphs) {
				rebuildMorphTargets(source, subject, source.keyformMorphTargetSet, { source.keyformMorphTargetSet = it }, source.keyforms, editedRotation.shapes) { existing, payload: PivotShape ->
					writeRotationForm(
						existing as? CRotationDeformerForm,
						Pivot(payload.x, payload.y, payload.angle, payload.scale),
						mapOf(
							Channel.OPACITY to ChannelValue.Scalar(payload.opacity),
							Channel.MULTIPLY_COLOR to ChannelValue.Color(payload.multiply),
							Channel.SCREEN_COLOR to ChannelValue.Color(payload.screen),
							Channel.FLIP_X to ChannelValue.Flag(payload.flipX),
							Channel.FLIP_Y to ChannelValue.Flag(payload.flipY),
						),
					)
				} ?: existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			} else {
				existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			}
		writePool(source, "CRotationDeformerSource", "keyforms", "handleLengthOnCanvas", source.keyforms, gridForms, morphForms) {
			source.keyforms = it
		}
	}

	fun lowerPart(source: CPartSource, editedPart: Part, rebuildMorphs: Boolean = false) {
		val subject = editedPart.id
		val isPre53 = source.colorComposition == null
		val statics =
			mapOf<Channel, ChannelValue>(
				Channel.DRAW_ORDER to ChannelValue.Scalar(editedPart.drawOrder.toFloat()),
				Channel.OPACITY to ChannelValue.Scalar(editedPart.composite.opacity),
				Channel.MULTIPLY_COLOR to ChannelValue.Color(editedPart.composite.multiply),
				Channel.SCREEN_COLOR to ChannelValue.Color(editedPart.composite.screen),
			)
		val bundle =
			buildBundle(
				ExportEntityCategory.Part,
				subject,
				null as KeyGrid<Unit>?,
				UnitInterpolator,
				editedPart.channels,
				statics,
				requireGeometry = false,
				hasExistingForms = Cmo3Import.elementsOf(source.keyforms).isNotEmpty(),
			) ?: return
		if (!drawOrdersAreIntegral(bundle)) {
			unsupported(ExportEntityCategory.Part, subject, ExportNoticeReason.FractionalDrawOrderNotStorable)
			return
		}
		if (bundle.axes.isEmpty() && !rebuildMorphs) {
			return
		}
		val template = templateForm<CPartForm>(source.keyforms, index.userPartSources.map { it.keyforms })
		val gridForms: List<ACForm>
		if (bundle.axes.isNotEmpty()) {
			val existingForms = existingFormsByValues(source.keyformGridSource, source.keyforms)
			val builtForms = ArrayList<ACForm>(bundle.cells.size)
			for (cell in bundle.cells) {
				val existing = existingForms[valueKey(cell.values)] as? CPartForm
				val form =
					existing
						?: CPartForm().apply {
							guid = freshGuidLike(template?.guid as? Guid)
							isAnimatedForm = template?.isAnimatedForm ?: false
							isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
							_source = source
							notes = template?.notes ?: ""
							multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
							screenColor = Cmo3SkeletonBuilder.identityScreenColor()
						}
				scalarOf(cell.channels[Channel.DRAW_ORDER])?.let { drawOrder ->
					form.drawOrder = drawOrder.toInt().coerceIn(0, 1000)
					editor.ensureChildSlot(form, "CPartForm", "drawOrder", "opacity")
				}
				scalarOf(cell.channels[Channel.OPACITY])?.let { opacity ->
					if (!(isPre53 && opacity == 1f && existing != null)) {
						form.opacity = opacity.coerceIn(0f, 1f)
						editor.ensureChildSlot(form, "CPartForm", "opacity", "multiplyColor")
					}
				}
				colorOf(cell.channels[Channel.MULTIPLY_COLOR])?.let { color ->
					writeFormColor(form, "CPartForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, color, Rgb.White)
				}
				colorOf(cell.channels[Channel.SCREEN_COLOR])?.let { color ->
					writeFormColor(form, "CPartForm", "screenColor", null, form.screenColor, { form.screenColor = it }, color, Rgb.Black)
				}
				builtForms.add(form)
			}
			if (!writeGridWeb(source, subject, source.keyformGridSource, { source.keyformGridSource = it }, bundle, builtForms)) {
				return
			}
			gridForms = builtForms
		} else {
			val morphGuids = existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
				.mapNotNull { Cmo3Import.uuidOf(it.guid) }
				.toSet()
			gridForms = Cmo3Import.elementsOf(source.keyforms)
				.filterIsInstance<ACForm>()
				.filter { Cmo3Import.uuidOf(it.guid) !in morphGuids }
		}
		val morphForms =
			if (rebuildMorphs) {
				rebuildMorphTargets(
					ownerSource = source,
					subject = subject,
					currentSet = source.keyformMorphTargetSet,
					assignSet = { source.keyformMorphTargetSet = it },
					formsField = source.keyforms,
					bindings = editedPart.shapes,
				) { existing, shape: PartShape ->
					val form =
						existing as? CPartForm
							?: CPartForm().apply {
								guid = freshGuidLike(template?.guid as? Guid)
								isAnimatedForm = template?.isAnimatedForm ?: false
								isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
								_source = source
								notes = template?.notes ?: ""
								multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
								screenColor = Cmo3SkeletonBuilder.identityScreenColor()
							}
					form.drawOrder = shape.drawOrder.toInt().coerceIn(0, 1000)
					editor.ensureChildSlot(form, "CPartForm", "drawOrder", "opacity")
					if (!(isPre53 && shape.opacity == 1f && existing != null)) {
						form.opacity = shape.opacity.coerceIn(0f, 1f)
						editor.ensureChildSlot(form, "CPartForm", "opacity", "multiplyColor")
					}
					writeFormColor(form, "CPartForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, shape.multiply, Rgb.White)
					writeFormColor(form, "CPartForm", "screenColor", null, form.screenColor, { form.screenColor = it }, shape.screen, Rgb.Black)
					form
				} ?: existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			} else {
				existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
			}
		writePool(source, "CPartSource", "keyforms", "enableDrawOrderGroup", source.keyforms, gridForms, morphForms) {
			source.keyforms = it
		}
	}

	fun writePartCompositeStatics(source: CPartSource, editedPart: Part) {
		val isPre53 = source.colorComposition == null
		for (form in Cmo3Import.elementsOf(source.keyforms).filterIsInstance<CPartForm>()) {
			val opacity = editedPart.composite.opacity
			if (!(isPre53 && opacity == 1f)) {
				form.opacity = opacity
				editor.ensureChildSlot(form, "CPartForm", "opacity", "multiplyColor")
			}
			writeFormColor(form, "CPartForm", "multiplyColor", "screenColor", form.multiplyColor, { form.multiplyColor = it }, editedPart.composite.multiply, Rgb.White)
			writeFormColor(form, "CPartForm", "screenColor", null, form.screenColor, { form.screenColor = it }, editedPart.composite.screen, Rgb.Black)
		}
	}

	fun lowerGlue(source: CGlueSource, editedGlue: CubismSeamRecord) {
		val subject = "${editedGlue.meshA}+${editedGlue.meshB}"
		val statics = mapOf<Channel, ChannelValue>(Channel.GLUE_INTENSITY to ChannelValue.Scalar(editedGlue.intensity))
		val bundle =
			buildBundle(
				ExportEntityCategory.Glue,
				subject,
				null as KeyGrid<Unit>?,
				UnitInterpolator,
				editedGlue.channels,
				statics,
				requireGeometry = false,
				hasExistingForms = Cmo3Import.elementsOf(source.keyforms).isNotEmpty(),
			) ?: return
		val template = templateForm<CGlueForm>(source.keyforms, index.glueSources.map { it.keyforms })
		val gridForms: List<ACForm>
		if (bundle.axes.isEmpty() && bundle.cells.isEmpty()) {
			val morphGuids = existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
				.mapNotNull { Cmo3Import.uuidOf(it.guid) }
				.toSet()
			val forms =
				Cmo3Import.elementsOf(source.keyforms)
					.filterIsInstance<CGlueForm>()
					.filter { Cmo3Import.uuidOf(it.guid) !in morphGuids }
			if (forms.isEmpty() && editedGlue.intensity != 1f) {
				unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.StaticGlueIntensityWithoutKeyforms)
				return
			}
			for (form in forms) {
				form.intensity = editedGlue.intensity
				editor.ensureChildSlot(form, "CGlueForm", "intensity")
			}
			gridForms = forms
		} else {
			val existingForms = existingFormsByValues(source.keyformGridSource, source.keyforms)
			val builtForms = ArrayList<ACForm>(bundle.cells.size)
			for (cell in bundle.cells) {
				val form =
					existingForms[valueKey(cell.values)] as? CGlueForm
						?: CGlueForm().apply {
							guid = freshGuidLike(template?.guid as? Guid)
							isAnimatedForm = template?.isAnimatedForm ?: false
							isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
							_source = source
							notes = template?.notes ?: ""
						}
				scalarOf(cell.channels[Channel.GLUE_INTENSITY])?.let { intensity ->
					form.intensity = intensity
					editor.ensureChildSlot(form, "CGlueForm", "intensity")
				}
				builtForms.add(form)
			}
			if (!writeGridWeb(source, subject, source.keyformGridSource, { source.keyformGridSource = it }, bundle, builtForms)) {
				return
			}
			gridForms = builtForms
		}
		val morphForms =
			rebuildMorphTargets(
				ownerSource = source,
				subject = subject,
				currentSet = source.keyformMorphTargetSet,
				assignSet = { source.keyformMorphTargetSet = it },
				formsField = source.keyforms,
				bindings = editedGlue.shapes,
			) { existing, intensity: Float ->
				val form =
					existing as? CGlueForm
						?: CGlueForm().apply {
							guid = freshGuidLike(template?.guid as? Guid)
							isAnimatedForm = template?.isAnimatedForm ?: false
							isLocalAnimatedForm = template?.isLocalAnimatedForm ?: false
							_source = source
							notes = template?.notes ?: ""
						}
				form.intensity = intensity
				editor.ensureChildSlot(form, "CGlueForm", "intensity")
				form
			} ?: existingMorphForms(source.keyformMorphTargetSet, source.keyforms)
		if (bundle.axes.isNotEmpty() || bundle.cells.isNotEmpty() || editedGlue.shapes.isNotEmpty() || source.keyformMorphTargetSet != null) {
			writePool(source, "CGlueSource", "keyforms", "targetArtMeshA_guid", source.keyforms, gridForms, morphForms) {
				source.keyforms = it
			}
		}
	}

	private fun gridFormGuids(gridSourceField: Any?): Set<String> {
		val gridSource = gridSourceField as? KeyformGridSource ?: return emptySet()
		return Cmo3Import.elementsOf(gridSource.keyformsOnGrid).filterIsInstance<KeyformOnGrid>()
			.mapNotNull { cell -> Cmo3Import.uuidOf(cell.keyformGuid) }
			.toSet()
	}

	private fun existingMorphForms(morphSetField: Any?, formsField: Any?): List<ACForm> {
		val set = morphSetField as? KeyFormMorphTargetSet ?: return emptyList()
		val formByUuid =
			Cmo3Import.elementsOf(formsField).filterIsInstance<ACForm>()
				.associateBy { form -> Cmo3Import.uuidOf(form.guid) }
		return Cmo3Import.elementsOf(set._morphTargets).filterIsInstance<KeyFormMorphTarget>()
			.mapNotNull { record -> formByUuid[Cmo3Import.uuidOf(record.keyformGuid)] }
	}

	private fun <TForm : Any> rebuildMorphTargets(
		ownerSource: Any,
		subject: String,
		currentSet: Any?,
		assignSet: (Any?) -> Unit,
		formsField: Any?,
		bindings: List<BlendBinding<TForm>>,
		writeForm: (existing: Any?, payload: TForm) -> ACForm,
	): List<ACForm>? {
		val set = currentSet as? KeyFormMorphTargetSet
		if (bindings.isEmpty()) {
			if (set != null) {
				writeCollection(set, "KeyFormMorphTargetSet", "_morphTargets", "blendWeightConstraintSet", set._morphTargets, emptyList(), { CArrayList() }) {
					set._morphTargets = it
				}
				(set.blendWeightConstraintSet as? MorphTargetBlendWeightConstraintSet)?.let { constraintSet ->
					writeCollection(constraintSet, "MorphTargetBlendWeightConstraintSet", "_constraints", null, constraintSet._constraints, emptyList(), { CArrayList() }) {
						constraintSet._constraints = it
					}
				}
			}
			return emptyList()
		}
		val targetSet =
			set
				?: KeyFormMorphTargetSet().also {
					it.blendWeightConstraintSet = MorphTargetBlendWeightConstraintSet().apply { _constraints = CArrayList<Any?>() }
					assignSet(it)
					editor.ensureChildSlot(ownerSource, "ACParameterControllableSource", "keyformMorphTargetSet", "_extensions")
				}
		val formByUuid =
			Cmo3Import.elementsOf(formsField).filterIsInstance<ACForm>()
				.associateBy { form -> Cmo3Import.uuidOf(form.guid) }
		val existingRecords =
			Cmo3Import.elementsOf(targetSet._morphTargets).filterIsInstance<KeyFormMorphTarget>()
				.associateBy { record -> "${Cmo3Import.uuidOf(record.parameterGuid)}@${record.keyValue.toRawBits()}" }
		val records = ArrayList<Any?>()
		val morphForms = ArrayList<ACForm>()
		val constraints = ArrayList<Any?>()
		for (binding in bindings) {
			val parameterSource = index.parameterByIdStr[binding.parameter]
			if (parameterSource == null) {
				unsupported(ExportEntityCategory.Keyform, subject, ExportNoticeReason.BlendShapeParameterHasNoSource(binding.parameter))
				return null
			}
			val parameterUuid = Cmo3Import.uuidOf(parameterSource.guid)
			val keysArray = binding.keys.shared()
			for (keyIndex in keysArray.indices) {
				val payload = binding.shapes[keyIndex] ?: continue
				val keyValue = keysArray[keyIndex]
				val existingRecord = existingRecords["$parameterUuid@${keyValue.toRawBits()}"]
				val existingForm = existingRecord?.let { record -> formByUuid[Cmo3Import.uuidOf(record.keyformGuid)] }
				val form = writeForm(existingForm, payload)
				morphForms.add(form)
				val record =
					existingRecord
						?: KeyFormMorphTarget().apply {
							parameterGuid = parameterSource.guid
							owner = ownerSource
							editBaseParameterMap = MorphTargetEditBaseParameterMap()
						}
				record.keyValue = keyValue
				record.keyformGuid = form.guid
				records.add(record)
			}
			for (limit in binding.limits) {
				val constraintSource = index.parameterByIdStr[limit.parameter] ?: continue
				for (point in limit.points) {
					constraints.add(
						MorphTargetBlendWeightConstraint().apply {
							morphTargetParameterGuid = parameterSource.guid
							constraintParameterGuid = constraintSource.guid
							constraintParameterValue = point.value
							blendWeight = point.weight
						},
					)
				}
			}
		}
		writeCollection(targetSet, "KeyFormMorphTargetSet", "_morphTargets", "blendWeightConstraintSet", targetSet._morphTargets, records, { CArrayList() }) {
			targetSet._morphTargets = it
		}
		val constraintSet =
			targetSet.blendWeightConstraintSet as? MorphTargetBlendWeightConstraintSet
				?: MorphTargetBlendWeightConstraintSet().also {
					targetSet.blendWeightConstraintSet = it
					editor.ensureChildSlot(targetSet, "KeyFormMorphTargetSet", "blendWeightConstraintSet")
				}
		writeCollection(constraintSet, "MorphTargetBlendWeightConstraintSet", "_constraints", null, constraintSet._constraints, constraints, { CArrayList() }) {
			constraintSet._constraints = it
		}
		return morphForms
	}

	private fun writePool(
		owner: Any,
		ownerTag: String,
		property: String,
		beforeProperty: String?,
		current: Any?,
		gridForms: List<ACForm>,
		morphForms: List<ACForm>,
		assign: (MutableList<Any?>) -> Unit,
	) {
		val gridIdentity = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
		gridForms.forEach { gridIdentity.add(it) }
		val pool = ArrayList<Any?>(gridForms.size + morphForms.size)
		pool.addAll(gridForms)
		for (form in morphForms) {
			if (form !in gridIdentity) {
				pool.add(form)
				gridIdentity.add(form)
			}
		}
		writeCollection(owner, ownerTag, property, beforeProperty, current, pool, { CArrayList() }, assign)
	}

	private object UnitInterpolator : FormInterpolator<Unit> {
		override fun interpolate(lower: Unit, upper: Unit, fraction: Float): Unit = Unit
		override fun isExactlyEqual(left: Unit, right: Unit): Boolean = true
	}
}
