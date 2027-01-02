/** Centralized, cached reflection access to Skiko and Compose Desktop internals with contract verification. */
package io.github.psd2live.render

import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Centralized, version-validated access to Skiko (0.156+ `AwtRenderer` architecture) and Compose Desktop internals.
 *
 * Every reflection lookup walks class hierarchies so superclass refactors do not silently break the
 * GPU or compositor pipeline, caches resolved [Field]/[Method] handles, and logs each missing symbol
 * at most once instead of swallowing errors silently.
 */
internal object SkikoInternals {
	private val reportedMissing = ConcurrentHashMap.newKeySet<String>()
	private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Field?>()

	internal fun reportMissingOnce(key: String, detail: Throwable? = null) {
		if (reportedMissing.add(key)) {
			val suffix = detail?.let { ": $it" }.orEmpty()
			System.err.println("Skiko/Compose internal unavailable ($key)$suffix")
		}
	}

	/** Walks [type] and its superclasses for a declared field named [name], returning an accessible [Field] or null. */
	internal fun findField(type: Class<*>, name: String): Field? {
		val cacheKey = type to name
		if (fieldCache.containsKey(cacheKey)) return fieldCache[cacheKey]
		var current: Class<*>? = type
		var found: Field? = null
		while (current != null) {
			try {
				found = current.getDeclaredField(name).apply { isAccessible = true }
				break
			} catch (_: NoSuchFieldException) {
				current = current.superclass
			} catch (failure: Throwable) {
				reportMissingOnce("${type.name}.$name", failure)
				break
			}
		}
		if (found == null) reportMissingOnce("${type.name}.$name")
		// ConcurrentHashMap disallows null values; only cache non-null hits (misses already reported once).
		if (found != null) fieldCache[cacheKey] = found
		return found
	}

	/** Walks [type] and its superclasses for a declared method matching [name] and [parameterTypes]. */
	internal fun findDeclaredMethod(type: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
		var current: Class<*>? = type
		while (current != null) {
			try {
				return current.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
			} catch (_: NoSuchMethodException) {
				current = current.superclass
			} catch (failure: Throwable) {
				reportMissingOnce("${type.name}.$name", failure)
				return null
			}
		}
		reportMissingOnce("${type.name}.$name")
		return null
	}

	internal fun findClass(name: String): Class<*>? = try {
		Class.forName(name)
	} catch (failure: Throwable) {
		reportMissingOnce(name, failure)
		null
	}

	// --- SkiaLayer & FrameDriver / FrameProducer ---

	val skiaLayerFrameDriverGetter: Method? by lazy {
		findDeclaredMethod(SkiaLayer::class.java, "getFrameDriver\$org_jetbrains_skiko_skiko")
	}

	val skiaLayerFrameDriverManagerField: Field? by lazy {
		findField(SkiaLayer::class.java, "frameDriverManager")
	}

	val skiaLayerBackedLayerGetter: Method? by lazy {
		findDeclaredMethod(SkiaLayer::class.java, "getBackedLayer\$org_jetbrains_skiko_skiko")
	}

	val skiaLayerContentHandleGetter: Method? by lazy {
		findDeclaredMethod(SkiaLayer::class.java, "getContentHandle")
	}

	val skiaLayerPictureField: Field? by lazy {
		findField(SkiaLayer::class.java, "picture")
	}

	val skiaLayerPictureLockField: Field? by lazy {
		findField(SkiaLayer::class.java, "pictureLock")
	}

