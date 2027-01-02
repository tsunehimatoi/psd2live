/** Preview runtime session management, frame acceptance, interactive overlays, and SDK/FFmpeg installation for [PSD2LiveViewModel]. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.psd2live.core.PreviewFrame
import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.core.PreviewRenderRequest
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Path
import io.github.psd2live.ui.state.PSD2LiveViewModel.Companion.SDK_PARAMETER_PUBLISH_INTERVAL_NANOS

internal fun PSD2LiveViewModel.releaseCanvasFrameImpl(renderKey: String) {
    clearPointer(renderKey)
    renderCoordinator.remove(renderKey)
    sdkSession.removeView(renderKey)
}

internal fun PSD2LiveViewModel.refreshSdkSession(preview: RigPreviewModel) = synchronized(stateLock) {
	if (_state.value.previewModel !== preview) return@synchronized
	val display = _layoutAnimationPreview.value?.forState(_state.value) ?: preview
	invalidateSdkModel(preview, display)
	if (renderCoordinator.claimModelLoad(_state.value.previewLive)) sdkSession.load(display, renderCoordinator.presentation)
}

internal fun PSD2LiveViewModel.invalidateSdkModel(source: RigPreviewModel, display: RigPreviewModel) {
	if (source !== display || sdkSourceModel !== sdkDisplayModel) {
		_sdkFrame.value = null
		renderCoordinator.clearFrames()
	}
	sdkSourceModel = source
	sdkDisplayModel = display
	val capturedAt = System.nanoTime()
	val origin = runCatching { workspaceBackend?.captureTextures()?.presentationOrigin(source) }.getOrNull()
	// Drafts without a matching committed capture still reject stale frames, but cannot report revision latency.
	val token = io.github.psd2live.util.PresentationToken(origin?.revision, origin?.state, capturedAt, observation = origin?.observation)
	renderCoordinator.invalidateModel(token)
}

internal fun PSD2LiveViewModel.ensureSdkSessionLoaded() = synchronized(stateLock) {
	val current = _state.value
	val preview = current.previewModel ?: return@synchronized
	val display = _layoutAnimationPreview.value?.forState(current) ?: preview
	if (sdkDisplayModel !== display) invalidateSdkModel(preview, display)
	if (renderCoordinator.claimModelLoad(current.previewLive)) sdkSession.load(display, renderCoordinator.presentation)
}

internal fun PSD2LiveViewModel.acceptSdkFrameImpl(frame: PreviewFrame, nowNanos: Long) {
	val current = state.value
	val canvas = if (frame.viewId.isNotEmpty()) findPreviewCanvasByViewId(current, frame.viewId) else null
	if (frame.viewId.isNotEmpty() && (canvas == null || !renderCoordinator.contains(frame.viewId))) return
	val animationEnabled = canvas?.presentation?.animationEnabled ?: current.animationEnabled
	if (!current.previewLive || frame.animationEnabled != (animationEnabled && !current.meshOnly)) return

	// The image and information overlays follow their own view's frame stream. Publishing every
	// frame through the document state makes every dock and every other canvas recompose.
	if (!renderCoordinator.publish(frame)) return
	if (canvas == null || canvas.id == current.activeCanvas.id) {
		_sdkFrame.value = frame
	}
	// The pose and the ready status publish together, so a software tick that checks the status under the
	// same lock either clears the pose before this frame sets it or sees the frame and leaves it.
	synchronized(stateLock) {
		if (canvas == null || canvas.id == current.previewControlCanvas().id) publishLivePose(current, frame)
		val activeAnimatedCanvas = canvas != null && canvas.id == current.previewControlCanvas().id &&
			animationEnabled && !current.meshOnly
		val canvasSwitched = lastSdkParameterCanvasId != frame.viewId
		val periodicPublish = !io.github.psd2live.render.SkiaGpu.hasActiveCompositor() &&
			(nowNanos - lastSdkParameterPublishNanos >= SDK_PARAMETER_PUBLISH_INTERVAL_NANOS)
		val publishParameters = activeAnimatedCanvas && (canvasSwitched || periodicPublish)
		if (publishParameters) {
			lastSdkParameterCanvasId = frame.viewId
			lastSdkParameterPublishNanos = nowNanos
		}
		frame.interactiveSnapshot?.let { snap ->
			if (nowNanos - lastInteractiveHudNanos >= 50_000_000L || snap.eventLabel != interactiveSnapshot?.eventLabel) {
				lastInteractiveHudNanos = nowNanos
				val prev = interactiveSnapshot
				val hudChanged = prev == null ||
					prev.hoveredHitAreaId != snap.hoveredHitAreaId ||
					prev.hoveredHitAreaName != snap.hoveredHitAreaName ||
					prev.hoveredMeshId != snap.hoveredMeshId ||
					prev.hoveredTouchPolicy != snap.hoveredTouchPolicy ||
					prev.hoveredOccluded != snap.hoveredOccluded ||
					prev.grabActive != snap.grabActive ||
					(snap.grabActive && kotlin.math.abs(prev.grabTension - snap.grabTension) >= 0.005f) ||
					prev.surfaceId != snap.surfaceId ||
					prev.surfaceOccluded != snap.surfaceOccluded ||
					prev.surfaceClicks != snap.surfaceClicks ||
					(snap.surfaceId != null && (
						kotlin.math.abs(prev.surfaceUvX - snap.surfaceUvX) >= 0.005f ||
							kotlin.math.abs(prev.surfaceUvY - snap.surfaceUvY) >= 0.005f
						)) ||
					prev.eventLabel != snap.eventLabel ||
					prev.graphInputs != snap.graphInputs ||
					prev.stateMachines != snap.stateMachines
				if (hudChanged) {
					interactiveSnapshot = snap
				}
			}
		}
		if (publishParameters || current.sdkStatus != "ready") {
			val applyStatus = {
				updateState { latest ->
					if (canvas == null || latest.activeWorkspace.id != current.activeWorkspace.id ||
						latest.previewControlCanvas().id != canvas.id || !previewFrameMatchesState(latest, frame.animationEnabled)) {
						if (latest.sdkStatus == "ready") latest else latest.copy(sdkStatus = "ready")
					} else {
						val values = if (publishParameters) parameterValuesAfterPreviewFrame(latest, frame.parameters)
							else latest.previewParameterValues
						if (latest.sdkStatus == "ready" && values == latest.previewParameterValues) latest
						else latest.copy(sdkStatus = "ready", previewParameterValues = values)
					}
				}
			}
			if (io.github.psd2live.render.SkiaGpu.isInsideRenderTurn()) {
				javax.swing.SwingUtilities.invokeLater(applyStatus)
			} else {
				applyStatus()
			}
		}
	}
}

internal fun PSD2LiveViewModel.isAuthoredCoveredBy(authored: Map<ParameterId, Float>, incoming: io.github.psd2live.rig.model.ParameterFloatMap) : Boolean {
	if (authored.isEmpty()) return true
	if (cachedCoveredAuthoredRef === authored && cachedCoveredKeyArray === incoming.keyArray) {
		return cachedCoveredResult
	}
	val covered = incoming.coversAll(authored)
	cachedCoveredAuthoredRef = authored
	cachedCoveredKeyArray = incoming.keyArray
	cachedCoveredResult = covered
	return covered
}

/** The frame's pose for the panels: all of it while animating, the pointer's look while paused. */
internal fun PSD2LiveViewModel.publishLivePose(current: PSD2LiveState, frame: PreviewFrame) {
	val panel = current.previewPanelState()
	val tracked = canvasPointers[frame.viewId] != null && panel.mouseTrackingEnabled && !current.meshOnly && current.activeWorkspace.pose?.authoringPose != true
	val swinging = pausedPhysics
	setLivePose(when {
		frame.animationEnabled -> {
			val incoming = frame.parameters
			if (panel.parameterValues.isEmpty() ||
				(incoming is io.github.psd2live.rig.model.ParameterFloatMap && isAuthoredCoveredBy(panel.parameterValues, incoming))
			) {
				incoming
			} else {
				HashMap<ParameterId, Float>((panel.parameterValues.size + incoming.size) * 2).apply {
					putAll(panel.parameterValues)
					putAll(incoming)
				}
			}
		}
		tracked || swinging.isNotEmpty() -> {
			val locked = panel.lockedParameters
			val out = HashMap<ParameterId, Float>(16)
			for ((k, v) in frame.parameters) {
				if (k !in locked && ((tracked && k in POINTER_POSE_PARAMETERS) || k in swinging)) {
					out[k] = v
				}
			}
			out
		}
		else -> emptyMap()
	})
}

