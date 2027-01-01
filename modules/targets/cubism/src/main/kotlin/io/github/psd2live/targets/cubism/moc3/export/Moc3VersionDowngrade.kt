/** Strips RigIR features unsupported by a target MOC3 version or CMO3 runtime target. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.AlphaBlend
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.activeComposite
import io.github.psd2live.targets.cubism.internal.isIsolated
import io.github.psd2live.targets.cubism.internal.isLegacy
import io.github.psd2live.targets.cubism.internal.varies
import io.github.psd2live.targets.cubism.internal.without
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.format.moc.Section
import io.github.psd2live.targets.cubism.nearestLegacyBlendMode
import io.github.psd2live.targets.cubism.runtimeTargetOfMocVersion

/**
 * Removes from a copy of the rig everything the export target's runtime cannot load.
 */
public object Moc3VersionDowngrade {
	/** A rig reduced to a target's capabilities, plus what that cost. */
	public class Stripped(public val ir: RigIR, public val notices: List<ExportNotice>)

	/** Strips [ir] down to what moc [version] can carry. */
	public fun strip(ir: RigIR, version: MocVersion): Stripped {
		val target = runtimeTargetOfMocVersion(version)
		return stripUnsupported(ir, RuntimeFeature.entries.filterNot { feature -> carries(feature, version) && target.supports(feature) })
	}

	/** Uses the editor's SDK feature ladder for a CMO3 project export. */
	public fun stripForCmo3(ir: RigIR, target: RuntimeTarget): Stripped =
		stripUnsupported(ir, RuntimeFeature.entries.filterNot(target::supports))

	private fun stripUnsupported(ir: RigIR, unsupported: List<RuntimeFeature>): Stripped {
		if (unsupported.isEmpty()) {
			return Stripped(ir, emptyList())
		}
		val notices = ArrayList<ExportNotice>()
		var stripped = ir

		fun report(feature: RuntimeFeature, subjects: List<String>) {
			if (subjects.isNotEmpty()) {
				notices.add(ExportNotice.FeatureStripped(feature, subjects))
			}
		}

		for (feature in unsupported) {
			stripped =
				when (feature) {
					RuntimeFeature.WarpQuadTransform -> stripQuadTransform(stripped, ::report)
					RuntimeFeature.MeshWarpBlendShapes -> stripMeshWarpBlendShapes(stripped, ::report)
					RuntimeFeature.BlendShapeParameters -> stripBlendShapeParameters(stripped, ::report)
					RuntimeFeature.MultiplyColor ->
						stripColorChannel(stripped, Channel.MULTIPLY_COLOR, Rgb.White, ::report)
					RuntimeFeature.ScreenColor ->
						stripColorChannel(stripped, Channel.SCREEN_COLOR, Rgb.Black, ::report)
					RuntimeFeature.ExtendedBlendShapes -> stripExtendedBlendShapes(stripped, ::report)
					RuntimeFeature.ExtendedBlendModes -> stripExtendedBlendModes(stripped, ::report)
					RuntimeFeature.PartComposite -> stripPartComposites(stripped, ::report)
					RuntimeFeature.ReversedMask -> stripReversedMasks(stripped, ::report)
					RuntimeFeature.ParameterRepeat -> stripParameterRepeat(stripped, ::report)
					RuntimeFeature.MotionSync, RuntimeFeature.ArtPath -> stripped
				}
		}
		return Stripped(stripped, notices)
	}

	private fun stripReversedMasks(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val meshes = ir.meshes.map { mesh ->
			if (!mesh.invertMask) mesh else {
				affected.add(mesh.name)
				mesh.copy(invertMask = false)
			}
		}
		val parts = ir.parts.map { part ->
			if (!part.isIsolated || !part.composite.invertMask) part else {
				affected.add(part.name)
				part.copy(composite = part.composite.copy(invertMask = false))
			}
		}
		report(RuntimeFeature.ReversedMask, affected)
		return if (affected.isEmpty()) ir else ir.copy(meshes = meshes, parts = parts)
	}

	private fun stripParameterRepeat(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val parameters = ir.parameters.map { parameter ->
			if (!parameter.repeat) parameter else {
				affected.add(parameter.id)
				parameter.copy(repeat = false)
			}
		}
		report(RuntimeFeature.ParameterRepeat, affected)
		return if (affected.isEmpty()) ir else ir.copy(parameters = parameters)
	}

