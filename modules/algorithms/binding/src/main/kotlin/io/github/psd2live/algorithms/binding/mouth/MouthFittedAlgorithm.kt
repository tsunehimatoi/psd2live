/** Modifier plugins generating fitted mouth geometry, blend shapes, and source-upgrade candidates. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.jsonObject

/** Builds the fitted mouth transition from neutral upstream geometry and source measurements. */
class MouthFittedAlgorithm(
    private val upgradeToSource: Boolean = false,
    private val preservedMeshes: Set<String> = emptySet(),
) : ChangingModifierAlgorithmPlugin {
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext, checkpoint: () -> Unit) =
        candidateChanges(input, instance, context, checkpoint, lowerShapes = false)

    internal fun candidateChanges(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext,
                                  checkpoint: () -> Unit, lowerShapes: Boolean = false): ModifierModelChanges {
        require(instance.targets.all { it.kind == "mesh" }) { "Fitted mouth requires mesh targets" }
        val inputs = MouthFittedInputs.decode(context)
        val scaffoldProvider = context.upstream.singleOrNull { it.type == "rig.scaffold" && it.instanceId != null }?.let {
            RigModifierInstance(requireNotNull(it.instanceId), it.type, it.version, it.targets, config = it.config, outputAliases = it.outputAliases, plugin = it.plugin)
        }
        val targets = instance.targets.mapTo(linkedSetOf()) { it.id }
        val tongues = linkedMapOf<String, String>()
        val prepared = withParameters(input, instance, context)
        val posed = sourceCandidate(prepared, targets, inputs, checkpoint, scaffold = scaffoldProvider, tongueId = { id ->
            instance.outputId("tongue-out:$id").also { tongues[it] = id }
        })
        // Defer blend-shape lowering to the Cubism compile boundary (RigIrCompiler -> CubismBlendShapes)
        // so ordinary-parameter mouth/head shapes stay native additive RigIR shapes mid-stack.
        val model = posed
        val parameters = objectChanges(input.parameters, model.parameters) { it.id }
        val meshes = objectChanges(input.meshes, model.meshes) { it.id }
        val deformers = objectChanges(input.deformers, model.deformers) { it.id }
        val parts = objectChanges(input.parts, model.parts) { it.id }
        val textureBindings = tongues.mapNotNull { (copy, owner) -> input.textures.bindings[owner]?.let { copy to it } }.toMap()
        val pose = input.restPose + (mouthOpen to 1f)
        return ModifierModelChanges(parameters = parameters, meshes = meshes, parts = parts, deformers = deformers,
            parameterTree = model.parameterTree.takeIf { it != input.parameterTree }?.let { ModifierFieldChange(input.parameterTree, it) },
            rootChildren = if (tongues.isEmpty()) null else model.rootChildren.takeIf { it != input.rootChildren }?.let { ModifierFieldChange(input.rootChildren, it) },
            renderRoot = if (tongues.isEmpty()) null else model.renderRoot.takeIf { it != input.renderRoot }?.let { ModifierFieldChange(input.renderRoot, it) },
            restPose = pose.takeIf { it != input.restPose }?.let { ModifierFieldChange(input.restPose, it) },
            textures = textureBindings.takeIf { it.isNotEmpty() }?.let {
                ModifierFieldChange(input.textures, input.textures.copy(bindings = input.textures.bindings + it))
            })
    }

    private fun withParameters(source: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext): RigIR {
        val i18n = ModifierParameterI18n.fromContext(context)
        val missing = listOf(
            Parameter(mouthForm, i18n.resolveName(mouthForm, "Mouth Form"), -1f, 1f, 0f),
            Parameter(mouthOpen, i18n.resolveName(mouthOpen, "Mouth Open"), 0f, 1f, 0f),
        ).filter { candidate -> source.parameters.none { it.id == candidate.id } }
        if (missing.isEmpty()) return source
        val group = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.MOUTH)
        val groupName = i18n.resolveGroup(ModifierParameterGroups.MOUTH).let { if (it == ModifierParameterGroups.MOUTH) "Mouth" else it }
        val folder = ParameterNode.Group(group, groupName, true, missing.map { ParameterNode.Param(it.id) })
        return source.copy(parameters = source.parameters + missing,
            parameterTree = BindingMerge.appendTree(source, listOf(folder), missing.mapTo(hashSetOf()) { it.id },
                instance.outputAliases.keys.any { it.startsWith("parameter-folder:") }))
    }

    /** Unchanged objects retain their identity. Diff only the objects the transition wrote. */
    private fun <T : Any> objectChanges(before: List<T>, after: List<T>, id: (T) -> String): ModifierObjectChanges<T> {
        val existing = before.associateBy(id)
        val additions = mutableListOf<T>()
        val updates = mutableListOf<ModifierObjectUpdate<T>>()
        for (value in after) {
            val old = existing[id(value)]
            if (old === value) continue
            if (old == null) additions += value
            else if (old != value) updates += ModifierObjectUpdate(old, value)
        }
        return ModifierObjectChanges(added = additions, updated = updates)
    }

    fun project(
        source: RigIR,
        targets: Set<String>,
        inputs: MouthFittedInputs,
        checkpoint: () -> Unit = {},
        onBindingInput: ((RigIR) -> Unit)? = null,
        tongueId: (String) -> String = { "${it}_Out" },
        sourcePositions: Map<String, FloatArray> = emptyMap(),
    ): RigIR {
        val posed = sourceCandidate(source, targets, inputs, checkpoint, sourcePositions, tongueId)
        onBindingInput?.invoke(posed)
        return posed
    }

    private fun sourceCandidate(
        source: RigIR,
        targets: Set<String>,
        inputs: MouthFittedInputs,
        checkpoint: () -> Unit,
        sourcePositions: Map<String, FloatArray> = emptyMap(),
        tongueId: (String) -> String,
        scaffold: RigModifierInstance? = null,
    ): RigIR {
        val landmarks = BindingLandmarks.of(source)
        val capturedAperture = inputs.layers.values.firstOrNull { it.tag in openTags && it.role == null }
            ?.let { it.aperture ?: it.bounds }
        val mouth = BindingLandmarks.resolveMouthSource(inputs.source, capturedAperture, landmarks)?.rig()
        val own = inputs.layers.values.filter { covers(it, inputs, mouth) && it.opaque }
        val layered = mouth?.fit?.layered != null && own.any { it.role in lips }
        val lipped = mouth?.fit?.layered != null && own.any { it.role in lipSkin }
        val closedLine = own.any { it.tag == "MOUTH_CLOSE" }
        val byId = source.meshes.associateBy { it.id }
        require(targets.all { it in byId } && inputs.layers.keys.all { it in byId }) { "Unknown fitted mouth mesh" }
        val vertexInputs = inputs.sourceVertices
        val rawMeshes = vertexInputs?.let {
            ScaffoldMeshContext.decodeRawMeshes(it.resource, checkpoint).also { meshes ->
                require(it.targets.values.all { target -> target.canonical in meshes }) { "Unknown fitted mouth canonical mesh" }
            }
        }.orEmpty()
        val head = inputs.head?.let { BindingLandmarks.resolveHeadTurn(it, landmarks) }?.rig(checkpoint)
        val active = source.parameters.mapTo(hashSetOf()) { it.id }
        val drawables = source.meshes.map { original ->
            checkpoint()
            val capturedLayer = inputs.layers[original.id]
            val geometry = original.geometry
            if (original.id !in targets || capturedLayer == null || geometry == null) return@map original
            val liveBounds = BindingLandmarks.resolveMeshBounds(capturedLayer.bounds, original.id, landmarks)
            val (liveCx, liveCy) = BindingLandmarks.resolveMeshCentroid(capturedLayer.centroidX, capturedLayer.centroidY, original.id, landmarks)
            val liveAperture = if (capturedLayer.tag in openTags) {
                BindingLandmarks.resolveMouthAperture(capturedLayer.aperture ?: capturedLayer.bounds, landmarks)
            } else capturedLayer.aperture
            val layer = if (liveBounds == capturedLayer.bounds && liveCx == capturedLayer.centroidX &&
                liveCy == capturedLayer.centroidY && liveAperture == capturedLayer.aperture
            ) capturedLayer else capturedLayer.copy(bounds = liveBounds, centroidX = liveCx, centroidY = liveCy, aperture = liveAperture)
            val covered = covers(layer, inputs, mouth)
            val follow = if (mouth != null && covered) follow(mouth, layer, layered, lipped) else null
            val faceSkin = mouth != null && lipped && !mouth.fit.hasLines && layer.tag == "FACE" && layer.role == null
            val mouthFace = mouth != null && (layer.role == null || layer.role == "SHADOW") &&
                (layer.tag in setOf("FACE", "NOSE") || layer.tag == "FACE_DETAIL" && mouth.fit.toMouth(layer.centroidX, layer.centroidY).second > 0f)
            val raw = vertexInputs?.targets?.get(original.id)?.takeIf { target ->
                val expectedParent = target.parent?.let { p -> scaffold?.let { ScaffoldBinding.deformerId(it, original.id, p) } ?: p }
                BindingWrap.isDirectParent(original.parent, expectedParent)
            }?.let { rawMeshes.getValue(it.canonical) }
            val suppliedPositions = sourcePositions[original.id]
            val matches = raw != null && matchesSource(raw, geometry, layer.frame, checkpoint)
            // Only the opening and lip skin replace their geometry grid below. Surrounding
            // face/nose meshes receive additive mouth shapes on their existing topology;
            // changing their vertices here would strand the preceding face grid and shapes.
            val upgradeMesh = upgradeToSource && original.id !in preservedMeshes && (covered || faceSkin) &&
                raw != null && suppliedPositions == null && !matches
            val nextMesh = if (!upgradeMesh) geometry else {
                val frame = layer.frame
                val normalized = FloatArray(raw.rigPositions.size) { index ->
                    val coordinate = raw.rigPositions[index]
                    if (original.parent == null) coordinate
                    else if (index % 2 == 0) (coordinate - frame.left) / frame.width.coerceAtLeast(1e-4f)
                    else (coordinate - frame.top) / frame.height.coerceAtLeast(1e-4f)
                }
                MeshGeometry(Floats.wrap(normalized), Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles))
            }
            val positions by lazy {
                suppliedPositions ?: if (matches || upgradeMesh) raw.rigPositions else positions(geometry.positions.shared(), layer.frame)
            }
            val grid = when {
                mouth != null && follow != null -> if (layer.tag == "MOUTH_CLOSE") mouth.closedGrid(positions, layer.frame, mouthForm)
                    else mouth.grid(positions, layer.frame, mouthForm, mouthOpen, follow, inputs.chin)
                mouth != null && faceSkin -> mouth.faceGrid(positions, layer.frame, mouthForm, mouthOpen, inputs.chin)
                layer.tag in openTags && inputs.fallback != null -> fallbackGrid(positions, layer, inputs.fallback)
                layer.tag in tags && original.offsets == null -> KeyGrid.single(meshOffsets(FloatArray(positions.size)))
                else -> original.offsets
            }
            val masks = if (layer.tag in components || covered && layer.tag in openTags &&
                (layer.role != null || layer.clipped) && follow in inner) {
                mouthMask(layer, inputs, byId.keys)?.let { listOf(it) }.orEmpty()
            } else original.maskedBy
            val channels = original.channels.toMutableMap()
            if (layer.preset && layer.tag in tags) {
                val opacity = opacity(layer.tag, closedLine && covered, inputs.closedMouth,
                    mouth?.fit?.layered != null && covered, inputs.teethFade, original.opacity)
                if (opacity != null) channels[Channel.OPACITY] = opacity
                else if (channels[Channel.OPACITY]?.axes?.any { it.parameter == mouthOpen } == true)
                    channels.remove(Channel.OPACITY)
            }
            if (mouth?.options?.depth == true && covered && Channel.MULTIPLY_COLOR !in channels &&
                (follow in inner || follow == MouthRig.Follow.TONGUE ||
                    layer.tag == "MOUTH_OPEN" && layer.role == null && inputs.separateInside)) {
                channels[Channel.MULTIPLY_COLOR] = channel(floatArrayOf(0f, 0.25f, 1f)) { key ->
                    val light = if (key == 0f) 0.72f else if (key < 1f) 0.82f else 1f
                    ChannelValue.Color(Rgb(light, light * 0.97f, light * 0.97f))
                }
            }
            val updated = if (nextMesh === geometry && grid === original.offsets && channels == original.channels && masks == original.maskedBy)
                original else original.copy(geometry = nextMesh, offsets = grid, channels = channels, maskedBy = masks)
            val rebuiltMouthMesh = suppliedPositions != null && layer.tag in tags
            if (!rebuiltMouthMesh && (mouth == null || follow == null && !mouthFace)) return@map updated
            val mouthShapes = if (mouth != null && follow != null) {
                val closed = layer.tag == "MOUTH_CLOSE"
                val depth = when (follow) {
                    MouthRig.Follow.UPPER_TEETH -> 0.06f
                    MouthRig.Follow.LOWER_TEETH -> 0.10f
                    MouthRig.Follow.TONGUE -> 0.16f
                    MouthRig.Follow.DEEP -> 0.20f
                    MouthRig.Follow.INSIDE, MouthRig.Follow.OPENING -> 0f
                    else -> if (layer.tag == "MOUTH_OPEN" && inputs.separateInside) 0.12f else 0f
                }
                mouth.shapes(positions, layer.frame, closed,
                    { opens -> if (!opens) Float.NaN else if (closed) 0f else 1f },
                    layer.tag == "TONGUE", follow, chin = inputs.chin) +
                    if (depth > 0f && angleX in active && angleY in active)
                        mouth.depthShapes(positions, layer.frame, depth, angleX, angleY) else emptyList()
            } else if (mouth != null && mouthFace) {
                mouth.faceShapes(positions, layer.frame, inputs.chin, layer.tag == "NOSE", mouthOpen,
                    MouthRig.SPRING.takeIf { mouth.options.spring }, lippedSkin = faceSkin)
            } else emptyList()
            val headShapes = if (head != null && layer.turnsWithHeadMesh && angleX in active && angleY in active &&
                (rebuiltMouthMesh || faceSkin || follow != null)) {
                val rest = when {
                    mouth != null && faceSkin -> mouth.atRestFace(positions, inputs.chin)
                    mouth != null && follow != null && layer.tag != "MOUTH_CLOSE" -> mouth.atRest(positions, follow, inputs.chin)
                    else -> positions
                }
                head.shapes(rest, layer.frame, HeadShell.SKIN, angleX, angleY)
            } else emptyList()
            val replaced = headShapes.mapTo(hashSetOf()) { it.parameter }
            val retained = original.shapes.filterNot { it.parameter in replaced }
            val shapes = retained + neutralize(mouthShapes.filter { it.parameter in active } + headShapes, updated)
            if (shapes == updated.shapes) updated else updated.copy(shapes = shapes)
        }
        val parameters = source.parameters.map {
            if (it.id == mouthOpen && mouth != null && mouth.openKeys.last() > it.max) it.copy(max = mouth.openKeys.last()) else it
        }
        return withTongues(source.copy(meshes = drawables, parameters = parameters), targets, inputs, mouth, tongueId)
    }

    private fun withTongues(
        model: RigIR, targets: Set<String>, inputs: MouthFittedInputs, mouth: MouthRig?, tongueId: (String) -> String,
    ): RigIR {
        if (mouth?.fit?.layered == null || !mouth.options.capture || !mouth.options.tongue ||
            model.parameters.none { it.id == MouthRig.TONGUE_OUT }) return model
        val lower = model.meshes.filter { inputs.layers[it.id]?.role in setOf("LOWER_LIP", "LOWER_LINE") }
            .maxOfOrNull { it.drawOrder } ?: return model
        val copies = model.meshes.mapNotNull { original ->
            val layer = inputs.layers[original.id] ?: return@mapNotNull null
            if (original.id !in targets || layer.tag != "TONGUE" || !covers(layer, inputs, mouth)) return@mapNotNull null
            val mesh = original.geometry ?: return@mapNotNull null
            val positions = positions(mesh.positions.shared(), layer.frame)
            val id = tongueId(original.id)
            require(model.meshes.none { it.id == id }) { "Generated tongue ID already exists: $id" }
            val base = original.copy(id = id, maskedBy = emptyList(), channels = emptyMap(), opacity = 0f,
                drawOrder = lower + 1f, offsets = mouth.grid(positions, layer.frame, mouthForm, mouthOpen,
                    MouthRig.Follow.PROTRUDING_TONGUE, inputs.chin))
            val shapes = mouth.protrudingTongueShapes(positions, layer.frame, original.opacity, chin = inputs.chin)
            val normalized = neutralize(shapes, base).mapIndexed { bindingIndex, binding ->
                if (binding.parameter != MouthRig.TONGUE_OUT) binding else binding.copy(shapes = binding.shapes.mapIndexed { i, form ->
                    form?.let { MeshShape(it.deltas, it.drawOrder, shapes[bindingIndex].shapes[i]!!.opacity, it.multiply, it.screen) }
                })
            }
            original.id to base.copy(shapes = normalized)
        }.toMap()
        if (copies.isEmpty()) return model
        val needsGap = model.meshes.any { it.drawOrder > lower && it.drawOrder < lower + 2f }
        fun children(children: List<ChildRef>): List<ChildRef> = children.flatMap { child ->
            val copy = (child as? ChildRef.MeshRef)?.let { copies[it.id] }
            if (copy == null) listOf(child) else listOf(ChildRef.MeshRef(copy.id), child)
        }
        val drawables = model.meshes.map { drawable ->
            if (needsGap && drawable.drawOrder > lower && inputs.layers[drawable.id]?.overridesDrawOrder == false)
                drawable.copy(drawOrder = drawable.drawOrder + 1f) else drawable
        } + copies.values
        return model.copy(meshes = drawables, parts = model.parts.map { it.copy(children = children(it.children)) },
            rootChildren = children(model.rootChildren)).withDerivedRenderRoot()
    }

    private fun neutralize(shapes: List<BlendBinding<MeshShape>>, drawable: Mesh): List<BlendBinding<MeshShape>> {
        val pose: (String) -> Float = { id -> if (id == "ParamEyeLOpen" || id == "ParamEyeROpen") 1f else 0f }
        val rest by lazy { drawable.channels.scalarAt(Channel.OPACITY, drawable.opacity, pose) }
        val order by lazy { drawable.channels.scalarAt(Channel.DRAW_ORDER, drawable.drawOrder, pose) }
        val multiply by lazy { drawable.channels.colorAt(Channel.MULTIPLY_COLOR, drawable.multiply, pose) }
        val screen by lazy { drawable.channels.colorAt(Channel.SCREEN_COLOR, drawable.screen, pose) }
        val deltas by lazy { meshGridDefaultDeltas(drawable, pose) }
        return shapes.map { binding ->
            binding.copy(shapes = binding.shapes.map { form ->
                form?.let {
                    val opacity = if (binding.parameter in MouthRig.OPENING && !it.opacity.isNaN()) it.opacity * drawable.opacity else rest
                    val base = if (binding.parameter in angles) deltas?.takeIf { d -> d.size == it.deltas.size } else null
                    val src = it.deltas.shared()
                    val positions = if (base == null) it.deltas else Floats.wrap(FloatArray(base.size) { i -> src[i] + base[i] })
                    MeshShape(positions, order, opacity, multiply, screen)
                }
            })
        }
    }

    private fun mouthMask(layer: MouthFittedInputs.Layer, inputs: MouthFittedInputs, present: Set<String>): String? {
        val candidates = inputs.maskSources.mapNotNull { id -> inputs.layers[id]?.takeIf { id in present }?.let { id to it } }
        val sameSide = candidates.filter { it.second.side == layer.side }
        val exact = sameSide.filter { it.second.variant == layer.variant }
        val neutral = candidates.filter { it.second.side == "NONE" }
        return MouthMaskAssociation.select(layer.bounds,
            exact.ifEmpty { sameSide.ifEmpty { neutral.ifEmpty { candidates } } }) { it.second.bounds }?.first
    }

    private fun positions(vertices: FloatArray, frame: Bounds): FloatArray = FloatArray(vertices.size) { i ->
        if (i % 2 == 0) frame.left + vertices[i] * frame.width else frame.top + vertices[i] * frame.height
    }

    /** Compare the exact source normalization, including same-topology edits to rest vertices. */
    private fun matchesSource(raw: ScaffoldMesh.RawMesh, geometry: MeshGeometry, frame: Bounds, checkpoint: () -> Unit): Boolean {
        if (raw.rigPositions.size != geometry.positions.size || !raw.triangles.contentEquals(geometry.indices.shared())) return false
        val width = frame.width.coerceAtLeast(1e-4f)
        val height = frame.height.coerceAtLeast(1e-4f)
        for (i in raw.rigPositions.indices step 2) {
            if (i % 1024 == 0) checkpoint()
            val x = (raw.rigPositions[i] - frame.left) / width
            val y = (raw.rigPositions[i + 1] - frame.top) / height
            if (x.toRawBits() != geometry.positions[i].toRawBits() || y.toRawBits() != geometry.positions[i + 1].toRawBits()) return false
        }
        return true
    }

    private fun fallbackGrid(positions: FloatArray, layer: MouthFittedInputs.Layer, fallback: MouthFittedInputs.Fallback): KeyGrid<MeshOffsets> {
        val axes = listOf(KeyAxis(mouthForm, Floats.values(-1f, 0f, 1f)), KeyAxis(mouthOpen, Floats.values(0f, 0.5f, 1f)))
        val cells = buildList {
            for ((f, form) in axes[0].keys.shared().withIndex()) for ((o, open) in axes[1].keys.shared().withIndex()) {
                val deltas = FloatArray(positions.size)
                for (i in positions.indices step 2) {
                    val (x, y) = fallback.point(positions[i], positions[i + 1], layer.aperture ?: layer.bounds, form, open)
                    deltas[i] = (x - positions[i]) / layer.frame.width.coerceAtLeast(1e-4f)
                    deltas[i + 1] = (y - positions[i + 1]) / layer.frame.height.coerceAtLeast(1e-4f)
                }
                add(KeyCell(Ints.values(f, o), meshOffsets(deltas)))
            }
        }
        return KeyGrid(axes, cells)
    }

    private fun covers(layer: MouthFittedInputs.Layer, inputs: MouthFittedInputs, mouth: MouthRig?): Boolean =
        mouth != null && layer.variant == inputs.variant && layer.tag in tags && (layer.role == null || layer.role in roles)

    private fun follow(mouth: MouthRig, layer: MouthFittedInputs.Layer, layered: Boolean, lipped: Boolean): MouthRig.Follow {
        val whole = if (mouth.options.exactClose) MouthRig.Follow.WHOLE_TIGHT else MouthRig.Follow.WHOLE
        return when (layer.tag) {
            "TOOTH_T" -> MouthRig.Follow.UPPER_TEETH
            "TOOTH_B" -> MouthRig.Follow.LOWER_TEETH
            "TONGUE" -> MouthRig.Follow.TONGUE
            "MOUTH_CLOSE" -> whole
            else -> when (layer.role) {
                "UPPER_LINE" -> MouthRig.Follow.UPPER_LINE
                "LOWER_LINE" -> MouthRig.Follow.LOWER_LINE
                "UPPER_LIP" -> MouthRig.Follow.UPPER_LIP
                "LOWER_LIP" -> MouthRig.Follow.LOWER_LIP
                "HIGHLIGHT", "SHADOW" -> {
                    val (u, v) = mouth.fit.toMouth(layer.centroidX, layer.centroidY)
                    val top = MouthFit.sample(mouth.fit.upper, u)
                    val bottom = MouthFit.sample(mouth.fit.lower, u)
                    val margin = (bottom - top) * 0.2f
                    when {
                        v < top + margin -> MouthRig.Follow.UPPER_LIP
                        v > bottom - margin -> MouthRig.Follow.LOWER_LIP
                        layer.role == "SHADOW" -> MouthRig.Follow.DEEP
                        lipped -> MouthRig.Follow.INSIDE
                        else -> MouthRig.Follow.OPENING
                    }
                }
                else -> if (layer.clipped && layered) MouthRig.Follow.DEEP else if (layered) MouthRig.Follow.OPENING else whole
            }
        }
    }

    private fun opacity(tag: String, swap: Boolean, closed: Boolean, layered: Boolean, fadePercent: Float, layerOpacity: Float): KeyGrid<ChannelValue>? {
        if (layerOpacity <= 0f) return null
        val fade = (fadePercent / 100f).coerceAtLeast(0.01f)
        fun fadeIn() = channel(floatArrayOf(0f, fade, 1f)) { ChannelValue.Scalar((it / fade).coerceIn(0f, 1f) * layerOpacity) }
        fun swapTrack(closedDrawing: Boolean) = channel(floatArrayOf(0f, MouthRig.SWAP, 1f)) {
            ChannelValue.Scalar((if ((it == 0f) == closedDrawing) 1f else 0f) * layerOpacity)
        }
        return when (tag) {
            "MOUTH_CLOSE" -> if (swap) swapTrack(true) else channel(floatArrayOf(0f, 1f)) { ChannelValue.Scalar((1f - it) * layerOpacity) }
            "MOUTH" -> if (swap) swapTrack(false) else null
            "MOUTH_OPEN" -> if (swap) swapTrack(false) else if (closed) fadeIn() else null
            else -> if (layered && !swap) null else fadeIn()
        }
    }

    private fun channel(keys: FloatArray, value: (Float) -> ChannelValue) =
        KeyGrid(listOf(KeyAxis(mouthOpen, Floats.wrap(keys))), keys.mapIndexed { index, key -> KeyCell(Ints.values(index), value(key)) })

    private companion object {
        const val mouthForm = "ParamMouthForm"
        const val mouthOpen = "ParamMouthOpenY"
        const val angleX = "ParamAngleX"
        const val angleY = "ParamAngleY"
        val angles = setOf(angleX, angleY, "ParamAngleZ")
        val openTags = setOf("MOUTH", "MOUTH_OPEN")
        val components = setOf("TOOTH_T", "TOOTH_B", "TONGUE")
        val tags = openTags + components + "MOUTH_CLOSE"
        val lipSkin = setOf("UPPER_LIP", "LOWER_LIP")
        val lips = lipSkin + setOf("UPPER_LINE", "LOWER_LINE")
        val roles = lips + setOf("HIGHLIGHT", "SHADOW")
        val inner = setOf(MouthRig.Follow.DEEP, MouthRig.Follow.INSIDE, MouthRig.Follow.OPENING)
    }
}