/** Toggles Preview-only physics playback without mutating project presets or modifier stack. */
internal fun PSD2LiveViewModel.setPreviewPhysicsEnabledImpl(enabled: Boolean) {
	if (_state.value.previewPhysicsEnabled == enabled) return
	updateState { it.copy(previewPhysicsEnabled = enabled) }
	if (!enabled) {
		pausedPhysics = emptyMap()
		if (!(_state.value.animationEnabled || _state.value.mouseTrackingEnabled)) {
			liveFramePose = emptyMap()
			setLivePose(emptyMap())
		}
	}
}

internal fun PSD2LiveViewModel.setPreviewInteractiveImpl(enabled: Boolean) {
	if (previewInteractiveEnabled == enabled) return
	if (enabled && io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable) {
		AppSettings.previewAdvanced = true
		if (sdkSession.active != PreviewBackend.P2LRT) {
			selectPreviewBackend(PreviewBackend.P2LRT)
		}
	}
	previewInteractiveEnabled = enabled
	if (!enabled) {
		interactiveSnapshot = null
	} else {
		sdkSession.sendInteractive(
			io.github.psd2live.core.PreviewInteractiveCommand.SetOverlayFlags(
				previewInteractiveShowColliders,
				previewInteractiveShowBounds,
			),
		)
	}
}

