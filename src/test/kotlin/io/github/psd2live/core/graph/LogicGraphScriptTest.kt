package io.github.psd2live.core.graph

import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogicGraphScriptTest {

	@Test
	fun compilesGlslStyleExpressionScriptAndStateTransitions() {
		val script = """
			// React to stroking and cloth pulling
			float head_react = smoothstep(0.1, 0.8, input.stroke_speed);
			param.AngleZ += smooth_damp(head_react * 12.0, 0.15);
			expr.blush = input.stroke_speed > 0.5;
			if (input.cloth_tension > 0.6) {
				state.main = "annoyed";
			}
		""".trimIndent()
		val baseSm = StateMachineIR(
			id = "main",
			initialState = "idle",
			states = listOf(SmStateIR("idle", clip = "idle"), SmStateIR("annoyed", clip = "annoyed")),
		)
		val res = LogicGraphScript.compile(script, listOf(baseSm))
		assertTrue(res.errors.isEmpty(), "Unexpected errors: ${res.errors}")
		assertEquals(listOf("stroke_speed", "cloth_tension"), res.graph.inputs.map { it.name })
		assertEquals(1, res.graph.stateSlots)
		assertTrue(res.graph.ops.any { it is GraphOpIR.Smoothstep })
		assertTrue(res.graph.ops.any { it is GraphOpIR.SmoothDamp })
		assertTrue(res.graph.ops.any { it is GraphOpIR.WriteParam && it.param == "AngleZ" && it.mode == GraphWriteMode.ADD })
		assertTrue(res.graph.ops.any { it is GraphOpIR.SetExpression && it.expression == "blush" })
		assertEquals(1, res.graph.machines.single().transitions.size)
		assertEquals("annoyed", res.graph.machines.single().transitions.single().to)

		// Round-trip decompile back to script and re-compile cleanly
		val decompiled = LogicGraphScript.toScript(res.graph)
		val recompiled = LogicGraphScript.compile(decompiled, listOf(baseSm))
		assertTrue(recompiled.errors.isEmpty(), "Decompiled script failed: ${recompiled.errors}\n$decompiled")
	}
}
