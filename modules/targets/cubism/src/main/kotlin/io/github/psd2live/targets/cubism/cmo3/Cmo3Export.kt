/** Lowers an edited RigIR back onto a retained CMO3 model graph and reconciles differences. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.DeformerField
import io.github.psd2live.targets.cubism.DrawableField
import io.github.psd2live.targets.cubism.EntityDiff
import io.github.psd2live.targets.cubism.ExportFormat
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.GlueDiff
import io.github.psd2live.targets.cubism.GlueField
import io.github.psd2live.targets.cubism.ParameterField
import io.github.psd2live.targets.cubism.ParameterGroupField
import io.github.psd2live.targets.cubism.PartField
import io.github.psd2live.targets.cubism.RigDiff
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.edit
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.diffRigs
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.lowering.CubismLateLowering
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord

/** Lowers an edited [RigIR] back onto the retained CMO3 graph it was imported from. */
public object Cmo3Export {
	private val ALL_DRAWABLE_FIELDS =
		setOf(
			DrawableField.NAME,
			DrawableField.PARENT_DEFORMER,
			DrawableField.BLEND_MODE,
			DrawableField.ALPHA_BLEND_MODE,
			DrawableField.MASKED_BY,
			DrawableField.INVERT_MASK,
			DrawableField.CULLING,
			DrawableField.VISIBLE,
			DrawableField.SELECTABLE,
			DrawableField.USER_DATA,
			DrawableField.MESH_TOPOLOGY,
			DrawableField.GEOMETRY,
			DrawableField.CHANNELS,
			DrawableField.STATICS,
			DrawableField.BLEND_SHAPES,
		)

	private val ALL_PART_FIELDS = PartField.entries.toSet()

	private val ALL_WARP_FIELDS = DeformerField.entries.toSet() - DeformerField.KIND - DeformerField.BASE_ANGLE - DeformerField.HANDLE_LENGTH

	private val ALL_ROTATION_FIELDS =
		DeformerField.entries.toSet() - DeformerField.KIND - DeformerField.LATTICE - DeformerField.QUAD_TRANSFORM

	private val ALL_GLUE_FIELDS = GlueField.entries.toSet()

