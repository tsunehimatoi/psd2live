/** Compiles and decompiles C/GLSL-style expression scripts to and from AOT [LogicGraphIR] bytecode. */
package io.github.psd2live.core.graph

import io.github.psd2live.format.model.*

/**
 * Compiler for the C/GLSL-style expression script language into AOT [LogicGraphIR] bytecode
 * executed with zero allocations by `p2lrt` (`GRPH` chunk).
 *
 * Supported statements:
 * - `float name = <expr>;`
 * - `param.<ParamId> = <expr>;` / `+=` / `*=`
 * - `expr.<ExprId> = <cond_expr>;`
 * - `if (<cond_expr>) { state.<sm_id> = "<state_id>"; }`
 */
object LogicGraphScript {

	data class CompileResult(
		val graph: LogicGraphIR,
		val errors: List<String> = emptyList(),
	)

	fun compile(source: String, machines: List<StateMachineIR> = emptyList()): CompileResult {
		val tokens = tokenize(source)
		val compiler = Compiler(tokens, machines)
		compiler.parseProgram()
		return CompileResult(compiler.build(), compiler.errors)
	}

	/** Decompiles a [LogicGraphIR] back into canonical C/GLSL expression script for dual-mode editing. */
	fun toScript(graph: LogicGraphIR): String {
		val sb = StringBuilder()
		val regExpr = HashMap<Int, String>()
		for (op in graph.ops) {
			when (op) {
				is GraphOpIR.Const -> regExpr[op.dst] = formatFloat(op.value)
				is GraphOpIR.ReadTime -> regExpr[op.dst] = "time"
				is GraphOpIR.ReadDt -> regExpr[op.dst] = "dt"
				is GraphOpIR.ReadInput -> regExpr[op.dst] = "input.${graph.inputs.getOrNull(op.slot)?.name ?: "in${op.slot}"}"
				is GraphOpIR.ReadParam -> regExpr[op.dst] = "param.${op.param}"
				is GraphOpIR.ReadState -> regExpr[op.dst] = "state_is(${op.sm}, ${op.state})"
				is GraphOpIR.ReadStateTime -> regExpr[op.dst] = "state_time(${op.sm})"
				is GraphOpIR.Add -> regExpr[op.dst] = "(${regExpr[op.a]} + ${regExpr[op.b]})"
				is GraphOpIR.Sub -> regExpr[op.dst] = "(${regExpr[op.a]} - ${regExpr[op.b]})"
				is GraphOpIR.Mul -> regExpr[op.dst] = "(${regExpr[op.a]} * ${regExpr[op.b]})"
				is GraphOpIR.Div -> regExpr[op.dst] = "(${regExpr[op.a]} / ${regExpr[op.b]})"
				is GraphOpIR.Neg -> regExpr[op.dst] = "(-${regExpr[op.a]})"
				is GraphOpIR.Abs -> regExpr[op.dst] = "abs(${regExpr[op.a]})"
				is GraphOpIR.Min -> regExpr[op.dst] = "min(${regExpr[op.a]}, ${regExpr[op.b]})"
				is GraphOpIR.Max -> regExpr[op.dst] = "max(${regExpr[op.a]}, ${regExpr[op.b]})"
				is GraphOpIR.Clamp -> regExpr[op.dst] = "clamp(${regExpr[op.x]}, ${regExpr[op.lo]}, ${regExpr[op.hi]})"
				is GraphOpIR.Mix -> regExpr[op.dst] = "mix(${regExpr[op.a]}, ${regExpr[op.b]}, ${regExpr[op.t]})"
				is GraphOpIR.Smoothstep -> regExpr[op.dst] = "smoothstep(${regExpr[op.edge0]}, ${regExpr[op.edge1]}, ${regExpr[op.x]})"
				is GraphOpIR.Sin -> regExpr[op.dst] = "sin(${regExpr[op.a]})"
				is GraphOpIR.Cos -> regExpr[op.dst] = "cos(${regExpr[op.a]})"
				is GraphOpIR.Sqrt -> regExpr[op.dst] = "sqrt(${regExpr[op.a]})"
				is GraphOpIR.Lt -> regExpr[op.dst] = "(${regExpr[op.a]} < ${regExpr[op.b]})"
				is GraphOpIR.Le -> regExpr[op.dst] = "(${regExpr[op.a]} <= ${regExpr[op.b]})"
				is GraphOpIR.Gt -> regExpr[op.dst] = "(${regExpr[op.a]} > ${regExpr[op.b]})"
				is GraphOpIR.Ge -> regExpr[op.dst] = "(${regExpr[op.a]} >= ${regExpr[op.b]})"
				is GraphOpIR.And -> regExpr[op.dst] = "(${regExpr[op.a]} && ${regExpr[op.b]})"
				is GraphOpIR.Or -> regExpr[op.dst] = "(${regExpr[op.a]} || ${regExpr[op.b]})"
				is GraphOpIR.Not -> regExpr[op.dst] = "(!${regExpr[op.a]})"
				is GraphOpIR.Select -> regExpr[op.dst] = "(${regExpr[op.cond]} ? ${regExpr[op.tVal]} : ${regExpr[op.fVal]})"
				is GraphOpIR.SmoothDamp -> regExpr[op.dst] = "smooth_damp(${regExpr[op.target]}, ${regExpr[op.smoothTime]})"
				is GraphOpIR.Spring -> regExpr[op.dst] = "spring(${regExpr[op.target]}, ${regExpr[op.stiffness]}, ${regExpr[op.damping]})"
				is GraphOpIR.WriteParam -> {
					val assign = when (op.mode) {
						GraphWriteMode.ADD -> "+="
						GraphWriteMode.MULTIPLY -> "*="
						GraphWriteMode.OVERWRITE -> "="
					}
					sb.append("param.").append(op.param).append(' ').append(assign).append(' ').append(regExpr[op.src] ?: "0.0").append(";\n")
				}
				is GraphOpIR.SetExpression -> {
					sb.append("expr.").append(op.expression).append(" = ").append(regExpr[op.active] ?: "0.0").append(";\n")
				}
			}
		}
		for (sm in graph.machines) {
			for (tr in sm.transitions) {
				val cond = regExpr[tr.condReg] ?: "1.0"
				sb.append("if (").append(cond).append(") { state.").append(sm.id).append(" = \"").append(tr.to).append("\"; }\n")
			}
		}
		return sb.toString()
	}

