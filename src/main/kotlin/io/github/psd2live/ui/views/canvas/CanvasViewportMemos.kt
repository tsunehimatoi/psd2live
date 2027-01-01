/**
 * Memoized draw-pass caches, identity wrappers, and frame counters used by the canvas viewport
 * to avoid redundant geometry, snapshot, guide, and wireframe recomputation across pan/zoom redraws.
 */
package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.sim.SimulatedFrame
import io.github.psd2live.document.Bounds
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.ArtworkPlan
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.render.OverlayItem
import io.github.psd2live.render.RenderRigSnapshot
import io.github.psd2live.render.WireItem
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.ui.DirectSourceRenderBinding
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.OnionGhost
import io.github.psd2live.ui.PanShift
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.toDirectSourceRenderBinding
import io.github.psd2live.ui.toRenderSnapshot
import io.github.psd2live.ui.utils.toImageBitmapFast
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.Arrays

/** Maps an [EditHierarchyMode] to its mode-specific [ShortcutScope] for key/mouse/wheel matching. */
internal fun EditHierarchyMode.shortcutScope(): ShortcutScope = when (this) {
	EditHierarchyMode.SIMULATE -> ShortcutScope.CANVAS_SIMULATE
	EditHierarchyMode.SKELETON -> ShortcutScope.CANVAS_SKELETON
	EditHierarchyMode.PAINT -> ShortcutScope.CANVAS_PAINT
	else -> ShortcutScope.CANVAS_RIG_MESH
}

/** Caches a [RigPreviewModel] copy wrapping a live dragged [PuppetModel]. */
internal class LiveModelMemo {
	private var base: RigPreviewModel? = null
	private var puppet: PuppetModel? = null
	private var cached: RigPreviewModel? = null

	fun model(base: RigPreviewModel, livePuppet: PuppetModel): RigPreviewModel {
		val existing = cached
		if (existing != null && this.base === base && this.puppet === livePuppet) return existing
		val next = base.copy(rig = base.rig.copy(puppet = livePuppet))
		this.base = base
		this.puppet = livePuppet
		this.cached = next
		return next
	}
}

/** Caches [descendantLayerIds] across redraws when model, deformer id, and parent overrides stay identical. */
internal class DescendantLayersMemo {
	private var model: RigPreviewModel? = null
	private var parentOverrides: Map<String, String?>? = null
	private val byDeformer = HashMap<String, Set<String>>(8)

	fun get(model: RigPreviewModel, deformerId: String, parentOverrides: Map<String, String?>): Set<String> {
		if (this.model !== model || this.parentOverrides != parentOverrides) {
			this.model = model
			this.parentOverrides = parentOverrides
			byDeformer.clear()
		}
		return byDeformer.getOrPut(deformerId) { descendantLayerIds(model, deformerId, parentOverrides) }
	}
}

/** Caches drawable and deformer selection bounds across camera pan/zoom. */
internal class SelectionBoundsMemo {
	private var model: RigPreviewModel? = null
	private var geometry: RigDeformedGeometry? = null
	private var cached: Pair<Map<String, Bounds>, Map<String, Bounds>> = emptyMap<String, Bounds>() to emptyMap()

	fun bounds(model: RigPreviewModel, geometry: RigDeformedGeometry): Pair<Map<String, Bounds>, Map<String, Bounds>> {
		if (this.model === model && this.geometry === geometry) return cached
		val drawable = RigCanvasSupport.boundsByDrawable(geometry)
		val deformer = RigCanvasSupport.boundsByDeformer(model, drawable)
		this.model = model
		this.geometry = geometry
		this.cached = drawable to deformer
		return cached
	}
}

/** Caches evaluated warp control points across camera pan/zoom. */
internal class WarpPointsMemo {
	private var puppet: PuppetModel? = null
	private var pose: Map<ParameterId, Float>? = null
	private var warpIds: Set<String>? = null
	private var points: Map<String, FloatArray> = emptyMap()

	fun points(
		puppet: PuppetModel,
		pose: Map<ParameterId, Float>,
		warpIds: Set<String>,
	): Map<String, FloatArray> {
		if (warpIds.isEmpty()) return emptyMap()
		if (this.puppet === puppet && this.warpIds == warpIds && this.pose == pose) return points
		val next = runCatching {
			RigInformationOverlay.warpPoints(puppet, pose, warpIds)
		}.getOrDefault(emptyMap())
		this.puppet = puppet
		this.pose = pose
		this.warpIds = warpIds
		this.points = next
		return next
	}
}