/** Supplies the source binding candidate for host-side composition and lowering. */
class MouthFittedSourceAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext, checkpoint: () -> Unit): ModifierModelChanges {
        val coarse = context.values[COARSE_CONTEXT]?.jsonObject ?: return MouthFittedAlgorithm()
            .candidateChanges(input, instance, context, checkpoint, lowerShapes = false)
        val captured = MouthFittedInputs.decode(context)
        val vertices = requireNotNull(captured.sourceVertices)
        val ordinary = ScaffoldAlgorithm().buildSource(ModifierAlgorithmContext(coarse,
            context.resources.filterKeys { it.startsWith("ordinary:") }.mapKeys { it.key.removePrefix("ordinary:") }), checkpoint)
            .meshes.associate { it.id to it.geometry }
        // Upgrade untouched ordinary geometry only. Authored or split topology keeps its own
        // vertices, UVs and indices; sub-features retain their explicit eligibility checks.
        val indexed = buildSet {
            input.glues.forEach { add(it.meshA); add(it.meshB) }
            input.authoring.paths.forEach { add(it.mesh) }
            input.authoring.vertexGroups.forEach { add(it.mesh) }
            input.advanced.colliders.forEach { it.mesh?.let(::add) }
            input.advanced.simulations.forEach { simulation ->
                simulation.targets.forEach { add(it.mesh) }
                addAll(simulation.particles.anchorMesh.filter(String::isNotEmpty))
                simulation.statics.forEach { addAll(it.offsets.keys) }
            }
        }
        val preserved = input.meshes.filter { mesh ->
            val target = vertices.targets[mesh.id] ?: return@filter true
            val expected = ordinary[target.canonical]
            val geometry = mesh.geometry
            mesh.id in indexed || geometry != expected || mesh.shapes.any {
                    captured.head == null || !captured.layers.getValue(mesh.id).turnsWithHeadMesh ||
                        it.parameter !in setOf("ParamAngleX", "ParamAngleY")
                }
        }.mapTo(hashSetOf()) { it.id }
        return MouthFittedAlgorithm(upgradeToSource = true, preservedMeshes = preserved)
            .candidateChanges(input, instance, context, checkpoint, lowerShapes = false)
    }

    companion object { const val COARSE_CONTEXT = "ordinary_mouth_scaffold" }
}