	val pictureHolderClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.PictureHolder")
	}

	val pictureHolderInstanceGetter: Method? by lazy {
		pictureHolderClass?.let { findDeclaredMethod(it, "getInstance") }
	}

	fun pictureOf(holder: Any?): org.jetbrains.skia.Picture? =
		holder?.let { runCatching { pictureHolderInstanceGetter?.invoke(it) as? org.jetbrains.skia.Picture }.getOrNull() }

	val skiaLayerPixelGeometryField: Field? by lazy {
		findField(SkiaLayer::class.java, "pixelGeometry")
	}

	val frameDriverClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.FrameDriver")
	}

	val frameDriverProducerField: Field? by lazy {
		frameDriverClass?.let { findField(it, "producer") }
	}

	val frameProducerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.FrameProducer")
	}

	val frameProducerRendererGetter: Method? by lazy {
		frameProducerClass?.let { findDeclaredMethod(it, "getRenderer\$org_jetbrains_skiko_skiko") }
	}

	/** Extracts the active `AwtRenderer` backing [layer] via `SkiaLayer -> FrameDriver -> FrameProducer -> AwtRenderer`. */
	fun rendererOf(layer: SkiaLayer): Any? {
		val driver = runCatching { skiaLayerFrameDriverGetter?.invoke(layer) }.getOrNull() ?: return null
		val producer = runCatching { frameDriverProducerField?.get(driver) }.getOrNull() ?: return null
		return runCatching { frameProducerRendererGetter?.invoke(producer) }.getOrNull()
	}

	fun backedLayerOf(layer: SkiaLayer): java.awt.Component? =
		runCatching { skiaLayerBackedLayerGetter?.invoke(layer) as? java.awt.Component }.getOrNull()

	fun ensureLayerPixelGeometry(layer: SkiaLayer, wanted: org.jetbrains.skia.PixelGeometry) {
		runBestEffort("SkikoInternals.ensureLayerPixelGeometry") {
			if (layer.pixelGeometry == org.jetbrains.skia.PixelGeometry.UNKNOWN) {
				skiaLayerPixelGeometryField?.set(layer, wanted)
			}
		}
	}

	fun contentHandleOf(layer: SkiaLayer): Long =
		runCatching { (skiaLayerContentHandleGetter?.invoke(layer) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)

	// --- AwtRenderer (common base for D3D12, Metal, OpenGL, Software) ---

	val awtRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.AwtRenderer")
	}

	val awtRendererIsDisposedMethod: Method? by lazy {
		awtRendererClass?.let { findDeclaredMethod(it, "isDisposed\$org_jetbrains_skiko_skiko") }
	}

	val awtRendererIsDisposedField: Field? by lazy {
		if (awtRendererIsDisposedMethod != null) return@lazy null
		awtRendererClass?.let { findField(it, "isDisposed") }
	}

	val awtRendererAnalyticsField: Field? by lazy {
		awtRendererClass?.let { findField(it, "analytics") }
	}

	val awtRendererDeviceAnalyticsField: Field? by lazy {
		awtRendererClass?.let { findField(it, "deviceAnalytics") }
	}

	/**
	 * True when Skiko's [renderer] has already been disposed (`wglDeleteContext` / `disposeDevice` / `DirectContext.close` already ran).
	 * Returns false if [renderer] is alive or is not an `AwtRenderer` (e.g., synthetic test double).
	 */
	fun isRendererDisposed(renderer: Any): Boolean {
		val method = awtRendererIsDisposedMethod
		if (method != null && method.declaringClass.isInstance(renderer)) {
			return runCatching { method.invoke(renderer) as? Boolean ?: false }.getOrDefault(false)
		}
		val field = awtRendererIsDisposedField
		if (field != null && field.declaringClass.isInstance(renderer)) {
			return runCatching { field.getBoolean(renderer) }.getOrDefault(false)
		}
		return false
	}

	// --- DirectContext & Surface access across Skiko 0.156 renderers ---

	val abstractOpenGlRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.AbstractOpenGLRenderer")
	}

	val abstractOpenGlRendererContextField: Field? by lazy {
		abstractOpenGlRendererClass?.let { findField(it, "glContext") }
	}

	val abstractOpenGlRendererSurfaceField: Field? by lazy {
		abstractOpenGlRendererClass?.let { findField(it, "surface") }
	}

	val windowsOpenGlRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.WindowsOpenGLRenderer")
	}

	val linuxOpenGlRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.LinuxOpenGLRenderer")
	}

	val direct3DRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.Direct3DRenderer")
	}

	val direct3DRendererContextField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "context") }
	}

	val direct3DRendererSurfaceField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "surface") }
	}

	val direct3DRendererCanvasField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "canvas") }
	}

	val direct3DRendererSurfacesField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "surfaces") }
	}

	val direct3DRendererRenderTargetsField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "renderTargets") }
	}

	val direct3DRendererDeviceField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "device") }
	}

	val direct3DRendererDrawLockField: Field? by lazy {
		direct3DRendererClass?.let { findField(it, "drawLock") }
	}

	val direct3DRendererAdapterNameGetter: Method? by lazy {
		direct3DRendererClass?.let { findDeclaredMethod(it, "getAdapterName") }
	}

	val direct3DRendererGetDirectXDeviceMethod: Method? by lazy {
		direct3DRendererClass?.let { findDeclaredMethod(it, "getDirectXDevice", Long::class.javaPrimitiveType!!) }
	}

	val direct3DRendererGetDirectXCommandQueueMethod: Method? by lazy {
		direct3DRendererClass?.let { findDeclaredMethod(it, "getDirectXCommandQueue", Long::class.javaPrimitiveType!!) }
	}

	val direct3DRendererDisposeSurfacesMethod: Method? by lazy {
		direct3DRendererClass?.let { findDeclaredMethod(it, "disposeSurfaces") }
	}

	val metalRendererClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.renderer.MetalRenderer")
	}

	val metalRendererContextField: Field? by lazy {
		metalRendererClass?.let { findField(it, "context") }
	}

	val metalRendererDeviceField: Field? by lazy {
		metalRendererClass?.let { findField(it, "_device") }
	}

	val metalRendererDrawLockField: Field? by lazy {
		metalRendererClass?.let { findField(it, "drawLock") }
	}

	val metalRendererGetMtlDeviceMethod: Method? by lazy {
		metalRendererClass?.let { findDeclaredMethod(it, "getMtlDevice", Long::class.javaPrimitiveType!!) }
	}

	val metalRendererGetCommandQueueMethod: Method? by lazy {
		metalRendererClass?.let { findDeclaredMethod(it, "getCommandQueue", Long::class.javaPrimitiveType!!) }
	}

	/** Extracts Skia's `DirectContext` from any Skiko 0.156 `AwtRenderer` (or synthetic test stub), or null before init. */
	fun directContextOf(renderer: Any): org.jetbrains.skia.DirectContext? {
		direct3DRendererContextField?.let { f ->
			if (f.declaringClass.isInstance(renderer)) {
				return runCatching { f.get(renderer) as? org.jetbrains.skia.DirectContext }.getOrNull()
			}
		}
		metalRendererContextField?.let { f ->
			if (f.declaringClass.isInstance(renderer)) {
				return runCatching { f.get(renderer) as? org.jetbrains.skia.DirectContext }.getOrNull()
			}
		}
		abstractOpenGlRendererContextField?.let { f ->
			if (f.declaringClass.isInstance(renderer)) {
				return runCatching { f.get(renderer) as? org.jetbrains.skia.DirectContext }.getOrNull()
			}
		}
		return null
	}

	/** Extracts the active window `Surface` from `Direct3DRenderer` or `AbstractOpenGLRenderer`, or null (e.g. Metal). */
	fun surfaceOf(renderer: Any): org.jetbrains.skia.Surface? {
		direct3DRendererSurfaceField?.let { f ->
			if (f.declaringClass.isInstance(renderer)) {
				return runCatching { f.get(renderer) as? org.jetbrains.skia.Surface }.getOrNull()
			}
		}
		abstractOpenGlRendererSurfaceField?.let { f ->
			if (f.declaringClass.isInstance(renderer)) {
				return runCatching { f.get(renderer) as? org.jetbrains.skia.Surface }.getOrNull()
			}
		}
		return null
	}

	/**
	 * Disposes Skiko's cached backbuffer `Surface` and `BackendRenderTarget` arrays on [renderer] (`Direct3DRenderer`)
	 * and nulls out every slot plus `surface`/`canvas`, so `Direct3DRenderer.isSurfacesNull()` triggers a clean
	 * `changeSize` + surface rebuild on the next frame without double-closing any resource.
	 */
	fun disposeDirect3DSurfaces(renderer: Any): Boolean = runCatching {
		val surfacesField = direct3DRendererSurfacesField
			?.takeIf { it.declaringClass.isInstance(renderer) }
			?: findField(renderer.javaClass, "surfaces")
			?: return@runCatching false
		@Suppress("UNCHECKED_CAST")
		val surfaces = surfacesField.get(renderer) as? Array<Any?> ?: return@runCatching false
		val surfaceField = direct3DRendererSurfaceField
			?.takeIf { it.declaringClass.isInstance(renderer) }
			?: findField(renderer.javaClass, "surface")
		val canvasField = direct3DRendererCanvasField
			?.takeIf { it.declaringClass.isInstance(renderer) }
			?: findField(renderer.javaClass, "canvas")
		surfaceField?.set(renderer, null)
		canvasField?.set(renderer, null)
		for (i in surfaces.indices) {
			val s = surfaces[i] as? AutoCloseable
			surfaces[i] = null
			s.closeQuietly()
		}
		val rtField = direct3DRendererRenderTargetsField
			?.takeIf { it.declaringClass.isInstance(renderer) }
			?: findField(renderer.javaClass, "renderTargets")
		if (rtField != null) {
			@Suppress("UNCHECKED_CAST")
			val rts = rtField.get(renderer) as? Array<Any?>
			if (rts != null) {
				for (i in rts.indices) {
					val rt = rts[i] as? AutoCloseable
					rts[i] = null
					rt.closeQuietly()
				}
			}
		}
		true
	}.getOrDefault(false)

	// --- Metal & Direct3D 12 native renderer helpers ---

	/** Extracts Skiko's `MetalRenderer.drawLock` monitor object, or null for synthetic test doubles. */
	fun metalDrawLockOf(renderer: Any): Any? {
		val field = metalRendererDrawLockField
		if (field != null && field.declaringClass.isInstance(renderer)) {
			return runCatching { field.get(renderer) }.getOrNull()
		}
		return null
	}

	/** Extracts Skiko's `MetalDevice` native handle from [renderer], or 0L if not initialized. */
	fun metalDeviceObjOf(renderer: Any): Long {
		val rawField = metalRendererDeviceField?.takeIf { it.declaringClass.isInstance(renderer) }
			?: findField(renderer.javaClass, "_device")
			?: return 0L
		val value = runCatching { rawField.get(renderer) }.getOrNull() ?: return 0L
		if (value is Number) return value.toLong()
		val ptrField = findField(value.javaClass, "ptr") ?: return 0L
		return runCatching { ptrField.getLong(value) }.getOrDefault(0L)
	}

	/** Queries Skiko's `MetalRenderer` JNI getters directly for `(id<MTLDevice>, id<MTLCommandQueue>)`. */
	fun metalDeviceAndQueueOf(renderer: Any): Pair<Long, Long>? {
		val getDev = metalRendererGetMtlDeviceMethod ?: return null
		val getQueue = metalRendererGetCommandQueueMethod ?: return null
		if (!getDev.declaringClass.isInstance(renderer)) return null
		val deviceObj = metalDeviceObjOf(renderer)
		if (deviceObj == 0L) return null
		val dev = runCatching { (getDev.invoke(renderer, deviceObj) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
		val queue = runCatching { (getQueue.invoke(renderer, deviceObj) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
		return if (dev != 0L && queue != 0L) dev to queue else null
	}

	/** Extracts Skiko's `Direct3DRenderer.drawLock` monitor object, or null for synthetic test doubles. */
	fun direct3DDrawLockOf(renderer: Any): Any? {
		val field = direct3DRendererDrawLockField
		if (field != null && field.declaringClass.isInstance(renderer)) {
			return runCatching { field.get(renderer) }.getOrNull()
		}
		return null
	}

	/** Extracts Skiko's native `DirectXDevice*` pointer from [renderer], or 0L before swapchain/device creation. */
	fun direct3DDevicePtrOf(renderer: Any): Long {
		val field = direct3DRendererDeviceField
		if (field != null && field.declaringClass.isInstance(renderer)) {
			return runCatching { field.getLong(renderer) }.getOrDefault(0L)
		}
		val fallback = findField(renderer.javaClass, "device") ?: return 0L
		return runCatching { fallback.getLong(renderer) }.getOrDefault(0L)
	}

	/** Queries Skiko's `Direct3DRenderer` JNI getters directly for `(ID3D12Device*, ID3D12CommandQueue*)`. */
	fun direct3DDeviceAndQueueOf(renderer: Any): Pair<Long, Long>? {
		val getDev = direct3DRendererGetDirectXDeviceMethod ?: return null
		val getQueue = direct3DRendererGetDirectXCommandQueueMethod ?: return null
		if (!getDev.declaringClass.isInstance(renderer)) return null
		val dxPtr = direct3DDevicePtrOf(renderer)
		if (dxPtr == 0L) return null
		val dev = runCatching { (getDev.invoke(renderer, dxPtr) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
		val queue = runCatching { (getQueue.invoke(renderer, dxPtr) as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
		return if (dev != 0L && queue != 0L) dev to queue else null
	}

	fun direct3DAdapterNameOf(renderer: Any): String? {
		val getter = direct3DRendererAdapterNameGetter
		if (getter != null && getter.declaringClass.isInstance(renderer)) {
			return runCatching { getter.invoke(renderer) as? String }.getOrNull()
		}
		return null
	}

	// --- Linux GLX renderer helpers ---

	val linuxDrawingSurfaceClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.LinuxDrawingSurface")
	}

	val hardwareLayerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.HardwareLayer")
	}

	val linuxLockDrawingSurface: Method? by lazy {
		val owner = findClass("org.jetbrains.skiko.AWTLinuxDrawingSurfaceKt") ?: return@lazy null
		val hw = hardwareLayerClass ?: return@lazy null
		findDeclaredMethod(owner, "lockLinuxDrawingSurface", hw)
	}

	val linuxUnlockDrawingSurface: Method? by lazy {
		val owner = findClass("org.jetbrains.skiko.AWTLinuxDrawingSurfaceKt") ?: return@lazy null
		val surf = linuxDrawingSurfaceClass ?: return@lazy null
		findDeclaredMethod(owner, "unlockLinuxDrawingSurface", surf)
	}

	val glxMakeCurrent: Method? by lazy {
		val owner = findClass("org.jetbrains.skiko.renderer.LinuxOpenGLRendererKt") ?: return@lazy null
		val surf = linuxDrawingSurfaceClass ?: return@lazy null
		// Prefer the direct private top-level function over Kotlin's synthetic access$ bridge when both exist.
		findDeclaredMethod(owner, "makeCurrent", surf, Long::class.javaPrimitiveType!!)
			?: findDeclaredMethod(owner, "access\$makeCurrent", surf, Long::class.javaPrimitiveType!!)
	}

	// --- ComposeSceneMediator & ComposeScene ---

	const val COMPOSE_SCENE_MEDIATOR_CLASS = "androidx.compose.ui.scene.ComposeSceneMediator"
	const val BASE_COMPOSE_SCENE_CLASS = "androidx.compose.ui.scene.BaseComposeScene"
	const val FRAME_RECOMPOSER_CLASS = "androidx.compose.ui.platform.FrameRecomposer"
	const val RENDERING_SCOPE_CLASS = "androidx.compose.ui.scene.SingleComposeSceneRenderingScope"

	val composeSceneMediatorClass: Class<*>? by lazy { findClass(COMPOSE_SCENE_MEDIATOR_CLASS) }
	val baseComposeSceneClass: Class<*>? by lazy { findClass(BASE_COMPOSE_SCENE_CLASS) }
	val frameRecomposerClass: Class<*>? by lazy { findClass(FRAME_RECOMPOSER_CLASS) }
	val renderingScopeClass: Class<*>? by lazy { findClass(RENDERING_SCOPE_CLASS) }

	/** Walks a wrapped [SkikoRenderDelegate] chain to find the underlying `ComposeSceneMediator`. */
	fun mediatorOf(delegate: SkikoRenderDelegate, depth: Int = 0): Any? =
		findWrappedDelegate(delegate, COMPOSE_SCENE_MEDIATOR_CLASS, depth)

	internal fun findWrappedDelegate(delegate: SkikoRenderDelegate, targetClassName: String, depth: Int = 0): Any? {
		if (delegate.javaClass.name == targetClassName) return delegate
		if (depth > 4) return null
		var cls: Class<*>? = delegate.javaClass
		while (cls != null && cls != Any::class.java) {
			for (f in cls.declaredFields) {
				if (!SkikoRenderDelegate::class.java.isAssignableFrom(f.type)) continue
				val next = runCatching { f.isAccessible = true; f.get(delegate) as? SkikoRenderDelegate }.getOrNull() ?: continue
				findWrappedDelegate(next, targetClassName, depth + 1)?.let { return it }
			}
			cls = cls.superclass
		}
		return null
	}

	/**
	 * Checks all static desktop Skiko/Compose internal contracts against the current classpath.
	 * Returns a list of missing symbol descriptions (empty when every contract holds).
	 */
	internal fun verifyDesktopContracts(): List<String> {
		val missing = ArrayList<String>()
		fun checkPresent(name: String, value: Any?) {
			if (value == null) missing += name
		}
		// SkiaLayer / FrameDriver / FrameProducer / AwtRenderer
		checkPresent("SkiaLayer.getFrameDriver\$org_jetbrains_skiko_skiko", skiaLayerFrameDriverGetter)
		checkPresent("SkiaLayer.frameDriverManager", skiaLayerFrameDriverManagerField)
		checkPresent("SkiaLayer.getBackedLayer\$org_jetbrains_skiko_skiko", skiaLayerBackedLayerGetter)
		checkPresent("SkiaLayer.getContentHandle", skiaLayerContentHandleGetter)
		checkPresent("SkiaLayer.picture", skiaLayerPictureField)
		checkPresent("SkiaLayer.pictureLock", skiaLayerPictureLockField)
		checkPresent("PictureHolder.getInstance", pictureHolderInstanceGetter)
		checkPresent("FrameDriver.producer", frameDriverProducerField)
		checkPresent("FrameProducer.getRenderer\$org_jetbrains_skiko_skiko", frameProducerRendererGetter)
		checkPresent("AwtRenderer.isDisposed", awtRendererIsDisposedMethod ?: awtRendererIsDisposedField)
		checkPresent("AwtRenderer.analytics", awtRendererAnalyticsField)
		checkPresent("AwtRenderer.deviceAnalytics", awtRendererDeviceAnalyticsField)
		// Concrete renderer classes (OpenGL, Metal, Direct3D 12)
		checkPresent("AbstractOpenGLRenderer.glContext", abstractOpenGlRendererContextField)
		checkPresent("AbstractOpenGLRenderer.surface", abstractOpenGlRendererSurfaceField)
		windowsOpenGlRendererClass?.let { cls ->
			checkPresent("WindowsOpenGLRenderer.context", findField(cls, "context"))
			checkPresent("WindowsOpenGLRenderer.device", findField(cls, "device"))
		} ?: missing.add("WindowsOpenGLRenderer")
		linuxOpenGlRendererClass?.let { cls ->
			checkPresent("LinuxOpenGLRenderer.context", findField(cls, "context"))
		} ?: missing.add("LinuxOpenGLRenderer")
		metalRendererClass?.let {
			checkPresent("MetalRenderer.context", metalRendererContextField)
			checkPresent("MetalRenderer._device", metalRendererDeviceField)
			checkPresent("MetalRenderer.drawLock", metalRendererDrawLockField)
			checkPresent("MetalRenderer.getMtlDevice", metalRendererGetMtlDeviceMethod)
			checkPresent("MetalRenderer.getCommandQueue", metalRendererGetCommandQueueMethod)
		} ?: missing.add("MetalRenderer")
		direct3DRendererClass?.let {
			checkPresent("Direct3DRenderer.context", direct3DRendererContextField)
			checkPresent("Direct3DRenderer.surface", direct3DRendererSurfaceField)
			checkPresent("Direct3DRenderer.canvas", direct3DRendererCanvasField)
			checkPresent("Direct3DRenderer.surfaces", direct3DRendererSurfacesField)
			checkPresent("Direct3DRenderer.renderTargets", direct3DRendererRenderTargetsField)
			checkPresent("Direct3DRenderer.device", direct3DRendererDeviceField)
			checkPresent("Direct3DRenderer.drawLock", direct3DRendererDrawLockField)
			checkPresent("Direct3DRenderer.getAdapterName", direct3DRendererAdapterNameGetter)
			checkPresent("Direct3DRenderer.getDirectXDevice", direct3DRendererGetDirectXDeviceMethod)
			checkPresent("Direct3DRenderer.getDirectXCommandQueue", direct3DRendererGetDirectXCommandQueueMethod)
			checkPresent("Direct3DRenderer.disposeSurfaces", direct3DRendererDisposeSurfacesMethod)
		} ?: missing.add("Direct3DRenderer")
		checkPresent("LinuxDrawingSurface", linuxDrawingSurfaceClass)
		checkPresent("HardwareLayer", hardwareLayerClass)
		checkPresent("AWTLinuxDrawingSurfaceKt.lockLinuxDrawingSurface", linuxLockDrawingSurface)
		checkPresent("AWTLinuxDrawingSurfaceKt.unlockLinuxDrawingSurface", linuxUnlockDrawingSurface)
		checkPresent("LinuxOpenGLRendererKt.makeCurrent", glxMakeCurrent)
		// ComposeSceneMediator / BaseComposeScene / FrameRecomposer / SingleComposeSceneRenderingScope
		composeSceneMediatorClass?.let { cls ->
			checkPresent("ComposeSceneMediator.scene\$delegate", findField(cls, "scene\$delegate"))
			checkPresent("ComposeSceneMediator.sceneBoundsInPx", findField(cls, "sceneBoundsInPx"))
			checkPresent("ComposeSceneMediator.sceneRenderingScope", findField(cls, "sceneRenderingScope"))
			checkPresent("ComposeSceneMediator.getContentComponent", findDeclaredMethod(cls, "getContentComponent"))
		} ?: missing.add(COMPOSE_SCENE_MEDIATOR_CLASS)
		baseComposeSceneClass?.let { cls ->
			checkPresent("BaseComposeScene.frameRecomposer", findField(cls, "frameRecomposer"))
		} ?: missing.add(BASE_COMPOSE_SCENE_CLASS)
		findClass("androidx.compose.ui.scene.ComposeScene")?.let { cls ->
			checkPresent("ComposeScene.getHasPendingMeasureOrLayout", findDeclaredMethod(cls, "getHasPendingMeasureOrLayout"))
			checkPresent("ComposeScene.getHasPendingDraw", findDeclaredMethod(cls, "getHasPendingDraw"))
		} ?: missing.add("androidx.compose.ui.scene.ComposeScene")
		frameRecomposerClass?.let { cls ->
			checkPresent("FrameRecomposer.frameClock", findField(cls, "frameClock"))
			checkPresent("FrameRecomposer.invalidate", findField(cls, "invalidate"))
			checkPresent("FrameRecomposer.hasPendingWork", findDeclaredMethod(cls, "hasPendingWork"))
		} ?: missing.add(FRAME_RECOMPOSER_CLASS)
		renderingScopeClass?.let { cls ->
			checkPresent("SingleComposeSceneRenderingScope.scheduleFrame", findField(cls, "scheduleFrame"))
		} ?: missing.add(RENDERING_SCOPE_CLASS)
		findClass("androidx.compose.runtime.BroadcastFrameClock")?.let { cls ->
			checkPresent("BroadcastFrameClock.getHasAwaiters", findDeclaredMethod(cls, "getHasAwaiters"))
		} ?: missing.add("androidx.compose.runtime.BroadcastFrameClock")
		return missing
	}
}