	internal fun apply(
		edited: RigIR,
		target: Cmo3Model,
		drawableTextureBindings: Map<String, Cmo3DrawableTextureBinding> = emptyMap(),
		recomposedPages: List<Cmo3Conversion.AtlasPage> = emptyList(),
		tileRasters: (String) -> RasterImage? = { null },
		nowMillis: Long = 0L,
		modelThumbnail: RasterImage? = null,
		enableInfluenceCompat: Boolean = true,
		preLoweredSeams: List<CubismSeamRecord>? = null,
		freshBase: Cmo3CanvasBase? = null,
	): ExportReport {
		val modelSource = target.root as? CModelSource ?: error("CMO3 model root is not a CModelSource")
		val baseline = Cmo3Import.fromModelSource(modelSource)
		val baselineSeams = Cmo3Import.readSeamRecords(modelSource)
		val notices = ArrayList<ExportNotice>()
		val effectiveEdited: RigIR
		val effectiveSeams: List<CubismSeamRecord>
		if (preLoweredSeams != null) {
			effectiveEdited = edited
			effectiveSeams = preLoweredSeams
		} else {
			val lowered = CubismLateLowering.lower(
				edited,
				RuntimeTarget.parseOrDefault(edited.authoring.runtime),
				enableInfluenceCompat,
			)
			notices.addAll(lowered.notices)
			effectiveEdited = lowered.ir
			effectiveSeams = lowered.seams
		}
		val diff = diffRigs(baseline, effectiveEdited, baselineSeams, effectiveSeams)
		val glueOrderUnchanged = baselineSeams.map { it.meshA to it.meshB } == effectiveSeams.map { it.meshA to it.meshB }
		if (diff.isEmpty && baseline.authoring.paths == effectiveEdited.authoring.paths && glueOrderUnchanged) {
			return ExportReport(ExportFormat.Cmo3, notices)
		}
		val canvasBase = freshBase ?: Cmo3CanvasBase(effectiveEdited, opened = baseline)
		val editor = target.edit()
		val webResult = Cmo3AtlasWebLowering(target, modelSource, baseline, effectiveEdited, editor, tileRasters, nowMillis).reconcile(recomposedPages)
		val pagesRecomposed = webResult.pagesRecomposed
		if (modelThumbnail != null) {
			(modelSource.textureManager as? CTextureManager)?.let { textureManager ->
				Cmo3RetainedLayerWeb(target, textureManager, editor, effectiveEdited, tileRasters, nowMillis).replaceModelIcons(modelSource, modelThumbnail)
			}
		}
		val bindings =
			if (webResult.mintedBindings.isEmpty()) {
				drawableTextureBindings
			} else {
				webResult.mintedBindings + drawableTextureBindings
			}

		var anyDeleted = webResult.pruneNeeded
		var structural =
			Cmo3StructureLowering(
				modelSource,
				Cmo3GraphIndex(modelSource),
				editor,
				effectiveEdited,
				canvasBase,
				notices,
				bindings,
				effectiveSeams,
			)

		fun refreshedStructural(): Cmo3StructureLowering {
			anyDeleted = anyDeleted || structural.deletedAnything
			return Cmo3StructureLowering(
				modelSource,
				Cmo3GraphIndex(modelSource),
				editor,
				effectiveEdited,
				canvasBase,
				notices,
				bindings,
				effectiveSeams,
			)
		}

		val editedParameterById = effectiveEdited.parameters.associateBy(Parameter::id)
		val editedPartById = effectiveEdited.parts.associateBy(Part::id)
		val editedDeformerById = effectiveEdited.deformers.associateBy(Deformer::id)
		val editedDrawableById = effectiveEdited.meshes.associateBy(Mesh::id)
		val synthesizedParameters = HashSet<String>()
		val synthesizedGroups = HashSet<String>()
		val synthesizedParts = HashSet<String>()
		val synthesizedDeformers = HashSet<String>()
		val synthesizedDrawables = HashSet<String>()
		val synthesizedGlues = HashSet<Triple<String, String, Int>>()
		for (entityDiff in diff.parameters) {
			when (entityDiff) {
				is EntityDiff.Created ->
					editedParameterById[entityDiff.id]?.let { parameter ->
						if (structural.synthesizeParameter(parameter)) {
							synthesizedParameters.add(entityDiff.id)
						}
					}
				is EntityDiff.Deleted -> structural.deleteParameter(entityDiff.id)
				is EntityDiff.Changed -> Unit
			}
		}
		for (entityDiff in diff.parameterGroups) {
			when (entityDiff) {
				is EntityDiff.Created ->
					if (structural.synthesizeParameterGroup(entityDiff.id)) {
						synthesizedGroups.add(entityDiff.id)
					}
				is EntityDiff.Deleted -> structural.deleteParameterGroup(entityDiff.id)
				is EntityDiff.Changed -> Unit
			}
		}
		for (entityDiff in diff.parts) {
			when (entityDiff) {
				is EntityDiff.Created ->
					editedPartById[entityDiff.id]?.let { part ->
						if (structural.synthesizePart(part)) {
							synthesizedParts.add(entityDiff.id)
						}
					}
				is EntityDiff.Deleted -> structural.deletePart(entityDiff.id)
				is EntityDiff.Changed -> Unit
			}
		}
		for (entityDiff in diff.deformers) {
			when (entityDiff) {
				is EntityDiff.Created ->
					editedDeformerById[entityDiff.id]?.let { deformer ->
						if (structural.synthesizeDeformer(deformer)) {
							synthesizedDeformers.add(entityDiff.id)
						}
					}
				is EntityDiff.Deleted -> structural.deleteDeformer(entityDiff.id)
				is EntityDiff.Changed -> Unit
			}
		}
		structural = refreshedStructural()
		for (entityDiff in diff.drawables) {
			when (entityDiff) {
				is EntityDiff.Created ->
					editedDrawableById[entityDiff.id]?.let { drawable ->
						if (structural.synthesizeDrawable(drawable)) {
							synthesizedDrawables.add(entityDiff.id)
						}
					}
				is EntityDiff.Deleted -> structural.deleteDrawable(entityDiff.id)
				is EntityDiff.Changed -> Unit
			}
		}
		structural = refreshedStructural()
		val editedGluesByPair = effectiveSeams.groupBy { glue -> glue.meshA to glue.meshB }
		for (glueDiff in diff.glues) {
			when (glueDiff) {
				is GlueDiff.Created ->
					editedGluesByPair[glueDiff.meshA to glueDiff.meshB]?.getOrNull(glueDiff.ordinal)?.let { glue ->
						if (structural.synthesizeGlue(glue, glueDiff.ordinal)) {
							synthesizedGlues.add(Triple(glueDiff.meshA, glueDiff.meshB, glueDiff.ordinal))
						}
					}
				is GlueDiff.Deleted -> structural.deleteGlue(glueDiff.meshA, glueDiff.meshB, glueDiff.ordinal)
				is GlueDiff.Changed -> Unit
			}
		}
		anyDeleted = anyDeleted || structural.deletedAnything

		val upgradedDiff =
			RigDiff(
				parameters =
					diff.parameters.mapNotNull { entityDiff ->
						when {
							entityDiff is EntityDiff.Created && entityDiff.id in synthesizedParameters ->
								EntityDiff.Changed(entityDiff.id, setOf(ParameterField.NAME, ParameterField.RANGE, ParameterField.REPEAT))
							entityDiff is EntityDiff.Deleted -> null
							else -> entityDiff
						}
					},
				parameterGroups =
					diff.parameterGroups.mapNotNull { entityDiff ->
						when {
							entityDiff is EntityDiff.Created && entityDiff.id in synthesizedGroups ->
								EntityDiff.Changed(
									entityDiff.id,
									setOf(
										ParameterGroupField.NAME,
										ParameterGroupField.INITIALLY_OPEN,
										ParameterGroupField.CHILDREN,
										ParameterGroupField.LABEL_COLOR,
									),
								)
							entityDiff is EntityDiff.Deleted -> null
							else -> entityDiff
						}
					},
				parts =
					diff.parts.mapNotNull { entityDiff ->
						when {
							entityDiff is EntityDiff.Created && entityDiff.id in synthesizedParts ->
								EntityDiff.Changed(entityDiff.id, ALL_PART_FIELDS)
							entityDiff is EntityDiff.Deleted -> null
							else -> entityDiff
						}
					},
				deformers =
					diff.deformers.mapNotNull { entityDiff ->
						when {
							entityDiff is EntityDiff.Created && entityDiff.id in synthesizedDeformers ->
								EntityDiff.Changed(
									entityDiff.id,
									if (editedDeformerById[entityDiff.id] is Deformer.Warp) ALL_WARP_FIELDS else ALL_ROTATION_FIELDS,
								)
							entityDiff is EntityDiff.Deleted -> null
							else -> entityDiff
						}
					},
				drawables =
					diff.drawables.mapNotNull { entityDiff ->
						when {
							entityDiff is EntityDiff.Created && entityDiff.id in synthesizedDrawables ->
								EntityDiff.Changed(entityDiff.id, ALL_DRAWABLE_FIELDS)
							entityDiff is EntityDiff.Deleted -> null
							else -> entityDiff
						}
					},
				glues =
					diff.glues.mapNotNull { glueDiff ->
						when {
							glueDiff is GlueDiff.Created &&
								Triple(glueDiff.meshA, glueDiff.meshB, glueDiff.ordinal) in synthesizedGlues ->
								GlueDiff.Changed(glueDiff.meshA, glueDiff.meshB, glueDiff.ordinal, ALL_GLUE_FIELDS)
							glueDiff is GlueDiff.Deleted -> null
							else -> glueDiff
						}
					},
				atlasTiles = diff.atlasTiles,
				document = diff.document,
			)

		val lowering =
			Cmo3PropertyLowering(
				target = target,
				index = Cmo3GraphIndex(modelSource),
				editor = editor,
				baseline = baseline,
				edited = effectiveEdited,
				canvasBase = canvasBase,
				notices = notices,
				pagesRecomposed = pagesRecomposed,
				reconciledTileIds = webResult.reconciledTileIds,
				editedSeams = effectiveSeams,
			)
		lowering.lowerParameters(upgradedDiff.parameters)
		lowering.lowerParameterGroups(upgradedDiff.parameterGroups)
		lowering.lowerDeformers(upgradedDiff.deformers)
		lowering.lowerParts(upgradedDiff.parts)
		lowering.lowerDrawables(upgradedDiff.drawables)
		lowering.flushWeldNotice()
		lowering.lowerGlues(upgradedDiff.glues)
		lowering.lowerAtlasTiles(upgradedDiff.atlasTiles)
		lowering.lowerDocument(upgradedDiff.document)
		refreshedStructural().preserveGlueEvaluationOrder()
		Cmo3DeformPaths.write(effectiveEdited, baseline, Cmo3GraphIndex(modelSource), editor)

		if (anyDeleted) {
			editor.pruneUnreachableShared()
		}
		return ExportReport(ExportFormat.Cmo3, notices)
	}
}
