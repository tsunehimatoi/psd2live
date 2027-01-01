/** Registration helper for reflective CMO3 mesh and geometry model classes. */
package io.github.psd2live.targets.cubism.cmo3.format.serialize

import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.CoordType
import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.MeshPointRef
import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.PointInTriangle
import io.github.psd2live.targets.cubism.cmo3.format.model.drawable.PointOnCurve

/**
 * Registers the mesh/geometry subsystem (all reflective). These are frequent shared-pool defs, so
 * typing them is validated directly by the whole-file byte-identity gate.
 *
 * @param SerializerRegistry registry The registry to populate.
 */
internal fun registerMeshSubsystem(registry: SerializerRegistry) {
	registry.register(CoordType::class)
	registry.register(PointInTriangle::class)
	registry.register(PointOnCurve::class)
	registry.register(MeshPointRef::class)
}