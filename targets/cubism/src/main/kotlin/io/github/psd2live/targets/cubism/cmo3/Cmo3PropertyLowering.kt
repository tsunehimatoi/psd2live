package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import io.github.psd2live.targets.cubism.AtlasTileField
import io.github.psd2live.targets.cubism.DeformerField
import io.github.psd2live.targets.cubism.DocumentField
import io.github.psd2live.targets.cubism.DrawableField
import io.github.psd2live.targets.cubism.EntityDiff
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.GlueDiff
import io.github.psd2live.targets.cubism.GlueField
import io.github.psd2live.targets.cubism.ParameterField
import io.github.psd2live.targets.cubism.ParameterGroupField
import io.github.psd2live.targets.cubism.PartField
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.alphaCompositionOf
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACParameterControllableSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CEffectParameterGroups
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageCanvas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLayeredImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelInfo
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPoint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CRotationDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_ModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_TextureAtlasRegion
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTransform2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.LayeredImageWrapper
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.cmo3.format.type.CHashMap
import io.github.psd2live.targets.cubism.cmo3TargetVersionNo
import io.github.psd2live.targets.cubism.colorCompositionOf
import io.github.psd2live.targets.cubism.internal.composeAffine
import io.github.psd2live.targets.cubism.internal.inversePlacementAffine
import io.github.psd2live.targets.cubism.internal.tileLineageRoot
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import kotlin.math.roundToInt