internal fun PSD2LiveViewModel.sendInteractiveCommandImpl(command: io.github.psd2live.core.PreviewInteractiveCommand, viewId: String) {
	sdkSession.sendInteractive(command, viewId)
}

internal fun PSD2LiveViewModel.previewBackendChanged(backend: PreviewBackend) {
	_sdkFrame.value = null
	renderCoordinator.clearFrames()
	_previewBackend.value = backend
	sdkSession.cubismFailure?.let { reason ->
		addLog(tr("log.preview.cubismUnavailable", reason), level = LogLevel.WARNING, tag = "Render")
	}
}

/** Says once per change how the preview's frames reach the window. */
internal fun PSD2LiveViewModel.logPreviewRenderPath() {
	val path = "${sdkSession.active.name.lowercase()} · ${sdkSession.renderPath ?: return}"
	if (path == loggedPreviewPath) return
	loggedPreviewPath = path
	addLog(tr("log.renderer.preview", path), level = if (path.contains("readback")) LogLevel.WARNING else LogLevel.INFO, tag = "Render")
}

/** Switches the preview runtime; the loaded model plays on it at once. */
internal fun PSD2LiveViewModel.selectPreviewBackendImpl(backend: PreviewBackend) {
	AppSettings.previewBackend = backend
	sdkSession.select(backend)
	_previewBackend.value = sdkSession.active
}

/** Installs a user-downloaded Cubism SDK (`.zip`, directory or Core shared library) and optionally activates Cubism preview. */
internal fun PSD2LiveViewModel.installCubismSdkImpl(source: Path, activatePreview: Boolean) : Result<io.github.psd2live.core.CubismSdkInstaller.Status> =
	runCatching {
		val status = io.github.psd2live.core.CubismSdkInstaller.install(source)
		addLog(
			tr("log.cubism.installed", status.versionText ?: "unknown", status.libraryPath?.toString().orEmpty()),
			level = LogLevel.INFO,
			tag = "Cubism",
		)
		if (activatePreview || AppSettings.previewBackend == PreviewBackend.CUBISM) {
			selectPreviewBackend(PreviewBackend.CUBISM)
		}
		status
	}.onFailure { err ->
		addLog(
			tr("log.cubism.installFailed", err.message ?: err.javaClass.simpleName),
			level = LogLevel.ERROR,
			tag = "Cubism",
		)
	}

