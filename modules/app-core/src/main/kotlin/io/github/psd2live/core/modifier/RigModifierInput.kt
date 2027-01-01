/**
 * Fingerprinting and input-scoping helpers for simulation modifiers, including skin-stamp
 * validation against unrelated bone channels before handing instances to archived workers.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.algorithms.simulation.RigSimEdit

object RigModifierInput {
    fun fingerprint(rig: RigIR): String = SimulationInput.fingerprint(rig)
    fun simulationFingerprint(rig: RigIR, edit: RigSimEdit): String = SimulationInput.simulationFingerprint(rig, edit)
    private const val SKIN_STAMP = "simulation-skin-v1:"

    fun isSkinStamp(stamp: String?) = stamp?.startsWith(SKIN_STAMP) == true

    /** Legacy workers hash every bone channel, including unrelated limbs. Keep the physical
     * input, glue component and all other sidecars under the original worker's hash contract. */
    fun skinFingerprint(input: RigIR, edit: RigSimEdit): String {
        val meshes = simulationMeshes(input, edit)
        return SKIN_STAMP + fingerprint(skinInput(input, meshes))
    }

    /** Canonical input hashed by SimulationInput after dropping unrelated bone channels. */
    fun skinInput(input: RigIR, meshes: Set<String>): RigIR {
        val parents = input.deformers.associate { it.id to it.parent }
        val ancestors = HashSet<String>()
        for (mesh in input.meshes) if (mesh.id in meshes) {
            var parent = mesh.parent
            while (parent != null && ancestors.add(parent)) parent = parents[parent]
        }
        return input.copy(
            meshes = input.meshes.filter { it.id in meshes },
            deformers = input.deformers.filter { it.id in ancestors },
            textures = io.github.psd2live.format.model.Textures(),
            authoring = input.authoring.copy(vertexGroups = input.authoring.vertexGroups.filter {
                it.kind != "bone" || it.mesh in meshes
            }),
            glues = input.glues.filter { it.meshA in meshes },
        )
    }

    fun simulationMeshes(input: RigIR, edit: RigSimEdit): Set<String> {
        val meshes = (edit.targets + edit.colliders.map { it.mesh }).toMutableSet()
        do {
            val count = meshes.size
            for (glue in input.glues) if (glue.meshA in meshes || glue.meshB in meshes) {
                meshes += glue.meshA
                meshes += glue.meshB
            }
        } while (count != meshes.size)
        return meshes
    }

    fun simulationMatches(rig: RigIR, edit: RigSimEdit, expected: String?): Boolean =
        if (expected?.startsWith(SKIN_STAMP) == true) skinFingerprint(rig, edit) == expected
        else SimulationInput.simulationMatches(rig, edit, expected)

    /** Validate the stored host stamp on the actual prefix before handing a v2 stamp to an archived worker. */
    fun workerInstance(rig: RigIR, item: RigModifierInstance): RigModifierInstance {
        if (item.type != "simulation" || item.inputFingerprint?.startsWith(SKIN_STAMP) != true) return item
        val edit = RigSimEdit.fromJson(item.config)
        require(simulationMatches(rig, edit, item.inputFingerprint)) { "${item.id}: simulation inputs changed; bake again" }
        return item.copy(inputFingerprint = simulationFingerprint(rig, edit))
    }
}
