/** Entry point for mapping a decoded MOC3 document and optional cdi3 display info into RigIR. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Authoring
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.partByMesh
import io.github.psd2live.targets.cubism.internal.withChannelsCompacted
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismSeamLifter
import io.github.psd2live.targets.cubism.moc3.format.MocDocument
import io.github.psd2live.targets.cubism.moc3.format.json.Cdi3Json
import io.github.psd2live.targets.cubism.runtimeTargetOfMocVersion

/**
 * Maps a decoded MOC3 document plus its optional cdi3 display info into [RigIR].
 */
public object Moc3Import {
	public fun toIr(
		document: MocDocument,
		runtimeTarget: RuntimeTarget,
	): RigIR = toIr(document, displayInfo = null, runtimeTarget = runtimeTarget, compactChannels = true)

	public fun toIr(
		document: MocDocument,
		displayInfo: Cdi3Json? = null,
		runtimeTarget: RuntimeTarget? = null,
		compactChannels: Boolean = true,
	): RigIR {
		val context = Moc3ImportContext(document, displayInfo)

		val parameters = importParameters(context)
		val parameterLinks = importParameterLinks(context)
		val parameterTree = importParameterTree(context)
		val deformers = importDeformers(context)
		val drawables = importDrawables(context)
		val seamRecords = importSeamRecords(context)

		val renderRoot = importRenderRoot(context)
		val panelIndexByDrawable = panelIndexesFrom(renderRoot)
		val importedParts = importParts(context, panelIndexByDrawable)

		val orderedDrawables =
			CubismSeamLifter.lift(
				drawables.sortedByDescending { drawable -> panelIndexByDrawable[drawable.id] ?: Int.MAX_VALUE },
				seamRecords,
			)

		val target = runtimeTarget ?: runtimeTargetOfMocVersion(document.version)
		val model =
			RigIR(
				canvas =
					Canvas(
						width = context.canvas?.width ?: 0f,
						height = context.canvas?.height ?: 0f,
						originX = context.canvasOriginX,
						originY = -context.canvasOriginY,
						pixelsPerUnit = context.canvas?.pixelsPerUnit,
					),
				parameters = parameters,
				parameterLinks = parameterLinks,
				parameterTree = parameterTree,
				parts = importedParts.records,
				rootChildren = importedParts.rootChildren,
				rootPart = null,
				deformers = deformers,
				meshes = orderedDrawables,
				glues = emptyList(),
				authoring = Authoring(runtime = target.name),
			)
		val withDeformerParts =
			if (deformers.isNotEmpty() && deformers.all { deformer -> deformer.part == null }) {
				model.copy(deformers = inferDeformerParts(deformers, orderedDrawables, model.partByMesh()))
			} else {
				model
			}
		val withRenderRoot =
			if (renderRoot != null) {
				withDeformerParts.copy(renderRoot = renderRoot)
			} else {
				withDeformerParts.withDerivedRenderRoot()
			}
		return if (compactChannels) withRenderRoot.withChannelsCompacted() else withRenderRoot
	}

	public fun fromMocDocument(
		mocDocument: MocDocument,
		displayInfo: Cdi3Json?,
		compactChannels: Boolean = true,
	): RigIR = toIr(mocDocument, displayInfo, runtimeTarget = null, compactChannels = compactChannels)
}
