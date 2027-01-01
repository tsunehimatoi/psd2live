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
 * Centralized, version-validated access to Skiko and Compose Desktop internals.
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

	// --- SkiaLayer ---

	val skiaLayerRedrawerGetter: Method? by lazy {
		findDeclaredMethod(SkiaLayer::class.java, "getRedrawer\$skiko")
	}

	val skiaLayerBackedLayerGetter: Method? by lazy {
		findDeclaredMethod(SkiaLayer::class.java, "getBackedLayer\$skiko")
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

	fun redrawerOf(layer: SkiaLayer): Any? =
		runCatching { skiaLayerRedrawerGetter?.invoke(layer) }.getOrNull()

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

	// --- ContextHandler ---

	val contextHandlerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.context.ContextHandler")
	}

	val contextHandlerContextField: Field? by lazy {
		contextHandlerClass?.let { findField(it, "context") }
	}

	val contextHandlerSurfaceField: Field? by lazy {
		contextHandlerClass?.let { findField(it, "surface") }
	}

	val contextHandlerDrawContentField: Field? by lazy {
		contextHandlerClass?.let { findField(it, "drawContent") }
	}

	fun contextHandlerOf(redrawer: Any): Any? {
		val field = findField(redrawer.javaClass, "contextHandler") ?: return null
		return runCatching { field.get(redrawer) }.getOrNull()
	}

	/**
	 * Disposes Skiko's cached backbuffer `Surface` wrappers on [handler] (`Direct3DContextHandler`) and nulls out
	 * every slot of `surfaces` (plus `ContextHandler.surface` / `canvas`) so `Direct3DContextHandler.isSurfacesNull()`
	 * triggers a clean `changeSize` + `makeSurface` rebuild on the next frame without double-closing any `Surface`.
	 */
	fun disposeContextHandlerCanvas(handler: Any): Boolean = runCatching {
		val surfacesField = findField(handler.javaClass, "surfaces") ?: return@runCatching false
		@Suppress("UNCHECKED_CAST")
		val surfaces = surfacesField.get(handler) as? Array<Any?> ?: return@runCatching false
		contextHandlerSurfaceField?.set(handler, null)
		contextHandlerClass?.let { findField(it, "canvas") }?.set(handler, null)
		for (i in surfaces.indices) {
			val s = surfaces[i] as? AutoCloseable
			surfaces[i] = null
			s.closeQuietly()
		}
		contextHandlerClass?.let { findField(it, "renderTarget") }?.let { rtField ->
			val rt = rtField.get(handler) as? AutoCloseable
			rtField.set(handler, null)
			rt.closeQuietly()
		}
		true
	}.getOrDefault(false)

	// --- Metal & Direct3D 12 native redrawer helpers ---

	val metalRedrawerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.redrawer.MetalRedrawer")
	}

	val metalRedrawerDrawLockField: Field? by lazy {
		metalRedrawerClass?.let { findField(it, "drawLock") }
	}

	/** Extracts Skiko's `MetalRedrawer.drawLock` monitor object, or null for synthetic test doubles. */
	fun metalDrawLockOf(redrawer: Any): Any? {
		val field = metalRedrawerDrawLockField
		if (field != null && field.declaringClass.isInstance(redrawer)) {
			return runCatching { field.get(redrawer) }.getOrNull()
		}
		return null
	}

	val metalContextHandlerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.context.MetalContextHandler")
	}

	val metalContextHandlerDeviceField: Field? by lazy {
		metalContextHandlerClass?.let { findField(it, "device") }
	}

	/** Extracts Skiko's `MetalDevice*` ObjC object pointer from [handler] or [redrawer], or 0L if not initialized. */
	fun metalDeviceObjOf(redrawer: Any, handler: Any): Long {
		val handlerField = metalContextHandlerDeviceField
		if (handlerField != null && handlerField.declaringClass.isInstance(handler)) {
			val ptr = runCatching { handlerField.getLong(handler) }.getOrDefault(0L)
			if (ptr != 0L) return ptr
		}
		val rawField = findField(redrawer.javaClass, "_device") ?: return 0L
		val value = runCatching { rawField.get(redrawer) }.getOrNull() ?: return 0L
		if (value is Number) return value.toLong()
		val ptrField = findField(value.javaClass, "ptr") ?: return 0L
		return runCatching { ptrField.getLong(value) }.getOrDefault(0L)
	}

	val direct3DRedrawerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.redrawer.Direct3DRedrawer")
	}

	val direct3DRedrawerDeviceField: Field? by lazy {
		direct3DRedrawerClass?.let { findField(it, "device") }
	}

	val direct3DRedrawerDrawLockField: Field? by lazy {
		direct3DRedrawerClass?.let { findField(it, "drawLock") }
	}

	val direct3DRedrawerAdapterNameGetter: Method? by lazy {
		direct3DRedrawerClass?.let { findDeclaredMethod(it, "getAdapterName") }
	}

	val direct3DContextHandlerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.context.Direct3DContextHandler")
	}

	/** Extracts Skiko's `Direct3DRedrawer.drawLock` monitor object, or null for synthetic test doubles. */
	fun direct3DDrawLockOf(redrawer: Any): Any? {
		val field = direct3DRedrawerDrawLockField
		if (field != null && field.declaringClass.isInstance(redrawer)) {
			return runCatching { field.get(redrawer) }.getOrNull()
		}
		return null
	}

	/** Extracts Skiko's native `DirectXDevice*` pointer from [redrawer], or 0L before swapchain/device creation. */
	fun direct3DDevicePtrOf(redrawer: Any): Long {
		val field = direct3DRedrawerDeviceField
		if (field != null && field.declaringClass.isInstance(redrawer)) {
			return runCatching { field.getLong(redrawer) }.getOrDefault(0L)
		}
		val fallback = findField(redrawer.javaClass, "device") ?: return 0L
		return runCatching { fallback.getLong(redrawer) }.getOrDefault(0L)
	}

	fun direct3DAdapterNameOf(redrawer: Any): String? {
		val getter = direct3DRedrawerAdapterNameGetter
		if (getter != null && getter.declaringClass.isInstance(redrawer)) {
			return runCatching { getter.invoke(redrawer) as? String }.getOrNull()
		}
		return null
	}

	// --- Linux GLX redrawer helpers ---

	val linuxDrawingSurfaceClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.LinuxDrawingSurface")
	}

	val hardwareLayerClass: Class<*>? by lazy {
		findClass("org.jetbrains.skiko.HardwareLayer")
	}

	val redrawerIsDisposedMethod: Method? by lazy {
		findClass("org.jetbrains.skiko.redrawer.AWTRedrawer")?.let { findDeclaredMethod(it, "isDisposed") }
	}

	val redrawerIsDisposedField: Field? by lazy {
		if (redrawerIsDisposedMethod != null) return@lazy null
		findClass("org.jetbrains.skiko.redrawer.AWTRedrawer")?.let { findField(it, "isDisposed") }
	}

	/**
	 * True when Skiko's [redrawer] has already been disposed (`wglDeleteContext` / `disposeDevice` / `DirectContext.close` already ran).
	 * Returns false if [redrawer] is alive or is not an `AWTRedrawer` (e.g., synthetic test double).
	 */
	fun isRedrawerDisposed(redrawer: Any): Boolean {
		val method = redrawerIsDisposedMethod
		if (method != null && method.declaringClass.isInstance(redrawer)) {
			return runCatching { method.invoke(redrawer) as? Boolean ?: false }.getOrDefault(false)
		}
		val field = redrawerIsDisposedField
		if (field != null && field.declaringClass.isInstance(redrawer)) {
			return runCatching { field.getBoolean(redrawer) }.getOrDefault(false)
		}
		return false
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
		val owner = findClass("org.jetbrains.skiko.redrawer.LinuxOpenGLRedrawerKt") ?: return@lazy null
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
		checkPresent("SkiaLayer.getRedrawer\$skiko", skiaLayerRedrawerGetter)
		checkPresent("SkiaLayer.getBackedLayer\$skiko", skiaLayerBackedLayerGetter)
		checkPresent("SkiaLayer.getContentHandle", skiaLayerContentHandleGetter)
		checkPresent("SkiaLayer.picture", skiaLayerPictureField)
		checkPresent("SkiaLayer.pictureLock", skiaLayerPictureLockField)
		checkPresent("PictureHolder.getInstance", pictureHolderInstanceGetter)
		checkPresent("ContextHandler", contextHandlerClass)
		checkPresent("ContextHandler.context", contextHandlerContextField)
		checkPresent("ContextHandler.surface", contextHandlerSurfaceField)
		checkPresent("ContextHandler.drawContent", contextHandlerDrawContentField)
		// Redrawer classes (OpenGL, Metal, Direct3D 12)
		findClass("org.jetbrains.skiko.redrawer.WindowsOpenGLRedrawer")?.let { cls ->
			checkPresent("WindowsOpenGLRedrawer.context", findField(cls, "context"))
			checkPresent("WindowsOpenGLRedrawer.device", findField(cls, "device"))
			checkPresent("WindowsOpenGLRedrawer.contextHandler", findField(cls, "contextHandler"))
		} ?: missing.add("WindowsOpenGLRedrawer")
		findClass("org.jetbrains.skiko.redrawer.LinuxOpenGLRedrawer")?.let { cls ->
			checkPresent("LinuxOpenGLRedrawer.context", findField(cls, "context"))
			checkPresent("LinuxOpenGLRedrawer.contextHandler", findField(cls, "contextHandler"))
		} ?: missing.add("LinuxOpenGLRedrawer")
		metalRedrawerClass?.let { cls ->
			checkPresent("MetalRedrawer.contextHandler", findField(cls, "contextHandler"))
			checkPresent("MetalRedrawer._device", findField(cls, "_device"))
			checkPresent("MetalRedrawer.drawLock", metalRedrawerDrawLockField)
		} ?: missing.add("MetalRedrawer")
		checkPresent("MetalContextHandler.device", metalContextHandlerDeviceField)
		direct3DRedrawerClass?.let { cls ->
			checkPresent("Direct3DRedrawer.device", direct3DRedrawerDeviceField)
			checkPresent("Direct3DRedrawer.drawLock", direct3DRedrawerDrawLockField)
			checkPresent("Direct3DRedrawer.contextHandler", findField(cls, "contextHandler"))
			checkPresent("Direct3DRedrawer.getAdapterName", direct3DRedrawerAdapterNameGetter)
		} ?: missing.add("Direct3DRedrawer")
		direct3DContextHandlerClass?.let { cls ->
			checkPresent("Direct3DContextHandler.surfaces", findField(cls, "surfaces"))
		} ?: missing.add("Direct3DContextHandler")
		checkPresent("LinuxDrawingSurface", linuxDrawingSurfaceClass)
		checkPresent("HardwareLayer", hardwareLayerClass)
		checkPresent("AWTRedrawer.isDisposed", redrawerIsDisposedMethod ?: redrawerIsDisposedField)
		checkPresent("AWTLinuxDrawingSurfaceKt.lockLinuxDrawingSurface", linuxLockDrawingSurface)
		checkPresent("AWTLinuxDrawingSurfaceKt.unlockLinuxDrawingSurface", linuxUnlockDrawingSurface)
		checkPresent("LinuxOpenGLRedrawerKt.makeCurrent", glxMakeCurrent)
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
