/** Computes canvas-space base mesh positions for CMO3 art mesh sources. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.eval.meshesAtRestOnCanvas
import io.github.psd2live.format.eval.meshesOnCanvas
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The bases of the meshes of a rig, as a `CArtMeshSource` holds them: on the canvas, in pixels, showing the art as drawn.
 * Its forms are in the space of the parent deformer, like the rest of a [Mesh]. The two stay apart, because a float
 * that counts pixels has no digits left for a form under a warp, which is 0..1.
 *
 * They are taken at the pose the rig names for them, or else at the default one. A mesh that its default key distorts lies
 * at rest then: a mouth that is closed by default is flat there. An edit of a file that is open keeps to the bases it has.
 */
internal class Cmo3CanvasBase(private val ir: RigIR, private val opened: RigIR? = null) {
	private val atRest by lazy { meshesAtRestOnCanvas(ir) }

	/** The meshes of the [opened] file as they rested, where the parents of [ir] put them. */
	private val restedBefore by lazy { opened?.let { file -> meshesAtRestOnCanvas(ir.copy(meshes = file.meshes)) }.orEmpty() }

	private val onCanvas = meshesOnCanvas(ir, ir.restPose) + if (ir.restPose.isEmpty()) distortedByDefault() else emptyMap()

	/** The meshes whose default key distorts them, as they rest. */
	private fun distortedByDefault(): Map<String, FloatArray> {
		val defaults = ir.parameters.associate { it.id to it.default }
		val atDefaultKey = meshesOnCanvas(ir.copy(meshes = ir.meshes.map { mesh ->
			val default = mesh.offsets?.defaultCoordinate(defaults)
			val key = mesh.offsets?.cells?.firstOrNull { it.coordinate.shared().contentEquals(default) }
			mesh.copy(offsets = key?.let { KeyGrid.single(it.form) }, shapes = emptyList())
		}))
		return atRest.filter { (id, rest) -> atDefaultKey[id]?.let { distortion(rest, it) > DISTORTED } == true }
	}

	/** The base of [mesh]. One that no pose puts on the canvas has only its rest. */
	fun of(mesh: Mesh): FloatArray? {
		val rest = mesh.geometry?.positions?.shared() ?: return null
		return onCanvas[mesh.id]?.takeIf { it.size == rest.size } ?: rest
	}

	/**
	 * The base of [mesh] in the file of [source]. That of a file that is open changes as the rest does and stays where it
	 * is, since the parents may have moved or mirrored the mesh after it was drawn.
	 */
	fun of(mesh: Mesh, source: CArtMeshSource): FloatArray? {
		val before = restedBefore[mesh.id]
		val now = atRest[mesh.id]
		val base = source.positions as? FloatArray
		if (before == null || now == null || base == null || before.size != base.size) return of(mesh)
		val toBase = fitAtlasPageToCanvasTransform(before, base, 1, 1)
		fun onBase(points: FloatArray, i: Int): Float {
			val x = points[i / 2 * 2]
			val y = points[i / 2 * 2 + 1]
			return if (i % 2 == 0) toBase.m00 * x + toBase.m01 * y + toBase.m02 else toBase.m10 * x + toBase.m11 * y + toBase.m12
		}
		// The base may differ from the rest in shape as well: as long as the vertices are the same, each keeps its share of that.
		return FloatArray(now.size) { i -> onBase(now, i) + if (now.size == base.size) base[i] - onBase(before, i) else 0f }
	}

	/** Moves the base of [source] to where [mesh] rests. Vertices that rest where they did [before] keep the numbers of the file. */
	fun write(source: CArtMeshSource, before: Mesh?, mesh: Mesh, editor: Cmo3GraphEditor) {
		val base = of(mesh, source)?.copyOf() ?: return
		val rest = mesh.geometry!!.positions.shared()
		val restBefore = before?.geometry?.positions?.shared()?.takeIf { it.size == base.size }
		val current = (source.positions as? FloatArray)?.takeIf { it.size == base.size }
		if (restBefore != null && current != null) {
			for (x in base.indices step 2) {
				if (rest[x].toRawBits() != restBefore[x].toRawBits() || rest[x + 1].toRawBits() != restBefore[x + 1].toRawBits()) continue
				base[x] = current[x]
				base[x + 1] = current[x + 1]
			}
		}
		source.positions = base
		editor.ensureChildSlot(source, "CArtMeshSource", "positions", "uvs")
		val editableMesh = Cmo3Import.editableMeshOf(source) ?: return
		val points = editableMesh.point as? FloatArray
		if (points == null || points.size == base.size) {
			editableMesh.point = base.copyOf()
			editor.ensureChildSlot(editableMesh, "GEditableMesh2", "point", "pointPriority")
		}
	}
}

/** The key of this grid that is nearest to [defaults] on every axis. */
internal fun KeyGrid<*>.defaultCoordinate(defaults: Map<String, Float>): IntArray =
	IntArray(axes.size) { axisIndex ->
		val axis = axes[axisIndex]
		val default = defaults[axis.parameter] ?: 0f
		(0 until axis.keys.size).minByOrNull { keyIndex -> abs(axis.keys[keyIndex] - default) } ?: 0
	}

/** The [distortion] from which on a pose does not show the art of a mesh as drawn. An eye that is nine tenths open is below it. */
internal const val DISTORTED = 0.05

/**
 * How much the shapes [a] and [b] differ, from 0 to 1: the part of one that is left over when it is moved, turned, scaled
 * evenly and maybe mirrored onto the other. Deformers do all of that to art without distorting it.
 */
internal fun distortion(a: FloatArray, b: FloatArray): Double {
	fun centre(points: FloatArray, axis: Int): Double = (axis until points.size step 2).sumOf { points[it].toDouble() } / (points.size / 2)
	val centreAx = centre(a, 0)
	val centreAy = centre(a, 1)
	val centreBx = centre(b, 0)
	val centreBy = centre(b, 1)
	var xx = 0.0
	var yy = 0.0
	var xy = 0.0
	var yx = 0.0
	var sizeA = 0.0
	var sizeB = 0.0
	for (i in a.indices step 2) {
		val ax = a[i] - centreAx
		val ay = a[i + 1] - centreAy
		val bx = b[i] - centreBx
		val by = b[i + 1] - centreBy
		xx += ax * bx
		yy += ay * by
		xy += ax * by
		yx += ay * bx
		sizeA += ax * ax + ay * ay
		sizeB += bx * bx + by * by
	}
	val alike = max((xx + yy).pow(2) + (xy - yx).pow(2), (xx - yy).pow(2) + (xy + yx).pow(2)) / (sizeA * sizeB)
	// Points that all fall together, or are no numbers, have no shape to compare.
	return if (alike.isFinite()) sqrt((1.0 - alike).coerceAtLeast(0.0)) else 1.0
}

/** [form] of a mesh whose rest went from [before] to [after]: moved along, and untouched where the rest is. */
internal fun formMovedWithRest(form: FloatArray, before: FloatArray, after: FloatArray): FloatArray =
	FloatArray(form.size) { component ->
		if (after[component].toRawBits() == before[component].toRawBits()) form[component]
		else after[component] + (form[component] - before[component])
	}
