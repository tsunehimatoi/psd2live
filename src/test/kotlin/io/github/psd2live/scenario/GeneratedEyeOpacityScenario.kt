package io.github.psd2live.scenario

import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import java.nio.file.Path
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.ParameterId
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class GeneratedEyeOpacityScenario {
    @TempDir lateinit var temp: Path

    @Test fun addingOpacityStopsKeepsFittedAndWideEyeBindings() {
        val source = Characters.eyed()
        val empty = source.copy(rigEdits = source.rigEdits.copy(modifierStack = RigModifierStack().toJson()))
        val targets = Studio(temp.resolve("ordinary"), emptySet()).use { studio ->
            studio.open(empty).puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
        }
        val stack = RigModifierStack().add("rig.scaffold", 2, targets, id = "scaffold")
            .add("eye/fitted", 1, targets, req("scaffold" to "scaffold"), id = "fit")
            .add("eye.wide", 1, targets, req("scaffold" to "scaffold", "base" to "fit"), id = "wide")
        val document = empty.copy(rigEdits = empty.rigEdits.copy(modifierStack = stack.toJson()))

        Studio.run(temp.resolve("editing"), document, setOf(Studio.Check.UNDO, Studio.Check.REPLAY)) {
            val open = ParameterId("ParamEyeLOpen")
            val eyeTargets = listOf(mesh("lash_l"), mesh("iris_l"), mesh("white_l"))
            val parameters = puppet.parameters.associateBy { it.id }
            assertEquals(2f, parameters.getValue(open).max)
            assertNotNull(parameters[ParameterId("ParamEyeBallX")])

            fun opacity(id: String, key: Float): Float {
                val drawable = puppet.drawables.single { it.id.raw == id }
                return drawable.channelGrids.scalarAt(FormChannel.OPACITY, drawable.opacity, paramValue = {
                    if (it == open) key else parameters.getValue(it).default
                })
            }
            fun setOpacity(target: String, key: Float, opacity: Float) = buildJsonObject {
                put("op", "set")
                put("target", "mesh:$target")
                putJsonObject("key") { put(open.raw, key) }
                putJsonObject("channels") { put("opacity", opacity) }
            }
            val eye = eyeTargets.first()
            edit("key existing wide opacity", "keyform_apply", buildJsonObject {
                put("changes", JsonArray(listOf(setOpacity(eye, 2f, .65f))))
            })
            assertEquals(.65f, opacity(eye, 2f), .0001f)
            val before = now
            val historySize = runtime.history().selections.size
            val stops = listOf(0f to 0f, .15f to .1f, .5f to .55f, 1f to 1f)
            edit("fade lashes, iris and white", "keyform_apply", buildJsonObject {
                put("changes", JsonArray(eyeTargets.flatMap { target -> stops.map { (key, value) -> setOpacity(target, key, value) } }))
            })
            fun verify() {
                assertEquals(parameters, puppet.parameters.associateBy { it.id })
                assertEquals(historySize + 1, runtime.history().selections.size)
                assertEquals(before.historyHead, head().parentId)
                assertTrue(now.model.modifierEvaluation!!.entries.all { it.status == ModifierStatus.ACTIVE })
                assertEquals(before.document.rigEdits.authoringJournal, now.document.rigEdits.authoringJournal)
                for (target in eyeTargets) for ((key, value) in stops)
                    assertEquals(value, opacity(target, key), .0001f, "$target at $key")
                assertEquals(.65f, opacity(eye, 2f), .0001f)
            }
            verify()
            reopen()
            verify()
        }
    }
}
