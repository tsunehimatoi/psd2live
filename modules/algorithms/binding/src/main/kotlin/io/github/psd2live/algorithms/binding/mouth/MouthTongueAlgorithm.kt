/** Adds tongue-out blend shapes and protruding companion meshes to a captured fitted mouth. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Adds tongue-out forms to the captured fitted mouth, using original source vertices. */
class MouthTongueAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val scaffold = instance.config.getValue("scaffold").jsonPrimitive.content
        val base = instance.config.getValue("base").jsonPrimitive.content
        val capture = instance.config.getValue("dependencies").jsonObject.getValue("mouth.capture").jsonPrimitive.content
        val structure = requireNotNull(input.providers("rig.scaffold").singleOrNull {
            it.instanceId == scaffold && it.version == 2 && it.targets.containsAll(instance.targets)
        }) { "Mouth tongue v2 requires a shared v2 scaffold" }
        fun compatible(capability: String, id: String) = input.providers(capability).any {
            it.instanceId == id && it.version in 1..2 && it.targets.containsAll(instance.targets) &&
                it.config["scaffold"] == JsonPrimitive(scaffold) &&
                (capability != "mouth.capture" || it.config["base"] == JsonPrimitive(base))
        }
        require(compatible("mouth/fitted", base) && compatible("mouth.capture", capture)) {
            "Mouth tongue v2 requires compatible fitted mouth and capture providers"
        }
        val scaffoldInstance = RigModifierInstance(scaffold, structure.type, structure.version, structure.targets,
            config = structure.config, outputAliases = structure.outputAliases, plugin = structure.plugin)
        val context = input.context
        val declared = parameter(context)
        val captured = MouthFittedInputs.decode(ModifierAlgorithmContext(context.values.getValue("source").jsonObject,
            context.resources, context.upstream))
        val landmarks = BindingLandmarks.of(input)
        val capturedAperture = captured.layers.values.firstOrNull { it.tag in setOf("MOUTH", "MOUTH_OPEN") && it.role == null }
            ?.let { it.aperture ?: it.bounds }
        val mouth = (BindingLandmarks.resolveMouthSource(captured.source, capturedAperture, landmarks)
            ?: return mouthParameterOnlyChanges(input, instance, listOf(declared),
                context.values.getValue("folder").jsonPrimitive.content)).rig()
        require(mouth.options.capture && mouth.options.tongue) { "Mouth tongue v2 requires fitted capture and tongue motion" }
        val vertices = requireNotNull(captured.sourceVertices)
        val raw = ScaffoldMeshContext.decodeRawMeshes(vertices.resource, checkpoint)
        val follows = context.values.getValue("follows").jsonObject.mapValues { MouthRig.Follow.valueOf(it.value.jsonPrimitive.content) }
        require(captured.layers.keys == vertices.targets.keys && captured.layers.keys == follows.keys &&
            MouthRig.Follow.TONGUE in follows.values && follows.keys.all { ModifierTarget("mesh", it) in instance.targets })

        val live = input.parameters
        val existing = live.singleOrNull { it.id == declared.id }
        require(existing == null || existing.copy(name = declared.name) == declared) { "Incompatible tongue-out parameter" }
        require(live.any { it.id == "ParamMouthOpenY" && !it.blend && it.default == 0f } &&
            live.any { it.id == MouthRig.MOUTH_X && it.blend }) { "Missing fitted mouth capture axes" }
        val additions = if (existing == null) listOf(declared) else emptyList()
        val meshes = captured.layers.keys.map { requireNotNull(input.mesh(it)) }
        val tree = input.parameterTree
        val model = RigIR(input.canvas, live, meshes = meshes, parameterTree = tree)
        val defaults = live.associate { it.id to it.default }
        val rest: (String) -> Float = { id -> defaults[id] ?: if (id in eyeOpen) 1f else 0f }
        val activeIds = (live + additions).mapTo(hashSetOf()) { it.id }
        val copies = ArrayList<Mesh>()
        val ownerToCopy = LinkedHashMap<String, String>()
        val lowerOrder = meshes.filter { captured.layers.getValue(it.id).role in setOf("LOWER_LIP", "LOWER_LINE") }
            .maxOfOrNull { it.drawOrder }
        // Overlapping rear artwork stays inside; the foremost tongue supplies the external tip.
        val tongues = meshes.filter { follows[it.id] == MouthRig.Follow.TONGUE }
        val tips = tongues.filter { candidate ->
            val a = captured.layers.getValue(candidate.id)
            tongues.none { other ->
                val b = captured.layers.getValue(other.id)
                val w = (minOf(a.bounds.right, b.bounds.right) - maxOf(a.bounds.left, b.bounds.left)).coerceAtLeast(0f)
                val h = (minOf(a.bounds.bottom, b.bounds.bottom) - maxOf(a.bounds.top, b.bounds.top)).coerceAtLeast(0f)
                other.drawOrder > candidate.drawOrder && a.side == b.side && a.variant == b.variant &&
                    w * h > .5f * minOf(a.bounds.width * a.bounds.height, b.bounds.width * b.bounds.height)
            }
        }.mapTo(hashSetOf()) { it.id }
        val updates = meshes.map { mesh ->
            checkpoint()
            val id = mesh.id
            val layer = captured.layers.getValue(id)
            val target = vertices.targets.getValue(id)
            val material = raw.getValue(target.canonical)
            val frame = layer.frame
            val geometry = requireNotNull(mesh.geometry)
            val rawPositions = mouthLayerPositions(material.rigPositions, frame, target.parent, checkpoint)
            val parent = target.parent?.let { ScaffoldBinding.deformerId(scaffoldInstance, id, it) }
            val directParent = BindingWrap.isDirectParent(mesh.parent, parent)
            val matchesSource = directParent &&
                geometry == MeshGeometry(Floats.wrap(rawPositions), Floats.wrap(material.atlasUvs), Ints.wrap(material.triangles))
            require(mesh.shapes.none { it.parameter == MouthRig.TONGUE_OUT } &&
                mesh.shapes.any { it.parameter == MouthRig.MOUTH_X }) {
                "Mouth tongue v2 requires the captured mesh without existing tongue tracks: $id"
            }
            val points = when {
                matchesSource -> material.rigPositions
                directParent && geometry.uvs == Floats.wrap(material.atlasUvs) ->
                    mouthRigPointsFromLocal(geometry.positions, frame, target.parent != null, checkpoint)
                BindingWrap.hasAncestor(input, mesh.parent, parent) && geometry.uvs == Floats.wrap(material.atlasUvs) ->
                    IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, parent, checkpoint = checkpoint)
                else -> mouthSourcePoints(material, geometry, checkpoint)
            }
            val positions = if (matchesSource) rawPositions else mouthLayerPositions(points, frame, target.parent, checkpoint)
            val role = follows.getValue(id)
            if (mouth.fit.layered != null && role == MouthRig.Follow.TONGUE && id in tips && lowerOrder != null && mesh.opacity > 0f) {
                // Reuse the layered-mouth companion: clipped inside at rest, with an
                // independent transparent copy above the lower lip when protruding.
                val copyId = instance.outputId("tongue-out:$id")
                require(input.mesh(copyId) == null) { "Generated tongue ID already exists: $copyId" }
                ownerToCopy[id] = copyId
                val copyOrder = lowerOrder + 1f
                val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
                val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
                val bindings = mouth.protrudingTongueShapes(points, frame, mesh.opacity, chin = captured.chin)
                    .filter { it.parameter in activeIds }
                    .map { shape ->
                        shape.copy(shapes = shape.shapes.map { form -> form?.let {
                            MeshShape(it.deltas, copyOrder,
                                if (shape.parameter == MouthRig.TONGUE_OUT) it.opacity else 0f, multiply, screen)
                        } })
                    }
                val copyParent = if (directParent) mesh.parent
                    else parent?.takeIf { input.deformer(it) != null }
                val copy = mesh.copy(id = copyId, parent = copyParent,
                    textureSource = mesh.textureSource ?: mesh.id,
                    maskedBy = emptyList(), channels = emptyMap(), opacity = 0f, drawOrder = copyOrder,
                    offsets = mouth.grid(points, frame, "ParamMouthForm", "ParamMouthOpenY",
                        MouthRig.Follow.PROTRUDING_TONGUE, captured.chin), shapes = bindings)
                copies += if (directParent) copy
                    else copy.copy(geometry = geometry.copy(positions = Floats.wrap(if (copyParent != null) positions else points)))
            }
            val closed = layer.tag == "MOUTH_CLOSE"
            val mouthShapes = mouth.shapes(points, frame, closed,
                { opens -> if (!opens) Float.NaN else if (closed) 0f else 1f },
                layer.tag == "TONGUE", role, chin = captured.chin)
            val tongue = mouthShapes.single { it.parameter == MouthRig.TONGUE_OUT }
            val precedingShapes = mouthShapes.takeWhile { it !== tongue }.mapTo(hashSetOf()) { it.parameter }
            val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { defaults[it] ?: 0f })
            val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
            val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
            val binding = tongue.copy(shapes = tongue.shapes.map { form ->
                form?.let {
                    MeshShape(it.deltas, order,
                        if (mesh.opacity <= 0f) 0f else it.opacity * mesh.opacity, multiply, screen)
                }
            })
            val projected = if (directParent) binding else {
                val sourceGrid = if (closed) mouth.closedGrid(points, frame, "ParamMouthForm")
                    else mouth.grid(points, frame, "ParamMouthForm", "ParamMouthOpenY", role, captured.chin)
                mouthProjectShapes(input, live, mesh, target.parent, parent,
                    points, positions, frame, sourceGrid, listOf(binding), checkpoint).single()
            }
            val shapes = mesh.shapes.toMutableList()
            val index = shapes.indexOfFirst { it.parameter !in precedingShapes }.takeIf { it >= 0 } ?: shapes.size
            shapes.add(index, projected)
            ModifierObjectUpdate(mesh, mesh.copy(shapes = shapes))
        }
        val ribbonUpdates = mouthOutlineRibbonUpdates(input, live, context, mouth, setOf(MouthRig.TONGUE_OUT), rest, checkpoint)
        val (partUpdates, rootChildrenChange, renderRootChange) = placeTongueCopies(input, ownerToCopy)
        val folder = ParameterNode.Group(ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.MOUTH),
            context.values.getValue("folder").jsonPrimitive.content, true, listOf(ParameterNode.Param(MouthRig.TONGUE_OUT)))
        val updatedTree = BindingMerge.appendTree(model, listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            parts = ModifierObjectChanges(updated = partUpdates),
            meshes = ModifierObjectChanges(added = copies, updated = updates + ribbonUpdates),
            parameterTree = updatedTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) },
            rootChildren = rootChildrenChange,
            renderRoot = renderRootChange)
    }

    private fun placeTongueCopies(
        input: ModifierEvaluationInput,
        ownerToCopy: Map<String, String>,
    ): Triple<List<ModifierObjectUpdate<Part>>, ModifierFieldChange<List<ChildRef>>?, ModifierFieldChange<RenderGroup>?> {
        if (ownerToCopy.isEmpty()) return Triple(emptyList(), null, null)
        val placedInHierarchy = HashSet<String>()
        fun insertChildren(children: List<ChildRef>): List<ChildRef> = children.flatMap { child ->
            val copy = (child as? ChildRef.MeshRef)?.let { ownerToCopy[it.id] }
            if (copy == null) listOf(child)
            else {
                placedInHierarchy += copy
                listOf(ChildRef.MeshRef(copy), child)
            }
        }
        val partUpdates = input.parts.mapNotNull { part ->
            val next = insertChildren(part.children)
            if (next == part.children) null else ModifierObjectUpdate(part, part.copy(children = next))
        }
        val oldRoot = input.rootChildren
        var nextRoot = insertChildren(oldRoot)
        val unplaced = ownerToCopy.values.filter { it !in placedInHierarchy }
        if (unplaced.isNotEmpty() && (input.parts.isNotEmpty() || oldRoot.isNotEmpty())) {
            nextRoot = nextRoot + unplaced.map(ChildRef::MeshRef)
        }
        val rootChange = if (nextRoot == oldRoot) null else ModifierFieldChange(oldRoot, nextRoot)

        val oldRender = input.renderRoot
        val renderChange = if (oldRender.children.isEmpty()) null else {
            val placedInRender = HashSet<String>()
            fun insertRender(group: RenderGroup): RenderGroup = group.copy(children = group.children.flatMap { child ->
                when (child) {
                    is RenderMesh -> {
                        val copy = ownerToCopy[child.id]
                        if (copy == null) listOf(child)
                        else {
                            placedInRender += copy
                            listOf(child, RenderMesh(copy))
                        }
                    }
                    is RenderGroup -> listOf(insertRender(child))
                }
            })
            val updated = insertRender(oldRender)
            val missing = ownerToCopy.values.filter { it !in placedInRender }
            val finalRender = if (missing.isEmpty()) updated else updated.copy(children = updated.children + missing.map(::RenderMesh))
            if (finalRender == oldRender) null else ModifierFieldChange(oldRender, finalRender)
        }
        return Triple(partUpdates, rootChange, renderChange)
    }

    companion object {
        const val TYPE = "mouth.tongue"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6d6f7574682e746f6e677565.v2/tongue"
        val WRITES = setOf("mesh", "part", "parameter", "hierarchy")
        val optionalUpstream = setOf("face/fitted", "face.depth-turn", "mouth.outline", "mouth.vowel")
        private val eyeOpen = setOf("ParamEyeLOpen", "ParamEyeROpen")

        fun context(source: ModifierAlgorithmContext, follows: Map<String, MouthRig.Follow>, name: String,
                    folder: String, outlineRibbons: JsonArray? = null) =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "mouth-tongue/1")
                put("source", source.values)
                put("follows", JsonObject(follows.mapValues { JsonPrimitive(it.value.name) }))
                put("name", name)
                put("folder", folder)
                if (outlineRibbons != null && outlineRibbons.isNotEmpty()) put("outlineRibbons", outlineRibbons)
            }, source.resources)

        fun parameter(context: ModifierAlgorithmContext): Parameter {
            require((context.values.keys - "outlineRibbons") == setOf("schema", "source", "follows", "name", "folder") &&
                context.values.getValue("schema").jsonPrimitive.content == "mouth-tongue/1")
            return Parameter(MouthRig.TONGUE_OUT, context.values.getValue("name").jsonPrimitive.content,
                0f, 1f, 0f, blend = true, keys = Floats.wrap(floatArrayOf(0f, 1f)))
        }
    }
}
