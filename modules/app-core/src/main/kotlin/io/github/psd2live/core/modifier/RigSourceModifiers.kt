/**
 * Definitions and deterministic ID helpers for source-aware rig binding modifiers (scaffold and folded parts).
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.BodyPartAlgorithm
import io.github.psd2live.algorithms.binding.BrowPartAlgorithm
import io.github.psd2live.algorithms.binding.EyePartAlgorithm
import io.github.psd2live.algorithms.binding.FacePartAlgorithm
import io.github.psd2live.algorithms.binding.HairPartAlgorithm
import io.github.psd2live.algorithms.binding.MouthPartAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldBinding
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Source-aware parts of the binding algorithms. The scaffold is explicit and contains no motion. */
object RigSourceModifiers {
    const val SCAFFOLD = "rig.scaffold"
    const val EYE = "eye"
    const val BROW = "brow"
    const val FACE = "face"
    const val BODY = "body"
    const val HAIR = "hair"
    const val MOUTH = "mouth"
    val PART_TYPES = listOf(FACE, EYE, BROW, MOUTH, BODY, HAIR)

    private fun partUpstream(type: String): Set<String> = ModifierPartConfig.features[type].orEmpty().values.flatMap { child ->
        val definition = RigLegacyBindings.definition(RigLegacyBindings.spec(child), null)
        definition.requires + definition.optionalUpstream
    }.toSet() - SCAFFOLD