	private fun formatFloat(v: Float): String {
		val s = v.toString()
		return if ('.' in s || 'E' in s || 'e' in s) s else "$s.0"
	}

	private enum class Kind {
		IDENT, NUMBER, STRING,
		LPAREN, RPAREN, LBRACE, RBRACE, COMMA, SEMI, DOT, QUESTION, COLON,
		PLUS, MINUS, STAR, SLASH, BANG,
		EQ, PLUSEQ, STAREQ, LT, LE, GT, GE, AND, OR,
		EOF,
	}

	private data class Token(val kind: Kind, val text: String, val line: Int)

	private fun tokenize(src: String): List<Token> {
		val out = ArrayList<Token>()
		var i = 0
		var line = 1
		while (i < src.length) {
			val c = src[i]
			when {
				c == '\n' -> { line++; i++ }
				c.isWhitespace() -> i++
				c == '/' && i + 1 < src.length && src[i + 1] == '/' -> {
					while (i < src.length && src[i] != '\n') i++
				}
				c == '"' -> {
					val start = ++i
					while (i < src.length && src[i] != '"') i++
					out += Token(Kind.STRING, src.substring(start, i), line)
					if (i < src.length) i++
				}
				c.isDigit() || (c == '.' && i + 1 < src.length && src[i + 1].isDigit()) -> {
					val start = i
					while (i < src.length && (src[i].isDigit() || src[i] == '.')) i++
					out += Token(Kind.NUMBER, src.substring(start, i), line)
				}
				c.isLetter() || c == '_' -> {
					val start = i
					while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
					out += Token(Kind.IDENT, src.substring(start, i), line)
				}
				c == '+' && src.getOrNull(i + 1) == '=' -> { out += Token(Kind.PLUSEQ, "+=", line); i += 2 }
				c == '*' && src.getOrNull(i + 1) == '=' -> { out += Token(Kind.STAREQ, "*=", line); i += 2 }
				c == '<' && src.getOrNull(i + 1) == '=' -> { out += Token(Kind.LE, "<=", line); i += 2 }
				c == '>' && src.getOrNull(i + 1) == '=' -> { out += Token(Kind.GE, ">=", line); i += 2 }
				c == '&' && src.getOrNull(i + 1) == '&' -> { out += Token(Kind.AND, "&&", line); i += 2 }
				c == '|' && src.getOrNull(i + 1) == '|' -> { out += Token(Kind.OR, "||", line); i += 2 }
				else -> {
					val k = when (c) {
						'(' -> Kind.LPAREN; ')' -> Kind.RPAREN; '{' -> Kind.LBRACE; '}' -> Kind.RBRACE
						',' -> Kind.COMMA; ';' -> Kind.SEMI; '.' -> Kind.DOT; '?' -> Kind.QUESTION; ':' -> Kind.COLON
						'+' -> Kind.PLUS; '-' -> Kind.MINUS; '*' -> Kind.STAR; '/' -> Kind.SLASH; '!' -> Kind.BANG
						'=' -> Kind.EQ; '<' -> Kind.LT; '>' -> Kind.GT
						else -> null
					}
					if (k != null) out += Token(k, c.toString(), line)
					i++
				}
			}
		}
		out += Token(Kind.EOF, "", line)
		return out
	}

