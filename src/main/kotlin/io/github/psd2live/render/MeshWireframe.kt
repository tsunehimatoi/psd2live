package io.github.psd2live.render

import io.github.psd2live.document.ComponentPalette
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.RigDeformedGeometry
import java.util.WeakHashMap

/** One mesh of the wireframe guide: selected meshes draw bright, hovered crisp, dimmed ones faint. */
internal class WireItem(
	val drawable: Drawable,
	val layerId: String,
	val selected: Boolean,
	val dimmed: Boolean,
	val hovered: Boolean = false,
)

/** The mesh wireframe guide as GPU line and point batches, in the style the Java2D guide pass drew it. */
internal object MeshWireframe {
	private val HALO = argb(140, 12, 13, 16)

	/** Each index array's unique edges as vertex pairs, kept while the array is alive. */
	private val edgeCache = WeakHashMap<IntArray, IntArray>()

	/** Each index array's boundary (silhouette) edges appearing in exactly one triangle. */
	private val boundaryCache = WeakHashMap<IntArray, IntArray>()

	fun strokeWidth(item: WireItem): Float = when {
		item.selected -> 1.6f
		item.hovered -> 1.2f
		item.dimmed -> 0.65f
		else -> 1f
	}

	fun wireColor(item: WireItem): java.awt.Color {
		val strong = ComponentPalette.strong(item.layerId)
		return when {
			item.selected -> strong.brighter()
			item.hovered -> java.awt.Color(strong.red, strong.green, strong.blue, 210)
			item.dimmed -> java.awt.Color(strong.red, strong.green, strong.blue, 65)
			else -> strong
		}
	}

	/**
	 * [items] in order, each mesh its own halo and wire batch so a later mesh's wire lies over an earlier one's.
	 * The channel is passive: it draws wires alone, in each part's own colour. Points are drawn only where they can be
	 * picked, by the editor overlay in the shared look (MeshLook), so the two never stack different dots on one mesh.
	 */
	fun overlay(geometry: RigDeformedGeometry, items: List<WireItem>, showTexture: Boolean): OverlayScene {
		if (items.isEmpty()) return OverlayScene.EMPTY
		val lines = ArrayList<OverlayItem>(items.size * 2)
		for (item in items) {
			val mesh = item.drawable.mesh ?: continue
			val world = geometry.worldPositions[item.drawable.id] ?: continue
			val edges = uniqueEdges(mesh.indices)
			val drawn = edgeSegments(world, edges)
			if (drawn.isEmpty()) continue
			val width = strokeWidth(item)
			// Opaque artwork needs a dark halo under every wire so the mesh stays readable.
			if (showTexture && !item.dimmed) lines += LineBatch(HALO, width + 1.6f, drawn)
			lines += LineBatch(wireColor(item).rgb, width, drawn)
		}
		return OverlayScene(lines)
	}

	/** Crisp outer-contour silhouette for hovered meshes, replacing heavy full-triangle colour washes. */
	fun hoverSilhouette(geometry: RigDeformedGeometry, drawables: List<Drawable>, colorArgb: Int): List<OverlayItem> {
		if (drawables.isEmpty() || colorArgb == 0) return emptyList()
		val items = ArrayList<OverlayItem>(drawables.size * 2)
		for (drawable in drawables) {
			val mesh = drawable.mesh ?: continue
			val world = geometry.worldPositions[drawable.id] ?: continue
			val edges = boundaryEdges(mesh.indices)
			val drawn = edgeSegments(world, edges)
			if (drawn.isEmpty()) continue
			items += LineBatch(HALO, 3.0f, drawn)
			items += LineBatch(colorArgb, 1.5f, drawn)
		}
		return items
	}

	private fun edgeSegments(world: FloatArray, edges: IntArray): FloatArray {
		val vertexCount = world.size / 2
		val segments = FloatArray(edges.size * 2)
		var n = 0
		for (e in edges.indices step 2) {
			val a = edges[e]
			val b = edges[e + 1]
			if (a >= vertexCount || b >= vertexCount) continue
			segments[n++] = world[a * 2]; segments[n++] = world[a * 2 + 1]
			segments[n++] = world[b * 2]; segments[n++] = world[b * 2 + 1]
		}
		return if (n == segments.size) segments else segments.copyOf(n)
	}

	fun uniqueEdges(indices: IntArray): IntArray = synchronized(edgeCache) {
		edgeCache.getOrPut(indices) {
			val seen = HashSet<Long>(indices.size * 2)
			val out = ArrayList<Int>(indices.size * 2)
			for (t in 0 until indices.size / 3 * 3 step 3) {
				for (k in 0..2) {
					val a = indices[t + k]
					val b = indices[t + (k + 1) % 3]
					val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
					if (seen.add(key)) { out += a; out += b }
				}
			}
			out.toIntArray()
		}
	}

	fun boundaryEdges(indices: IntArray): IntArray = synchronized(boundaryCache) {
		boundaryCache.getOrPut(indices) {
			val counts = HashMap<Long, Int>(indices.size * 2)
			val order = ArrayList<Long>(indices.size)
			for (t in 0 until indices.size / 3 * 3 step 3) {
				for (k in 0..2) {
					val a = indices[t + k]
					val b = indices[t + (k + 1) % 3]
					val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
					val prev = counts[key]
					if (prev == null) {
						counts[key] = 1
						order += key
					} else {
						counts[key] = prev + 1
					}
				}
			}
			val out = ArrayList<Int>(order.size)
			for (key in order) {
				if (counts[key] == 1) {
					out += (key ushr 32).toInt()
					out += (key and 0xFFFFFFFFL).toInt()
				}
			}
			out.toIntArray()
		}
	}

	private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
}