	private fun carries(feature: RuntimeFeature, version: MocVersion): Boolean =
		when (feature) {
			RuntimeFeature.WarpQuadTransform -> Section.WARP_MODE.indexIn(version) >= 0
			RuntimeFeature.MeshWarpBlendShapes -> Section.BLENDSHAPE_MESH_OBJECT.indexIn(version) >= 0
			RuntimeFeature.BlendShapeParameters -> Section.PARAM_TYPE.indexIn(version) >= 0
			RuntimeFeature.MultiplyColor, RuntimeFeature.ScreenColor -> Section.COLOR_MULTIPLY_R.indexIn(version) >= 0
			RuntimeFeature.ExtendedBlendShapes -> Section.BLENDSHAPE_ROTATION_OBJECT.indexIn(version) >= 0
			RuntimeFeature.ExtendedBlendModes -> Section.ARTMESH_EXTENDED_BLEND.indexIn(version) >= 0
			RuntimeFeature.PartComposite -> Section.OFFSCREEN_OWNER_PART.indexIn(version) >= 0
			RuntimeFeature.ParameterRepeat -> Section.PARAM_REPEAT.indexIn(version) >= 0
			RuntimeFeature.ReversedMask -> true
			RuntimeFeature.MotionSync, RuntimeFeature.ArtPath -> true
		}

	private fun stripQuadTransform(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val deformers =
			ir.deformers.map { deformer ->
				if (deformer is Deformer.Warp && deformer.bilinear) {
					affected.add(deformer.name)
					deformer.copy(bilinear = false)
				} else {
					deformer
				}
			}
		report(RuntimeFeature.WarpQuadTransform, affected)
		return if (affected.isEmpty()) ir else ir.copy(deformers = deformers)
	}

	private fun stripMeshWarpBlendShapes(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val meshes =
			ir.meshes.map { mesh ->
				if (mesh.shapes.isEmpty()) {
					mesh
				} else {
					affected.add(mesh.name)
					mesh.copy(shapes = emptyList())
				}
			}
		val deformers =
			ir.deformers.map { deformer ->
				if (deformer is Deformer.Warp && deformer.shapes.isNotEmpty()) {
					affected.add(deformer.name)
					deformer.copy(shapes = emptyList())
				} else {
					deformer
				}
			}
		report(RuntimeFeature.MeshWarpBlendShapes, affected)
		return if (affected.isEmpty()) ir else ir.copy(meshes = meshes, deformers = deformers)
	}

	internal fun stripSeams(
		seams: List<CubismSeamRecord>,
		target: RuntimeTarget,
	): Pair<List<CubismSeamRecord>, List<ExportNotice>> {
		if (seams.isEmpty() || target.supports(RuntimeFeature.ExtendedBlendShapes)) return seams to emptyList()
		val affected = ArrayList<String>()
		val stripped = seams.map { seam ->
			if (seam.shapes.isEmpty()) seam else {
				affected.add(seam.id ?: "${seam.meshA}:${seam.meshB}")
				seam.copy(shapes = emptyList())
			}
		}
		if (affected.isEmpty()) return seams to emptyList()
		return stripped to listOf(ExportNotice.FeatureStripped(RuntimeFeature.ExtendedBlendShapes, affected))
	}

	private fun stripExtendedBlendShapes(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val deformers =
			ir.deformers.map { deformer ->
				if (deformer is Deformer.Rotation && deformer.shapes.isNotEmpty()) {
					affected.add(deformer.name)
					deformer.copy(shapes = emptyList())
				} else {
					deformer
				}
			}
		val parts =
			ir.parts.map { part ->
				if (part.shapes.isEmpty()) {
					part
				} else {
					affected.add(part.name)
					part.copy(shapes = emptyList())
				}
			}
		report(RuntimeFeature.ExtendedBlendShapes, affected)
		return if (affected.isEmpty()) ir else ir.copy(deformers = deformers, parts = parts)
	}