	private class Compiler(private val tokens: List<Token>, baseMachines: List<StateMachineIR>) {
		private var pos = 0
		private var nextReg = 0
		private var nextStateSlot = 0
		private val inputs = LinkedHashMap<String, Int>()
		private val locals = HashMap<String, Int>()
		private val ops = ArrayList<GraphOpIR>()
		private val machines = baseMachines.map { it.copy(transitions = it.transitions.toMutableList()) }.toMutableList()
		val errors = ArrayList<String>()

		private fun peek(offset: Int = 0): Token = tokens.getOrElse(pos + offset) { tokens.last() }
		private fun next(): Token = tokens[pos++].also { if (pos >= tokens.size) pos = tokens.size - 1 }
		private fun match(k: Kind): Boolean = if (peek().kind == k) { pos++; true } else false
		private fun expect(k: Kind, msg: String) {
			if (!match(k)) errors += "Line ${peek().line}: expected $msg, got '${peek().text}'"
		}
		private fun allocReg(): Int = nextReg++
		private fun emitConst(v: Float): Int = allocReg().also { ops += GraphOpIR.Const(it, v) }
		private fun inputSlot(name: String): Int = inputs.getOrPut(name) { inputs.size }

		fun parseProgram() {
			while (peek().kind != Kind.EOF) {
				parseStmt()
			}
		}

		private fun parseStmt() {
			val t = peek()
			when {
				t.kind == Kind.IDENT && t.text == "float" -> {
					next()
					val name = next().text
					expect(Kind.EQ, "'='")
					val r = parseExpr()
					expect(Kind.SEMI, "';'")
					locals[name] = r
				}
				t.kind == Kind.IDENT && t.text == "if" -> {
					next()
					expect(Kind.LPAREN, "'('")
					val cond = parseExpr()
					expect(Kind.RPAREN, "')'")
					expect(Kind.LBRACE, "'{'")
					while (peek().kind != Kind.RBRACE && peek().kind != Kind.EOF) {
						if (peek().kind == Kind.IDENT && peek().text == "state") {
							next()
							expect(Kind.DOT, "'.'")
							val smId = next().text
							expect(Kind.EQ, "'='")
							val targetState = next().text
							expect(Kind.SEMI, "';'")
							if (smId.isBlank() || targetState.isBlank()) {
								errors += "Line ${t.line}: state transition requires non-empty machine and target state names"
							} else {
								addStateTransition(smId, targetState, cond)
							}
						} else {
							errors += "Line ${peek().line}: only state.<sm> = \"<state>\"; is supported inside if-blocks"
							next()
						}
					}
					expect(Kind.RBRACE, "'}'")
				}
				t.kind == Kind.IDENT && (t.text == "param" || t.text == "expr") -> {
					val targetKind = next().text
					expect(Kind.DOT, "'.'")
					val id = next().text
					val mode = when (peek().kind) {
						Kind.EQ -> { next(); GraphWriteMode.OVERWRITE }
						Kind.PLUSEQ -> { next(); GraphWriteMode.ADD }
						Kind.STAREQ -> { next(); GraphWriteMode.MULTIPLY }
						else -> { errors += "Line ${peek().line}: expected assignment operator"; GraphWriteMode.OVERWRITE }
					}
					val rhs = parseExpr()
					expect(Kind.SEMI, "';'")
					if (targetKind == "param") {
						val w = emitConst(1f)
						ops += GraphOpIR.WriteParam(id, rhs, w, mode)
					} else {
						ops += GraphOpIR.SetExpression(id, rhs)
					}
				}
				else -> {
					errors += "Line ${t.line}: unexpected token '${t.text}'"
					next()
				}
			}
		}

