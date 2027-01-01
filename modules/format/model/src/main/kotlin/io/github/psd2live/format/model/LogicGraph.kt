/**
 * IR types for AOT-compiled expression graphs and state machines serialized to runtime GRPH chunks.
 */
package io.github.psd2live.format.model

/** Blend mode for a compiled graph parameter write instruction. */
public enum class GraphWriteMode(public val code: Int) {
	OVERWRITE(0),
	ADD(1),
	MULTIPLY(2),
}

/** One named input slot on the graph's zero-allocation input bus. */
public data class GraphInputIR(val name: String, val defaultValue: Float = 0f)

/** One flat AOT instruction matching `runtime/src/graph.rs` (`GRPH` chunk v1). */
public sealed interface GraphOpIR {
	public data class Const(val dst: Int, val value: Float) : GraphOpIR
	public data class ReadTime(val dst: Int) : GraphOpIR
	public data class ReadDt(val dst: Int) : GraphOpIR
	public data class ReadInput(val slot: Int, val dst: Int) : GraphOpIR
	public data class ReadParam(val param: String, val dst: Int) : GraphOpIR
	public data class ReadState(val sm: Int, val state: Int, val dst: Int) : GraphOpIR
	public data class ReadStateTime(val sm: Int, val dst: Int) : GraphOpIR

	public data class Add(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Sub(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Mul(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Div(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Neg(val a: Int, val dst: Int) : GraphOpIR
	public data class Abs(val a: Int, val dst: Int) : GraphOpIR
	public data class Min(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Max(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Clamp(val x: Int, val lo: Int, val hi: Int, val dst: Int) : GraphOpIR
	public data class Mix(val a: Int, val b: Int, val t: Int, val dst: Int) : GraphOpIR
	public data class Smoothstep(val edge0: Int, val edge1: Int, val x: Int, val dst: Int) : GraphOpIR
	public data class Sin(val a: Int, val dst: Int) : GraphOpIR
	public data class Cos(val a: Int, val dst: Int) : GraphOpIR
	public data class Sqrt(val a: Int, val dst: Int) : GraphOpIR

	public data class Lt(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Le(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Gt(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Ge(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class And(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Or(val a: Int, val b: Int, val dst: Int) : GraphOpIR
	public data class Not(val a: Int, val dst: Int) : GraphOpIR
	public data class Select(val cond: Int, val tVal: Int, val fVal: Int, val dst: Int) : GraphOpIR

	public data class SmoothDamp(val target: Int, val smoothTime: Int, val stateSlot: Int, val dst: Int) : GraphOpIR
	public data class Spring(val target: Int, val stiffness: Int, val damping: Int, val stateSlot: Int, val dst: Int) : GraphOpIR

	public data class WriteParam(val param: String, val src: Int, val weight: Int, val mode: GraphWriteMode) : GraphOpIR
	public data class SetExpression(val expression: String, val active: Int) : GraphOpIR
}

public data class SmStateIR(
	val id: String,
	val clip: String? = null,
	val layer: Int = 0,
	val fadeIn: Float = 0.2f,
	val onFinish: String? = null,
	val expression: String? = null,
)

public data class SmTransitionIR(
	val from: String? = null, // null = ANY_STATE
	val to: String,
	val condReg: Int,
	val priority: Int = 0,
	val fadeTime: Float = -1f,
)

public data class StateMachineIR(
	val id: String,
	val initialState: String,
	val states: List<SmStateIR>,
	val transitions: List<SmTransitionIR> = emptyList(),
)

/** AOT-compiled expression graph and state machines written to `.p2lrt` `GRPH` chunk. */
public data class LogicGraphIR(
	val registerCount: Int,
	val stateSlots: Int = 0,
	val inputs: List<GraphInputIR> = emptyList(),
	val ops: List<GraphOpIR> = emptyList(),
	val machines: List<StateMachineIR> = emptyList(),
) {
	public val isEmpty: Boolean get() = ops.isEmpty() && machines.isEmpty()
}
