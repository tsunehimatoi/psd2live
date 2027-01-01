/** Executes the source-frame binding scaffold algorithm from captured binary and JSON inputs. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Source-frame hierarchy algorithm executable in process or in an external worker. */
class ScaffoldAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        checkpoint()
        require(instance.version in 1..2) { "Unsupported scaffold algorithm version" }
        val context = input.context
        val template = buildSource(context, checkpoint)
        val materials = RigIrBinary.decode(context.resources.getValue("materials").read()).meshes.associateBy { it.id }
        val canonical = context.values.getValue("canonical_targets").jsonObject
        val projections = HashMap<String, RigIR>()
        val source = object : ScaffoldBinding.Source {
            override fun scaffoldFor(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): RigIR {
                checkpoint()
                return projections.getOrPut(target.id) {
                    val id = canonical.getValue(target.id).jsonPrimitive.content
                    if (id == target.id) template else ModelIdRemap(drawables = mapOf(id to target.id)).model(template)
                }
            }
            override fun originalMaterial(actual: Mesh, desired: Mesh) =
                ScaffoldBinding.isOriginalMaterial(actual, desired, materials[actual.id])
        }
        val projection = ScaffoldReadInputs.capture(input, instance, checkpoint)
        return ScaffoldBinding.applyChanges(projection, instance.copy(type = "rig.scaffold"), source, checkpoint)
    }

    /** Builds canonical source structure for execution and downstream ownership queries. */
    fun buildSource(context: ModifierAlgorithmContext, checkpoint: () -> Unit = {}): RigIR {
        checkpoint()
        val schema = context.values["schema"]?.jsonPrimitive?.content
        require(schema in setOf("scaffold/1", "scaffold/2", "scaffold/3", "scaffold/4", "scaffold/5")) { "Missing scaffold author inputs" }
        val captured = if (schema == "scaffold/5") {
            require("template" !in context.resources) { "Source scaffold does not accept a generated template" }
            RigIR(Canvas(0f, 0f), emptyList())
        } else RigIrBinary.decode(context.resources.getValue("template").read())
        return if (schema != "scaffold/1") {
            require(captured.parts.isEmpty() && captured.rootChildren.isEmpty() && captured.rootPart == null) {
                "Source organization must be computed by the scaffold plugin"
            }
            val organization = ScaffoldPartsContext.build(context.values.getValue("organization").jsonObject, checkpoint)
            val frames = if (schema in setOf("scaffold/3", "scaffold/4", "scaffold/5")) {
                require(captured.deformers.none { ScaffoldFramesContext.owns(it.id) }) {
                    "Source body and head frames must be computed by the scaffold plugin"
                }
                ScaffoldFramesContext.build(context.values.getValue("frames").jsonObject, checkpoint)
            } else emptyList()
            val branches = if (schema in setOf("scaffold/4", "scaffold/5")) {
                require(captured.deformers.isEmpty()) { "Source structure must be computed by the scaffold plugin" }
                ScaffoldBranchesContext.build(context.values.getValue("branches").jsonObject, frames, checkpoint)
            } else null
            val meshes = if (schema == "scaffold/5")
                ScaffoldMeshContext.build(context, requireNotNull(branches).parents, checkpoint) else captured.meshes
            captured.copy(parts = organization.parts, rootChildren = organization.rootChildren,
                deformers = frames + (branches?.deformers ?: captured.deformers), meshes = meshes)
        } else captured
    }

    companion object {
        fun captureSource(materials: RigIR, canonicalTargets: Map<String, String>, organization: JsonObject,
                          frames: JsonObject, branches: JsonObject, meshes: ModifierAlgorithmContext): ModifierAlgorithmContext =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "scaffold/5")
                put("canonical_targets", JsonObject(canonicalTargets.mapValues { JsonPrimitive(it.value) }))
                put("organization", organization)
                put("frames", frames)
                put("branches", branches)
                put("mesh_inputs", meshes.values.getValue("mesh_inputs"))
            }, resources = mapOf("materials" to materialsResource(materials, canonicalTargets.keys),
                "source_meshes" to meshes.resources.getValue("source_meshes")))

        private fun materialsResource(materials: RigIR, targets: Set<String>): ModifierAlgorithmResource {
            val original = RigIR(Canvas(0f, 0f), emptyList(), meshes = materials.meshes.filter { it.id in targets }.map {
                Mesh(id = it.id, name = it.id, parent = null, geometry = it.geometry, offsets = null)
            })
            return ModifierAlgorithmResource(RigIrBinary.encode(original))
        }

        /** Capture immutable binary model resources once; no live source or application callbacks cross the boundary. */
        fun capture(template: RigIR, materials: RigIR, canonicalTargets: Map<String, String>,
                    organization: JsonObject? = null, frames: JsonObject? = null, branches: JsonObject? = null): ModifierAlgorithmContext {
            require(branches == null || frames != null) { "Source branches require body and head measurements" }
            require(frames == null || organization != null) { "Source frames require source organization" }
            val sourceIds = canonicalTargets.values.toHashSet()
            // The executor reads source hierarchy and target rest geometry, not texture inventory,
            // editor metadata or source appearance. Keep full part order for materialized aliases.
            val model = RigIR(Canvas(0f, 0f), template.parameters,
                parts = if (organization == null) template.parts else emptyList(),
                rootChildren = if (organization == null) template.rootChildren else emptyList(),
                rootPart = if (organization == null) template.rootPart else null,
                deformers = if (branches != null) emptyList() else template.deformers.filter { frames == null || !ScaffoldFramesContext.owns(it.id) },
                meshes = template.meshes.filter { it.id in sourceIds }.map {
                    Mesh(id = it.id, name = it.id, parent = it.parent, geometry = it.geometry, offsets = it.offsets)
                })
            return ModifierAlgorithmContext(buildJsonObject {
                put("schema", if (organization == null) "scaffold/1" else if (frames == null) "scaffold/2" else if (branches == null) "scaffold/3" else "scaffold/4")
                organization?.let { put("organization", it) }
                frames?.let { put("frames", it) }
                branches?.let { put("branches", it) }
                put("canonical_targets", JsonObject(canonicalTargets.mapValues { JsonPrimitive(it.value) }))
            }, resources = mapOf(
                "template" to ModifierAlgorithmResource(RigIrBinary.encode(model)),
                "materials" to materialsResource(materials, canonicalTargets.keys),
            ))
        }
    }
}
