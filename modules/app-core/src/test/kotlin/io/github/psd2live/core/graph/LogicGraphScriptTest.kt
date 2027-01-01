/** Verifies LogicGraphScript compilation, decompilation round-trips, and visual node graph editing. */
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

	@Test
	fun visualNodeGraphSupportsWiringCycleGuardMuteDuplicateAndBidirectionalScriptSync() {
		var doc = LogicGraphDocument()
		val (d1, nIn) = doc.addNode(LogicNodeKind.INPUT, 20f, 40f, mapOf("name" to "stroke_speed"))
		val (d2, nMul) = d1.addNode(LogicNodeKind.MATH, 260f, 40f, mapOf("op" to "mul"), mapOf("b" to 12f))
		val (d3, nOut) = d2.addNode(LogicNodeKind.WRITE_PARAM, 500f, 40f, mapOf("param" to "ParamAngleZ", "mode" to "add"))
		doc = d3
			.connect(nIn.id, "out", nMul.id, "a")
			.connect(nMul.id, "out", nOut.id, "value")

		// Cycle prevention rejects back-edge from downstream to upstream
		assertTrue(doc.wouldCreateCycle(nOut.id, nIn.id))
		val cyclicAttempt = doc.connect(nOut.id, "out", nIn.id, "a")
		assertEquals(doc.links, cyclicAttempt.links)

		// Generated script compiles cleanly to valid LogicGraphIR
		val script = doc.toScript()
		val compiled = LogicGraphScript.compile(script)
		assertTrue(compiled.errors.isEmpty(), "Generated script failed: ${compiled.errors}\n$script")
		assertTrue(compiled.graph.ops.any { it is GraphOpIR.Mul })
		assertTrue(compiled.graph.ops.any { it is GraphOpIR.WriteParam && it.param == "ParamAngleZ" })

		// Muting the Multiply node bypasses it cleanly (passes input directly to output)
		val mutedScript = doc.toggleMute(setOf(nMul.id)).toScript()
		val mutedCompiled = LogicGraphScript.compile(mutedScript)
		assertTrue(mutedCompiled.errors.isEmpty(), "Muted script failed: ${mutedCompiled.errors}\n$mutedScript")
		assertTrue(mutedCompiled.graph.ops.none { it is GraphOpIR.Mul })

		// Duplicate preserves internal links between duplicated nodes
		val (dupDoc, dupIds) = doc.duplicateNodes(setOf(nIn.id, nMul.id))
		assertEquals(2, dupIds.size)
		assertEquals(doc.nodes.size + 2, dupDoc.nodes.size)
		assertEquals(doc.links.size + 1, dupDoc.links.size)

		// Round-trip script -> visual graph -> script
		val lifted = LogicGraphModel.fromScript(script, emptyList())
		assertTrue(lifted.nodes.size >= 3)
		val reScript = lifted.toScript()
		assertTrue(LogicGraphScript.compile(reScript).errors.isEmpty())
	}
}