		private fun addStateTransition(smId: String, targetState: String, condReg: Int) {
			val idx = machines.indexOfFirst { it.id == smId }
			if (idx >= 0) {
				val sm = machines[idx]
				val updated = sm.copy(transitions = sm.transitions + SmTransitionIR(from = null, to = targetState, condReg = condReg, priority = 10))
				machines[idx] = updated
			} else {
				machines += StateMachineIR(
					id = smId,
					initialState = "idle",
					states = listOf(SmStateIR("idle"), SmStateIR(targetState)),
					transitions = listOf(SmTransitionIR(from = null, to = targetState, condReg = condReg, priority = 10)),
				)
			}
		}

		private fun parseExpr(): Int {
			val cond = parseOr()
			if (match(Kind.QUESTION)) {
				val tVal = parseExpr()
				expect(Kind.COLON, "':'")
				val fVal = parseExpr()
				return allocReg().also { ops += GraphOpIR.Select(cond, tVal, fVal, it) }
			}
			return cond
		}

		private fun parseOr(): Int {
			var left = parseAnd()
			while (match(Kind.OR)) {
				val right = parseAnd()
				left = allocReg().also { ops += GraphOpIR.Or(left, right, it) }
			}
			return left
		}

		private fun parseAnd(): Int {
			var left = parseCompare()
			while (match(Kind.AND)) {
				val right = parseCompare()
				left = allocReg().also { ops += GraphOpIR.And(left, right, it) }
			}
			return left
		}

		private fun parseCompare(): Int {
			var left = parseAdd()
			while (peek().kind in setOf(Kind.LT, Kind.LE, Kind.GT, Kind.GE)) {
				val k = next().kind
				val right = parseAdd()
				left = allocReg().also { dst ->
					ops += when (k) {
						Kind.LT -> GraphOpIR.Lt(left, right, dst)
						Kind.LE -> GraphOpIR.Le(left, right, dst)
						Kind.GT -> GraphOpIR.Gt(left, right, dst)
						else -> GraphOpIR.Ge(left, right, dst)
					}
				}
			}
			return left
		}

		private fun parseAdd(): Int {
			var left = parseMul()
			while (peek().kind == Kind.PLUS || peek().kind == Kind.MINUS) {
				val k = next().kind
				val right = parseMul()
				left = allocReg().also { ops += if (k == Kind.PLUS) GraphOpIR.Add(left, right, it) else GraphOpIR.Sub(left, right, it) }
			}
			return left
		}

		private fun parseMul(): Int {
			var left = parseUnary()
			while (peek().kind == Kind.STAR || peek().kind == Kind.SLASH) {
				val k = next().kind
				val right = parseUnary()
				left = allocReg().also { ops += if (k == Kind.STAR) GraphOpIR.Mul(left, right, it) else GraphOpIR.Div(left, right, it) }
			}
			return left
		}

		private fun parseUnary(): Int = when (peek().kind) {
			Kind.MINUS -> { next(); val a = parseUnary(); allocReg().also { ops += GraphOpIR.Neg(a, it) } }
			Kind.BANG -> { next(); val a = parseUnary(); allocReg().also { ops += GraphOpIR.Not(a, it) } }
			else -> parsePrimary()
		}

		private fun parsePrimary(): Int {
			val t = peek()
			return when (t.kind) {
				Kind.NUMBER -> { next(); emitConst(t.text.toFloatOrNull() ?: 0f) }
				Kind.LPAREN -> { next(); val r = parseExpr(); expect(Kind.RPAREN, "')'"); r }
				Kind.IDENT -> {
					next()
					when {
						match(Kind.LPAREN) -> parseCall(t.text)
						match(Kind.DOT) -> {
							val field = next().text
							when (t.text) {
								"input" -> allocReg().also { ops += GraphOpIR.ReadInput(inputSlot(field), it) }
								"param" -> allocReg().also { ops += GraphOpIR.ReadParam(field, it) }
								else -> { errors += "Line ${t.line}: unknown namespace '${t.text}'"; emitConst(0f) }
							}
						}
						t.text == "time" -> allocReg().also { ops += GraphOpIR.ReadTime(it) }
						t.text == "dt" -> allocReg().also { ops += GraphOpIR.ReadDt(it) }
						t.text in locals -> locals.getValue(t.text)
						else -> { errors += "Line ${t.line}: unknown identifier '${t.text}'"; emitConst(0f) }
					}
				}
				else -> { errors += "Line ${t.line}: unexpected '${t.text}'"; next(); emitConst(0f) }
			}
		}

