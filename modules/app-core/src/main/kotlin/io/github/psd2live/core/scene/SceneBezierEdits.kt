/** Reads, prepares, encodes, and applies immediate-mode Bezier warp lattice edits. */
package io.github.psd2live.core.scene

import io.github.psd2live.core.BezierAnchor
import io.github.psd2live.core.BezierDeformerState
import io.github.psd2live.core.BezierHandle
import io.github.psd2live.core.BezierHandleDir
import io.github.psd2live.core.CanvasEdits
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigWarpTopology
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.scene.SceneBezierAnchor
import io.github.psd2live.document.scene.SceneBezierControls
import io.github.psd2live.document.scene.SceneBezierHandle
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.math.abs

/** Immediate-mode Bezier warp lattice editing helpers persisted directly on [Deformer.Warp] / [WarpDeformerNode]. */
object SceneBezierEdits {
	const val OP = "warp_bezier"

	data class Controls(val state: BezierDeformerState, val residual: FloatArray, val persisted: Boolean = false)

	fun divisions(model: PuppetModel, id: String): Pair<Int, Int> {
		val warp = model.deformers.firstOrNull { it.id.raw == id } as? Deformer.Warp
		return (warp?.bezierRows ?: 2).coerceIn(1, 16) to (warp?.bezierColumns ?: 2).coerceIn(1, 16)
	}

	fun divisionsMap(model: PuppetModel): Map<String, Pair<Int, Int>> =
		model.deformers.filterIsInstance<Deformer.Warp>().associate {
			it.id.raw to (it.bezierRows.coerceIn(1, 16) to it.bezierColumns.coerceIn(1, 16))
		}

	fun read(model: PuppetModel, id: String, key: Map<String, Float>, pose: Map<String, Float> = key): Controls {
		val refPose = RigGeometryTools.referencePose(model, "warp", id, key, pose)
		val geometry = RigGeometryTools.geometry(model, "warp", id, refPose)
		val warp = model.deformers.firstOrNull { it.id.raw == id } as? Deformer.Warp
		val (rows, columns) = divisions(model, id)
		val fp = fingerprint(geometry.points)
		val saved = findPersistedControls(
			model = model,
			warp = warp,
			activeAxes = geometry.axes.mapTo(HashSet()) { it.parameterId.raw } +
				warp?.blendShapes.orEmpty().map { it.parameterId.raw },
			key = key,
			refPose = refPose,
			rows = rows,
			columns = columns,
			fp = fp,
			pointCount = geometry.points.size,
		)
		if (saved != null) {
			val state = BezierDeformerState(saved.rows, saved.columns)
			for (a in saved.anchors) {
				state.anchors[a.row to a.col] = BezierAnchor(a.row, a.col, a.x, a.y)
			}
			for (h in saved.handles) {
				val dir = BezierHandleDir.valueOf(h.dir.uppercase())
				state.handles[Triple(h.row, h.col, dir)] = BezierHandle(h.row, h.col, dir, h.x, h.y)
			}
			return Controls(state, saved.residual.copyOf(), persisted = true)
		}
		val state = BezierDeformerState(rows, columns).apply {
			initFromLattice(geometry.points, geometry.rows!!, geometry.columns!!)
		}
		val sampled = state.evaluateLattice(geometry.rows!!, geometry.columns!!)
		return Controls(state, FloatArray(sampled.size) { geometry.points[it] - sampled[it] }, persisted = false)
	}

