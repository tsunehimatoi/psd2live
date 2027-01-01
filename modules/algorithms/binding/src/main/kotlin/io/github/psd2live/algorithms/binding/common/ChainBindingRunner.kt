/** Shared chain-binding runner for outfit creature and ribbon modifier plugins. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.algorithms.physics.PhysicsGroups
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Executes scaffold validation, chain warp binding, parameter registration, and physics wiring. */
internal object ChainBindingRunner {
    private const val TOKEN = "{chain}"
    private val REQUIRED_PROVIDERS = setOf("rig.scaffold", "body/legacy", "face/legacy")

    data class LayerSpec(
        val id: String,
        val meshes: List<String>,
        val parameterName: String,
        val warpName: String,
        val attachmentFrame: Bounds?,
        val attachmentPart: String?,
        val accessoryName: String?,
        val resolveAnchor: (scaffold: RigModifierInstance, meshId: String, branch: List<Deformer>, parent: String?) -> String,
    )

    data class PhysicsConfig(
        val folder: String,
        val swayKey: String,
        val swayLabel: String,
        val bounceLabel: String,
        val impulses: List<String>,
    )

    data class Request(
        val label: String,
        val accessoryCollisionLabel: String,
        val expectedVersion: Int,
        val layers: List<LayerSpec>,
        val physics: PhysicsConfig,
        val planChains: (swingFactor: Float) -> (meshId: String, layerId: String) -> ChainMotion,
    )