/** Installs FFmpeg from a local archive, folder, or executable into `~/.psd2live/ffmpeg`. */
internal fun PSD2LiveViewModel.installFfmpegImpl(source: Path) : Result<io.github.psd2live.core.FfmpegInstaller.Status> =
	runCatching {
		val status = io.github.psd2live.core.FfmpegInstaller.install(source)
		addLog(
			tr("log.ffmpeg.installed", status.versionText ?: "unknown", status.executablePath?.toString().orEmpty()),
			level = LogLevel.INFO,
			tag = "FFmpeg",
		)
		status
	}.onFailure { err ->
		addLog(
			tr("log.ffmpeg.installFailed", err.message ?: err.javaClass.simpleName),
			level = LogLevel.ERROR,
			tag = "FFmpeg",
		)
	}

/** Downloads and installs FFmpeg in the background, honoring saved proxy and GitHub mirror settings. */
internal fun PSD2LiveViewModel.startFfmpegDownloadImpl() {
	if (io.github.psd2live.core.FfmpegInstaller.downloadStateFlow.value.active) return
	scope.launch(Dispatchers.IO) {
		val network = runCatching { textureEnhance.configStore.load() }.getOrNull()
		val result = runCatching {
			io.github.psd2live.core.FfmpegInstaller.downloadAndInstall(
				proxyUrl = network?.httpProxy,
				customMirrorPrefix = network?.customMirrorPrefix,
			)
		}
		withContext(Dispatchers.Main) {
			result.onSuccess { status ->
				addLog(
					tr("log.ffmpeg.installed", status.versionText ?: "unknown", status.executablePath?.toString().orEmpty()),
					level = LogLevel.INFO,
					tag = "FFmpeg",
				)
			}.onFailure { err ->
				if (err !is java.io.InterruptedIOException) {
					addLog(
						tr("log.ffmpeg.installFailed", err.message ?: err.javaClass.simpleName),
						level = LogLevel.ERROR,
						tag = "FFmpeg",
					)
				}
			}
		}
	}
}

/** Cancels an active FFmpeg download, if any. */
internal fun PSD2LiveViewModel.cancelFfmpegDownloadImpl() {
	io.github.psd2live.core.FfmpegInstaller.cancelDownload()
}

/** Removes user-installed FFmpeg files under `~/.psd2live/ffmpeg`, keeping any system `PATH` installation intact. */
internal fun PSD2LiveViewModel.removeFfmpegImpl() : io.github.psd2live.core.FfmpegInstaller.Status =
	io.github.psd2live.core.FfmpegInstaller.remove()