	fun prepare(model: PuppetModel, action: String, request: JsonObject): JsonObject {
		val target = request.getValue("target").jsonPrimitive.content
		require(target.startsWith("warp:") && target.substringAfter(':').isNotBlank()) { "Use a warp:id handle" }
		val id = target.substringAfter(':')
		val key = request["coordinate"]?.let(::coordinate).orEmpty()
		val pose = request["pose"]?.let(::coordinate).orEmpty() + key
		val geometry = RigGeometryTools.geometry(model, "warp", id, pose)
		val existing = read(model, id, key, pose)
		val controls = when (action) {
			"divisions", "reset" -> {
				val rows = request["rows"]?.jsonPrimitive?.int ?: existing.state.bezierRows
				val columns = request["columns"]?.jsonPrimitive?.int ?: existing.state.bezierCols
				require(rows in 1..16 && columns in 1..16) { "Bezier divisions must be in 1..16" }
				val state = BezierDeformerState(rows, columns).apply {
					initFromLattice(geometry.points, geometry.rows!!, geometry.columns!!)
				}
				val sampled = state.evaluateLattice(geometry.rows!!, geometry.columns!!)
				Controls(
					state,
					if (action == "reset") FloatArray(sampled.size) else FloatArray(sampled.size) { geometry.points[it] - sampled[it] },
				)
			}
			"anchor", "handle" -> {
				val row = request.getValue("row").jsonPrimitive.int
				val column = request.getValue("column").jsonPrimitive.int
				val x = request.getValue("x").jsonPrimitive.float
				val y = request.getValue("y").jsonPrimitive.float
				require(x.isFinite() && y.isFinite()) { "Bezier control coordinates must be finite" }
				val anchor = requireNotNull(existing.state.anchors[row to column]) { "Bezier anchor is outside the control grid" }
				if (action == "anchor") existing.state.moveAnchor(row, column, x - anchor.x, y - anchor.y)
				else {
					val direction = BezierHandleDir.valueOf(request.getValue("direction").jsonPrimitive.content.uppercase())
					require(Triple(row, column, direction) in existing.state.handles) { "Bezier handle does not exist on this boundary" }
					existing.state.moveHandle(row, column, direction, x, y, request["smooth"]?.jsonPrimitive?.boolean ?: true)
				}
				existing
			}
			else -> error("Unknown Bezier operation: $action")
		}
		return materialize(model, id, key, pose, controls, action != "divisions", request["preserve_children"]?.jsonPrimitive?.boolean ?: false)
	}

	fun materialize(
		model: PuppetModel,
		id: String,
		key: Map<String, Float>,
		pose: Map<String, Float>,
		controls: Controls,
		changeGeometry: Boolean = true,
		preserveChildren: Boolean = false,
	): JsonObject {
		RigWarpTopology.checkpoint()
		val refPose = RigGeometryTools.referencePose(model, "warp", id, key, pose)
		val geometry = RigGeometryTools.geometry(model, "warp", id, refPose)
		val blend = key.keys.any { name -> model.parameters.any { it.id.raw == name && it.kind == ParameterKind.BLEND_SHAPE } }
		require(key.isEmpty() || blend || geometry.axes.all { it.parameterId.raw in key }) { "Include every bound geometry axis in coordinate" }
		require(controls.state.bezierRows in 1..16 && controls.state.bezierCols in 1..16 && controls.residual.size == geometry.points.size)
		val sampled = controls.state.evaluateLattice(geometry.rows!!, geometry.columns!!)
		val points = FloatArray(sampled.size) { sampled[it] + controls.residual[it] }.also { require(it.all(Float::isFinite)) }
		val edit = if (changeGeometry) buildJsonObject {
			put("op", "canvas_geometry"); put("kind", "warp"); put("id", id)
			put("key", keyJson(key)); put("pose", keyJson(refPose)); put("points", RigWarpTopology.floats(points))
			put("preserve_children", preserveChildren)
		} else null
		val after = if (edit == null) model else CanvasEdits.apply(model, edit)
		val basis = fingerprint(RigGeometryTools.geometry(after, "warp", id, refPose).points)
		return buildJsonObject {
			put("op", OP); put("id", id); put("key", keyJson(key)); put("pose", keyJson(refPose))
			put("expected", fingerprint(geometry.points)); put("basis", basis); put("geometry", edit ?: JsonNull)
			put("controls", encode(controls))
		}
	}