/** O(1) reference-identity wrapper so draw cache keys never invoke deep `PuppetModel`/`RigPreviewModel` equality on EDT. */
internal class IdentityKey(val value: Any?) {
	override fun equals(other: Any?): Boolean = other is IdentityKey && value === other.value
	override fun hashCode(): Int = System.identityHashCode(value)
}

/** Caches [RigPreviewModel.toRenderSnapshot] and GPU-native [DirectSourceRenderBinding] across pan/zoom/pose frames. */
internal class RenderSnapshotMemo {
	private var model: RigPreviewModel? = null
	private var snapshot: RenderRigSnapshot? = null
	private var directModel: RigPreviewModel? = null
	private var directBinding: DirectSourceRenderBinding? = null

	private fun direct(model: RigPreviewModel): DirectSourceRenderBinding {
		val existing = directBinding
		if (existing != null && directModel === model) return existing
		val next = model.toDirectSourceRenderBinding()
		directModel = model
		directBinding = next
		return next
	}

	fun snapshot(model: RigPreviewModel, sourcePixels: Boolean = false): RenderRigSnapshot {
		if (sourcePixels) return direct(model).snapshot
		val existing = snapshot
		if (existing != null && this.model === model) return existing
		val next = model.toRenderSnapshot()
		this.model = model
		this.snapshot = next
		return next
	}

	fun pageOverride(model: RigPreviewModel, sourcePixels: Boolean): Map<String, Int>? =
		if (sourcePixels) direct(model).pageByDrawableId else null
}

/** Caches [ArtworkDrawList.buildPlan] across pan/zoom frames. */
internal class ArtworkDrawListMemo {
	private var model: RigPreviewModel? = null
	private var geometry: RigDeformedGeometry? = null
	private var options: ArtworkOptions? = null
	private var pageOverride: Map<String, Int>? = null
	private var plan: ArtworkPlan = ArtworkPlan.EMPTY

	fun build(
		model: RigPreviewModel,
		geometry: RigDeformedGeometry,
		options: ArtworkOptions,
		pageOverride: Map<String, Int>? = null,
	): ArtworkPlan {
		if (this.model === model && this.geometry === geometry && this.options == options && this.pageOverride === pageOverride) return plan
		val next = ArtworkDrawList.buildPlan(model, geometry, options, pageOverride)
		this.model = model
		this.geometry = geometry
		this.options = options
		this.pageOverride = pageOverride
		this.plan = next
		return next
	}
}

/** Caches [MeshWireframe.overlay] items across pan/zoom frames. */
internal class MeshWireframeMemo {
	private var geometry: RigDeformedGeometry? = null
	private var wireKey: Any? = null
	private var showTexture: Boolean = false
	private var items: List<OverlayItem> = emptyList()

	fun items(
		geometry: RigDeformedGeometry,
		wireItems: List<WireItem>,
		wireKey: Any,
		showTexture: Boolean,
	): List<OverlayItem> {
		if (wireItems.isEmpty()) return emptyList()
		if (this.geometry === geometry && this.wireKey == wireKey && this.showTexture == showTexture) return items
		val next = MeshWireframe.overlay(geometry, wireItems, showTexture).items
		this.geometry = geometry
		this.wireKey = wireKey
		this.showTexture = showTexture
		this.items = next
		return next
	}
}

/** Caches pan-invariant GPU rig guide [OverlayItem]s keyed by `(guideContentKey, geometry, pathIds, viewport.scale)`. */
internal class RigGuidesMemo {
	private var key: List<Any?>? = null
	private var cached: List<OverlayItem> = emptyList()

	fun items(key: List<Any?>, build: () -> List<OverlayItem>): List<OverlayItem> {
		if (this.key == key) return cached
		val next = build()
		this.key = key
		this.cached = next
		return next
	}
}

/** One guide's name or point index, drawn as text over the GPU frame; [baseline] as Java2D's drawString takes it. */
internal class GuideLabel(val text: String, val x: Float, val baseline: Float, val argb: Int, val plate: Boolean)

/** The onion skin's ghosts and the rig they were evaluated from, which is the one they are drawn with. */
internal class OnionFrame(
	val model: RigPreviewModel,
	val ghosts: List<Pair<OnionGhost, RigDeformedGeometry>>,
)

/** The guide labels laid out for one set of guide inputs, kept across redraws that change nothing they show. */
internal class GuideLabelMemo {
	private var key: List<Any?>? = null
	private var labels: List<GuideLabel> = emptyList()