    fun run(
        input: ModifierEvaluationInput,
        instance: RigModifierInstance,
        request: Request,
        checkpoint: () -> Unit,
    ): ModifierModelChanges {
        val label = request.label
        require(instance.version == request.expectedVersion && instance.targets.all { it.kind == "mesh" })
        val dependencies = instance.config["dependencies"]?.jsonObject.orEmpty()
        val providers = dependencies + ("rig.scaffold" to instance.config.getValue("scaffold"))
        require(providers.keys == REQUIRED_PROVIDERS)
        val upstream = providers.mapValues { (capability, owner) ->
            input.providers(capability).singleOrNull {
                it.instanceId == owner.jsonPrimitive.content && it.targets.containsAll(instance.targets)
            } ?: error("Missing $label provider: $capability")
        }
        val structure = upstream.getValue("rig.scaffold")
        val scaffold = RigModifierInstance(
            requireNotNull(structure.instanceId),
            structure.type,
            structure.version,
            structure.targets,
            config = structure.config,
            outputAliases = structure.outputAliases,
            plugin = structure.plugin,
        )
        val values = instance.config["values"]?.jsonObject.orEmpty()
        require(values.keys.all { it == "swing" })
        val swing = values["swing"]?.jsonPrimitive?.float ?: 100f
        require(swing in 30f..200f)

        val layers = request.layers.flatMap { layer -> layer.meshes.map { it to layer } }.toMap()
        val selected = instance.targets.filter { it.id in layers }
        val chainFor = request.planChains(swing / 100f)
        if (selected.isEmpty()) {
            require(
                instance.config["physicsEnabled"]?.jsonPrimitive?.booleanOrNull == false ||
                    instance.config["physics"]?.jsonObject.orEmpty().isEmpty(),
            ) { "Unavailable $label physics group" }
            return ModifierModelChanges()
        }

        val raw = ScaffoldMeshContext.decodeRawMeshes(input.context.resources.getValue("source_meshes"), checkpoint)
        val beforeParameters = input.parameters
        val parameters = linkedMapOf<String, Parameter>()
        val warps = linkedMapOf<String, Deformer>()
        val active = linkedMapOf<String, ChainMotion>()
        val parts = input.parts.associateBy { it.id }
        val addedParts = linkedMapOf<String, Part>()
        val updatedParts = linkedMapOf<String, Part>()
        val meshes = buildList {
            for (target in selected) {
                checkpoint()
                val id = target.id
                val layer = layers.getValue(id)
                val chain = chainFor(id, layer.id)
                val aliases = chain.aliases(instance)
                val prior = active.putIfAbsent(chain.key, chain)
                require(prior == null || prior == chain) { "Conflicting $label chain order for ${layer.id}" }
                for ((native, alias) in aliases) parameters.putIfAbsent(
                    alias,
                    Parameter(
                        alias,
                        layer.parameterName.replace(TOKEN, ChainLabels.parameter(input.context, chain, native)),
                        -1f,
                        1f,
                        0f,
                        blend = true,
                        keys = Floats.values(-1f, 0f, 1f),
                    ),
                )
                val before = requireNotNull(input.mesh(id)) { "Missing $label mesh: $id" }
                val branch = input.parentsOfMesh(id)
                val model = RigIR(input.canvas, beforeParameters, deformers = branch, meshes = listOf(before))
                val frame = requireNotNull(layer.attachmentFrame)
                val attachmentPart = requireNotNull(layer.attachmentPart)
                val anchor = layer.resolveAnchor(scaffold, id, branch, before.parent)
                val part = if (layer.accessoryName == null) {
                    ScaffoldBinding.partId(scaffold, id, attachmentPart)
                } else {
                    // Ear art can live in the face part while its carrier belongs to the head accessories.
                    val accessory = ScaffoldBinding.partId(instance, id, attachmentPart, scaffold.version >= 2)
                    require(accessory !in parts) { "${request.accessoryCollisionLabel} accessory part ID collision: $accessory" }
                    val head = ScaffoldBinding.partId(scaffold, id, "PartHead")
                    val parent = updatedParts[head] ?: parts.getValue(head)
                    val child = ChildRef.PartRef(accessory)
                    if (child !in parent.children) updatedParts[head] = parent.copy(children = parent.children + child)
                    addedParts.putIfAbsent(accessory, Part(accessory, layer.accessoryName, emptyList()))
                    accessory
                }
                val warpId = ScaffoldBinding.deformerId(instance, id, "SourceChain:${chain.key}", scaffold.version >= 2)
                val native = warp(chain, warpId, layer.warpName, anchor, frame, part, aliases)
                val carrier = BindingWrap.reparentSafely(
                    model, before, native, anchor, before.parent, instance.outputId("$id/carrier-frame"), checkpoint,
                )
                val existing = warps.putIfAbsent(carrier.id, carrier)
                require(existing == null || existing == carrier) { "Conflicting shared $label carrier: $warpId" }
                val sourceMesh = raw.getValue(layer.id)
                val moved = move(model, before, carrier, anchor, frame, chain.frame, sourceMesh, checkpoint)
                add(
                    ModifierObjectUpdate(
                        before,
                        before.copy(
                            parent = moved.parent,
                            geometry = moved.geometry,
                            offsets = moved.offsets,
                            shapes = moved.shapes,
                        ),
                    ),
                )
            }
        }
        val added = parameters.values.filter { candidate ->
            val existing = beforeParameters.firstOrNull { it.id == candidate.id } ?: return@filter true
            require(existing.copy(name = candidate.name) == candidate) { "Incompatible $label parameter: ${candidate.id}" }
            false
        }
        val tree = input.parameterTree
        val parameterView = RigIR(input.canvas, beforeParameters, parameterTree = tree)
        val nextTree = if (added.isEmpty()) tree else HairChainsParameterTree.append(
            parameterView,
            ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.PHYSICS),
            request.physics.folder,
            added.map { it.id },
        )
        val physics = physics(
            input,
            instance,
            label,
            active.values,
            (beforeParameters.map { it.id } + parameters.keys).toSet(),
            request.physics,
            checkpoint,
        )
        return ModifierModelChanges(
            parameters = ModifierObjectChanges(added = added),
            meshes = ModifierObjectChanges(updated = meshes),
            deformers = ModifierObjectChanges(added = warps.values.toList()),
            physicsGroups = physics,
            parts = ModifierObjectChanges(
                added = addedParts.values.toList(),
                updated = updatedParts.map { (id, part) -> ModifierObjectUpdate(parts.getValue(id), part) },
            ),
            parameterTree = nextTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) },
        )
    }

    private fun move(
        model: RigIR,
        mesh: Mesh,
        carrier: Deformer.Warp,
        anchor: String,
        parentFrame: Bounds,
        frame: Bounds,
        raw: ScaffoldMesh.RawMesh,
        checkpoint: () -> Unit,
    ): Mesh {
        val geometry = requireNotNull(mesh.geometry)
        val next = mesh.copy(parent = carrier.id)
        fun normalized(bounds: Bounds) = Floats.wrap(FloatArray(raw.rigPositions.size) { i ->
            if (i % 2 == 0) (raw.rigPositions[i] - bounds.left) / bounds.width.coerceAtLeast(1e-4f)
            else (raw.rigPositions[i] - bounds.top) / bounds.height.coerceAtLeast(1e-4f)
        })
        if (
            BindingWrap.isDirectParent(mesh.parent, anchor) &&
            geometry.positions == normalized(parentFrame) &&
            mesh.shapes.isEmpty() &&
            mesh.offsets?.cells.orEmpty().all { it.form.deltas.shared().all { delta -> delta == 0f } }
        ) {
            return next.copy(geometry = MeshGeometry(normalized(frame), geometry.uvs, geometry.indices))
        }
        return BindingWrap.carriedToWrapper(model, mesh, carrier, checkpoint)
    }

    private fun warp(
        chain: ChainMotion,
        id: String,
        name: String,
        parent: String,
        parentFrame: Bounds,
        part: String,
        aliases: Map<String, String>,
    ): Deformer.Warp {
        val rows = ChainMotion.ROWS
        val columns = ChainMotion.COLUMNS
        val frame = chain.frame
        val carrier = ScaffoldPairs.identityWarp(id, name, parent, frame, parentFrame, part, rows, columns)
        val rest = FloatArray((rows + 1) * (columns + 1) * 2)
        var i = 0
        for (row in 0..rows) for (column in 0..columns) {
            rest[i++] = frame.left + frame.width * column / columns
            rest[i++] = frame.top + frame.height * row / rows
        }
        val shapes = chain.shapes(rest, rows, columns) { points ->
            FloatArray(points.size) { index ->
                if (index % 2 == 0) (points[index] - parentFrame.left) / parentFrame.width.coerceAtLeast(1e-4f)
                else (points[index] - parentFrame.top) / parentFrame.height.coerceAtLeast(1e-4f)
            }
        }.map { it.copy(parameter = aliases.getValue(it.parameter)) }
        return carrier.copy(shapes = shapes)
    }

    private fun physics(
        input: ModifierEvaluationInput,
        instance: RigModifierInstance,
        label: String,
        active: Collection<ChainMotion>,
        available: Set<String>,
        config: PhysicsConfig,
        checkpoint: () -> Unit,
    ): ModifierObjectChanges<PhysicsGroup> {
        if (instance.config["physicsEnabled"]?.jsonPrimitive?.booleanOrNull == false) return ModifierObjectChanges()
        val rules = linkedMapOf<String, RigPhysicsEdit>()
        for (chain in active) {
            checkpoint()
            val aliases = chain.aliases(instance)
            for (rule in ChainMotion.physics(available + aliases.keys, .5f) { key, name ->
                (if (key == config.swayKey) config.swayLabel else config.bounceLabel)
                    .replace(TOKEN, ChainLabels.physics(input.context, name))
            }.filter { rule -> rule.outputs.all { it.parameter in aliases } }) {
                val slot = "chain:${chain.key}:${chain.suffix(rule.outputs.first().parameter)}"
                rules[slot] = rule.copy(outputs = rule.outputs.map { it.copy(parameter = aliases.getValue(it.parameter)) })
            }
        }
        val overrides = instance.config["physics"]?.jsonObject.orEmpty()
        require(overrides.keys.all { it in rules }) { "Unavailable $label physics group" }
        val before = input.physics
        val groups = rules.map { (slot, native) ->
            val edit = overrides[slot]?.jsonObject?.let(RigPhysicsEdit::fromJson) ?: native
            require(
                edit.inputs.isNotEmpty() && edit.outputs.isNotEmpty() && edit.parameters.all { it in available } &&
                    edit.inputs.none { source -> edit.outputs.any { it.parameter == source.parameter } },
            ) { "Invalid $label physics $slot" }
            PhysicsGroups.fromSetting(edit.copy(id = instance.outputId("physics:$slot")))
        }
        val reused = groups.mapNotNull { group -> before.groups.firstOrNull { it.copy(id = group.id, name = group.name) == group } }
        val additions = groups.filter { group -> reused.none { it.copy(id = group.id, name = group.name) == group } }
        val impulses = ExpressionAlgorithm.addPhysicsInputs(
            RigIR(input.canvas, input.parameters, physics = before.copy(groups = additions)),
            listOf(instance),
            config.impulses,
        ).physics.groups
        PhysicsGroups.validateAppend(before, impulses)
        return ModifierObjectChanges(added = impulses, reused = reused.distinct())
    }
}
