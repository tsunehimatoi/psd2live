/**
 * Source context builders for mouth, lip-outline, vowel, capture, tongue, jaw, spring, and depth rig modifiers.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.MouthCaptureAlgorithm
import io.github.psd2live.algorithms.binding.MouthColumn
import io.github.psd2live.algorithms.binding.MouthFittedInputs
import io.github.psd2live.algorithms.binding.MouthFittedSourceAlgorithm
import io.github.psd2live.algorithms.binding.MouthJawAlgorithm
import io.github.psd2live.algorithms.binding.MouthOutlineInputs
import io.github.psd2live.algorithms.binding.MouthOutlineOwner
import io.github.psd2live.algorithms.binding.MouthRig
import io.github.psd2live.algorithms.binding.MouthSpringAlgorithm
import io.github.psd2live.algorithms.binding.MouthTongueAlgorithm
import io.github.psd2live.algorithms.binding.MouthVowelAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigFittedFaceSource
import io.github.psd2live.core.RigMouthOutlineSource
import io.github.psd2live.core.fit.FittedMouth
import io.github.psd2live.core.modifier.source.RigStaticSourceCollector
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.settings.RigModule
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DeformerId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun RigModifierSource.mouthFittedContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val preceding = activeBefore(instance)
    val precedingWithFitted = if (preceding.any { it.type == "mouth/fitted" || it.type == "mouth" }) preceding
        else preceding + instance.copy(type = "mouth/fitted")
    val (native, context) = RigFittedMouthModuleSource.context(this, scaffold, precedingWithFitted, activeModule = null, neutralScaffold = true)
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { layersById[it] }?.let { t.id to it } }.toMap()
    val measured = RigFittedMouthModuleSource.measure(this, native, context, precedingWithFitted, targetLayers)
    // Older pre-1.0.68 workers did not support the coarse scaffold field; check semantic version cleanly.
    val pinned = instance.plugin
    if (pinned != null && pinned.id.startsWith("builtin.") &&
        !BuiltinModifierPlugins.isSameVersionBuiltinReference(instance.type, instance.version, pinned)
    ) {
        val parsedVersion = runCatching { ModifierPluginVersion.parse(pinned.version, legacy = true) }.getOrNull()
        if (parsedVersion == null || parsedVersion < ModifierPluginVersion.parse("1.0.68")) {
            val bundled = BundledAlgorithmArtifacts.find(instance.type, instance.version)?.manifest
            val saved = ModifierPluginStore.shared.findRunnable(pinned)?.manifest
            if (bundled == null || saved == null || saved.copy(name = bundled.name, version = bundled.version) != bundled) return measured
        }
    }
    val ordinary = sourceScaffoldContext(scaffold)
    return ModifierAlgorithmContext(
        JsonObject(
            measured.values + mapOf(
                ModifierParameterI18n.CONTEXT_KEY to partParameterContext(instance, "fitted").values.getValue(ModifierParameterI18n.CONTEXT_KEY),
                MouthFittedSourceAlgorithm.COARSE_CONTEXT to ordinary.values,
            ),
        ),
        measured.resources + ordinary.resources.mapKeys { "ordinary:${it.key}" },
        measured.upstream,
    )
}

internal fun RigModifierSource.mouthLegacyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { layersById[it] }?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.mouthLegacySourceInputs(
        analysis, sourceConfig(), meshCache, targetLayers, primaryByLayer, sourceScaffoldContext(scaffold),
    )
}

internal fun RigModifierSource.mouthOutlineContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    provider(instance)
    val preceding = activeBefore(instance)
    val fittedProvider = preceding.lastOrNull {
        (it.type == "mouth/fitted" || it.type == "mouth") && it.config["scaffold"] == instance.config["scaffold"]
    }?.id
    val headProvider = preceding.lastOrNull {
        (it.type in setOf("face/fitted", "face.depth-turn") ||
            (it.type == "face" && ((it.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted" ||
                it.config["depthTurn"]?.jsonPrimitive?.booleanOrNull == true))) &&
            it.config["scaffold"] == instance.config["scaffold"]
    }?.id
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { layersById[it] }?.let { t.id to it } }.toMap()
    val thickness = instance.config["values"]?.jsonObject?.get("thickness")?.jsonPrimitive?.floatOrNull ?: 1.5f
    val color = instance.config["color"]?.jsonPrimitive?.intOrNull
    val outlineConfig = activeRecipeConfig(instance).copy(
        mouthOutlineEnabled = true,
        mouthThickness = thickness,
        mouthColor = color,
    )
    val outlineRigContext by lazy { RigBuilder.rigContext(analysis, outlineConfig, meshCache) }
    val owners = targetLayers.mapNotNull { (id, layer) ->
        if (layer.semantic.tag !in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) || layer.semantic.role != null) null
        else {
            val parent = outlineRigContext.parentAndFrame(layer, outlineConfig).first
            val carriedByFace = outlineRigContext.faceTurn(outlineConfig) != null &&
                (parent == DeformerId(ScaffoldHead.faceId) || parent in outlineRigContext.underFace)
            id to RigMouthOutlineSource.Owner(
                layer.source.id.raw, id, fittedProvider = fittedProvider,
                headOnMesh = headProvider != null && MouthOutlineOwner.headOnMesh(parent?.raw, carriedByFace),
            )
        }
    }.toMap()
    val head = headProvider?.let { providerId ->
        RigFittedFaceSource.headTurn(outlineRigContext, outlineConfig)?.let { turn ->
            MouthFittedInputs.Head(
                providerId, turn.centerX, turn.centerY, turn.radiusX, turn.radiusY, turn.turn, turn.depth, turn.chinY,
            )
        }
    }
    return RigMouthOutlineSource.capture(analysis, outlineConfig, owners, head = head, cache = meshCache).encode()
}

internal fun RigModifierSource.mouthModuleContextImpl(instance: RigModifierInstance, module: RigModule): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val preceding = activeBefore(instance)
    val extraModules = buildList {
        if (preceding.none { it.type == "mouth/fitted" || it.type == "mouth" }) {
            add(instance.copy(type = "mouth/fitted", config = JsonObject(instance.config - "values" - "tuning")))
        }
        if (module == RigModules.MOUTH_TONGUE &&
            instance.config["capture"]?.jsonPrimitive?.booleanOrNull == true &&
            preceding.none { it.type == RigModules.MOUTH_CAPTURE.id }
        ) {
            add(instance.copy(type = RigModules.MOUTH_CAPTURE.id, config = JsonObject(instance.config - "values" - "tuning")))
        }
        if (module == RigModules.MOUTH_SPRING &&
            instance.config["jaw"]?.jsonPrimitive?.booleanOrNull == true &&
            preceding.none { it.type == RigModules.MOUTH_JAW.id }
        ) {
            add(instance.copy(type = RigModules.MOUTH_JAW.id, config = JsonObject(instance.config - "values" - "tuning")))
        }
    }
    val precedingWithFitted = preceding + extraModules
    val (native, context) = RigFittedMouthModuleSource.context(this, scaffold, precedingWithFitted, activeModule = module, neutralScaffold = true)
    val allTargetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { layersById[it] }?.let { t.id to it } }.toMap()
    val fitted = context.fittedMouth(native)
    val rig = fitted?.rig
    val hasSeparateMouth = fitted?.result?.layers?.any { it.semantic.tag == SemanticTag.MOUTH } == true
    val lippedSkin = allTargetLayers.entries.mapNotNullTo(linkedSetOf()) { (id, layer) ->
        if (fitted != null && rig != null && layer.semantic.tag == SemanticTag.FACE &&
            layer.semantic.role == null && fitted.lipped && !rig.fit.hasLines
        ) id else null
    }
    val targetLayers = when (module) {
        RigModules.MOUTH_TONGUE -> allTargetLayers.filter { (_, layer) -> fitted != null && fitted.covers(layer) }
        RigModules.MOUTH_VOWEL, RigModules.MOUTH_CAPTURE -> allTargetLayers.filter { (id, layer) ->
            (fitted != null && fitted.covers(layer)) || id in lippedSkin
        }
        RigModules.MOUTH_SPRING -> allTargetLayers.filter { (id, _) -> id in lippedSkin }
        RigModules.MOUTH_DEPTH -> allTargetLayers.filter { (_, layer) ->
            (fitted != null && fitted.covers(layer)) ||
                (layer.semantic.tag == SemanticTag.MOUTH_OPEN && layer.semantic.role == null && hasSeparateMouth)
        }
        else -> allTargetLayers
    }
    val measured = RigFittedMouthModuleSource.measure(this, native, context, precedingWithFitted, targetLayers)
    val fittedProvider = preceding.lastOrNull {
        it.type in setOf("mouth/fitted", "mouth") && it.config["scaffold"] == instance.config["scaffold"] &&
            it.targets.containsAll(instance.targets)
    }
    val inner = if (fittedProvider == null) measured else {
        val captured = MouthFittedInputs.decode(measured)
        val bound = MouthFittedInputs.decode(mouthFittedContext(fittedProvider))
        val motion = captured.source?.options
        val binding = bound.source?.let { base ->
            if (motion == null) base else base.copy(
                options = base.options.copy(
                    vowels = motion.vowels, capture = motion.capture, jaw = motion.jaw, jawShare = motion.jawShare,
                    depth = motion.depth, depthAmount = motion.depthAmount, spring = motion.spring, tongue = motion.tongue,
                ),
            )
        }
        // Add-ons capture motion options at their own position, but their source topology
        // and base fit remain those emitted by their fitted provider. In particular,
        // inserting outline ribbons cannot silently enable exactClose on the owner grid.
        captured.copy(
            source = binding,
            chin = bound.chin,
            layers = captured.layers.mapValues { (id, layer) -> layer.copy(frame = bound.layers.getValue(id).frame) },
            sourceVertices = requireNotNull(bound.sourceVertices).let { vertices ->
                vertices.copy(targets = vertices.targets.filterKeys { it in captured.layers })
            },
        ).encode()
    }
    val folder = tr("model.group.mouth")
    val boundInputs = MouthFittedInputs.decode(inner)
    val boundFitted = fitted?.let {
        FittedMouth(it.result, boundInputs.source?.rig(), boundInputs.chin, analysis.layers, boundInputs.source)
    }
    val followsOrNull = targetLayers.mapValues { (_, layer) ->
        if (boundFitted != null && boundFitted.covers(layer)) boundFitted.follow(layer) else null
    }
    val outlineRibbons = if (module !in setOf(RigModules.MOUTH_VOWEL, RigModules.MOUTH_CAPTURE, RigModules.MOUTH_TONGUE)) null else {
        val foldedOutline = stack.instances.singleOrNull {
            it.id == instance.id && it.type == "mouth" && ModifierPartConfig.enabled(it.config, "outline")
        }?.let { partChild(it, RigModules.MOUTH_OUTLINE.id) }
        val outlines = preceding.filter { it.type == "mouth.outline" && it.config["scaffold"] == instance.config["scaffold"] } +
            listOfNotNull(foldedOutline)
        if (outlines.isEmpty()) null else buildJsonArray {
            for (outlineInstance in outlines) {
                val outlineInputs = MouthOutlineInputs.decode(mouthOutlineContext(outlineInstance))
                val thickness = outlineInstance.config["values"]?.jsonObject?.get("thickness")?.jsonPrimitive?.floatOrNull ?: 1.5f
                for ((ownerId, target) in outlineInputs.targets) {
                    if (ownerId !in targetLayers || target.rasterColumns.size < 2 || target.sides.isEmpty()) continue
                    for (side in target.sides.sorted()) addJsonObject {
                        put("id", outlineInstance.outputId("mouth-lip:$ownerId:$side"))
                        put("side", side)
                        put("thickness", thickness)
                        put("frame", Json.encodeToJsonElement(ModifierSourceBounds.serializer(), target.frame))
                        put(
                            "columns",
                            Json.encodeToJsonElement(ListSerializer(MouthColumn.serializer()), target.rasterColumns),
                        )
                    }
                }
            }
        }.takeIf { it.isNotEmpty() }
    }
    return when (module) {
        RigModules.MOUTH_VOWEL -> MouthVowelAlgorithm.context(
            inner, followsOrNull, module.defines.associate { it.id to tr(it.nameKey) }, folder, outlineRibbons,
        )
        RigModules.MOUTH_CAPTURE -> MouthCaptureAlgorithm.context(
            inner, followsOrNull, lippedSkin, module.defines.associate { it.id to tr(it.nameKey) }, folder, outlineRibbons,
        )
        RigModules.MOUTH_TONGUE -> MouthTongueAlgorithm.context(
            inner, targetLayers.mapValues { (_, layer) -> requireNotNull(boundFitted).follow(layer) },
            tr(module.defines.single().nameKey), folder, outlineRibbons,
        )
        RigModules.MOUTH_SPRING -> MouthSpringAlgorithm.context(
            // Spring captures only the jaw overshoot. Tongue motion belongs to its own
            // binding and does not affect the neutral/open jaw poses used by spring.
            boundInputs.copy(source = boundInputs.source?.let { it.copy(options = it.options.copy(tongue = false)) }).encode(),
            lippedSkin, tr(module.defines.single().nameKey), folder, tr("model.physics.mouthSpring"),
        )
        RigModules.MOUTH_DEPTH -> ModifierAlgorithmContext(
            buildJsonObject {
                put("schema", "mouth-depth/1")
                put("source", inner.values)
                put(
                    "interior",
                    JsonObject(targetLayers.mapValues { (_, layer) ->
                        val follow = boundFitted?.follow(layer)
                        val depth = when (follow) {
                            MouthRig.Follow.UPPER_TEETH -> 0.06f
                            MouthRig.Follow.LOWER_TEETH -> 0.1f
                            MouthRig.Follow.TONGUE -> 0.16f
                            MouthRig.Follow.DEEP -> 0.2f
                            MouthRig.Follow.INSIDE,
                            MouthRig.Follow.OPENING -> 0f
                            else -> if (layer.semantic.tag == SemanticTag.MOUTH_OPEN && hasSeparateMouth) 0.12f else 0f
                        }
                        val shade = follow == MouthRig.Follow.TONGUE ||
                            follow == MouthRig.Follow.DEEP ||
                            follow == MouthRig.Follow.INSIDE ||
                            follow == MouthRig.Follow.OPENING ||
                            (layer.semantic.tag == SemanticTag.MOUTH_OPEN && layer.semantic.role == null && hasSeparateMouth)
                        buildJsonObject { put("depth", depth); put("shade", shade) }
                    }),
                )
            },
            inner.resources,
        )
        else -> ModifierAlgorithmContext(buildJsonObject { put("source", inner.values) }, inner.resources)
    }
}

internal fun RigModifierSource.mouthCheekLidContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val names = eyeModuleParameterNames(RigModules.MOUTH_CHEEK_LID)
    return RigStaticSourceCollector.mouthCheekLidSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, names, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.mouthJawContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val cfg = activeRecipeConfig(instance)
    val rigContext = RigBuilder.rigContext(analysis, cfg, meshCache, neutralScaffold = true)
    val rig = rigContext.fittedMouth(cfg)?.rig
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { layersById[it] }?.let { t.id to it } }
        .filter { (_, layer) ->
            val tag = layer.semantic.tag
            tag == SemanticTag.FACE || tag == SemanticTag.NOSE ||
                (tag == SemanticTag.FACE_DETAIL && rig != null && rigContext.rigLayer(layer).let { aligned ->
                    rig.fit.toMouth(aligned.centroidX, aligned.centroidY).second > 0f
                })
        }.toMap()
    val scaffold = instance.config["scaffold"]
    val preceding = activeBefore(instance).filter { it.config["scaffold"] == scaffold }
    val providers = linkedMapOf<String, String>()
    for (p in preceding) {
        if (p.type in MouthJawAlgorithm.optionalUpstream) {
            providers[p.type] = p.id
        }
    }
    return RigStaticSourceCollector.mouthJawSourceInputs(
        analysis, atlas, cfg, meshCache, targetLayers, primaryByLayer, providers,
    )
}
