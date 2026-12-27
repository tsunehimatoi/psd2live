package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceLayoutPreview
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspacePlaybackSessions
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.WorkspaceGeneration
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test

@org.junit.jupiter.api.Tag("integration")
class LayoutAnimationPreviewScenario {
    @TempDir lateinit var temp: Path

    @Test fun placedSourceLayerFollowsTheExistingMotionWithoutWritingHistory() = Studio.run(temp, Characters.withPlacedHat()) {
        val hat = DrawableId(mesh("hat"))
        val face = DrawableId(mesh("face"))
        fun points(id: DrawableId, pose: Map<ParameterId, Float> = emptyMap()) =
            RigCanvasSupport.evaluateExact(now.model, pose).worldPositions.getValue(id)
        fun displacement(a: FloatArray, b: FloatArray) = a.indices.maxOf { abs(a[it] - b[it]) }

        val original = points(hat)
        edit("move the pending source layer", "layer_transform", req("layer_id" to "hat", "translate" to listOf(9, 12)))
        val placed = points(hat)
        expect("artwork placement", abs(placed[0] - original[0] - 9f) < 0.05f &&
            abs(placed[1] - original[1] + 12f) < 0.05f) { "The source layer did not move" }

        val angle = ParameterId("ParamAngleZ")
        val clip = MotionClip("layout-turn", "Layout turn", loop = false, duration = 1f, fadeIn = 0f, fadeOut = 0f,
            curves = listOf(MotionCurveMath.linear(angle.raw, listOf(0f to 0f, 1f to 30f))))
        edit("save an animation curve", "motion_put", req("clip" to MotionClips.toJson(clip)))

        fun checkPreview() {
            val before = now
            val history = runtime.history()
            val playback = WorkspacePlaybackSessions(runtime)
            val display = WorkspaceLayoutPreview.animationModel(before.document, before.model)
            val shown = display.rig.puppet.drawables.single { it.id == hat }
            expect("preview parent", shown.parentDeformerId?.raw == "DeformHeadContainer") {
                "The pending hat's preview parent is ${shown.parentDeformerId}"
            }
            expect("authored parent", puppet.drawables.single { it.id == hat }.parentDeformerId == null) {
                "Preview changed the authored hierarchy"
            }
            val begin = playback.configure(before.projectId, before.state, "layout", req("mode" to "start", "clip_id" to clip.id))
            val later = playback.frame("layout", 0.75f)
            fun pose(frame: JsonObject) = frame.getValue("values").jsonObject.entries.associate { (id, value) ->
                ParameterId(id) to value.jsonPrimitive.float
            }
            expect("clock", pose(begin)[angle] == 0f && pose(later)[angle] == 22.5f) { "Playback did not sample the existing curve" }
            val start = RigCanvasSupport.evaluateExact(display, pose(begin)).worldPositions
            val animated = RigCanvasSupport.evaluateExact(display, pose(later)).worldPositions
            expect("placement", displacement(start.getValue(hat), placed) < 0.05f) { "Binding moved the mesh at rest" }
            val moved = displacement(start.getValue(hat), animated.getValue(hat))
            expect("motion", moved > 1f && displacement(placed, points(hat, pose(later))) == 0f) {
                "The preview should move the pending hat through the existing head rotation, but moved $moved"
            }
            expect("existing rig", displacement(animated.getValue(face), points(face, pose(later))) == 0f &&
                display.rig.puppet.parameters == puppet.parameters) { "Preview changed the generated rig or its axes" }
            val moc = display.runtimeBundle.assets.single { it.path.endsWith(".moc3") }
            val sdkModel = RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(moc.bytes), null))
            expect("preview runtime bundle", sdkModel.drawables.single { it.id == hat }.parentDeformerId == shown.parentDeformerId) {
                "The preview bundle does not contain the temporary parent"
            }
            expect("read only", now.state == before.state && now.historyHead == before.historyHead && runtime.history() == history) {
                "Preview or playback created a project revision"
            }
        }

        checkPreview()
        reopen("save and cold reopen the Layout project")
        expect("pending after reopening", WorkspaceLayoutPreview.pendingIds(now.document) == setOf("hat")) {
            "The archive lost the pending-layer status"
        }
        checkPreview()

        allow("REGENERATION_CONFLICT")
        edit("generate the real binding", "rig_generate", req())
        expect("normal generation", now.document.layout.generation == WorkspaceGeneration.Generated && mesh("hat") == hat.raw &&
            puppet.drawables.single { it.id == hat }.parentDeformerId?.raw == "DeformHeadContainer" &&
            motion(hat.raw, angle.raw, 30f) > 1.0) { "The normal generator did not bind the source mesh" }
        expect("no pending layers", WorkspaceLayoutPreview.animationModel(now.document, now.model) === now.model) {
            "Preview replaced a fully generated model"
        }
    }

    @Test fun aPlacedMaterialInAnExplicitStackFindsTheExistingScopedDeformer() {
        val document = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
        Studio.run(temp, document.copy(rigEdits = document.rigEdits.copy(modifierStack = RigModifierStack().toJson()))) {
            edit("use the explicit modern rig", "modifier_switch", req("group" to "modern"))
            val material = now.document.layout.layerMaterials.getValue("face")
            edit("place a tagged material", "layer_place", req("material_id" to material, "layer_id" to "pending_face",
                "rect" to mapOf("left" to 68, "top" to 66, "width" to 24, "height" to 24)))
            edit("tag the pending layer", "layer_classify", req("layer_id" to "pending_face", "role" to "face"))
            val id = mesh("pending_face")
            val original = puppet.drawables.single { it.id.raw == id }
            expect("placed layer waits", WorkspaceLayoutPreview.pendingIds(now.document) == setOf("pending_face") &&
                original.parentDeformerId == null) { "The placed material is already bound" }
            val display = WorkspaceLayoutPreview.animationModel(now.document, now.model)
            val shown = display.rig.puppet.drawables.single { it.id.raw == id }
            expect("scoped deformer", shown.parentDeformerId != null &&
                puppet.deformers.any { it.id == shown.parentDeformerId } && motion(id, "ParamAngleX", 20f, display.rig.puppet) > 0.1) {
                "The placed material did not inherit the existing modern rig's motion"
            }
        }
    }

    @Test fun rootAndCustomBindingsTakePrecedenceAndUngeneratedLayoutRemainsStatic() {
        val waiting = Characters.withPlacedHat()
        val root = waiting.copy(parentOverrides = waiting.parentOverrides + ("hat" to null))
        Studio.run(Files.createDirectory(temp.resolve("root")), root) {
            expect("explicit root", WorkspaceLayoutPreview.animationModel(now.document, now.model) === now.model) {
                "Preview ignored an explicit root binding"
            }
        }
        Studio.run(Files.createDirectory(temp.resolve("custom")), waiting) {
            val id = mesh("hat")
            structural("bind the hat to an authored warp", "canvas_warp" to req("id" to "HatWarp", "name" to "Hat", "meshes" to listOf(id)))
            expect("custom binding", WorkspaceLayoutPreview.animationModel(now.document, now.model) === now.model &&
                puppet.drawables.single { it.id.raw == id }.parentDeformerId?.raw == "HatWarp") {
                "Preview changed an authored binding"
            }
            structural("explicitly bind the hat back to the root", "rig_edit_structure" to req("edits" to
                listOf(mapOf("kind" to "mesh", "action" to "bind", "id" to id, "space" to "canvas", "parent_id" to null))))
            expect("root in authored journal", WorkspaceLayoutPreview.animationModel(now.document, now.model) === now.model &&
                puppet.drawables.single { it.id.raw == id }.parentDeformerId == null) { "Preview undid the authored unbind" }
        }
        val ungenerated = waiting.copy(layout = waiting.layout.copy(generation = WorkspaceGeneration.NotGenerated))
        Studio.run(Files.createDirectory(temp.resolve("ungenerated")), ungenerated) {
            expect("ungenerated layout", WorkspaceLayoutPreview.animationModel(now.document, now.model) === now.model &&
                puppet.deformers.isEmpty() && puppet.parameters.isEmpty()) { "Preview generated an empty rig" }
        }
    }
}
