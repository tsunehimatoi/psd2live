/**
 * Orchestrates the Cubism export late-lowering pipeline across bones, surface slices,
 * and deform influences in deterministic order.
 */
package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.RuntimeTarget

/** Result of running the `:targets:cubism` late-lowering pipeline on a native [RigIR]. */
internal data class LoweredCubismRig(
	val ir: RigIR,
	val seams: List<CubismSeamRecord>,
	val notices: List<ExportNotice>,
)

/**
 * Orchestrates `:targets:cubism` export late-lowering in deterministic order:
 * 1. [CubismBoneLowering]: native `BONE + INFL(Bone)` -> nested `Deformer.Rotation` + BlendShape/keyform correctives.
 * 2. [CubismSliceLowering]: native `SLCE` -> matching-topology ArtMeshes (cloning lowered bone skinning).
 * 3. [CubismInfluenceLowering]: native `INFL(DeformerChain)` -> pluggable `CubismInfluenceCompat`
 *    (emitting module-private [CubismSeamRecord]s) or `CubismInfluenceBakeFallback` (keyform bake).
 */
internal object CubismLateLowering {
	fun lower(
		ir: RigIR,
		target: RuntimeTarget,
		enableInfluenceCompat: Boolean = true,
	): LoweredCubismRig {
		val notices = ArrayList<ExportNotice>()
		val bonesLowered = CubismBoneLowering.lower(ir, target, notices)
		val slicesLowered = CubismSliceLowering.lower(bonesLowered)
		val influencesLowered = CubismInfluenceLowering.lower(slicesLowered, target, enableInfluenceCompat, notices)
		return LoweredCubismRig(
			ir = influencesLowered.ir,
			seams = influencesLowered.seams,
			notices = notices,
		)
	}
}