	fun apply(model: PuppetModel, record: JsonObject): PuppetModel {
		val id = record.getValue("id").jsonPrimitive.content
		val key = coordinate(record.getValue("key"))
		val pose = coordinate(record.getValue("pose"))
		val before = RigGeometryTools.geometry(model, "warp", id, pose)
		val controlsObj = record.getValue("controls").jsonObject
		val decoded = decode(controlsObj, before.points.size)
		val afterGeom = record.getValue("geometry").takeIf { it != JsonNull }?.jsonObject?.let { edit ->
			require(
				edit["op"]?.jsonPrimitive?.contentOrNull == "canvas_geometry" &&
					edit["kind"]?.jsonPrimitive?.contentOrNull == "warp" &&
					edit["id"]?.jsonPrimitive?.contentOrNull == id,
			) { "Bezier geometry target changed" }
			CanvasEdits.apply(model, edit)
		} ?: model
		val afterPoints = RigGeometryTools.geometry(afterGeom, "warp", id, pose).points
		val basis = fingerprint(afterPoints)
		val rows = decoded.state.bezierRows.coerceIn(1, 16)
		val columns = decoded.state.bezierCols.coerceIn(1, 16)
		val stored = SceneBezierControls(
			rows = rows,
			columns = columns,
			anchors = decoded.state.anchors.values
				.sortedWith(compareBy({ it.row }, { it.col }))
				.map { SceneBezierAnchor(it.row, it.col, it.x, it.y) },
			handles = decoded.state.handles.values
				.sortedWith(compareBy({ it.row }, { it.col }, { it.dir.ordinal }))
				.map { SceneBezierHandle(it.row, it.col, it.dir.name.lowercase(), it.x, it.y) },
			residual = decoded.residual.copyOf(),
			basisFingerprint = basis,
		)
		val coordKey = canonicalKey(key)
		val updatedDeformers = afterGeom.deformers.map { d ->
			if (d is Deformer.Warp && d.id.raw == id) {
				val kept = d.bezierControlsByKey.filter { (k, v) ->
					v.rows == rows && v.columns == columns &&
						parseKey(k)?.let { !sameCoordinate(it, key) } != false
				}
				d.copy(
					bezierRows = rows,
					bezierColumns = columns,
					bezierControlsByKey = kept + (coordKey to stored),
				)
			} else d
		}
		return afterGeom.copy(deformers = updatedDeformers)
	}

	fun encode(controls: Controls): JsonObject = buildJsonObject {
		put("rows", controls.state.bezierRows); put("columns", controls.state.bezierCols)
		put("residual", RigWarpTopology.floats(controls.residual))
		put("anchors", JsonArray(controls.state.anchors.values.sortedWith(compareBy({ it.row }, { it.col })).map { a ->
			buildJsonArray { add(a.row); add(a.col); add(a.x); add(a.y) }
		}))
		put("handles", JsonArray(controls.state.handles.values.sortedWith(compareBy({ it.row }, { it.col }, { it.dir.ordinal })).map { h ->
			buildJsonArray { add(h.row); add(h.col); add(h.dir.name.lowercase()); add(h.x); add(h.y) }
		}))
	}

	private fun decode(value: JsonObject, size: Int): Controls {
		val rows = value.getValue("rows").jsonPrimitive.int
		val columns = value.getValue("columns").jsonPrimitive.int
		require(rows in 1..16 && columns in 1..16)
		val state = BezierDeformerState(rows, columns)
		value.getValue("anchors").jsonArray.forEach { element ->
			RigWarpTopology.checkpoint()
			val a = element.jsonArray
			require(a.size == 4)
			val row = a[0].jsonPrimitive.int
			val column = a[1].jsonPrimitive.int
			val x = a[2].jsonPrimitive.float
			val y = a[3].jsonPrimitive.float
			require(row in 0..rows && column in 0..columns && x.isFinite() && y.isFinite() && (row to column) !in state.anchors)
			state.anchors[row to column] = BezierAnchor(row, column, x, y)
		}
		require(state.anchors.size == (rows + 1) * (columns + 1))
		value.getValue("handles").jsonArray.forEach { element ->
			RigWarpTopology.checkpoint()
			val h = element.jsonArray
			require(h.size == 5)
			val row = h[0].jsonPrimitive.int
			val column = h[1].jsonPrimitive.int
			val direction = BezierHandleDir.valueOf(h[2].jsonPrimitive.content.uppercase())
			val x = h[3].jsonPrimitive.float
			val y = h[4].jsonPrimitive.float
			val key = Triple(row, column, direction)
			require(row in 0..rows && column in 0..columns && x.isFinite() && y.isFinite() && key !in state.handles)
			state.handles[key] = BezierHandle(row, column, direction, x, y)
		}
		val residual = value.getValue("residual").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
		require(residual.size == size && residual.all(Float::isFinite))
		return Controls(state, residual)
	}

