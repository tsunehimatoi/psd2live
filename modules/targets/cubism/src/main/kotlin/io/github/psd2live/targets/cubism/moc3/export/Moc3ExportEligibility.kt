/** Resolves which RigIR drawables and parts are eligible for MOC3 export and records dropped reasons. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.compile.RigIrVisibility
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions

/** Which of a rig's objects an export actually writes, and why the rest were left out. */
internal class Moc3ExportEligibility(
	val drawables: List<Mesh>,
	val parts: Set<String>,
	val partByDrawable: Map<String, String?>,
	val partParentById: Map<String, String>,
	val droppedDrawables: Map<String, ExportNoticeReason>,
)

/** Decides which objects of [ir] the export can write, sharing visibility rules with [RigIrVisibility]. */
internal fun resolveExportEligibility(
	ir: RigIR,
	canvasToParentSpace: CanvasToParentSpace?,
	options: Moc3ExportOptions = Moc3ExportOptions.Default,
): Moc3ExportEligibility {
	val preExcluded = ir.meshes.mapNotNullTo(LinkedHashSet()) { mesh ->
		mesh.id.takeIf {
			mesh.geometry == null || (mesh.offsets == null && mesh.parent != null && canvasToParentSpace == null)
		}
	}
	val visibility = RigIrVisibility.resolve(
		ir,
		RigIrVisibility.Options(
			hiddenParts = options.exportHiddenParts,
			hiddenMeshes = options.exportHiddenDrawables,
			guideParts = options.exportGuideImageParts,
		),
		preExcludedMeshes = preExcluded,
	)
	val partByDrawable = visibility.partByDrawable
	val partParentById = HashMap<String, String>()
	for (part in ir.parts) {
		for (child in part.children) {
			if (child is ChildRef.PartRef) {
				partParentById[child.id] = part.id
			}
		}
	}
	val dropped = LinkedHashMap<String, ExportNoticeReason>()
	for (mesh in ir.meshes) {
		val visReason = visibility.omittedMeshes[mesh.id]
		when {
			visReason == RigIrVisibility.OmissionReason.GUIDE_PART ->
				dropped[mesh.id] = ExportNoticeReason.SketchPartIsNotRuntimeContent
			mesh.geometry == null ->
				dropped[mesh.id] = ExportNoticeReason.DrawableHasNoMesh
			mesh.offsets == null && mesh.parent != null && canvasToParentSpace == null ->
				dropped[mesh.id] = ExportNoticeReason.UnkeyedDrawableUnderDeformerHasNoParentGeometry
			visReason == RigIrVisibility.OmissionReason.HIDDEN_PART ->
				dropped[mesh.id] = ExportNoticeReason.HiddenPartOmittedByExportOption
			visReason == RigIrVisibility.OmissionReason.HIDDEN_MESH ->
				dropped[mesh.id] = ExportNoticeReason.HiddenDrawableOmittedByExportOption
		}
	}
	return Moc3ExportEligibility(
		drawables = ir.meshes.filter { mesh -> mesh.id !in dropped },
		parts = visibility.keptParts,
		partByDrawable = partByDrawable,
		partParentById = partParentById,
		droppedDrawables = dropped,
	)
}