	private fun stripBlendShapeParameters(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val parameters =
			ir.parameters.map { parameter: Parameter ->
				if (parameter.blend) {
					affected.add(parameter.id)
					parameter.copy(blend = false)
				} else {
					parameter
				}
			}
		report(RuntimeFeature.BlendShapeParameters, affected)
		return if (affected.isEmpty()) ir else ir.copy(parameters = parameters)
	}

	private fun stripColorChannel(
		ir: RigIR,
		channel: Channel,
		identity: Rgb,
		report: Reporter,
	): RigIR {
		val isMultiply = channel == Channel.MULTIPLY_COLOR
		val identityValue = ChannelValue.Color(identity)
		val affected = ArrayList<String>()

		fun tints(staticColor: Rgb, channels: Channels): Boolean =
			staticColor != identity || channels.varies(channel, identityValue)

		val meshes =
			ir.meshes.map { mesh: Mesh ->
				val staticColor = if (isMultiply) mesh.multiply else mesh.screen
				if (!tints(staticColor, mesh.channels)) {
					mesh
				} else {
					affected.add(mesh.name)
					mesh
						.copy(channels = mesh.channels.without(channel))
						.let { if (isMultiply) it.copy(multiply = identity) else it.copy(screen = identity) }
				}
			}
		val deformers =
			ir.deformers.map { deformer ->
				val staticColor = if (isMultiply) deformer.multiply else deformer.screen
				if (!tints(staticColor, deformer.channels)) {
					deformer
				} else {
					affected.add(deformer.name)
					val channels = deformer.channels.without(channel)
					when (deformer) {
						is Deformer.Warp ->
							if (isMultiply) {
								deformer.copy(channels = channels, multiply = identity)
							} else {
								deformer.copy(channels = channels, screen = identity)
							}
						is Deformer.Rotation ->
							if (isMultiply) {
								deformer.copy(channels = channels, multiply = identity)
							} else {
								deformer.copy(channels = channels, screen = identity)
							}
					}
				}
			}
		val parts =
			ir.parts.map { part: Part ->
				val composite = part.activeComposite ?: return@map part
				val staticColor = if (isMultiply) composite.multiply else composite.screen
				if (!tints(staticColor, part.channels)) {
					part
				} else {
					affected.add(part.name)
					val reset =
						if (isMultiply) {
							composite.copy(multiply = identity)
						} else {
							composite.copy(screen = identity)
						}
					part.copy(composite = reset, channels = part.channels.without(channel))
				}
			}
		report(if (isMultiply) RuntimeFeature.MultiplyColor else RuntimeFeature.ScreenColor, affected)
		return if (affected.isEmpty()) {
			ir
		} else {
			ir.copy(meshes = meshes, deformers = deformers, parts = parts)
		}
	}

	private fun stripExtendedBlendModes(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val meshes =
			ir.meshes.map { mesh ->
				if (mesh.blend.isLegacy && mesh.alphaBlend == AlphaBlend.OVER) {
					mesh
				} else {
					affected.add(mesh.name)
					mesh.copy(
						blend = nearestLegacyBlendMode(mesh.blend),
						alphaBlend = AlphaBlend.OVER,
					)
				}
			}
		val parts =
			ir.parts.map { part ->
				val composite = part.activeComposite ?: return@map part
				if (composite.blend.isLegacy && composite.alphaBlend == AlphaBlend.OVER) {
					part
				} else {
					affected.add(part.name)
					part.copy(
						composite =
							composite.copy(
								blend = nearestLegacyBlendMode(composite.blend),
								alphaBlend = AlphaBlend.OVER,
							),
					)
				}
			}
		report(RuntimeFeature.ExtendedBlendModes, affected)
		return if (affected.isEmpty()) ir else ir.copy(meshes = meshes, parts = parts)
	}

	private fun stripPartComposites(ir: RigIR, report: Reporter): RigIR {
		val affected = ArrayList<String>()
		val parts =
			ir.parts.map { part ->
				if (part.isIsolated) {
					affected.add(part.name)
					part.copy(groupMode = GroupMode.GROUPED)
				} else {
					part
				}
			}
		report(RuntimeFeature.PartComposite, affected)
		return if (affected.isEmpty()) ir else ir.copy(parts = parts)
	}
}

private typealias Reporter = (RuntimeFeature, List<String>) -> Unit
