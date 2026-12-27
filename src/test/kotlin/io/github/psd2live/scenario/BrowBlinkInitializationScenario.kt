package io.github.psd2live.scenario

import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ModifierStatus
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class BrowBlinkInitializationScenario {
    @TempDir lateinit var temp: Path

    @Test fun browBlinkInitializesAndReopensWhenEyeWideningHasNoFit() =
        Studio.run(temp, Characters.browWithUnfittableEye()) {
            edit("initialize modifiers", "modifier_initialize", req("modifiers" to "recommended"))
            val entries = now.model.modifierEvaluation!!.entries
            assertTrue(entries.any { (it.instance.type == "eye" && ModifierPartConfig.enabled(it.instance.config, "wide")) ||
                it.instance.type == "eye.wide" }, "The preset must request widening")
            val blink = entries.single { (it.instance.type == "brow" && ModifierPartConfig.enabled(it.instance.config, "blink")) ||
                it.instance.type == "brow.blink" }
            assertEquals(ModifierStatus.ACTIVE, blink.status, blink.errorDetails ?: blink.error)

            val open = ParameterId("ParamEyeLOpen")
            assertEquals(1f, puppet.parameters.single { it.id == open }.max)
            val brow = DrawableId(now.model.rig.ownLayerIdByDrawableId.entries.single { it.value == "brow_l" }.key)
            val evaluator = RigDeformationEvaluator()
            val rest = evaluator.evaluate(puppet, mapOf(open to 1f)).worldPositions.getValue(brow)
            val closed = evaluator.evaluate(puppet, mapOf(open to 0f)).worldPositions.getValue(brow)
            assertTrue(!rest.contentEquals(closed), "Blink must move the brow even without widening")
            reopen()
        }
}
