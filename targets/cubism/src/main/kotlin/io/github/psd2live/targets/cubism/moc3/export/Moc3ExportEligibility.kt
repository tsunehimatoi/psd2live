package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.internal.partByMesh
import io.github.psd2live.targets.cubism.moc3.Moc3ExportOptions

/** Which of a rig's objects an export actually writes, and why the rest were left out. */
internal class Moc3ExportEligibility(
	val drawables: List<Mesh>,
	val parts: Set<String>,
	val partByDrawable: Map<String, String?>,
	val partParentById: Map<String, String>,
	val droppedDrawables: Map<String, ExportNoticeReason>,
)

/** Decides which objects of [ir] the export can write. */
internal fun resolveExportEligibility(
	ir: RigIR,
	canvasToParentSpace: CanvasToParentSpace?,
	options: Moc3ExportOptions = Moc3ExportOptions.Default,
): Moc3ExportEligibility {
	val sketchParts =
		if (options.exportGuideImageParts) {
			emptySet()
		} else {
			partSubtree(ir, ir.parts.filter { part -> part.sketch })
		}
	val hiddenParts =
		if (options.exportHiddenParts) {
			emptySet()
		} else {
			partSubtree(ir, ir.parts.filter { part -> !part.visible })
		}
	val exportableParts =
		ir.parts.mapNotNullTo(LinkedHashSet()) { part ->
			part.id.takeIf { it !in sketchParts && it !in hiddenParts }
		}
	val partByDrawable = ir.partByMesh()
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
		if (partByDrawable[mesh.id] in sketchParts) {
			dropped[mesh.id] = ExportNoticeReason.SketchPartIsNotRuntimeContent
		} else if (mesh.geometry == null) {
			dropped[mesh.id] = ExportNoticeReason.DrawableHasNoMesh
		} else if (mesh.offsets == null && mesh.parent != null && canvasToParentSpace == null) {
			dropped[mesh.id] = ExportNoticeReason.UnkeyedDrawableUnderDeformerHasNoParentGeometry
		} else if (partByDrawable[mesh.id] in hiddenParts) {
			dropped[mesh.id] = ExportNoticeReason.HiddenPartOmittedByExportOption
		} else if (!options.exportHiddenDrawables && !mesh.visible) {
			dropped[mesh.id] = ExportNoticeReason.HiddenDrawableOmittedByExportOption
		}
	}
	if (dropped.isNotEmpty()) {
		val masksOfSurvivors = LinkedHashSet<String>()
		for (mesh in ir.meshes) {
			if (mesh.id !in dropped) {
				masksOfSurvivors.addAll(mesh.maskedBy)
			}
		}
		for (maskId in masksOfSurvivors) {
			if (dropped[maskId] == ExportNoticeReason.HiddenDrawableOmittedByExportOption) {
				dropped.remove(maskId)
			}
		}
	}
	return Moc3ExportEligibility(
		drawables = ir.meshes.filter { mesh -> mesh.id !in dropped },
		parts = exportableParts,
		partByDrawable = partByDrawable,
		partParentById = partParentById,
		droppedDrawables = dropped,
	)
}

private fun partSubtree(ir: RigIR, roots: List<Part>): Set<String> {
	if (roots.isEmpty()) {
		return emptySet()
	}
	val partsById = ir.parts.associateBy { part -> part.id }
	val omitted = LinkedHashSet<String>()
	val pending = ArrayDeque(roots.map { part -> part.id })
	while (pending.isNotEmpty()) {
		val partId = pending.removeFirst()
		if (!omitted.add(partId)) {
			continue
		}
		for (child in partsById[partId]?.children.orEmpty()) {
			if (child is ChildRef.PartRef) {
				pending.addLast(child.id)
			}
		}
	}
	return omitted
}