	private fun findPersistedControls(
		model: PuppetModel,
		warp: Deformer.Warp?,
		activeAxes: Set<String>,
		key: Map<String, Float>,
		refPose: Map<String, Float>,
		rows: Int,
		columns: Int,
		fp: String,
		pointCount: Int,
	): SceneBezierControls? {
		val byKey = warp?.bezierControlsByKey ?: return null
		if (byKey.isEmpty()) return null
		fun valid(c: SceneBezierControls?): SceneBezierControls? =
			c?.takeIf { it.rows == rows && it.columns == columns && it.basisFingerprint == fp && it.residual.size == pointCount }

		valid(byKey[canonicalKey(key)])?.let { return it }
		valid(byKey[canonicalKey(refPose)])?.let { return it }

		val validEntries = byKey.entries.mapNotNull { (raw, ctrl) ->
			val ok = valid(ctrl) ?: return@mapNotNull null
			val parsed = parseKey(raw) ?: return@mapNotNull null
			parsed to ok
		}
		if (validEntries.isEmpty()) return null

		validEntries.firstOrNull { (parsed, _) -> sameCoordinate(parsed, key) }?.let { return it.second }
		validEntries.firstOrNull { (parsed, _) -> sameCoordinate(parsed, refPose) }?.let { return it.second }

		val defaults = model.parameters.associate { it.id.raw to it.default }
		val activeMatched = validEntries.filter { (parsed, _) ->
			parsed.all { (paramId, value) ->
				if (paramId !in activeAxes) true
				else {
					val expected = key[paramId] ?: refPose[paramId] ?: defaults[paramId] ?: 0f
					abs(value - expected) < EPS_KEY
				}
			}
		}
		if (activeMatched.isEmpty()) return null
		return activeMatched.minByOrNull { (parsed, _) ->
			val extraNonActive = parsed.keys.count { it !in activeAxes }
			val missingActive = activeAxes.count { it !in parsed }
			extraNonActive * 1024 + missingActive
		}?.second
	}

	private fun sameCoordinate(a: Map<String, Float>, b: Map<String, Float>): Boolean =
		a.size == b.size && a.all { (pid, v) -> b[pid]?.let { abs(v - it) < EPS_KEY } == true }

	private fun parseKey(raw: String): Map<String, Float>? {
		if (raw.isEmpty()) return emptyMap()
		val out = LinkedHashMap<String, Float>()
		for (part in raw.split(',')) {
			val idx = part.indexOf('=')
			if (idx <= 0) return null
			val k = part.substring(0, idx)
			val v = part.substring(idx + 1).toFloatOrNull() ?: return null
			out[k] = if (v == 0f) 0f else v
		}
		return out
	}

	private fun canonicalKey(key: Map<String, Float>): String =
		key.toSortedMap().entries.joinToString(",") { (k, v) -> "$k=${if (v == 0f) 0f else v}" }

	private fun coordinate(value: JsonElement) = value.jsonObject.mapValues { it.value.jsonPrimitive.float }
	private fun keyJson(key: Map<String, Float>) = buildJsonObject { key.toSortedMap().forEach { (id, value) -> put(id, value) } }
	private fun fingerprint(points: FloatArray): String = MessageDigest.getInstance("SHA-256")
		.digest(RigWarpTopology.floats(points).toString().toByteArray(Charsets.UTF_8))
		.joinToString("") { "%02x".format(it.toInt() and 255) }
}