    private fun partDefinitions(source: RigModifierSource?): List<RigModifierDefinition> = listOf(
        RigModifierDefinition(
            type = EYE,
            version = 1,
            requires = setOf(SCAFFOLD),
            provides = setOf("eye/fitted", "eye/legacy"),
            exclusiveFamily = "base:eye",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify eye's scaffold" }
                val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
                require(mode == "fitted" || mode == "legacy") { "Invalid eye mode: $mode" }
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Eye targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            plugin = object : ChangingModifierAlgorithmPlugin by EyePartAlgorithm(), ModifierOptionalUpstream {
                override val optionalUpstream = partUpstream(EYE)
            },
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            authorContext = { requireNotNull(source).eyePartContext(it) },
        ),
        RigModifierDefinition(
            type = BROW,
            version = 1,
            requires = setOf(SCAFFOLD),
            provides = setOf("brow/fitted", "brow/legacy"),
            exclusiveFamily = "base:brow",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify brow's scaffold" }
                val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
                require(mode == "fitted" || mode == "legacy") { "Invalid brow mode: $mode" }
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Brow targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            plugin = object : ChangingModifierAlgorithmPlugin by BrowPartAlgorithm(), ModifierOptionalUpstream {
                override val optionalUpstream = setOf("eye/fitted") + partUpstream(BROW)
            },
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics", "restPose"),
            authorContext = { requireNotNull(source).browPartContext(it) },
        ),
        RigModifierDefinition(
            type = FACE,
            version = 1,
            requires = setOf(SCAFFOLD),
            provides = setOf("face/fitted", "face/legacy"),
            exclusiveFamily = "base:face",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify face's scaffold" }
                val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
                require(mode == "fitted" || mode == "legacy") { "Invalid face mode: $mode" }
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Face targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter"),
            plugin = object : ChangingModifierAlgorithmPlugin by FacePartAlgorithm(), ModifierOptionalUpstream {
                override val optionalUpstream = partUpstream(FACE)
            },
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter"),
            authorContext = { requireNotNull(source).facePartContext(it) },
        ),
        RigModifierDefinition(
            type = BODY,
            version = 1,
            requires = setOf(SCAFFOLD),
            provides = setOf("body/legacy"),
            exclusiveFamily = "base:body",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify body's scaffold" }
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Body targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            plugin = object : ChangingModifierAlgorithmPlugin by BodyPartAlgorithm(), ModifierOptionalUpstream {
                override val optionalUpstream = setOf("face/legacy", "face/fitted") + partUpstream(BODY)
            },
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            authorContext = { requireNotNull(source).bodyPartContext(it) },
        ),
        RigModifierDefinition(
            type = HAIR,
            version = 1,
            requires = setOf(SCAFFOLD, "body/legacy", "face/legacy"),
            provides = setOf("hair/chains", "hair/legacy"),
            exclusiveFamily = "base:hair",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify hair's scaffold" }
                val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "chains"
                require(mode == "chains" || mode == "legacy") { "Invalid hair mode: $mode" }
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Hair targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            plugin = HairPartAlgorithm(),
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics"),
            authorContext = { requireNotNull(source).hairPartContext(it) },
        ),
        RigModifierDefinition(
            type = MOUTH,
            version = 1,
            requires = setOf(SCAFFOLD),
            provides = setOf("mouth/fitted", "mouth/legacy"),
            exclusiveFamily = "base:mouth",
            providers = { mapOf(SCAFFOLD to it.config.getValue("scaffold").jsonPrimitive.content) },
            upstreamInputs = true,
            appliedConfig = { it.config },
            parameters = { requireNotNull(source).partParameters(it) },
            validate = { _, instance ->
                require("scaffold" in instance.config) { "Specify mouth's scaffold" }
                val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
                require(mode == "fitted" || mode == "legacy") { "Invalid mouth mode: $mode" }
                ClosedMouthVisibility.fromConfig(instance.config)
                require(instance.targets.all { it.kind == "mesh" && source?.hasMesh(it.id) == true }) {
                    "Mouth targets must have captured source layers"
                }
                requireNotNull(source).provider(instance)
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics", "rest_pose", "textures", "authoring"),
            plugin = object : ChangingModifierAlgorithmPlugin by MouthPartAlgorithm(), ModifierOptionalUpstream {
                override val optionalUpstream = setOf(
                    "face/fitted", "face.depth-turn", "body/legacy", "face/legacy",
                    "eye/fitted", "eye.smile", "eye.wide",
                ) + partUpstream(MOUTH)
            },
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy", "relations", "parameter", "physics", "restPose", "textures", "authoring"),
            authorContext = { requireNotNull(source).mouthPartContext(it) },
        ),
    )

    fun rawDefinitions(source: RigModifierSource?): List<RigModifierDefinition> = listOf(1, 2).map { version ->
        RigModifierDefinition(
            SCAFFOLD,
            version,
            exclusiveFamily = SCAFFOLD,
            appliedConfig = { it.config },
            validate = { _, instance ->
                require(instance.config.keys.all { it in setOf("featureDisplacement", "corrections", "frontHairSway", "backHairSway") }) { "Unknown binding scaffold configuration" }
                instance.config["corrections"]?.jsonObject?.let { corrections ->
                    require(corrections.keys.all { it in setOf("moves", "eyeParts") }) { "Invalid binding scaffold corrections" }
                    WorkspaceSettingsCodec.mergeRecipe(RigRecipe.Modern, corrections)
                }
                for (key in listOf("featureDisplacement", "frontHairSway", "backHairSway")) {
                    val _ = instance.config[key]?.jsonPrimitive?.boolean
                }
                require(instance.targets.all { it.kind == "mesh" }) { "A binding scaffold targets source meshes" }
                val input = requireNotNull(source) { "Binding modifiers require the captured source artwork" }
                require(instance.targets.all { input.hasMesh(it.id) }) { "A binding scaffold target has no source layer" }
            },
            composableKinds = setOf("mesh", "part", "deformer", "hierarchy"),
            plugin = ScaffoldAlgorithm(),
            changeWrites = setOf("mesh", "part", "deformer", "hierarchy"),
            authorContext = { requireNotNull(source).scaffoldContext(it) },
        )
    } + partDefinitions(source) + RigLegacyBindings.specs.map { RigLegacyBindings.definition(it, source) }

    fun definitions(source: RigModifierSource?): List<RigModifierDefinition> {
        val raw = rawDefinitions(source)
        if (source == null) return raw
        return raw.map { def ->
            def.copy(
                irAuthorContext = { beforeIr, instance ->
                    val staged = source.forStage(beforeIr)
                    if (staged === source) def.authorContext(instance)
                    else staged.definitionFor(def.type, def.version).authorContext(instance)
                },
                workerIrAuthorContext = def.workerAuthorContext?.let { workerFn ->
                    { beforeIr, instance ->
                        val staged = source.forStage(beforeIr)
                        if (staged === source) workerFn(instance)
                        else (staged.definitionFor(def.type, def.version).workerAuthorContext
                            ?: staged.definitionFor(def.type, def.version).authorContext)(instance)
                    }
                },
            )
        }
    }

    /** Version 2 retains the source hierarchy; version 1 keeps persisted per-mesh identities replayable. */
    fun deformerId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean = instance.type == SCAFFOLD && instance.version >= 2) =
        ScaffoldBinding.deformerId(instance, mesh, canonical, shared)

    fun partId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean = instance.type == SCAFFOLD && instance.version >= 2) =
        ScaffoldBinding.partId(instance, mesh, canonical, shared)
}
