/** Injects editable Cubism physics settings into a CMO3 model source graph. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.targets.cubism.Cmo3Physics
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource

/** Writes editable Cubism physics settings into a fresh CMO3 graph; see [Cmo3Physics]. */
object Cmo3PhysicsInjector {
	fun inject(root: CModelSource, rules: List<RigPhysicsEdit>, fps: Int = RigEditOverlay.DEFAULT_PHYSICS_FPS): Int =
		Cmo3Physics.inject(root, rules.map(Physics3Json::group), fps)
}
