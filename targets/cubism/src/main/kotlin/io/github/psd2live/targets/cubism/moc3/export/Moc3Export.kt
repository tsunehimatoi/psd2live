package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.canvasToParentSpaceFor
import io.github.psd2live.targets.cubism.internal.restMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.lowering.CubismLateLowering
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.moc.CanvasInfo
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.mocVersion
import io.github.psd2live.targets.cubism.runtimeTargetOfMocVersion

/**
 * Lowers a [RigIR] into a [MocDocument].
 */
public object Moc3Export {
	/** The lowered document plus whatever the lowering could not express. */
	public class Lowered(
		public val document: MocDocument,
		public val report: ExportReport,
		public val writtenIds: Moc3WrittenIds,
	)

	/** Lowers [ir] into a [MocDocument] at [version], stripping whatever that version cannot carry. */
	public fun toMocDocument(
		ir: RigIR,
		version: MocVersion = RuntimeTarget.parseOrDefault(ir.authoring.runtime).mocVersion(),
		canvasToParentSpace: CanvasToParentSpace? = null,
		options: Moc3ExportOptions = Moc3ExportOptions.Default,
	): Lowered = toMocDocumentInternal(ir, version, canvasToParentSpace, options, preLoweredSeams = null)

	internal fun toMocDocumentInternal(
		ir: RigIR,
		version: MocVersion,
		canvasToParentSpace: CanvasToParentSpace?,
		options: Moc3ExportOptions,
		preLoweredSeams: List<io.github.psd2live.targets.cubism.lowering.CubismSeamRecord>?,
	): Lowered {
		val noticeSink = Moc3ExportNotices()
		val target = runtimeTargetOfMocVersion(version)
		val effectiveIr: RigIR
		val effectiveCanvasToParent: CanvasToParentSpace?
		val seams: List<io.github.psd2live.targets.cubism.lowering.CubismSeamRecord>
		if (preLoweredSeams != null) {
			effectiveIr = ir
			effectiveCanvasToParent = canvasToParentSpace
			seams = preLoweredSeams
		} else {
			val hadNativeWork = ir.bones.isNotEmpty() || ir.surfaceSlices.isNotEmpty() || ir.meshes.any { it.influences.isNotEmpty() }
			val lateLowered = CubismLateLowering.lower(ir, target, options.enableInfluenceCompat)
			noticeSink.addStripNotices(lateLowered.notices)
			seams = lateLowered.seams
			if (hadNativeWork && canvasToParentSpace == null) {
				effectiveIr = restMeshesToCanvasSpace(lateLowered.ir, lateLowered.ir.restPose)
				effectiveCanvasToParent = canvasToParentSpaceFor(effectiveIr, effectiveIr.restPose)
			} else {
				effectiveIr = lateLowered.ir
				effectiveCanvasToParent = canvasToParentSpace
			}
		}
		val downgraded = Moc3VersionDowngrade.strip(effectiveIr, version)
		noticeSink.addStripNotices(downgraded.notices)
		val downgradedIr = downgraded.ir
		val eligibility = resolveExportEligibility(downgradedIr, effectiveCanvasToParent, options)
		val plan = Moc3IndexPlan.of(downgradedIr, eligibility.drawables, eligibility.parts)
		val context = Moc3ExportContext(downgradedIr, version, eligibility, plan, effectiveCanvasToParent, options)
		val pool = Moc3KeyformPool { parameterId -> plan.parameterIndex(parameterId) }
		val ids = Moc3ExportIds(plan, seams, noticeSink)

		val parameters = lowerParameters(context, ids)
		val renderOrderGroups = lowerRenderOrder(downgradedIr, plan)

		val loweredParts = lowerParts(context, pool, ids, noticeSink)
		val parts = loweredParts.records
		val deformers = lowerDeformers(context, pool, ids, noticeSink)
		val artMeshes = lowerArtMeshes(context, pool, ids, noticeSink)
		val glues = lowerGlues(seams, context, pool, ids, noticeSink)

		noticeSink.reportDroppedDrawables(eligibility.droppedDrawables)

		val document =
			MocDocument(
				version = version,
				canvas =
					CanvasInfo(
						pixelsPerUnit = context.pixelsPerUnit,
						originX = downgradedIr.canvas.originX,
						originY = -downgradedIr.canvas.originY,
						width = downgradedIr.canvas.width,
						height = downgradedIr.canvas.height,
					),
				parameters = parameters,
				keyformBindings = pool.bindings().associateBy { binding -> binding.index },
				parts = parts,
				deformers = deformers,
				artMeshes = artMeshes,
				glues = glues,
				renderOrderGroups = renderOrderGroups,
				offscreens =
					if (context.offscreensEnabled) {
						lowerOffscreens(downgradedIr, plan, loweredParts.keyformsByPartId, context.colorsEnabled, noticeSink)
					} else {
						emptyList()
					},
				blendShapes =
					if (version.byteValue < 4) {
						emptyList()
					} else {
						lowerBlendShapes(
							plan.drawables,
							plan.deformers,
							plan.parts,
							plan.parameters,
							plan,
							context.canvas,
							{ parentId -> context.spaceOfParent(parentId) },
							{ rotation -> context.rotationScaleFactorFor(rotation) },
							context.colorsEnabled,
							noticeSink,
						)
					},
			)
		return Lowered(document, noticeSink.report(), ids.writtenIds())
	}

	/** Lowers [ir] and bakes it to `.moc3` bytes. */
	public fun write(
		ir: RigIR,
		version: MocVersion = RuntimeTarget.parseOrDefault(ir.authoring.runtime).mocVersion(),
		canvasToParentSpace: CanvasToParentSpace? = null,
		options: Moc3ExportOptions = Moc3ExportOptions.Default,
	): Pair<ByteArray, ExportReport> {
		val lowered = toMocDocument(ir, version, canvasToParentSpace, options)
		return Moc3.write(lowered.document) to lowered.report
	}

	/** The pixels-per-unit a bake of [ir] should carry. */
	public fun mocPixelsPerUnitFor(ir: RigIR): Float {
		ir.canvas.pixelsPerUnit?.let { recorded -> return recorded }
		return ir.canvas.width.takeIf { width -> width > 0f } ?: 1f
	}
}

/** Inverts a drawable's canvas-space rest mesh into its parent deformer's space. */
public typealias CanvasToParentSpace = (drawable: String, positions: FloatArray) -> FloatArray?