internal class Cmo3PropertyLowering(
	private val target: Cmo3Model,
	private val index: Cmo3GraphIndex,
	private val editor: Cmo3GraphEditor,
	private val baseline: RigIR,
	private val edited: RigIR,
	private val notices: MutableList<ExportNotice>,
	private val pagesRecomposed: Boolean = false,
	private val reconciledTileIds: Set<String> = emptySet(),
	private val editedSeams: List<CubismSeamRecord> = edited.glues.map(CubismSeamRecord::fromLegacyGlue),
) {
	private val editedParameterById = edited.parameters.associateBy(Parameter::id)
	private val editedPartById = edited.parts.associateBy(Part::id)
	private val editedDeformerById = edited.deformers.associateBy(Deformer::id)
	private val editedDrawableById = edited.meshes.associateBy(Mesh::id)
	private val baselinePartById = baseline.parts.associateBy(Part::id)
	private val baselineDeformerById = baseline.deformers.associateBy(Deformer::id)
	private val baselineDrawableById = baseline.meshes.associateBy(Mesh::id)
	private val writesExtendedBlend = (index.modelSource.targetVersionNo as? Int)?.supportsCmo3ExtendedBlend == true

	private val weldDivergedDrawableNames = ArrayList<String>()
	private val keyforms = Cmo3KeyformLowering(index, editor, baseline, notices)
	private val structure = Cmo3StructureLowering(index.modelSource, index, editor, edited, notices, editedSeams = editedSeams)

	private fun unsupported(
		category: ExportEntityCategory,
		subject: String?,
		reason: ExportNoticeReason,
	) {
		notices.add(ExportNotice.UnsupportedChange(category, subject, reason))
	}

	fun lowerParameters(diffs: List<EntityDiff<String, ParameterField>>) {
		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created -> Unit
				is EntityDiff.Deleted -> Unit
				is EntityDiff.Changed -> {
					val source = index.parameterByIdStr[diff.id]
					val editedParameter = editedParameterById[diff.id]
					if (source == null || editedParameter == null) {
						unsupported(ExportEntityCategory.Parameter, diff.id, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					for (field in diff.fields) {
						when (field) {
							ParameterField.NAME -> {
								source.name = editedParameter.name
								editor.ensureChildSlot(source, "CParameterSource", "name", "description")
							}
							ParameterField.RANGE -> {
								source.minValue = editedParameter.min
								source.maxValue = editedParameter.max
								source.defaultValue = editedParameter.default
								editor.ensureChildSlot(source, "CParameterSource", "minValue", "maxValue")
								editor.ensureChildSlot(source, "CParameterSource", "maxValue", "defaultValue")
								editor.ensureChildSlot(source, "CParameterSource", "defaultValue", "isRepeat")
							}
							ParameterField.KIND ->
								unsupported(ExportEntityCategory.Parameter, diff.id, ExportNoticeReason.ParameterKindChangeNotLowered)
							ParameterField.REPEAT -> {
								source.isRepeat = editedParameter.repeat
								editor.ensureChildSlot(source, "CParameterSource", "isRepeat", "id")
							}
						}
					}
				}
			}
		}
	}

	fun lowerParameterGroups(diffs: List<EntityDiff<String, ParameterGroupField>>) {
		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created -> Unit
				is EntityDiff.Deleted -> Unit
				is EntityDiff.Changed -> {
					val group = index.groupByIdStr[diff.id]
					val editedGroup = findEditedGroup(diff.id)
					if (group == null || editedGroup == null) {
						unsupported(ExportEntityCategory.ParameterGroup, diff.id, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					for (field in diff.fields) {
						when (field) {
							ParameterGroupField.NAME -> {
								group.name = editedGroup.name
								editor.ensureChildSlot(group, "CParameterGroup", "name", "description")
							}
							ParameterGroupField.INITIALLY_OPEN -> {
								group.folderIsOpened = editedGroup.open
								editor.ensureChildSlot(group, "CParameterGroup", "folderIsOpened", "guid")
							}
							ParameterGroupField.CHILDREN -> rebuildGroupChildren(group, editedGroup.children)
							ParameterGroupField.LABEL_COLOR -> {
								group.labelColor = Cmo3SkeletonBuilder.cLabelColorOf(editedGroup.label)
								editor.ensureChildSlot(group, "CParameterGroup", "labelColor")
							}
						}
					}
				}
			}
		}
	}

	fun lowerParts(diffs: List<EntityDiff<String, PartField>>) {
		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created -> Unit
				is EntityDiff.Deleted -> Unit
				is EntityDiff.Changed -> {
					val source = index.partByIdStr[diff.id]
					val editedPart = editedPartById[diff.id]
					val baselinePart = baselinePartById[diff.id] ?: Part(id = diff.id, name = "", children = emptyList())
					if (source == null || editedPart == null) {
						unsupported(ExportEntityCategory.Part, diff.id, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					val rebuildPartKeyforms = PartField.CHANNELS in diff.fields || PartField.SHAPES in diff.fields
					var partKeyformsLowered = false
					for (field in diff.fields) {
						when (field) {
							PartField.NAME -> lowerLocalName(source, editedPart.name)
							PartField.VISIBLE -> lowerIsVisible(source, editedPart.visible)
							PartField.SELECTABLE -> lowerIsLocked(source, editedPart.selectable)
							PartField.SKETCH -> {
								source.isSketch = editedPart.sketch
								editor.ensureChildSlot(source, "CPartSource", "isSketch", "partsEditColor")
							}
							PartField.GROUP_MODE -> {
								source.useOffscreen = editedPart.groupMode == GroupMode.ISOLATED
								source.enableDrawOrderGroup = editedPart.groupMode != GroupMode.PASS_THROUGH
								editor.ensureChildSlot(source, "CPartSource", "useOffscreen", "clipGuidList")
								editor.ensureChildSlot(source, "CPartSource", "enableDrawOrderGroup", "defaultOrder_forEditor")
							}
							PartField.DRAW_ORDER -> lowerPartDrawOrder(source, editedPart)
							PartField.CHILDREN -> rebuildOrgChildren(source, editedPart.children)
							PartField.CHANNELS, PartField.SHAPES -> if (rebuildPartKeyforms && !partKeyformsLowered) {
								keyforms.lowerPart(source, editedPart, rebuildMorphs = PartField.SHAPES in diff.fields)
								partKeyformsLowered = true
							}
							PartField.COMPOSITE -> lowerPartComposite(source, diff.id, baselinePart, editedPart)
						}
					}
				}
			}
		}
	}

	fun lowerDeformers(diffs: List<EntityDiff<String, DeformerField>>) {
		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created -> Unit
				is EntityDiff.Deleted -> Unit
				is EntityDiff.Changed -> {
					val source = index.deformerByIdStr[diff.id]
					val editedDeformer = editedDeformerById[diff.id]
					if (source == null || editedDeformer == null) {
						unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					for (field in diff.fields) {
						when (field) {
							DeformerField.KIND -> unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerKindChangeNotLowered)
							DeformerField.NAME -> lowerLocalName(source, editedDeformer.name)
							DeformerField.VISIBLE -> lowerIsVisible(source, editedDeformer.visible)
							DeformerField.SELECTABLE -> lowerIsLocked(source, editedDeformer.selectable)
							DeformerField.PARENT -> {
								source.targetDeformerGuid =
									editedDeformer.parent?.let { index.deformerByIdStr[it]?.guid }
										?: Cmo3SkeletonBuilder.rootDeformerSentinel()
								editor.ensureChildSlot(source, "ACDeformerSource", "targetDeformerGuid")
							}
							DeformerField.PART -> lowerDeformerPart(source, diff.id, editedDeformer.part)
							DeformerField.QUAD_TRANSFORM -> {
								val warpSource = source as? CWarpDeformerSource
								if (warpSource == null) {
									unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerEditNeedsWarpSource)
								} else {
									warpSource.isQuadTransform = (editedDeformer as Deformer.Warp).bilinear
									editor.ensureChildSlot(warpSource, "CWarpDeformerSource", "isQuadTransform", "keyforms")
								}
							}
							DeformerField.BASE_ANGLE -> {
								val rotationSource = source as? CRotationDeformerSource
								if (rotationSource == null) {
									unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerEditNeedsRotationSource)
								} else {
									rotationSource.baseAngle = (editedDeformer as Deformer.Rotation).baseAngle
									editor.ensureChildSlot(rotationSource, "CRotationDeformerSource", "baseAngle")
								}
							}
							DeformerField.HANDLE_LENGTH -> {
								val rotationSource = source as? CRotationDeformerSource
								val length = (editedDeformer as? Deformer.Rotation)?.handleLength
								if (rotationSource != null && length != null) {
									rotationSource.handleLengthOnCanvas = length
									editor.ensureChildSlot(rotationSource, "CRotationDeformerSource", "handleLengthOnCanvas", "circleRadiusOnCanvas")
								}
							}
							DeformerField.LATTICE -> {
								val warpSource = source as? CWarpDeformerSource
								if (warpSource != null && editedDeformer is Deformer.Warp) {
									warpSource.col = editedDeformer.columns
									warpSource.row = editedDeformer.rows
									editor.ensureChildSlot(warpSource, "CWarpDeformerSource", "col", "row")
									editor.ensureChildSlot(warpSource, "CWarpDeformerSource", "row", "isQuadTransform")
								} else {
									unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerEditNeedsWarpSource)
								}
							}
							DeformerField.GEOMETRY,
							DeformerField.CHANNELS,
							DeformerField.STATICS,
							DeformerField.BLEND_SHAPES,
							-> Unit
						}
					}
					val rebuildGrid =
						DeformerField.GEOMETRY in diff.fields ||
							DeformerField.CHANNELS in diff.fields ||
							DeformerField.STATICS in diff.fields ||
							DeformerField.LATTICE in diff.fields
					val rebuildMorphs = DeformerField.BLEND_SHAPES in diff.fields
					if (rebuildGrid || rebuildMorphs) {
						when (editedDeformer) {
							is Deformer.Warp -> {
								val warpSource = source as? CWarpDeformerSource
								if (warpSource == null) {
									unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerEditNeedsWarpSource)
								} else {
									keyforms.lowerWarp(warpSource, editedDeformer, rebuildGrid, rebuildMorphs)
								}
							}
							is Deformer.Rotation -> {
								val rotationSource = source as? CRotationDeformerSource
								if (rotationSource == null) {
									unsupported(ExportEntityCategory.Deformer, diff.id, ExportNoticeReason.DeformerEditNeedsRotationSource)
								} else {
									keyforms.lowerRotation(rotationSource, editedDeformer, rebuildGrid, rebuildMorphs)
								}
							}
						}
					}
				}
			}
		}
	}

	fun lowerDrawables(diffs: List<EntityDiff<String, DrawableField>>) {
		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created -> Unit
				is EntityDiff.Deleted -> Unit
				is EntityDiff.Changed -> {
					val source = index.drawableByIdStr[diff.id]
					val editedDrawable = editedDrawableById[diff.id]
					if (source == null || editedDrawable == null) {
						unsupported(ExportEntityCategory.Drawable, diff.id, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					for (field in diff.fields) {
						when (field) {
							DrawableField.NAME -> lowerLocalName(source, editedDrawable.name)
							DrawableField.VISIBLE -> lowerIsVisible(source, editedDrawable.visible)
							DrawableField.SELECTABLE -> lowerIsLocked(source, editedDrawable.selectable)
							DrawableField.USER_DATA -> {
								source.userData = editedDrawable.userData
								editor.ensureChildSlot(source, "CArtMeshSource", "userData")
							}
							DrawableField.PARENT_DEFORMER -> {
								source.targetDeformerGuid =
									editedDrawable.parent?.let { index.deformerByIdStr[it]?.guid }
										?: Cmo3SkeletonBuilder.rootDeformerSentinel()
								editor.ensureChildSlot(source, "ACDrawableSource", "targetDeformerGuid", "clipGuidList")
							}
							DrawableField.BLEND_MODE -> {
								source.colorComposition = colorCompositionOf(editedDrawable.blend)
								editor.ensureChildSlot(source, "CArtMeshSource", "colorComposition", "culling")
							}
							DrawableField.ALPHA_BLEND_MODE -> {
								if (writesExtendedBlend) {
									source.alphaComposition = alphaCompositionOf(editedDrawable.alphaBlend)
									editor.ensureChildSlot(source, "CArtMeshSource", "alphaComposition")
								}
							}
							DrawableField.MASKED_BY -> {
								writeListField(
									owner = source,
									tag = "ACDrawableSource",
									property = "clipGuidList",
									beforeProperty = "invertClippingMask",
									current = source.clipGuidList,
									newElements = editedDrawable.maskedBy.mapNotNull { index.drawableByIdStr[it]?.guid },
									assign = { list -> source.clipGuidList = list },
								)
							}
							DrawableField.INVERT_MASK -> {
								source.invertClippingMask = editedDrawable.invertMask
								editor.ensureChildSlot(source, "ACDrawableSource", "invertClippingMask", "icon32")
							}
							DrawableField.CULLING -> {
								source.culling = editedDrawable.culling
								editor.ensureChildSlot(source, "CArtMeshSource", "culling", "textureState")
							}
							DrawableField.TEXTURE_SOURCE ->
								unsupported(ExportEntityCategory.Drawable, diff.id, ExportNoticeReason.TextureSourceRebindingIsEditorOnly)
							DrawableField.ATLAS_TILE ->
								unsupported(ExportEntityCategory.Drawable, diff.id, ExportNoticeReason.AtlasTileRebindingNotLowered)
							DrawableField.MESH_TOPOLOGY -> {
								val hadBaseline = baselineDrawableById[diff.id] != null
								if (structure.lowerMeshTopology(source, editedDrawable) && hadBaseline) {
									weldDivergedDrawableNames.add(editedDrawable.name)
								}
							}
							DrawableField.MESH_POSITIONS -> {
								if (DrawableField.GEOMETRY !in diff.fields) {
									lowerMeshPositions(source, diff.id, editedDrawable)
								}
								if (baselineDrawableById[diff.id] != null) {
									weldDivergedDrawableNames.add(editedDrawable.name)
								}
							}
							DrawableField.MESH_UVS -> {
								lowerMeshUvs(source, diff.id, editedDrawable)
								if (baselineDrawableById[diff.id] != null) {
									weldDivergedDrawableNames.add(editedDrawable.name)
								}
							}
							DrawableField.GEOMETRY,
							DrawableField.CHANNELS,
							DrawableField.STATICS,
							DrawableField.BLEND_SHAPES,
							-> Unit
						}
					}
					val rebuildGrid =
						DrawableField.GEOMETRY in diff.fields ||
							DrawableField.CHANNELS in diff.fields ||
							DrawableField.STATICS in diff.fields ||
							DrawableField.MESH_TOPOLOGY in diff.fields
					val rebuildMorphs = DrawableField.BLEND_SHAPES in diff.fields
					if (rebuildGrid || rebuildMorphs) {
						keyforms.lowerDrawable(
							source = source,
							editedDrawable = editedDrawable,
							rebuildGrid = rebuildGrid,
							rebuildMorphs = rebuildMorphs,
							alsoWriteBase = DrawableField.MESH_POSITIONS in diff.fields && DrawableField.GEOMETRY in diff.fields,
						)
					}
				}
			}
		}
	}

	fun flushWeldNotice() {
		if (weldDivergedDrawableNames.isNotEmpty()) {
			notices.add(ExportNotice.WeldDivergence(weldDivergedDrawableNames.toList()))
		}
	}

	private fun lowerMeshPositions(source: CArtMeshSource, drawableId: String, editedDrawable: Mesh) {
		val origBase = source.positions as? FloatArray
		val newBase = editedDrawable.geometry?.positions?.shared()
		if (origBase == null || newBase == null || origBase.size != newBase.size) {
			unsupported(ExportEntityCategory.Drawable, drawableId, ExportNoticeReason.BaseGeometryVertexCountMismatch)
			return
		}
		for (form in Cmo3Import.elementsOf(source.keyforms).filterIsInstance<CArtMeshForm>()) {
			val origAbsolute = form.positions as? FloatArray ?: continue
			if (origAbsolute.size != newBase.size) {
				continue
			}
			val rebased =
				FloatArray(origAbsolute.size) { component ->
					if (newBase[component].toRawBits() == origBase[component].toRawBits()) {
						origAbsolute[component]
					} else {
						newBase[component] + (origAbsolute[component] - origBase[component])
					}
				}
			form.positions = rebased
			editor.ensureChildSlot(form, "CArtMeshForm", "positions")
		}
		source.positions = newBase.copyOf()
		editor.ensureChildSlot(source, "CArtMeshSource", "positions", "uvs")
		val editableMesh = Cmo3Import.editableMeshOf(source)
		val pointArray = editableMesh?.point as? FloatArray
		if (editableMesh != null && (pointArray == null || pointArray.size == newBase.size)) {
			editableMesh.point = newBase.copyOf()
			editor.ensureChildSlot(editableMesh, "GEditableMesh2", "point", "pointPriority")
		}
	}

	private fun lowerMeshUvs(source: CArtMeshSource, drawableId: String, editedDrawable: Mesh) {
		val newUvs = editedDrawable.geometry?.uvs?.shared()
		if (newUvs == null) {
			unsupported(ExportEntityCategory.Drawable, drawableId, ExportNoticeReason.NoUvsToReconcile)
			return
		}
		val storedUvs = source.uvs as? FloatArray
		val baselineUvs = baselineDrawableById[drawableId]?.geometry?.uvs?.shared()
		if (Cmo3Import.hasAtlasRegion(source)) {
			source.uvs = newUvs.copyOf()
		} else {
			val affine = (source.texture as? GTexture2D)?.transformImageResource01toLogical01 as? CAffine
			val isIdentity =
				affine == null ||
					(
						affine.m00 == 1f &&
							affine.m01 == 0f &&
							affine.m02 == 0f &&
							affine.m10 == 0f &&
							affine.m11 == 1f &&
							affine.m12 == 0f
					)
			if (isIdentity) {
				source.uvs = newUvs.copyOf()
			} else {
				val result = FloatArray(newUvs.size)
				var component = 0
				while (component + 1 < newUvs.size) {
					val unchangedPair =
						storedUvs != null &&
							storedUvs.size == newUvs.size &&
							baselineUvs != null &&
							baselineUvs.size == newUvs.size &&
							newUvs[component].toRawBits() == baselineUvs[component].toRawBits() &&
							newUvs[component + 1].toRawBits() == baselineUvs[component + 1].toRawBits()
					if (unchangedPair) {
						result[component] = storedUvs[component]
						result[component + 1] = storedUvs[component + 1]
					} else {
						val u = newUvs[component]
						val v = newUvs[component + 1]
						result[component] = affine.m00 * u + affine.m01 * v + affine.m02
						result[component + 1] = affine.m10 * u + affine.m11 * v + affine.m12
					}
					component += 2
				}
				source.uvs = result
			}
		}
		editor.ensureChildSlot(source, "CArtMeshSource", "uvs", "texture")
	}

	fun lowerGlues(diffs: List<GlueDiff>) {
		if (diffs.isEmpty()) {
			return
		}
		val sourcesByPair =
			index.glueSources.groupBy { glueSource ->
				val meshA = index.drawableIdStrByUuid[Cmo3Import.uuidOf(glueSource.targetArtMeshA_guid)]
				val meshB = index.drawableIdStrByUuid[Cmo3Import.uuidOf(glueSource.targetArtMeshB_guid)]
				meshA to meshB
			}
		val editedByPair = editedSeams.groupBy { glue -> glue.meshA to glue.meshB }
		for (diff in diffs) {
			val subject = "${diff.meshA}+${diff.meshB}"
			when (diff) {
				is GlueDiff.Created -> Unit
				is GlueDiff.Deleted -> Unit
				is GlueDiff.Changed -> {
					val pairKey = diff.meshA to diff.meshB
					val glueSource = sourcesByPair[pairKey as Pair<String?, String?>]?.getOrNull(diff.ordinal)
					val editedGlue = editedByPair[pairKey]?.getOrNull(diff.ordinal)
					if (glueSource == null || editedGlue == null) {
						unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.NoMatchingSourceToReconcile)
						continue
					}
					if (GlueField.PAIRS in diff.fields) {
						structure.lowerGluePairsFor(editedGlue)
					}
					if (GlueField.CHANNELS in diff.fields || GlueField.INTENSITY in diff.fields || GlueField.SHAPES in diff.fields) {
						keyforms.lowerGlue(glueSource, editedGlue)
					}
				}
			}
		}
	}

	fun lowerAtlasTiles(diffs: List<EntityDiff<String, AtlasTileField>>) {
		if (diffs.isEmpty()) {
			return
		}
		val textureManager = index.modelSource.textureManager as? CTextureManager
		if (textureManager == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoTextureManagerToReconcile)
			return
		}
		val web = indexAtlasWeb(textureManager)
		val editedTileById = edited.textures.tiles.associateBy { tile -> tile.id.tileLineageRoot() }

		for (diff in diffs) {
			when (diff) {
				is EntityDiff.Created, is EntityDiff.Deleted ->
					unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.AtlasTileMetadataNotReconcilable)
				is EntityDiff.Changed -> {
					if (AtlasTileField.METADATA in diff.fields && diff.id !in reconciledTileIds) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.AtlasTileMetadataNotReconcilable)
					}
					if (AtlasTileField.PLACEMENT !in diff.fields) {
						continue
					}
					val placement = editedTileById[diff.id]?.placement
					if (placement == null && pagesRecomposed) {
						continue
					}
					val entry = web.siteByTileId[diff.id]?.entry
					if (placement == null || entry == null) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoAtlasEntryToReconcile)
						continue
					}
					val canvasAffine = web.canvasAffineByTileId[diff.id]
					if (canvasAffine == null) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoAtlasEntryToReconcile)
						continue
					}
					lowerAtlasEntry(entry, placement, canvasAffine)
					if (!pagesRecomposed) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.AtlasPageNotRecomposed)
					}
				}
			}
		}
	}

	private fun lowerAtlasEntry(entry: ModelImageEntry, placement: TilePlacement, canvasAffine: FloatArray) {
		val transform = (entry.materialLocalToAtlasTransform as? GTransform2) ?: GTransform2()
		entry.materialLocalToAtlasTransform = Cmo3ImageChainBuilder.writePacking(transform, placement)
		editor.ensureChildSlot(entry, "ModelImageEntry", "materialLocalToAtlasTransform", "atlasLocalToCanvasTransform")

		val canvasTransform = entry.atlasLocalToCanvasTransform as? CAffine
		if (canvasTransform == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoAtlasEntryToReconcile)
			return
		}
		val composed = atlasLocalToCanvasFor(canvasAffine, placement)
		if (composed == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoAtlasEntryToReconcile)
			return
		}
		canvasTransform.setFromAffineArray(composed)
		editor.ensureChildSlot(entry, "ModelImageEntry", "atlasLocalToCanvasTransform", null)
	}

	fun lowerDocument(fields: Set<DocumentField>) {
		if (DocumentField.PARAMETER_ORDER in fields || DocumentField.PARAMETER_LINKS in fields) {
			lowerParameterOrderAndLinks()
		}
		for (field in fields) {
			when (field) {
				DocumentField.RUNTIME_TARGET ->
					target.setTargetVersionNo(RuntimeTarget.parseOrDefault(edited.authoring.runtime).cmo3TargetVersionNo())
				DocumentField.CANVAS_SIZE -> lowerCanvasSize()
				DocumentField.SOURCE_LAYER_DISPLAY -> lowerSourceLayerDisplay()
				DocumentField.SOURCE_FILES -> lowerSourceFiles()
				DocumentField.ATLAS_PAGES -> {
					if (!pagesRecomposed) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.AtlasPageNotRecomposed)
					}
				}
				DocumentField.WORLD_ORIGIN -> lowerWorldOrigin()
				DocumentField.PIXELS_PER_UNIT -> lowerPixelsPerUnit()
				DocumentField.PARAMETER_ORDER, DocumentField.PARAMETER_LINKS -> Unit
				DocumentField.PARAMETER_TREE -> {
					val rootGroup = index.rootParameterGroup
					if (rootGroup == null) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoRootParameterGroup)
					} else {
						rebuildGroupChildren(rootGroup, edited.parameterTree)
					}
				}
				DocumentField.ROOT_CHILDREN -> {
					val rootPart = index.rootPartSource
					if (rootPart == null) {
						unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoRootPart)
					} else {
						rebuildOrgChildren(rootPart, edited.rootChildren)
					}
				}
			}
		}
	}

	private fun lowerLocalName(source: ACParameterControllableSource, name: String) {
		source.localName = name
		editor.ensureChildSlot(source, "ACParameterControllableSource", "localName", "isVisible")
	}

	private fun lowerIsVisible(source: ACParameterControllableSource, isVisible: Boolean) {
		source.isVisible = isVisible
		editor.ensureChildSlot(source, "ACParameterControllableSource", "isVisible", "isLocked")
	}

	private fun lowerIsLocked(source: ACParameterControllableSource, isSelectable: Boolean) {
		source.isLocked = !isSelectable
		editor.ensureChildSlot(source, "ACParameterControllableSource", "isLocked", "parentGuid")
	}

	private fun lowerPartDrawOrder(source: CPartSource, editedPart: Part) {
		val drawOrderTrack = editedPart.channels[Channel.DRAW_ORDER]
		if (drawOrderTrack != null) {
			val headDrawOrder = (drawOrderTrack.cells.firstOrNull()?.form as? ChannelValue.Scalar)?.value?.toInt()
			if (headDrawOrder != editedPart.drawOrder) {
				unsupported(ExportEntityCategory.Part, editedPart.id, ExportNoticeReason.StaticDrawOrderShadowedByKeyforms)
			}
			return
		}
		source.defaultOrder_forEditor = editedPart.drawOrder
		editor.ensureChildSlot(source, "CPartSource", "defaultOrder_forEditor", "isSketch")
		for (form in Cmo3Import.elementsOf(source.keyforms).filterIsInstance<CPartForm>()) {
			form.drawOrder = editedPart.drawOrder
			editor.ensureChildSlot(form, "CPartForm", "drawOrder", "opacity")
		}
	}

	private fun lowerPartComposite(source: CPartSource, partId: String, baselinePart: Part, editedPart: Part) {
		val baselineComposite = baselinePart.composite
		val editedComposite = editedPart.composite
		if (baselineComposite.blend != editedComposite.blend) {
			source.colorComposition = colorCompositionOf(editedComposite.blend)
			editor.ensureChildSlot(source, "CPartSource", "colorComposition", "alphaComposition")
		}
		if (writesExtendedBlend && baselineComposite.alphaBlend != editedComposite.alphaBlend) {
			source.alphaComposition = alphaCompositionOf(editedComposite.alphaBlend)
			editor.ensureChildSlot(source, "CPartSource", "alphaComposition", "targetDeformerGuid")
		}
		if (
			baselineComposite.maskedBy != editedComposite.maskedBy ||
			baselineComposite.maskedByParts != editedComposite.maskedByParts
		) {
			if (editedComposite.maskedByParts.isNotEmpty()) {
				unsupported(ExportEntityCategory.Part, partId, ExportNoticeReason.PartMasksFlattenToDrawables)
			}
			val expandedMask = editedComposite.maskedBy + editedComposite.maskedByParts.flatMap(::descendantDrawables)
			writeListField(
				owner = source,
				tag = "CPartSource",
				property = "clipGuidList",
				beforeProperty = "invertClippingMask",
				current = source.clipGuidList,
				newElements = expandedMask.distinct().mapNotNull { index.drawableByIdStr[it]?.guid },
				assign = { list -> source.clipGuidList = list },
			)
		}
		if (baselineComposite.invertMask != editedComposite.invertMask) {
			source.invertClippingMask = editedComposite.invertMask
			editor.ensureChildSlot(source, "CPartSource", "invertClippingMask", "colorComposition")
		}
		val staticsChanged =
			baselineComposite.opacity != editedComposite.opacity ||
				baselineComposite.multiply != editedComposite.multiply ||
				baselineComposite.screen != editedComposite.screen
		if (staticsChanged) {
			val opacityTrack = editedPart.channels[Channel.OPACITY]
			val multiplyTrack = editedPart.channels[Channel.MULTIPLY_COLOR]
			val screenTrack = editedPart.channels[Channel.SCREEN_COLOR]
			if (opacityTrack != null || multiplyTrack != null || screenTrack != null) {
				val opacitySurvives = (opacityTrack?.cells?.firstOrNull()?.form as? ChannelValue.Scalar)?.value == editedComposite.opacity
				val multiplySurvives =
					(multiplyTrack?.cells?.firstOrNull()?.form as? ChannelValue.Color)?.color == editedComposite.multiply
				val screenSurvives =
					(screenTrack?.cells?.firstOrNull()?.form as? ChannelValue.Color)?.color == editedComposite.screen
				if (!opacitySurvives || !multiplySurvives || !screenSurvives) {
					unsupported(ExportEntityCategory.Part, partId, ExportNoticeReason.CompositeStaticsShadowedByKeyforms)
				}
			} else {
				keyforms.writePartCompositeStatics(source, editedPart)
			}
		}
	}

	private fun lowerDeformerPart(source: ACDeformerSource, deformerId: String, newPartId: String?) {
		val deformerUuid = Cmo3Import.uuidOf(source.guid)
		val oldPartId = baselineDeformerById[deformerId]?.part
		val oldPartSource = oldPartId?.let { index.partByIdStr[it] } ?: index.rootPartSource
		val newPartSource = newPartId?.let { index.partByIdStr[it] } ?: index.rootPartSource
		if (newPartSource == null) {
			unsupported(ExportEntityCategory.Deformer, deformerId, ExportNoticeReason.DeformerHasNoPartToMoveTo)
			return
		}
		source.parentGuid = newPartSource.guid
		editor.ensureChildSlot(source, "ACParameterControllableSource", "parentGuid", "keyformGridSource")
		if (deformerUuid == null) {
			return
		}
		mutableGraphListOf(oldPartSource?._childGuids)?.removeAll { entry -> Cmo3Import.uuidOf(entry) == deformerUuid }
		val newChildList = mutableGraphListOf(newPartSource._childGuids)
		if (newChildList != null) {
			if (newChildList.none { entry -> Cmo3Import.uuidOf(entry) == deformerUuid }) {
				newChildList.add(source.guid)
			}
		} else {
			writeListField(
				owner = newPartSource,
				tag = "CPartSource",
				property = "_childGuids",
				beforeProperty = "useOffscreen",
				current = newPartSource._childGuids,
				newElements = listOf(source.guid),
				assign = { list -> newPartSource._childGuids = list },
			)
		}
	}

	private fun rebuildOrgChildren(source: CPartSource, editedChildren: List<ChildRef>) {
		val currentEntries = Cmo3Import.elementsOf(source._childGuids)
		val nonOrgAfterAnchor = LinkedHashMap<String?, MutableList<Any?>>()
		var lastOrgUuid: String? = null
		for (entry in currentEntries) {
			val uuid = Cmo3Import.uuidOf(entry)
			val isOrgChild = uuid != null && (uuid in index.drawableUuids || uuid in index.userPartUuids)
			if (isOrgChild) {
				lastOrgUuid = uuid
			} else {
				nonOrgAfterAnchor.getOrPut(lastOrgUuid) { ArrayList() }.add(entry)
			}
		}
		val newEntries = ArrayList<Any?>()
		nonOrgAfterAnchor[null]?.let(newEntries::addAll)
		for (child in editedChildren) {
			val childGuid =
				when (child) {
					is ChildRef.MeshRef -> index.drawableByIdStr[child.id]?.guid
					is ChildRef.PartRef -> index.partByIdStr[child.id]?.guid
				}
			if (childGuid == null) {
				val childId = if (child is ChildRef.MeshRef) child.id else (child as ChildRef.PartRef).id
				unsupported(ExportEntityCategory.Part, childId, ExportNoticeReason.CreatedEntityHasNoSourceYet)
				continue
			}
			newEntries.add(childGuid)
			nonOrgAfterAnchor.remove(Cmo3Import.uuidOf(childGuid))?.let(newEntries::addAll)
		}
		for ((anchorUuid, trailing) in nonOrgAfterAnchor) {
			if (anchorUuid != null) {
				newEntries.addAll(trailing)
			}
		}
		writeListField(
			owner = source,
			tag = "CPartSource",
			property = "_childGuids",
			beforeProperty = "useOffscreen",
			current = source._childGuids,
			newElements = newEntries,
			assign = { list -> source._childGuids = list },
		)
	}

	private fun rebuildGroupChildren(group: CParameterGroup, editedNodes: List<ParameterNode>) {
		val newEntries = ArrayList<Any?>()
		for (node in editedNodes) {
			when (node) {
				is ParameterNode.Param -> {
					val parameterSource = index.parameterByIdStr[node.id]
					if (parameterSource == null) {
						unsupported(ExportEntityCategory.Parameter, node.id, ExportNoticeReason.CreatedEntityHasNoSourceYet)
						continue
					}
					newEntries.add(parameterSource.guid)
					parameterSource.parentGroupGuid = group.guid
					editor.ensureChildSlot(parameterSource, "CParameterSource", "parentGroupGuid")
				}
				is ParameterNode.Group -> {
					val childGroup = index.groupByIdStr[node.id]
					if (childGroup == null) {
						unsupported(ExportEntityCategory.ParameterGroup, node.id, ExportNoticeReason.CreatedEntityHasNoSourceYet)
						continue
					}
					newEntries.add(childGroup.guid)
					childGroup.parentGroupGuid = group.guid
					editor.ensureChildSlot(childGroup, "CParameterGroup", "parentGroupGuid", "_childGuids")
				}
			}
		}
		writeListField(
			owner = group,
			tag = "CParameterGroup",
			property = "_childGuids",
			beforeProperty = "id",
			current = group._childGuids,
			newElements = newEntries,
			assign = { list -> group._childGuids = list },
		)
	}

	private fun lowerParameterOrderAndLinks() {
		val sourceSet = index.modelSource.parameterSourceSet as? CParameterSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoParameterSourceSet)
			return
		}
		val orderedSources = ArrayList<Any?>()
		val placed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
		for (parameter in edited.parameters) {
			val source = index.parameterByIdStr[parameter.id] ?: continue
			orderedSources.add(source)
			placed.add(source)
		}
		for (source in index.parameterSources) {
			if (source !in placed) {
				orderedSources.add(source)
			}
		}
		val linkByHorizontal = edited.parameterLinks.associateBy { link -> link.horizontal }
		for (source in index.parameterSources) {
			val idStr = Cmo3Import.idStrOf(source.id) ?: continue
			val shouldCombine = idStr in linkByHorizontal
			if (source.combined != shouldCombine) {
				source.combined = shouldCombine
				editor.ensureChildSlot(source, "CParameterSource", "combined", "parentGroupGuid")
			}
		}
		for (link in edited.parameterLinks) {
			val horizontalSource = index.parameterByIdStr[link.horizontal] ?: continue
			val verticalSource = index.parameterByIdStr[link.vertical] ?: continue
			val horizontalIndex = orderedSources.indexOfFirst { it === horizontalSource }
			val verticalIndex = orderedSources.indexOfFirst { it === verticalSource }
			if (horizontalIndex < 0 || verticalIndex < 0 || verticalIndex == horizontalIndex + 1) {
				continue
			}
			orderedSources.removeAt(verticalIndex)
			val anchorIndex = orderedSources.indexOfFirst { it === horizontalSource }
			orderedSources.add(anchorIndex + 1, verticalSource)
			unsupported(
				ExportEntityCategory.Document,
				null,
				ExportNoticeReason.CombinedPairReordered(link.horizontal, link.vertical),
			)
		}
		writeListField(
			owner = sourceSet,
			tag = "CParameterSourceSet",
			property = "_sources",
			beforeProperty = null,
			current = sourceSet._sources,
			newElements = orderedSources,
			assign = { list -> sourceSet._sources = list },
		)
	}

	private fun lowerSourceFiles() {
		val textureManager = index.modelSource.textureManager as? CTextureManager
		if (textureManager == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoTextureManagerToReconcile)
			return
		}
		val imageByGuid = HashMap<String, CLayeredImage>()
		for (wrapper in Cmo3Import.elementsOf(textureManager._rawImages)) {
			val image = (wrapper as? LayeredImageWrapper)?.image as? CLayeredImage ?: continue
			val guid = Cmo3Import.uuidOf(image.guid) ?: continue
			imageByGuid.putIfAbsent(guid, image)
		}
		val baselineById = baseline.authoring.sources.associateBy { source -> source.id }
		for (source in edited.authoring.sources) {
			val before = baselineById[source.id] ?: continue
			if (before.name == source.name && before.path == source.path && before.lastModified == source.lastModified) {
				continue
			}
			val image = imageByGuid[source.id]
			if (image == null) {
				unsupported(ExportEntityCategory.Document, source.name, ExportNoticeReason.NoMatchingSourceToReconcile)
				continue
			}
			image.name = source.name
			val fileRef =
				image.psdFile as? FileRef
					?: FileRef().also { created ->
						image.psdFile = created
						editor.ensureChildSlot(image, "CLayeredImage", "psdFile", "description")
					}
			fileRef.archivePath = null
			fileRef.textPath = source.path.orEmpty()
			val lastModified = source.lastModified
			if (lastModified != null) {
				image.psdFileLastModified = lastModified
				editor.ensureChildSlot(image, "CLayeredImage", "psdFileLastModified", "_rootLayer")
			}
		}
	}

	private fun lowerSourceLayerDisplay() {
		val textureManager = index.modelSource.textureManager as? CTextureManager
		if (textureManager == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoTextureManagerToReconcile)
			return
		}
		val fromSourceLayers = edited.authoring.rendersFromSourceLayers
		textureManager.isTextureInputModelImageMode = fromSourceLayers
		editor.ensureChildSlot(textureManager, "CTextureManager", "isTextureInputModelImageMode", "previewReductionRatio")
		for (drawable in edited.meshes) {
			val source = index.drawableByIdStr[drawable.id] ?: continue
			val extension = Cmo3Import.elementsOf(source._extensions).filterIsInstance<CTextureInputExtension>().firstOrNull() ?: continue
			val inputs = Cmo3Import.elementsOf(extension._textureInputs)
			val wanted =
				if (fromSourceLayers) {
					inputs.filterIsInstance<CTextureInput_ModelImage>().firstOrNull()
				} else {
					inputs.filterIsInstance<CTextureInput_TextureAtlasRegion>().firstOrNull()
				}
			if (wanted == null) {
				unsupported(ExportEntityCategory.Drawable, drawable.name, ExportNoticeReason.NoTextureInputForDisplayMode)
				continue
			}
			extension.currentTextureInputData = wanted
			editor.ensureChildSlot(extension, "CTextureInputExtension", "currentTextureInputData", null)
		}
	}

	private fun lowerCanvasSize() {
		val canvas = index.modelSource.canvas as? CImageCanvas
		if (canvas == null) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.NoCanvasToReconcile)
			return
		}
		val width = edited.canvas.width
		val height = edited.canvas.height
		if (width != width.toInt().toFloat() || height != height.toInt().toFloat()) {
			unsupported(ExportEntityCategory.Document, null, ExportNoticeReason.FractionalCanvasSizeNotStorable)
			return
		}
		canvas.pixelWidth = width.toInt()
		canvas.pixelHeight = height.toInt()
		editor.ensureChildSlot(canvas, "CImageCanvas", "pixelWidth", "pixelHeight")
		editor.ensureChildSlot(canvas, "CImageCanvas", "pixelHeight", "background")
	}

	private fun ensureModelInfo(): CModelInfo {
		(index.modelSource.modelInfo as? CModelInfo)?.let { return it }
		return CModelInfo().apply {
			pixelsPerUnit = edited.canvas.pixelsPerUnit?.takeIf { it.isFinite() && it > 0f }
				?: edited.canvas.width.takeIf { it.isFinite() && it > 0f }
				?: 1f
			originInPixels = CPoint()
			_effectParameterGroups = CEffectParameterGroups().apply { _parameterGroups = CHashMap<Any?, Any?>() }
		}.also { created ->
			index.modelSource.modelInfo = created
			editor.ensureChildSlot(index.modelSource, "CModelSource", "modelInfo", "modelOptions")
		}
	}

	private fun lowerPixelsPerUnit() {
		val ppu = edited.canvas.pixelsPerUnit?.takeIf { it.isFinite() && it > 0f } ?: return
		val modelInfo = ensureModelInfo()
		modelInfo.pixelsPerUnit = ppu
		editor.ensureChildSlot(modelInfo, "CModelInfo", "pixelsPerUnit", "originInPixels")
	}

	private fun lowerWorldOrigin() {
		val ox = edited.canvas.originX
		val oy = -edited.canvas.originY
		if (!ox.isFinite() || !oy.isFinite()) return
		val modelInfo = ensureModelInfo()
		val point = (modelInfo.originInPixels as? CPoint) ?: CPoint().also { modelInfo.originInPixels = it }
		point.x = ox.roundToInt()
		point.y = oy.roundToInt()
		editor.ensureChildSlot(modelInfo, "CModelInfo", "originInPixels", "_effectParameterGroups")
		editor.ensureChildSlot(point, "CPoint", "x", "y")
		editor.ensureChildSlot(point, "CPoint", "y", null)
	}

	private fun descendantDrawables(partId: String): List<String> {
		val part = editedPartById[partId] ?: return emptyList()
		val drawableIds = ArrayList<String>()

		fun walk(children: List<ChildRef>) {
			for (child in children) {
				when (child) {
					is ChildRef.MeshRef -> drawableIds.add(child.id)
					is ChildRef.PartRef -> editedPartById[child.id]?.let { walk(it.children) }
				}
			}
		}
		walk(part.children)
		return drawableIds
	}

	private fun findEditedGroup(groupId: String): ParameterNode.Group? {
		fun walk(nodes: List<ParameterNode>): ParameterNode.Group? {
			for (node in nodes) {
				if (node is ParameterNode.Group) {
					if (node.id == groupId) {
						return node
					}
					walk(node.children)?.let { return it }
				}
			}
			return null
		}
		return walk(edited.parameterTree)
	}

	private fun writeListField(
		owner: Any,
		tag: String,
		property: String,
		beforeProperty: String?,
		current: Any?,
		newElements: List<Any?>,
		assign: (MutableList<Any?>) -> Unit,
	) {
		val mutable = mutableGraphListOf(current)
		if (mutable != null) {
			mutable.clear()
			mutable.addAll(newElements)
			return
		}
		val fresh: MutableList<Any?> = CArrayList()
		fresh.addAll(newElements)
		assign(fresh)
		editor.ensureChildSlot(owner, tag, property, beforeProperty)
	}
}

internal fun atlasLocalToCanvasFor(canvasAffine: FloatArray, placement: TilePlacement): FloatArray? {
	val inverse = inversePlacementAffine(placement) ?: return null
	return composeAffine(canvasAffine, inverse)
}
