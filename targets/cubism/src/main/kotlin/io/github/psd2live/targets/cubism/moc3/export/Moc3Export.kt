package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.moc.CanvasInfo
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.mocVersion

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
	): Lowered {
		val noticeSink = Moc3ExportNotices()
		val downgraded = Moc3VersionDowngrade.strip(ir, version)
		noticeSink.addStripNotices(downgraded.notices)
		val downgradedIr = downgraded.ir
		val eligibility = resolveExportEligibility(downgradedIr, canvasToParentSpace, options)
		val plan = Moc3IndexPlan.of(downgradedIr, eligibility.drawables, eligibility.parts)
		val context = Moc3ExportContext(downgradedIr, version, eligibility, plan, canvasToParentSpace, options)
		val pool = Moc3KeyformPool { parameterId -> plan.parameterIndex(parameterId) }
		val ids = Moc3ExportIds(plan, downgradedIr.glues, noticeSink)

		val parameters = lowerParameters(context, ids)
		val renderOrderGroups = lowerRenderOrder(downgradedIr, plan)

		val loweredParts = lowerParts(context, pool, ids, noticeSink)
		val parts = loweredParts.records
		val deformers = lowerDeformers(context, pool, ids, noticeSink)
		val artMeshes = lowerArtMeshes(context, pool, ids, noticeSink)
		val glues = lowerGlues(downgradedIr, context, pool, ids, noticeSink)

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