		private fun resolveSmIndex(tok: Token): Int {
			val idx = when (tok.kind) {
				Kind.NUMBER -> tok.text.toIntOrNull() ?: -1
				Kind.STRING, Kind.IDENT -> machines.indexOfFirst { it.id == tok.text }
				else -> -1
			}
			if (idx !in machines.indices) {
				errors += "Line ${tok.line}: unknown state machine '${tok.text}'"
				return -1
			}
			return idx
		}

		private fun parseCall(name: String): Int {
			if (name == "state_is") {
				val smTok = next()
				expect(Kind.COMMA, "','")
				val stTok = next()
				expect(Kind.RPAREN, "')'")
				val smIdx = resolveSmIndex(smTok)
				if (smIdx < 0) return emitConst(0f)
				val sm = machines[smIdx]
				val stIdx = when (stTok.kind) {
					Kind.NUMBER -> stTok.text.toIntOrNull() ?: -1
					Kind.STRING, Kind.IDENT -> sm.states.indexOfFirst { it.id == stTok.text }
					else -> -1
				}
				if (stIdx !in sm.states.indices) {
					errors += "Line ${stTok.line}: unknown state '${stTok.text}' in state machine '${sm.id}'"
					return emitConst(0f)
				}
				return allocReg().also { ops += GraphOpIR.ReadState(smIdx, stIdx, it) }
			}
			if (name == "state_time") {
				val smTok = next()
				expect(Kind.RPAREN, "')'")
				val smIdx = resolveSmIndex(smTok)
				return if (smIdx >= 0) allocReg().also { ops += GraphOpIR.ReadStateTime(smIdx, it) } else emitConst(0f)
			}
			val args = ArrayList<Int>()
			if (peek().kind != Kind.RPAREN) {
				args += parseExpr()
				while (match(Kind.COMMA)) args += parseExpr()
			}
			expect(Kind.RPAREN, "')'")
			fun req(n: Int): Boolean {
				if (args.size != n) { errors += "Function '$name' expects $n args, got ${args.size}"; return false }
				return true
			}
			return when (name) {
				"abs" -> if (req(1)) allocReg().also { ops += GraphOpIR.Abs(args[0], it) } else emitConst(0f)
				"sin" -> if (req(1)) allocReg().also { ops += GraphOpIR.Sin(args[0], it) } else emitConst(0f)
				"cos" -> if (req(1)) allocReg().also { ops += GraphOpIR.Cos(args[0], it) } else emitConst(0f)
				"sqrt" -> if (req(1)) allocReg().also { ops += GraphOpIR.Sqrt(args[0], it) } else emitConst(0f)
				"min" -> if (req(2)) allocReg().also { ops += GraphOpIR.Min(args[0], args[1], it) } else emitConst(0f)
				"max" -> if (req(2)) allocReg().also { ops += GraphOpIR.Max(args[0], args[1], it) } else emitConst(0f)
				"clamp" -> if (req(3)) allocReg().also { ops += GraphOpIR.Clamp(args[0], args[1], args[2], it) } else emitConst(0f)
				"mix", "lerp" -> if (req(3)) allocReg().also { ops += GraphOpIR.Mix(args[0], args[1], args[2], it) } else emitConst(0f)
				"smoothstep" -> if (req(3)) allocReg().also { ops += GraphOpIR.Smoothstep(args[0], args[1], args[2], it) } else emitConst(0f)
				"smooth_damp" -> if (req(2)) allocReg().also { ops += GraphOpIR.SmoothDamp(args[0], args[1], nextStateSlot++, it) } else emitConst(0f)
				"spring" -> if (req(3)) allocReg().also { ops += GraphOpIR.Spring(args[0], args[1], args[2], nextStateSlot++, it) } else emitConst(0f)
				else -> { errors += "Unknown function '$name'"; emitConst(0f) }
			}
		}

		fun build(): LogicGraphIR = LogicGraphIR(
			registerCount = nextReg,
			stateSlots = nextStateSlot,
			inputs = inputs.keys.map { GraphInputIR(it) },
			ops = ops,
			machines = machines,
		)
	}
}
