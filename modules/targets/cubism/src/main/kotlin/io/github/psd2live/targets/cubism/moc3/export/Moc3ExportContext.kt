/**
 * Derived read-only export context shared by MOC3 lowering producers (canvas mapping,
 * version feature flags, parent coordinate spaces, and index plan).
 */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions
import io.github.psd2live.targets.cubism.moc3.MocCanvasMapping
import io.github.psd2live.targets.cubism.moc3.PointSpace
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.rotationAncestorsById
import io.github.psd2live.targets.cubism.moc3.rotationScaleFactor

/** Everything the export producers derive from a rig before any of them writes a record. */
internal class Moc3ExportContext(
	val ir: RigIR,
	val version: MocVersion,
	val eligibility: Moc3ExportEligibility,
	val plan: Moc3IndexPlan,
	val canvasToParentSpace: CanvasToParentSpace?,
	options: Moc3ExportOptions = Moc3ExportOptions.Default,
) {
	val pixelsPerUnit: Float =
		options.pixelsPerUnitOverride?.takeIf { override -> override > 0f }
			?: Moc3Export.mocPixelsPerUnitFor(ir)

	val canvas: MocCanvasMapping = MocCanvasMapping(pixelsPerUnit, ir.canvas.originX, -ir.canvas.originY)

	val colorsEnabled: Boolean = version.byteValue >= 4

	val offscreensEnabled: Boolean = version.byteValue >= 6

	val extendedBlendEnabled: Boolean = version.byteValue >= 6

	private val rotationAncestors: Map<String, Boolean> = rotationAncestorsById(plan.deformers)

	val partByDrawable: Map<String, String?> get() = eligibility.partByDrawable

	val partParentById: Map<String, String> get() = eligibility.partParentById

	fun spaceOfParent(parentId: String?): PointSpace {
		val index = plan.deformerIndex(parentId)
		return when (plan.deformers.getOrNull(index)) {
			is Deformer.Warp -> PointSpace.WarpLattice
			is Deformer.Rotation -> PointSpace.RotationLocal
			null -> PointSpace.ModelRoot
		}
	}

	fun rotationScaleFactorFor(rotation: Deformer.Rotation): Float =
		rotationScaleFactor(rotationAncestors[rotation.id] ?: false, canvas)
}
