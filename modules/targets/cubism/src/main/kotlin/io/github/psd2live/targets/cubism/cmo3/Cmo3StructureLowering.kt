/** Lowers RigIR structural additions, deletions, mesh topology, and glue bindings onto a CMO3 CModelSource graph. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.GEditableMesh2
import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.CoordType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.AlphaComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CAffecterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDeformerSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CEditableMeshExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CMeshGeneratorExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroupSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CRotationDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_ModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_TextureAtlasRegion
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ColorComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridAccessKey
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformOnGrid
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MeshGenerateSetting
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.TextureState
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.Type
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CColor
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.internal.partByMesh
import io.github.psd2live.targets.cubism.internal.vertexCount
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord

internal class Cmo3StructureLowering(
	private val modelSource: CModelSource,
	private val index: Cmo3GraphIndex,
	private val editor: Cmo3GraphEditor,
	private val edited: RigIR,
	private val canvasBase: Cmo3CanvasBase,
	private val notices: MutableList<ExportNotice>,
	private val drawableBindings: Map<String, Cmo3DrawableTextureBinding> = emptyMap(),
	private val editedSeams: List<CubismSeamRecord> = edited.glues.map(CubismSeamRecord::fromLegacyGlue),
) {
	var deletedAnything: Boolean = false
		private set

	private fun unsupported(
		category: ExportEntityCategory,
		subject: String?,
		reason: ExportNoticeReason,
	) {
		notices.add(ExportNotice.UnsupportedChange(category, subject, reason))
	}

	private fun freshGuidLike(template: Guid?, fallbackKind: String): Guid =
		Guid(template?.kind ?: fallbackKind).apply {
			uuid = java.util.UUID.randomUUID().toString()
			note = template?.note ?: "(no debug info)"
		}

	private val basicCoordType: CoordType by lazy {
		CoordType().apply { coordName = "Basic Coord" }
	}

	private fun freshIdLike(template: Id?, fallbackKind: String, idStr: String): Id =
		Id(template?.kind ?: fallbackKind).apply { idstr = idStr }

	private fun appendToCollection(owner: Any, ownerTag: String, property: String, current: Any?, assign: (MutableList<Any?>) -> Unit, element: Any) {
		val mutable = mutableGraphListOf(current)
		if (mutable != null) {
			mutable.add(element)
			return
		}
		val fresh: MutableList<Any?> = CArrayList()
		fresh.add(element)
		assign(fresh)
		editor.ensureChildSlot(owner, ownerTag, property)
	}

	private fun removeFromCollection(current: Any?, matches: (Any?) -> Boolean): Boolean {
		val mutable = mutableGraphListOf(current) ?: return false
		return mutable.removeAll(matches)
	}

	private fun stripFromChildLists(uuid: String?) {
		if (uuid == null) {
			return
		}
		val parts = index.userPartSources + listOfNotNull(index.rootPartSource)
		for (part in parts) {
			mutableGraphListOf(part._childGuids)?.removeAll { entry -> Cmo3Import.uuidOf(entry) == uuid }
		}
	}

	fun synthesizeParameter(editedParameter: Parameter): Boolean {
		val sourceSet = modelSource.parameterSourceSet as? CParameterSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Parameter, editedParameter.id, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val template = index.parameterSources.firstOrNull()
		val fresh =
			CParameterSource().apply {
				guid = freshGuidLike(template?.guid as? Guid, "CParameterGuid")
				id = freshIdLike(template?.id as? Id, "CParameterId", editedParameter.id)
				decimalPlaces = template?.decimalPlaces ?: 3
				snapEpsilon = template?.snapEpsilon ?: 0.001f
				minValue = editedParameter.min
				maxValue = editedParameter.max
				defaultValue = editedParameter.default
				isRepeat = editedParameter.repeat
				paramType = if (editedParameter.blend) Type.MORPH_TARGET else Type.NORMAL
				description = ""
				name = editedParameter.name
				combined = false
				parentGroupGuid = index.rootParameterGroup?.guid
			}
		appendToCollection(sourceSet, "CParameterSourceSet", "_sources", sourceSet._sources, { sourceSet._sources = it }, fresh)
		return true
	}

	fun deleteParameter(parameterId: String) {
		val sourceSet = modelSource.parameterSourceSet as? CParameterSourceSet ?: return
		if (removeFromCollection(sourceSet._sources) { entry ->
				entry is CParameterSource && Cmo3Import.idStrOf(entry.id) == parameterId
			}
		) {
			deletedAnything = true
		}
	}

	fun synthesizeParameterGroup(groupId: String): Boolean {
		val groupSet = modelSource.parameterGroupSet as? CParameterGroupSet
		if (groupSet == null) {
			unsupported(ExportEntityCategory.ParameterGroup, groupId, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val editedGroup = findEditedGroup(groupId)
		if (editedGroup == null) {
			unsupported(ExportEntityCategory.ParameterGroup, groupId, ExportNoticeReason.CreatedGroupIsNotInTheEditedTree)
			return false
		}
		val template = index.groupSources.firstOrNull() ?: index.rootParameterGroup
		val fresh =
			CParameterGroup().apply {
				guid = freshGuidLike(template?.guid as? Guid, "CParameterGroupGuid")
				id = freshIdLike(template?.id as? Id, "CParameterGroupId", groupId)
				name = editedGroup.name
				description = ""
				labelColor = Cmo3SkeletonBuilder.cLabelColorOf(editedGroup.label)
				folderIsOpened = editedGroup.open
				_childGuids = CArrayList<Any?>()
				parentGroupGuid = index.rootParameterGroup?.guid
			}
		appendToCollection(groupSet, "CParameterGroupSet", "_groups", groupSet._groups, { groupSet._groups = it }, fresh)
		return true
	}

	fun deleteParameterGroup(groupId: String) {
		val groupSet = modelSource.parameterGroupSet as? CParameterGroupSet ?: return
		if (removeFromCollection(groupSet._groups) { entry ->
				entry is CParameterGroup && Cmo3Import.idStrOf(entry.id) == groupId
			}
		) {
			deletedAnything = true
		}
	}

	fun synthesizeDrawable(editedDrawable: Mesh): Boolean {
		val subject = editedDrawable.id
		val sourceSet = modelSource.drawableSourceSet as? CDrawableSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Drawable, subject, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val textureSource = editedDrawable.textureSource?.let { index.drawableByIdStr[it] }
		val binding = drawableBindings[subject]
		if (textureSource == null && binding == null) {
			unsupported(ExportEntityCategory.Drawable, subject, ExportNoticeReason.CreatedDrawableHasNoTextureSource)
			return false
		}
		val templateMesh = textureSource?.let(Cmo3Import::editableMeshOf)
		val ownerPartId = edited.partByMesh()[editedDrawable.id]
		val ownerGuid = ownerPartId?.let { index.partByIdStr[it]?.guid } ?: index.rootPartSource?.guid
		val fresh = CArtMeshSource()
		fresh.apply {
			guid = freshGuidLike(textureSource?.guid as? Guid, "CDrawableGuid")
			id = freshIdLike(textureSource?.id as? Id, "CDrawableId", subject)
			parentGuid = ownerGuid
			keyformMorphTargetSet = Cmo3SkeletonBuilder.emptyMorphTargetSet()
			labelColor = Cmo3SkeletonBuilder.undefinedLabelColor()
			userData = editedDrawable.userData
			icon32 = binding?.icon32
			icon16 = binding?.icon16
			if (textureSource != null) {
				texture = textureSource.texture
				textureState = textureSource.textureState
			} else {
				texture = binding!!.texture
				textureState = TextureState.TEXTURE_ATLAS
			}
			_extensions =
				CArrayList<Any?>().apply {
					if (textureSource != null) {
						Cmo3Import.elementsOf(textureSource._extensions)
							.filterIsInstance<CTextureInputExtension>()
							.firstOrNull()
							?.let(::add)
					} else {
						add(freshTextureInputExtension(fresh, binding!!, editedDrawable.name))
					}
					add(
						CEditableMeshExtension().apply {
							guid = freshGuidLike(null, "CExtensionGuid")
							_owner = fresh
							editableMesh =
								GEditableMesh2().apply {
									meshGuid = freshGuidLike(templateMesh?.meshGuid as? Guid, "GEditableMeshGuid")
									coordType = templateMesh?.coordType ?: basicCoordType
									useDelaunayTriangulation = false
								}
						},
					)
					add(
						CMeshGeneratorExtension().apply {
							guid = freshGuidLike(null, "CExtensionGuid")
							_owner = fresh
							meshGenerateSetting = MeshGenerateSetting().apply {
								polygonOuterDensity = 100
								polygonInnerDensity = 100
								polygonMargin = 20
								polygonInnerMargin = 20
								polygonMinMargin = 5
								polygonMinBoundsPt = 5
								thresholdAlpha = 0
							}
						},
					)
				}
		}
		appendToCollection(sourceSet, "CDrawableSourceSet", "_sources", sourceSet._sources, { sourceSet._sources = it }, fresh)
		return true
	}

	private fun freshTextureInputExtension(
		owner: CArtMeshSource,
		binding: Cmo3DrawableTextureBinding,
		subjectName: String,
	): CTextureInputExtension {
		val extension = CTextureInputExtension()
		val atlasRegion =
			CTextureInput_TextureAtlasRegion().apply {
				optionalTransformOnCanvas = CAffine()
				_owner = extension
				textureAtlasGuid = binding.textureAtlasGuid
				inputImageLocalToCanvasTransform = binding.inputImageLocalToCanvasTransform
			}
		val modelImage =
			binding.modelImageGuid?.let { imageGuid ->
				CTextureInput_ModelImage().apply {
					optionalTransformOnCanvas = CAffine()
					_owner = extension
					_modelImageGuid = imageGuid
				}
			}
		if (edited.authoring.rendersFromSourceLayers && modelImage == null) {
			unsupported(ExportEntityCategory.Drawable, subjectName, ExportNoticeReason.NoTextureInputForDisplayMode)
		}
		return extension.apply {
			guid = freshGuidLike(null, "CExtensionGuid")
			_owner = owner
			_textureInputs =
				CArrayList<Any?>().apply {
					modelImage?.let(::add)
					add(atlasRegion)
				}
			currentTextureInputData =
				if (edited.authoring.rendersFromSourceLayers) {
					modelImage ?: atlasRegion
				} else {
					atlasRegion
				}
		}
	}

	fun synthesizePart(editedPart: Part): Boolean {
		val sourceSet = modelSource.partSourceSet as? CPartSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Part, editedPart.id, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val template = index.userPartSources.firstOrNull() ?: index.rootPartSource
		val part = CPartSource()
		val formGuid = freshGuidLike(null, "CFormGuid")
		val form =
			CPartForm().apply {
				guid = formGuid
				_source = part
				notes = ""
				drawOrder = editedPart.drawOrder
				opacity = 1f
				multiplyColor = Cmo3SkeletonBuilder.identityMultiplyColor()
				screenColor = Cmo3SkeletonBuilder.identityScreenColor()
			}
		part.apply {
			localName = editedPart.name
			isVisible = editedPart.visible
			keyformGridSource =
				KeyformGridSource().apply {
					keyformsOnGrid =
						ArrayList<Any?>(
							mutableListOf(
								KeyformOnGrid().apply {
									accessKey =
										KeyformGridAccessKey().apply {
											_keyOnParameterList = ArrayList<Any?>()
										}
									keyformGuid = formGuid
								},
							),
						)
					keyformBindings = ArrayList<Any?>()
				}
			keyformMorphTargetSet = Cmo3SkeletonBuilder.emptyMorphTargetSet()
			_extensions = CArrayList<Any?>()
			labelColor = Cmo3SkeletonBuilder.undefinedLabelColor()
			guid = freshGuidLike(template?.guid as? Guid, "CPartGuid")
			id = freshIdLike(template?.id as? Id, "CPartId", editedPart.id)
			keyforms = CArrayList<Any?>(mutableListOf(form))
			defaultOrder_forEditor = editedPart.drawOrder
			partsEditColor = CColor()
			_childGuids = CArrayList<Any?>()
			clipGuidList = CArrayList<Any?>()
			colorComposition = ColorComposition.NORMAL
			if ((modelSource.targetVersionNo as? Int)?.supportsCmo3ExtendedBlend == true) {
				alphaComposition = AlphaComposition.OVER
			}
		}
		appendToCollection(sourceSet, "CPartSourceSet", "_sources", sourceSet._sources, { sourceSet._sources = it }, part)
		return true
	}

	fun synthesizeDeformer(editedDeformer: Deformer): Boolean {
		val sourceSet = modelSource.deformerSourceSet as? CDeformerSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Deformer, editedDeformer.id, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val fresh: ACDeformerSource =
			when (editedDeformer) {
				is Deformer.Warp -> {
					val template =
						index.deformerSources.filterIsInstance<CWarpDeformerSource>().firstOrNull()
					CWarpDeformerSource().apply {
						guid = freshGuidLike(template?.guid as? Guid, "CDeformerGuid")
						id = freshIdLike(template?.id as? Id, "CDeformerId", editedDeformer.id)
						isQuadTransform = editedDeformer.bilinear
						keyforms = CArrayList<Any?>()
					}
				}
				is Deformer.Rotation -> {
					val template =
						index.deformerSources.filterIsInstance<CRotationDeformerSource>().firstOrNull()
					CRotationDeformerSource().apply {
						guid = freshGuidLike(template?.guid as? Guid, "CDeformerGuid")
						id = freshIdLike(template?.id as? Id, "CDeformerId", editedDeformer.id)
						keyforms = CArrayList<Any?>()
						handleLengthOnCanvas = template?.handleLengthOnCanvas ?: 100f
						circleRadiusOnCanvas = template?.circleRadiusOnCanvas ?: 20f
					}
				}
			}
		fresh.apply {
			localName = editedDeformer.name
			isVisible = editedDeformer.visible
			isLocked = !editedDeformer.selectable
			keyformMorphTargetSet = Cmo3SkeletonBuilder.emptyMorphTargetSet()
			_extensions = CArrayList<Any?>()
			labelColor = Cmo3SkeletonBuilder.undefinedLabelColor()
		}
		appendToCollection(sourceSet, "CDeformerSourceSet", "_sources", sourceSet._sources, { sourceSet._sources = it }, fresh)
		return true
	}

	fun synthesizeGlue(editedGlue: CubismSeamRecord, ordinal: Int): Boolean {
		val subject = "${editedGlue.meshA}~${editedGlue.meshB}"
		val sourceSet = modelSource.affecterSourceSet as? CAffecterSourceSet
		if (sourceSet == null) {
			unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.NoSourceSetToCreateInto)
			return false
		}
		val meshAGuid = index.drawableByIdStr[editedGlue.meshA]?.guid as? Guid
		val meshBGuid = index.drawableByIdStr[editedGlue.meshB]?.guid as? Guid
		if (meshAGuid == null || meshBGuid == null) {
			unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.GluedDrawableHasNoSource)
			return false
		}
		val template = index.glueSources.firstOrNull()
		val ownerPartId = edited.partByMesh()[editedGlue.meshA]
		val ownerPart = ownerPartId?.let { index.partByIdStr[it] } ?: index.rootPartSource
		val ownerGuid = ownerPart?.guid
		val fresh = CGlueSource()
		val glueGuid = freshGuidLike(template?.guid as? Guid, "CAffecterGuid")
		val formGuid = freshGuidLike(null, "CFormGuid")
		val form =
			CGlueForm().apply {
				guid = formGuid
				isAnimatedForm = false
				isLocalAnimatedForm = false
				_source = fresh
				notes = ""
				intensity = 1f
			}
		fresh.apply {
			localName = ""
			isVisible = true
			parentGuid = ownerGuid
			keyformGridSource =
				KeyformGridSource().apply {
					keyformsOnGrid =
						ArrayList<Any?>(
							mutableListOf(
								KeyformOnGrid().apply {
									accessKey =
										KeyformGridAccessKey().apply {
											_keyOnParameterList = ArrayList<Any?>()
										}
									keyformGuid = formGuid
								},
							),
						)
					keyformBindings = ArrayList<Any?>()
				}
			keyformMorphTargetSet = Cmo3SkeletonBuilder.emptyMorphTargetSet()
			_extensions = CArrayList<Any?>()
			labelColor = Cmo3SkeletonBuilder.undefinedLabelColor()
			guid = glueGuid
			id = freshIdLike(template?.id as? Id, "CAffecterId", editedGlue.id ?: "Glue_${editedGlue.meshA}_${editedGlue.meshB}_$ordinal")
			targetDeformerGuid = Cmo3SkeletonBuilder.rootDeformerSentinel()
			targetArtMeshA_guid = meshAGuid
			targetArtMeshB_guid = meshBGuid
			tabPosOnCanvas =
				GVector2().apply {
					x = -100f
					y = 100f * (ordinal + 1)
				}
			keyforms = CArrayList<Any?>(mutableListOf(form))
		}
		appendToCollection(sourceSet, "CAffecterSourceSet", "_sources", sourceSet._sources, { sourceSet._sources = it }, fresh)
		if (ownerPart != null) {
			appendToCollection(ownerPart, "CPartSource", "_childGuids", ownerPart._childGuids, { ownerPart._childGuids = it }, glueGuid)
		}
		return true
	}

	fun preserveGlueEvaluationOrder() {
		val sourceSet = modelSource.affecterSourceSet as? CAffecterSourceSet ?: return
		val entries = mutableGraphListOf(sourceSet._sources) ?: return
		val byPair = index.glueSources.groupBy { source ->
			index.drawableIdStrByUuid[Cmo3Import.uuidOf(source.targetArtMeshA_guid)] to
				index.drawableIdStrByUuid[Cmo3Import.uuidOf(source.targetArtMeshB_guid)]
		}
		val ordinals = HashMap<Pair<String, String>, Int>()
		val ordered = editedSeams.mapNotNull { glue ->
			val pair = glue.meshA to glue.meshB
			val ordinal = ordinals.getOrDefault(pair, 0)
			ordinals[pair] = ordinal + 1
			byPair[pair]?.getOrNull(ordinal)
		}.toMutableList()
		ordered += index.glueSources.filter { source -> ordered.none { it === source } }
		val slots = entries.indices.filter { entries[it] is CGlueSource }
		if (slots.size != ordered.size || slots.indices.all { entries[slots[it]] === ordered[it] }) return
		for (position in slots.indices) entries[slots[position]] = ordered[position]
		editor.ensureChildSlot(sourceSet, "CAffecterSourceSet", "_sources")
	}

	fun deleteDrawable(drawableId: String) {
		val sourceSet = modelSource.drawableSourceSet as? CDrawableSourceSet ?: return
		val source = index.drawableByIdStr[drawableId]
		if (removeFromCollection(sourceSet._sources) { entry -> entry === source }) {
			stripFromChildLists(Cmo3Import.uuidOf(source?.guid))
			deletedAnything = true
		}
	}

	fun deletePart(partIdRaw: String) {
		val sourceSet = modelSource.partSourceSet as? CPartSourceSet ?: return
		val source = index.partByIdStr[partIdRaw]
		if (removeFromCollection(sourceSet._sources) { entry -> entry === source }) {
			stripFromChildLists(Cmo3Import.uuidOf(source?.guid))
			deletedAnything = true
		}
	}

	fun deleteDeformer(deformerIdRaw: String) {
		val sourceSet = modelSource.deformerSourceSet as? CDeformerSourceSet ?: return
		val source = index.deformerByIdStr[deformerIdRaw]
		if (removeFromCollection(sourceSet._sources) { entry -> entry === source }) {
			stripFromChildLists(Cmo3Import.uuidOf(source?.guid))
			deletedAnything = true
		}
	}

	fun deleteGlue(meshA: String, meshB: String, ordinal: Int) {
		val sourceSet = modelSource.affecterSourceSet as? CAffecterSourceSet ?: return
		val matching =
			index.glueSources.filter { glueSource ->
				index.drawableIdStrByUuid[Cmo3Import.uuidOf(glueSource.targetArtMeshA_guid)] == meshA &&
					index.drawableIdStrByUuid[Cmo3Import.uuidOf(glueSource.targetArtMeshB_guid)] == meshB
			}
		val victim = matching.getOrNull(ordinal) ?: return
		if (removeFromCollection(sourceSet._sources) { entry -> entry === victim }) {
			stripFromChildLists(Cmo3Import.uuidOf(victim.guid))
			deletedAnything = true
		}
	}

	fun lowerMeshTopology(source: CArtMeshSource, editedDrawable: Mesh): Boolean {
		val subject = editedDrawable.id
		val geometry = editedDrawable.geometry
		if (geometry == null) {
			unsupported(ExportEntityCategory.Drawable, subject, ExportNoticeReason.DrawableHasNoMesh)
			return false
		}
		val positions = requireNotNull(canvasBase.of(editedDrawable, source))
		val cleanIndices = Cmo3MeshSanitizer.cleanIndices(geometry.indices, positions).shared()
		val uvs = geometry.uvs.shared()
		source.indices = cleanIndices.copyOf()
		editor.ensureChildSlot(source, "CArtMeshSource", "indices", "keyforms")
		source.positions = positions.copyOf()
		editor.ensureChildSlot(source, "CArtMeshSource", "positions", "uvs")
		source.uvs = storedUvsFor(source, uvs)
		editor.ensureChildSlot(source, "CArtMeshSource", "uvs", "texture")

		val editableMesh = Cmo3Import.editableMeshOf(source)
		if (editableMesh != null) {
			val vertexCount = editedDrawable.vertexCount
			editableMesh.point = positions.copyOf()
			editor.ensureChildSlot(editableMesh, "GEditableMesh2", "point", "pointPriority")
			editableMesh.pointUid = IntArray(vertexCount) { vertexOrdinal -> vertexOrdinal }
			editor.ensureChildSlot(editableMesh, "GEditableMesh2", "pointUid", "meshGuid")
			editableMesh.nextPointUid = vertexCount
			editor.ensurePresentAttr(editableMesh, "GEditableMesh2", "nextPointUid")
			editableMesh.useDelaunayTriangulation = false
			editor.ensurePresentAttr(editableMesh, "GEditableMesh2", "useDelaunayTriangulation")
			if (vertexCount <= Short.MAX_VALUE.toInt()) {
				editableMesh.edge = triangleEdges(cleanIndices)
				editor.ensureChildSlot(editableMesh, "GEditableMesh2", "edge", "edgePriority")
			} else {
				unsupported(
					ExportEntityCategory.Drawable,
					subject,
					ExportNoticeReason.VertexCountExceedsEdgeTable(vertexCount, Short.MAX_VALUE.toInt()),
				)
			}
			editableMesh.pointPriority = resizedPriorityArray(editableMesh.pointPriority, vertexCount, freshDefault = 10)
			editor.ensureChildSlot(editableMesh, "GEditableMesh2", "pointPriority", "edge")
			(editableMesh.edge as? ShortArray)?.let { edges ->
				editableMesh.edgePriority = resizedPriorityArray(editableMesh.edgePriority, edges.size / 2, freshDefault = 30)
				editor.ensureChildSlot(editableMesh, "GEditableMesh2", "edgePriority", "pointUid")
			}
		}
		for (glue in editedSeams) {
			if (glue.meshA != editedDrawable.id && glue.meshB != editedDrawable.id) {
				continue
			}
			if (uidTableOf(glue.meshA) == null || uidTableOf(glue.meshB) == null) {
				continue
			}
			lowerGluePairsFor(glue)
		}
		return true
	}

	fun lowerGluePairsFor(editedGlue: CubismSeamRecord): Boolean {
		val subject = "${editedGlue.meshA}+${editedGlue.meshB}"
		val editedByPair = editedSeams.filter { it.meshA == editedGlue.meshA && it.meshB == editedGlue.meshB }
		val ordinal = editedByPair.indexOfFirst { it === editedGlue }.coerceAtLeast(0)
		val glueSource =
			index.glueSources.filter { candidate ->
				index.drawableIdStrByUuid[Cmo3Import.uuidOf(candidate.targetArtMeshA_guid)] == editedGlue.meshA &&
					index.drawableIdStrByUuid[Cmo3Import.uuidOf(candidate.targetArtMeshB_guid)] == editedGlue.meshB
			}.getOrNull(ordinal)
		if (glueSource == null) {
			unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.NoMatchingSourceToReconcile)
			return false
		}
		val uidTableA = uidTableOf(editedGlue.meshA)
		val uidTableB = uidTableOf(editedGlue.meshB)
		if (uidTableA == null || uidTableB == null) {
			unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.GluedMeshHasNoUidTable)
			return false
		}
		val pairCount = editedGlue.pairs.size
		val weights = FloatArray(pairCount * 2)
		val uids = LongArray(pairCount * 2)
		for (pairIndex in 0 until pairCount) {
			val pair = editedGlue.pairs[pairIndex]
			val uidA = uidTableA.getOrNull(pair.vertexA)
			val uidB = uidTableB.getOrNull(pair.vertexB)
			if (uidA == null || uidB == null) {
				unsupported(ExportEntityCategory.Glue, subject, ExportNoticeReason.GluePairIndexesPastUidTable)
				return false
			}
			weights[pairIndex * 2] = pair.weightA
			weights[pairIndex * 2 + 1] = pair.weightB
			uids[pairIndex * 2] = uidA.toLong()
			uids[pairIndex * 2 + 1] = uidB.toLong()
		}
		glueSource.weights = weights
		editor.ensureChildSlot(glueSource, "CGlueSource", "weights", "keyforms")
		glueSource.bindVertexUids = uids
		editor.ensureChildSlot(glueSource, "CGlueSource", "bindVertexUids", "tabPosOnCanvas")
		return true
	}

	private fun uidTableOf(drawableId: String): IntArray? =
		index.drawableByIdStr[drawableId]?.let { source -> Cmo3Import.editableMeshOf(source)?.pointUid as? IntArray }

	private fun triangleEdges(indices: IntArray): ShortArray {
		val seen = LinkedHashSet<Int>()
		var triangleStart = 0
		while (triangleStart + 2 < indices.size) {
			for (cornerIndex in 0 until 3) {
				val endpointA = indices[triangleStart + cornerIndex]
				val endpointB = indices[triangleStart + (cornerIndex + 1) % 3]
				require(endpointA in 0..0xFFFF && endpointB in 0..0xFFFF) {
					"CMO3 mesh triangle vertex indices ($endpointA, $endpointB) exceed 16-bit limit (65535)"
				}
				if (endpointA == endpointB) continue
				val low = minOf(endpointA, endpointB)
				val high = maxOf(endpointA, endpointB)
				seen.add(low shl 16 or high)
			}
			triangleStart += 3
		}
		val edges = ShortArray(seen.size * 2)
		var writeIndex = 0
		for (packed in seen) {
			edges[writeIndex++] = (packed shr 16).toShort()
			edges[writeIndex++] = (packed and 0xFFFF).toShort()
		}
		return edges
	}

	private fun resizedPriorityArray(existing: Any?, count: Int, freshDefault: Byte): Any? =
		when (existing) {
			is IntArray -> IntArray(count)
			is ShortArray -> ShortArray(count)
			is FloatArray -> FloatArray(count)
			is ByteArray -> ByteArray(count) { freshDefault }
			else -> ByteArray(count) { freshDefault }
		}

	private fun storedUvsFor(source: CArtMeshSource, uvs: FloatArray): FloatArray {
		if (Cmo3Import.hasAtlasRegion(source)) {
			return uvs.copyOf()
		}
		val affine = (source.texture as? GTexture2D)?.transformImageResource01toLogical01 as? CAffine ?: return uvs.copyOf()
		val isIdentity =
			affine.m00 == 1f &&
				affine.m01 == 0f &&
				affine.m02 == 0f &&
				affine.m10 == 0f &&
				affine.m11 == 1f &&
				affine.m12 == 0f
		if (isIdentity) {
			return uvs.copyOf()
		}
		val result = FloatArray(uvs.size)
		var component = 0
		while (component + 1 < uvs.size) {
			val u = uvs[component]
			val v = uvs[component + 1]
			result[component] = affine.m00 * u + affine.m01 * v + affine.m02
			result[component + 1] = affine.m10 * u + affine.m11 * v + affine.m12
			component += 2
		}
		return result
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
}
