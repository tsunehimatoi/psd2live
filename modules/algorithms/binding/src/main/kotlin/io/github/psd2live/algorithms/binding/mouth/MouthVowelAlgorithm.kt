/** Adds vowel parameters and additive vowel shape tracks to a fitted mouth binding. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Adds only the vowel parameters and the fitted mouth's additive vowel tracks. */
class MouthVowelAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val scaffold = instance.config.getValue("scaffold").jsonPrimitive.content
        val base = instance.config.getValue("base").jsonPrimitive.content
        val scaffoldProvider = input.requireScaffoldV2(scaffold, instance.targets) {
            "Mouth vowel v2 requires a shared v2 scaffold"
        }
        require(input.hasCompatibleProvider("mouth/fitted", base, instance.targets, 1..2, JsonPrimitive(scaffold))) {
            "Mouth vowel v2 requires a compatible fitted mouth provider"
        }

        val structure = scaffoldProvider.toInstance(scaffold)
        val context = input.context
        val captured = MouthFittedInputs.decode(ModifierAlgorithmContext(context.values.getValue("source").jsonObject,
            context.resources, context.upstream))
        val vertices = requireNotNull(captured.sourceVertices)
        val raw = ScaffoldMeshContext.decodeRawMeshes(vertices.resource, checkpoint)
        val landmarks = BindingLandmarks.of(input)
        val capturedAperture = captured.layers.values.firstOrNull { it.tag in openTags && it.role == null }
            ?.let { it.aperture ?: it.bounds }
        val mouth = (BindingLandmarks.resolveMouthSource(captured.source, capturedAperture, landmarks)
            ?: return mouthParameterOnlyChanges(input, instance, parameters(context),
                context.values.getValue("folder").jsonPrimitive.content)).rig()
        require(mouth.options.vowels)
        val follows = context.values.getValue("follows").jsonObject
        require(captured.layers.keys == vertices.targets.keys && captured.layers.keys == follows.keys &&
            follows.keys.all { ModifierTarget("mesh", it) in instance.targets })
        val live = input.parameters
        val declared = parameters(context)
        val byParameter = live.associateBy { it.id }
        val additions = requireCompatibleParameterAdditions(input, declared) {
            "Incompatible vowel parameter ${it.id}"
        }
        val open = requireNotNull(input.parameter("ParamMouthOpenY"))
        require(!open.blend && open.default == 0f)
        val mouthForm = "ParamMouthForm"
        val mouthOpen = open.id
        val rest: (String) -> Float = { parameter -> byParameter[parameter]?.default ?: if (parameter in eyeOpen) 1f else 0f }
        val updates = captured.layers.map { (id, layer) ->
            checkpoint()
            val mesh = requireNotNull(input.mesh(id))
            val target = vertices.targets.getValue(id)
            val geometry = requireNotNull(mesh.geometry)
            val material = raw.getValue(target.canonical)
            val parent = target.parent?.let { ScaffoldBinding.deformerId(structure, id, it) }
            require(mesh.shapes.none { it.parameter in vowelIds }) {
                "Mouth vowel v2 requires a mesh without existing vowel tracks: $id"
            }
            val frame = layer.frame
            val resolved = resolveMouthSourceGeometry(input, mesh, geometry, material, frame, target.parent, parent, checkpoint)
            val points = resolved.points
            val positions = resolved.positions
            val matchesSource = resolved.matchesSource
            val follow = follows.getValue(id).jsonPrimitive.contentOrNull
            val role = follow?.let(MouthRig.Follow::valueOf)
            val closed = layer.tag == "MOUTH_CLOSE"
            val shapes = if (role == null) {
                mouth.faceShapes(points, frame, captured.chin, false, mouthOpen, null, lippedSkin = true)
            } else {
                mouth.shapes(points, frame, closed, { opens -> if (!opens) Float.NaN else if (closed) 0f else 1f },
                    layer.tag == "TONGUE", role, chin = captured.chin)
            }
            val opacity = if (mesh.opacity <= 0f) 0f else mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
            val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { byParameter[it]?.default ?: 0f })
            val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
            val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
            val neutralized = shapes.filter { it.parameter in vowelIds }.map { binding ->
                binding.copy(shapes = binding.shapes.map { form ->
                    form?.let { MeshShape(it.deltas, order,
                        if (mesh.opacity <= 0f) 0f else if (it.opacity.isNaN()) opacity else it.opacity * mesh.opacity,
                        multiply, screen) }
                })
            }
            val projected = if (matchesSource) neutralized else {
                val sourceGrid = when {
                    role == null -> mouth.faceGrid(points, frame, mouthForm, mouthOpen, captured.chin)
                    closed -> mouth.closedGrid(points, frame, mouthForm)
                    else -> mouth.grid(points, frame, mouthForm, mouthOpen, role, captured.chin)
                }
                mouthProjectShapes(input, live + additions, mesh, target.parent, parent,
                    points, positions, frame, sourceGrid, neutralized, checkpoint)
            }
            ModifierObjectUpdate(mesh, mesh.copy(shapes = mesh.shapes + projected))
        }
        val ribbonUpdates = mouthOutlineRibbonUpdates(input, live + additions, context, mouth, vowelIds, rest, checkpoint)
        val treeChange = appendParameterTreeGroupChange(
            input, instance, ModifierParameterGroups.MOUTH, context.values.getValue("folder").jsonPrimitive.content,
            declared.map { it.id }, additions.mapTo(hashSetOf()) { it.id },
        )
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates + ribbonUpdates),
            parameterTree = treeChange)
    }

    companion object {
        const val TYPE = "mouth.vowel"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6d6f7574682e766f77656c.v2/vowel"
        val WRITES = setOf("mesh", "parameter", "hierarchy")
        val optionalUpstream = setOf("face/fitted", "face.depth-turn", "mouth.outline")
        private val openTags = setOf("MOUTH", "MOUTH_OPEN")
        private val eyeOpen = setOf("ParamEyeLOpen", "ParamEyeROpen")
        private val vowelIds = MouthRig.VOWELS.mapTo(hashSetOf()) { it.second }

        fun context(source: ModifierAlgorithmContext, follows: Map<String, MouthRig.Follow?>, names: Map<String, String>,
                    folder: String, outlineRibbons: JsonArray? = null) =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "mouth-vowel/1")
                put("source", source.values)
                put("follows", JsonObject(follows.mapValues { it.value?.name?.let(::JsonPrimitive) ?: JsonNull }))
                put("names", JsonObject(names.mapValues { JsonPrimitive(it.value) }))
                put("folder", folder)
                if (outlineRibbons != null && outlineRibbons.isNotEmpty()) put("outlineRibbons", outlineRibbons)
            }, source.resources)

        fun parameters(context: ModifierAlgorithmContext): List<Parameter> {
            require((context.values.keys - "outlineRibbons") == setOf("schema", "source", "follows", "names", "folder") &&
                context.values.getValue("schema").jsonPrimitive.content == "mouth-vowel/1")
            val names = context.values.getValue("names").jsonObject
            return MouthRig.VOWELS.map { (_, id) ->
                Parameter(id, names.getValue(id).jsonPrimitive.content, 0f, 1f, 0f, blend = true,
                    keys = Floats.wrap(floatArrayOf(0f, 1f)))
            }
        }
    }
}