	fun labels(key: List<Any?>, build: () -> List<GuideLabel>): List<GuideLabel> {
		if (this.key != key) {
			labels = build()
			this.key = key
		}
		return labels
	}
}

/**
 * The geometry the canvas draws, kept while its inputs stay the same: the edit tab's own, or the pose evaluated
 * here, with a live simulation's vertices laid over it.
 */
internal class DrawnGeometryMemo {
	private var puppet: PuppetModel? = null
	private var edit: RigDeformedGeometry? = null
	private var pose: Map<ParameterId, Float>? = null
	private var simulation: Any? = null
	private var geometry: RigDeformedGeometry? = null

	fun geometry(
		model: RigPreviewModel,
		editGeometry: RigDeformedGeometry?,
		pose: Map<ParameterId, Float>,
		simulated: SimulatedFrame?,
		transient: Boolean = false,
	): RigDeformedGeometry {
		val cached = geometry
		if (cached != null && puppet === model.rig.puppet && edit === editGeometry && simulation === simulated &&
			(editGeometry != null || this.pose == pose)
		) return cached
		val evaluated = editGeometry ?: RigCanvasSupport.evaluate(model, pose, transient = transient)
		val next = if (simulated == null) evaluated else evaluated.withWorldPositions(
			evaluated.worldPositions + simulated.positions.filterKeys { it in evaluated.worldPositions },
		)
		puppet = model.rig.puppet
		edit = editGeometry
		this.pose = pose
		simulation = simulated
		geometry = next
		return next
	}
}

/** The export's geometry with a simulation frame's vertices in place of its meshes', kept while both stay the same. */
internal class SimulationGhostMemo {
	private var exported: RigDeformedGeometry? = null
	private var frame: SimulatedFrame? = null
	private var geometry: RigDeformedGeometry? = null

	fun geometry(exported: RigDeformedGeometry, frame: SimulatedFrame): RigDeformedGeometry {
		val cached = geometry
		if (cached != null && this.exported === exported && this.frame === frame) return cached
		val next = exported.withWorldPositions(exported.worldPositions + frame.positions.filterKeys { it in exported.worldPositions })
		this.exported = exported
		this.frame = frame
		geometry = next
		return next
	}
}

/** The Java2D guide pass is rebuilt only when this canvas's visible inputs change. */
internal class CanvasGuideImageCache {
	private var key: List<Any?>? = null
	private var image: ImageBitmap? = null
	private var built = false
	/** Reused between rebuilds: a canvas-sized allocation per hover change or pan step adds up. */
	private var buffer: BufferedImage? = null
	private var shift: PanShift? = null
	/** Where the last image goes this frame: shifted by the pan since it was drawn, or in place. */
	var offset: Offset = Offset.Zero
		private set

	/** The guides for [key], or null when [paint] drew nothing, so there is nothing to composite. */
	fun imageFor(key: List<Any?>, width: Int, height: Int, pan: PanShift? = null, paint: (Graphics2D) -> Boolean): ImageBitmap? {
		val cached = shift
		if (pan != null && pan.panning && cached != null && built && cached.stableKey == pan.stableKey) {
			offset = Offset((pan.offsetX - cached.offsetX).toFloat(), (pan.offsetY - cached.offsetY).toFloat())
			return image
		}
		offset = Offset.Zero
		if (!built || this.key != key) {
			val buffer = buffer?.takeIf { it.width == width && it.height == height }
				?: BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE).also { buffer = it }
			Arrays.fill((buffer.raster.dataBuffer as DataBufferInt).data, 0)
			val graphics = buffer.createGraphics()
			try {
				image = if (paint(graphics)) buffer.toImageBitmapFast() else null
				this.key = key
				shift = pan
				built = true
			} catch (_: Exception) {
				// A bad guide frame must not escape into composition and stop this canvas.
			} finally {
				graphics.dispose()
			}
		}
		return image
	}
}

internal class ActualFpsCounter {
	private var windowStartNanos = 0L
	private var frames = 0

	fun record(nowNanos: Long): Float? {
		if (windowStartNanos == 0L) {
			windowStartNanos = nowNanos
			return null
		}
		frames++
		val elapsed = nowNanos - windowStartNanos
		if (elapsed < 250_000_000L) return null
		val measured = (frames * 1_000_000_000.0 / elapsed).toFloat()
		windowStartNanos = nowNanos
		frames = 0
		return measured
	}

	fun reset() {
		windowStartNanos = 0L
		frames = 0
	}
}