internal fun PSD2LiveViewModel.requestSdkFrameImpl(width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float, deltaTime: Float, frameTimeNanos: Long, viewId: String, gpu: io.github.psd2live.render.WindowGpu?) {
	var snapshot = _state.value
	var canvas = if (viewId.isNotEmpty()) findPreviewCanvasByViewId(snapshot, viewId) else null
	if (viewId.isNotEmpty() && canvas == null) return
	if (snapshot.previewModel == null) return
	// The canvas the panels follow drives the clock, once per frame it asks for.
	val drivesClock = canvas == null || canvas.id == snapshot.previewControlCanvas().id
	if (drivesClock) {
		lastPumpTickNanos = System.nanoTime()
		tickMotion()
	}
	val latest = _state.value
	if (latest.projectOpenGeneration != snapshot.projectOpenGeneration || latest.activeWorkspace.id != snapshot.activeWorkspace.id) return
	snapshot = latest
	canvas = canvas?.let { previous -> snapshot.activeWorkspace.canvases.firstOrNull { it.id == previous.id && it.mode == CanvasMode.PREVIEW } ?: return }
	val useActiveCanvasFields = canvas == null || canvas.id == snapshot.activeCanvas.id
	val presAnim = if (useActiveCanvasFields) snapshot.animationEnabled else canvas.presentation.animationEnabled
	val presTracking = if (useActiveCanvasFields) snapshot.mouseTrackingEnabled else canvas.presentation.mouseTrackingEnabled
	val presParams = if (useActiveCanvasFields) snapshot.parameterValues else canvas.presentation.parameterValues
	val presLocked = if (useActiveCanvasFields) snapshot.lockedParameters else canvas.presentation.lockedParameters
	val inPreview = snapshot.previewLive
	if (inPreview) {
		ensureSdkSessionLoaded()
	}
	val isAnim = inPreview && presAnim && !snapshot.meshOnly
	val tracking = inPreview && presTracking && !snapshot.meshOnly && snapshot.activeWorkspace.pose?.authoringPose != true
	val useInteractiveP2lrt = previewInteractiveEnabled && sdkSession.active == PreviewBackend.P2LRT && !snapshot.meshOnly
	val useNativeCubismClock = sdkSession.active == PreviewBackend.CUBISM &&
		isAnim &&
		motionEditor.clipId == null &&
		snapshot.activeWorkspace.pose?.authoringPose != true
	val rawPointer = canvasPointers[viewId] ?: (if (pointerActive) pointerX to pointerY else null)
	val nativePointerActive = (sdkSession.active == PreviewBackend.CUBISM || useInteractiveP2lrt) && tracking && rawPointer != null
	val reqPointerX = if (nativePointerActive) rawPointer.first else 0f
	val reqPointerY = if (nativePointerActive) -rawPointer.second else 0f
	val effectiveOverrides = if (useNativeCubismClock || useInteractiveP2lrt) {
		if (presLocked.isEmpty()) emptyMap() else presParams.filterKeys { it in presLocked }
	} else {
		val liveParams = latestLiveParameters
		val canReuseLiveDirect = isAnim &&
			presLocked.isEmpty() &&
			!snapshot.meshOnly &&
			parameterScrub == null &&
			liveParams is io.github.psd2live.rig.model.ParameterFloatMap &&
			isAuthoredCoveredBy(presParams, liveParams)
		if (canReuseLiveDirect) {
			liveParams
		} else {
			val pose = parameterValuesForPreview(
				snapshot, presAnim, parameterScrubPose(snapshot, presParams),
				presLocked, liveParams,
			)
			// Playing, the pose already carries the session frame and its physics; paused, the frame adds open motion curves and active tracking.
			val framed = if (isAnim) {
				pose
			} else {
				var out = pose
				if (motionEditor.clipId != null && motionFramePose.isNotEmpty()) {
					out = out + if (presLocked.isEmpty()) motionFramePose else motionFramePose.filterKeys { it !in presLocked }
				}
				if (tracking && (pointerActive || processPointerActive) && processFrameValues.isNotEmpty()) {
					out = out + processFrameValues.filterKeys { it in POINTER_POSE_PARAMETERS && it !in presLocked }
				}
				out
			}
			parameterScrubPose(snapshot, if (!isAnim && snapshot.activeWorkspace.pose?.authoringPose != true && pausedPhysics.isNotEmpty()) framed + pausedPhysics else framed)
		}
	}
	val previewCanvasState = if (useActiveCanvasFields) snapshot else snapshot.forCanvas(canvas.id)
	sdkSession.render(
		PreviewRenderRequest(
			width = width,
			height = height,
			scale = scale,
			offsetX = offsetX,
			offsetY = offsetY,
			deltaTime = deltaTime,
			pointerX = reqPointerX,
			pointerY = reqPointerY,
			animationEnabled = isAnim,
			nativeClock = useNativeCubismClock,
			parameterOverrides = effectiveOverrides,
			parameterDefinitions = snapshot.previewModel?.rig?.puppet?.parameters.orEmpty(),
			pointerTrackingEnabled = nativePointerActive,
			lockedParameters = presLocked,
			frameTimeNanos = frameTimeNanos,
            viewId = viewId,
			gpu = io.github.psd2live.ui.RenderPreviewBridge.wrapWindow(gpu),
			advanced = AppSettings.previewAdvanced || useInteractiveP2lrt,
			physics = snapshot.previewPhysicsActive,
			interactive = useInteractiveP2lrt,
			hiddenDrawableIds = previewCanvasState.nativePreviewVisibility.hiddenDrawableIds,
			drawableDrawOrders = previewCanvasState.nativePreviewVisibility.drawableDrawOrders,
		),
	)
}
