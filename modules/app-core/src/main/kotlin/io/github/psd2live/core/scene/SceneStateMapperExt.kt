/** RigIR extension serialization and parameter-tree mapping helpers for SceneStateMapper. */
package io.github.psd2live.core.scene

import io.github.psd2live.document.scene.SceneParameterTreeNode
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.Deformer as IrDeformer
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLabelColor
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartGroupMode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.util.IdentityWeakCache
import java.util.Base64

private const val RIG_EXT_PREFIX = "rigir_ext:"

private class CachedExt(val value: Pair<PuppetModel, List<IrDeformer.Rotation>>?)

private val extCache = IdentityWeakCache<List<String>, CachedExt>()

internal fun encodeRigExtensionsInternal(
	puppet: PuppetModel,
	virtualBones: List<IrDeformer.Rotation>,
): List<String> {
	val extParts = puppet.parts.mapNotNull { part ->
		val needsExt = part.blendShapes.isNotEmpty() || part.isSketch ||
			part.groupMode != PartGroupMode.PassThrough ||
			part.drawOrder != DEFAULT_DRAW_ORDER ||
			part.composite != PartComposite()
		if (!needsExt) null else part.copy(
			children = emptyList(),
			channelGrids = ChannelGrids.Empty,
		)
	}
	val extDeformers = puppet.deformers.mapNotNull { def ->
		when (def) {
			is Deformer.Warp -> {
				val needsExt = def.blendShapes.isNotEmpty() ||
					def.multiplyColor != ColorRgb.MultiplyIdentity ||
					def.screenColor != ColorRgb.ScreenIdentity ||
					!def.isEnabled
				if (!needsExt) null else def.copy(
					geometryGrid = null,
					channelGrids = ChannelGrids.Empty,
					bezierControlsByKey = emptyMap(),
				)
			}
			is Deformer.Rotation -> {
				val needsExt = def.blendShapes.isNotEmpty() ||
					def.handleLength != null ||
					def.multiplyColor != ColorRgb.MultiplyIdentity ||
					def.screenColor != ColorRgb.ScreenIdentity ||
					!def.isEnabled
				if (!needsExt) null else def.copy(
					geometryGrid = null,
					channelGrids = ChannelGrids.Empty,
				)
			}
		}
	}
	val extDrawables = puppet.drawables.mapNotNull { drawable ->
		val needsExt = drawable.blendShapes.isNotEmpty() || drawable.influences.isNotEmpty() ||
			drawable.textureSourceId != null ||
			drawable.multiplyColor != ColorRgb.MultiplyIdentity ||
			drawable.screenColor != ColorRgb.ScreenIdentity ||
			drawable.alphaBlendMode != AlphaBlendMode.Over ||
			drawable.culling
		// Sparse influences do not tell the vertex count they were made for, so the rest positions go along with them.
		val restMesh = drawable.mesh?.takeIf { drawable.influences.any { it.vertexIndices.isNotEmpty() } }
		if (!needsExt) null else drawable.copy(
			mesh = restMesh?.let { DrawableMesh(it.positions, FloatArray(0), IntArray(0)) },
			geometryGrid = null,
			channelGrids = ChannelGrids.Empty,
			maskedBy = emptyList(),
			userData = "",
		)
	}
	val hasParamKeys = puppet.parameters.any { it.keys != null }
	if (virtualBones.isEmpty() && puppet.bones.isEmpty() && puppet.surfaceSlices.isEmpty() &&
		!hasParamKeys && puppet.landmarks == null && !puppet.rendersFromSourceLayers &&
		extParts.isEmpty() && extDeformers.isEmpty() && extDrawables.isEmpty()
	) return emptyList()
	val minimalPuppet = PuppetModel(
		parameters = puppet.parameters,
		parts = extParts,
		deformers = extDeformers,
		drawables = extDrawables,
		rootChildren = emptyList(),
		rootPartId = null,
		bones = puppet.bones,
		surfaceSlices = puppet.surfaceSlices,
		canvasWidth = puppet.canvasWidth,
		canvasHeight = puppet.canvasHeight,
		worldOriginX = puppet.worldOriginX,
		worldOriginY = puppet.worldOriginY,
		pixelsPerUnit = puppet.pixelsPerUnit,
		rendersFromSourceLayers = puppet.rendersFromSourceLayers,
		landmarks = puppet.landmarks,
	)
	val baseIr = RigIrMapper.toIr(minimalPuppet)
	val extIr = baseIr.copy(advanced = baseIr.advanced.copy(virtualBones = virtualBones))
	val encoded = Base64.getEncoder().encodeToString(RigIrBinary.encode(extIr))
	return listOf(RIG_EXT_PREFIX + encoded)
}

internal fun decodeRigExtensionsInternal(entries: List<String>): Pair<PuppetModel, List<IrDeformer.Rotation>>? =
	extCache.getOrPut(entries) {
		val raw = entries.firstOrNull { it.startsWith(RIG_EXT_PREFIX) }?.removePrefix(RIG_EXT_PREFIX)
		val decoded = if (raw == null) null else {
			val ir = RigIrBinary.decode(Base64.getDecoder().decode(raw))
			RigIrMapper.fromIr(ir) to ir.advanced.virtualBones
		}
		CachedExt(decoded)
	}.value

internal fun toSceneParamTreeNode(node: ParameterNode): SceneParameterTreeNode = when (node) {
	is ParameterNode.Param -> SceneParameterTreeNode.ParamRef(node.id.raw)
	is ParameterNode.Group -> {
		val (colorKind, colorArgb) = when (val c = node.labelColor) {
			ParameterLabelColor.None -> null to null
			is ParameterLabelColor.Preset -> c.kind.name to null
			is ParameterLabelColor.Custom -> null to c.argb
		}
		SceneParameterTreeNode.GroupNode(
			id = node.id.raw,
			name = node.name,
			initiallyOpen = node.initiallyOpen,
			children = node.children.map(::toSceneParamTreeNode),
			labelColorKind = colorKind,
			labelColorArgb = colorArgb,
		)
	}
}

internal fun fromSceneParamTreeNode(node: SceneParameterTreeNode): ParameterNode = when (node) {
	is SceneParameterTreeNode.ParamRef -> ParameterNode.Param(ParameterId(node.id))
	is SceneParameterTreeNode.GroupNode -> {
		val color = when {
			node.labelColorKind != null -> ParameterLabelColor.Preset.Kind.entries
				.firstOrNull { it.name.equals(node.labelColorKind, ignoreCase = true) }
				?.let { ParameterLabelColor.Preset(it) }
				?: ParameterLabelColor.None
			node.labelColorArgb != null -> ParameterLabelColor.Custom(node.labelColorArgb)
			else -> ParameterLabelColor.None
		}
		ParameterNode.Group(
			id = ParameterGroupId(node.id),
			name = node.name,
			initiallyOpen = node.initiallyOpen,
			children = node.children.map(::fromSceneParamTreeNode),
			labelColor = color,
		)
	}
}
