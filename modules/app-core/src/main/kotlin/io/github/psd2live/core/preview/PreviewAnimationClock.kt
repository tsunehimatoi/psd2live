/** Immutable preview animation clock and zero-allocation dense-array pose samplers for idle, blink, and tracking. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.rig.model.ParameterId
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.abs
import kotlin.math.sin
import io.github.psd2live.document.settings.MotionPresetSettings

/** Immutable animation clock; both process sampling and desktop pumps advance this same state. */
data class PreviewAnimationClock(val elapsed: Double = 0.0, val followX: Float = 0f, val followY: Float = 0f,
                                         val bodyX: Float = 0f, val bodyY: Float = 0f) {
    fun advance(dt: Float, animate: Boolean, config: PipelineConfig, pointer: Pair<Float, Float>?): PreviewAnimationClock {
        val elapsed = elapsed + if (animate) dt else 0f
        val idle = animate && config.motionBasic && config.motionIdle && config.rigEdits.motionPresets["Idle"]?.let { !it.deleted && !it.disabled } != false
        val x = pointer?.first ?: if (idle) (sin(elapsed * 0.47) * 0.12).toFloat() else 0f
        val y = pointer?.second?.let { -it } ?: if (idle) (sin(elapsed * 0.31 + 1.1) * 0.08).toFloat() else 0f
        val response = (dt * 7.5f).coerceAtMost(1f)
        var fx = followX + (x - followX) * response; var fy = followY + (y - followY) * response
        var bx = bodyX + (fx - bodyX) * (dt * 2.6f).coerceAtMost(1f)
        var by = bodyY + (fy - bodyY) * (dt * 2.6f).coerceAtMost(1f)
        if (pointer == null) {
            if (abs(fx - x) < 0.001f) fx = x
            if (abs(fy - y) < 0.001f) fy = y
            if (abs(bx - fx) < 0.001f) bx = fx
            if (abs(by - fy) < 0.001f) by = fy
        }
        return PreviewAnimationClock(elapsed, fx, fy, bx, by)
    }

    /** Exact cascaded exponential response: fast head, softer body, independent of frame subdivision. */
    fun advanceTracking(dt: Float, pointer: Pair<Float, Float>?): PreviewAnimationClock {
        if (dt == 0f) return this
        val headRate = 18.0
        val bodyRate = 10.0
        val headDecay = exp(-headRate * dt)
        val bodyDecay = exp(-bodyRate * dt)
        fun head(value: Float, target: Float) = (target + (value - target) * headDecay).toFloat()
        fun body(value: Float, previousHead: Float, target: Float) =
            (target + (value - target) * bodyDecay +
                bodyRate * (previousHead - target) * (bodyDecay - headDecay) / (headRate - bodyRate)).toFloat()
        val x = pointer?.first ?: 0f
        val y = pointer?.second?.let { -it } ?: 0f
        return copy(followX = head(followX, x), followY = head(followY, y),
            bodyX = body(bodyX, followX, x), bodyY = body(bodyY, followY, y))
    }

    /**
     * Zero-HashMap dense-array sampling for both modifier-stack and legacy models when [motion] and [locked] are empty.
     * Allocates only one `FloatArray(parameters.size)` wrapped in [io.github.psd2live.rig.model.ParameterFloatMap].
     */
    fun sampleArray(
        model: RigPreviewModel,
        basePoseValues: FloatArray,
        animate: Boolean,
        tracking: Boolean,
        pointerX: Float,
        pointerY: Float,
        smooth: PreviewAnimationClock?,
    ): io.github.psd2live.rig.model.ParameterFloatMap? {
        val config = model.config
        if (config.meshOnly) return null
        return if (config.rigEdits.modifierStack != null) {
            sampleModifierArray(model, animate, tracking, pointerX, pointerY, smooth)
        } else {
            sampleLegacyArray(model, basePoseValues, animate, tracking, pointerX, pointerY, smooth)
        }
    }

    /**
     * Zero-HashMap dense-array sampling for non-modifier (legacy or modifiers-cleared) models when `motion` and
     * `locked` are empty. Preserves untouched parameter values from [basePoseValues] and produces bit-exact results
     * matching [sample] followed by [applyPointerPreviewPoseInPlace].
     */
    fun sampleLegacyArray(
        model: RigPreviewModel,
        basePoseValues: FloatArray,
        animate: Boolean,
        tracking: Boolean,
        pointerX: Float,
        pointerY: Float,
        smooth: PreviewAnimationClock?,
    ): io.github.psd2live.rig.model.ParameterFloatMap? {
        val config = model.config
        if (config.meshOnly || config.rigEdits.modifierStack != null) return null
        val parameters = model.rig.puppet.parameters
        if (basePoseValues.size != parameters.size) return null
        val cached = LegacySampleCache.forModel(model)
        val values = basePoseValues.copyOf()
        val hasIdle = animate && cached.idleEnabledConfig
        if (cached.idxAngleX >= 0) values[cached.idxAngleX] = 0f
        if (cached.idxAngleY >= 0) values[cached.idxAngleY] = 0f
        if (cached.idxAngleZ >= 0) values[cached.idxAngleZ] = 0f
        if (cached.idxBodyX >= 0) values[cached.idxBodyX] = 0f
        if (cached.idxBodyY >= 0) values[cached.idxBodyY] = 0f
        if (cached.idxBodyZ >= 0) values[cached.idxBodyZ] = 0f
        if (cached.idxBreath >= 0) values[cached.idxBreath] = 0f
        if (cached.idxEyeLOpen >= 0) values[cached.idxEyeLOpen] = 1f
        if (cached.idxEyeROpen >= 0) values[cached.idxEyeROpen] = 1f
        if (hasIdle) {
            val overrideClip = cached.idleOverrideClip
            if (overrideClip != null) {
                MotionClips.sampleIntoArray(overrideClip, elapsed, true, cached.idleOverrideSlots, values)
            } else {
                val tracks = cached.idleTracks
                val slots = cached.idleTrackSlots
                for (i in tracks.indices) {
                    val slot = slots[i]
                    if (slot >= 0) values[slot] = SkeletonMotions.sample(tracks[i], elapsed, loop = true)
                }
            }
        }
        val blinking = animate && cached.blinkEnabledConfig
        val blink = if (cached.settings.natural) {
            if (blinking) MotionClips.sample(
                MotionGenerator.naturalBlinkTracks[0],
                (elapsed % SkeletonMotions.IDLE_DURATION.toDouble()).toFloat(),
            ) else 1f
        } else {
            val phase = elapsed % 4.6
            if (blinking && phase in 4.18..4.46) {
                (1.0 - sin((phase - 4.18) / 0.28 * PI)).toFloat().coerceIn(0f, 1f)
            } else 1f
        }
        val follow = hasIdle
        if (cached.idxAngleX >= 0 && follow) values[cached.idxAngleX] = followX * 38f + values[cached.idxAngleX]
        if (cached.idxAngleY >= 0 && follow) values[cached.idxAngleY] = -followY * 24f + values[cached.idxAngleY]
        if (cached.idxBodyX >= 0) values[cached.idxBodyX] = ((if (follow) bodyX * 8f else 0f) + values[cached.idxBodyX]).coerceIn(-10f, 10f)
        if (cached.idxBodyY >= 0) values[cached.idxBodyY] = ((if (follow) -bodyY * 8f else 0f) + values[cached.idxBodyY]).coerceIn(-10f, 10f)
        if (cached.idxEyeBallX >= 0) values[cached.idxEyeBallX] = if (follow) followX.coerceIn(-1f, 1f) else 0f
        if (cached.idxEyeBallY >= 0) values[cached.idxEyeBallY] = if (follow) (-followY).coerceIn(-1f, 1f) else 0f
        if (cached.idxEyeLOpen >= 0) values[cached.idxEyeLOpen] = minOf(blink, 1f, values[cached.idxEyeLOpen])
        if (cached.idxEyeROpen >= 0) values[cached.idxEyeROpen] = minOf(blink, 1f, values[cached.idxEyeROpen])
        if (cached.idxMouthForm >= 0) values[cached.idxMouthForm] = if (hasIdle) sin(elapsed * 0.41).toFloat() * 0.18f else 0f
        if (cached.idxMouthOpen >= 0) {
            val mouthPhase = elapsed % 5.8
            values[cached.idxMouthOpen] = if (hasIdle && mouthPhase in 1.25..2.45) {
                sin((mouthPhase - 1.25) / 1.2 * PI).toFloat().coerceAtLeast(0f)
            } else 0f
        }
        applyPointerPreviewPoseArray(
            values = values,
            x = pointerX,
            y = pointerY,
            parameters = parameters,
            indexByRaw = cached.indexByRaw,
            tracking = tracking,
            locked = emptySet(),
            smooth = smooth,
        )
        return io.github.psd2live.rig.model.ParameterFloatMap(cached.paramKeys, values, cached.indexByRaw)
    }

    /**
     * Zero-HashMap dense-array sampling for modifier-stack models when [motion] and [locked] are empty.
     * Allocates only one `FloatArray(parameters.size)` wrapped in [io.github.psd2live.rig.model.ParameterFloatMap].
     */
    fun sampleModifierArray(
        model: RigPreviewModel,
        animate: Boolean,
        tracking: Boolean,
        pointerX: Float,
        pointerY: Float,
        smooth: PreviewAnimationClock?,
    ): io.github.psd2live.rig.model.ParameterFloatMap? {
        val config = model.config
        if (config.meshOnly || config.rigEdits.modifierStack == null) return null
        val cached = ModifierSampleCache.forModel(model)
        val parameters = model.rig.puppet.parameters
        val values = cached.defaultValues.copyOf()
        if (animate) {
            val idleClips = cached.idleClips
            val idleSlots = cached.idleCurveSlots
            for (i in idleClips.indices) {
                MotionClips.sampleIntoArray(idleClips[i], elapsed, true, idleSlots[i], values)
            }
        }
        applyPointerPreviewPoseArray(
            values = values,
            x = pointerX,
            y = pointerY,
            parameters = parameters,
            indexByRaw = cached.indexByRaw,
            tracking = tracking,
            locked = emptySet(),
            smooth = smooth,
        )
        return io.github.psd2live.rig.model.ParameterFloatMap(cached.paramKeys, values, cached.indexByRaw)
    }

    /**
     * Zero-extra-map sampling for modifier-stack models directly into [out] (respecting [locked] parameters).
     * Returns true if handled directly into [out], false when caller should fall back to [sample].
     */
    fun sampleModifierInto(
        model: RigPreviewModel,
        animate: Boolean,
        tracking: Boolean,
        motion: Map<ParameterId, Float>,
        locked: Set<ParameterId>,
        out: MutableMap<ParameterId, Float>,
    ): Boolean {
        val config = model.config
        if (config.meshOnly || config.rigEdits.modifierStack == null) return false
        val parameters = model.rig.puppet.parameters
        val cached = ModifierSampleCache.forModel(model)
        if (locked.isEmpty()) {
            for (i in parameters.indices) {
                val p = parameters[i]
                out[p.id] = p.default
            }
            if (animate) {
                val idleClips = cached.idleClips
                for (i in idleClips.indices) {
                    MotionClips.sampleInto(idleClips[i], elapsed, true, out)
                }
            }
            if (motion.isNotEmpty()) out.putAll(motion)
        } else {
            val tmp = HashMap<ParameterId, Float>(parameters.size * 2)
            for (i in parameters.indices) {
                val p = parameters[i]
                if (p.id !in locked) tmp[p.id] = p.default
            }
            if (animate) {
                val idleClips = cached.idleClips
                for (i in idleClips.indices) {
                    MotionClips.sampleInto(idleClips[i], elapsed, true, tmp)
                }
            }
            if (motion.isNotEmpty()) tmp.putAll(motion)
            for ((k, v) in tmp) if (k !in locked) out[k] = v
        }
        applyPointerPreviewPoseInPlace(out, followX, followY, parameters, cached.paramById, tracking, locked)
        return true
    }

    fun sample(model: RigPreviewModel, animate: Boolean, tracking: Boolean, motion: Map<ParameterId, Float>): Map<ParameterId, Float> {
        val config = model.config
        val parameters = model.rig.puppet.parameters
        if (config.meshOnly) {
            val out = HashMap<ParameterId, Float>(parameters.size * 2)
            for (i in parameters.indices) {
                val p = parameters[i]
                out[p.id] = p.default
            }
            return out
        }
        if (config.rigEdits.modifierStack != null) {
            val cached = ModifierSampleCache.forModel(model)
            val pose = HashMap<ParameterId, Float>(parameters.size * 2)
            for (i in parameters.indices) {
                val p = parameters[i]
                pose[p.id] = p.default
            }
            if (animate) {
                val idleClips = cached.idleClips
                for (i in idleClips.indices) {
                    MotionClips.sampleInto(idleClips[i], elapsed, true, pose)
                }
            }
            if (motion.isNotEmpty()) pose.putAll(motion)
            applyPointerPreviewPoseInPlace(pose, followX, followY, parameters, cached.paramById, tracking, emptySet())
            return pose
        }
        val settings = MotionPresetSettings.of(config, "Idle")
        val hasIdle = animate && config.motionBasic && config.motionIdle && !settings.deleted && !settings.disabled
        val idle = when {
            !hasIdle || settings.deleted -> emptyMap()
            MotionClips.overrideOf(config.rigEdits.motionClips, "Idle") != null -> MotionClips.sampleAll(MotionClips.overrideOf(config.rigEdits.motionClips, "Idle")!!, elapsed, true)
            else -> SkeletonMotions.liveIdle(config.rigEdits.skeleton, elapsed, settings)
        }
        // Played the natural way, a clip layers over the idle rather than stopping it: where both move a parameter the
        // idle keeps a third of its own motion about the default, so the figure never freezes into the clip.
        val defaults = if (settings.natural) model.rig.puppet.parameters.associate { it.id to it.default } else emptyMap()
        fun value(id: ParameterId): Float {
            val played = motion[id] ?: return idle[id] ?: 0f
            val kept = idle[id]?.takeIf { settings.natural }?.let { (it - (defaults[id] ?: 0f)) * 0.35f } ?: 0f
            return played + kept
        }
        val phase = elapsed % 4.6
        val blinking = animate && config.motionBasic && config.motionBlink && config.rigEdits.motionPresets["Blink"]?.let { !it.deleted && !it.disabled } != false
        val blink = if (settings.natural) (if (blinking) MotionClips.sample(MotionGenerator.naturalBlinkTracks[0], (elapsed % SkeletonMotions.IDLE_DURATION.toDouble()).toFloat()) else 1f)
            else if (blinking && phase in 4.18..4.46) (1.0 - sin((phase - 4.18) / 0.28 * PI)).toFloat().coerceIn(0f, 1f) else 1f
        val mouthPhase = elapsed % 5.8
        val follow = hasIdle || tracking
        val base = mapOf(
            StandardParameters.ANGLE_X to ((if (follow) followX * 38f else 0f) + value(StandardParameters.ANGLE_X)),
            StandardParameters.ANGLE_Y to ((if (follow) -followY * 24f else 0f) + value(StandardParameters.ANGLE_Y)),
            StandardParameters.ANGLE_Z to value(StandardParameters.ANGLE_Z),
            StandardParameters.BODY_X to ((if (follow) bodyX * 8f else 0f) + value(StandardParameters.BODY_X)).coerceIn(-10f, 10f),
            StandardParameters.BODY_Y to ((if (follow) -bodyY * 8f else 0f) + value(StandardParameters.BODY_Y)).coerceIn(-10f, 10f),
            StandardParameters.BODY_Z to value(StandardParameters.BODY_Z),
            StandardParameters.EYE_BALL_X to if (follow) followX.coerceIn(-1f, 1f) else 0f,
            StandardParameters.EYE_BALL_Y to if (follow) (-followY).coerceIn(-1f, 1f) else 0f,
            StandardParameters.EYE_L_OPEN to minOf(blink, motion[StandardParameters.EYE_L_OPEN] ?: 1f, idle[StandardParameters.EYE_L_OPEN] ?: 1f),
            StandardParameters.EYE_R_OPEN to minOf(blink, motion[StandardParameters.EYE_R_OPEN] ?: 1f, idle[StandardParameters.EYE_R_OPEN] ?: 1f),
            StandardParameters.MOUTH_FORM to if (hasIdle) sin(elapsed * 0.41).toFloat() * 0.18f else 0f,
            StandardParameters.MOUTH_OPEN to if (hasIdle && mouthPhase in 1.25..2.45) sin((mouthPhase - 1.25) / 1.2 * PI).toFloat().coerceAtLeast(0f) else 0f,
            StandardParameters.BREATH to value(StandardParameters.BREATH))
        val ids = model.rig.puppet.parameters.mapTo(hashSetOf()) { it.id }
        return boundedPreviewPose((base + idle.filterKeys { it !in base } + motion.filterKeys { it !in base }).filterKeys { it in ids }, model.rig.puppet.parameters)
    }

    private class ModifierSampleEntry(
        val model: RigPreviewModel,
        val idleClips: Array<io.github.psd2live.algorithms.motion.MotionClip>,
        val idleCurveSlots: Array<IntArray>,
        val paramById: Map<ParameterId, io.github.psd2live.rig.model.Parameter>,
        val paramKeys: Array<ParameterId>,
        val indexByRaw: Map<String, Int>,
        val defaultValues: FloatArray,
    )

    private object ModifierSampleCache {
        @Volatile private var cached: ModifierSampleEntry? = null

        fun forModel(model: RigPreviewModel): ModifierSampleEntry {
            val current = cached
            if (current != null && current.model === model) return current
            val active = model.rig.modifierOutput?.clips.orEmpty().mapTo(HashSet()) { it.id }
            val idle = MotionCatalog.entries(model.config.rigEdits)
                .filter { it.enabled && it.id in active && (it.exportGroup ?: it.name).let { g -> g == "Idle" || g == "Blink" } }
                .toTypedArray()
            val params = model.rig.puppet.parameters
            val byId = HashMap<ParameterId, io.github.psd2live.rig.model.Parameter>(params.size * 2)
            val indexByRaw = HashMap<String, Int>(params.size * 2)
            val keys = Array(params.size) { params[it].id }
            val defaults = FloatArray(params.size) { params[it].default }
            for (i in params.indices) {
                val p = params[i]
                byId[p.id] = p
                indexByRaw[p.id.raw] = i
            }
            val curveSlots = Array(idle.size) { ci ->
                val curves = idle[ci].curves
                IntArray(curves.size) { k -> indexByRaw[curves[k].parameterId] ?: -1 }
            }
            return ModifierSampleEntry(model, idle, curveSlots, byId, keys, indexByRaw, defaults).also { cached = it }
        }
    }

    private class LegacySampleEntry(
        val model: RigPreviewModel,
        val settings: MotionPresetSettings,
        val idleEnabledConfig: Boolean,
        val blinkEnabledConfig: Boolean,
        val idleOverrideClip: io.github.psd2live.algorithms.motion.MotionClip?,
        val idleOverrideSlots: IntArray,
        val idleTracks: Array<MotionTrack>,
        val idleTrackSlots: IntArray,
        val paramKeys: Array<ParameterId>,
        val indexByRaw: Map<String, Int>,
        val idxAngleX: Int,
        val idxAngleY: Int,
        val idxAngleZ: Int,
        val idxBodyX: Int,
        val idxBodyY: Int,
        val idxBodyZ: Int,
        val idxEyeBallX: Int,
        val idxEyeBallY: Int,
        val idxEyeLOpen: Int,
        val idxEyeROpen: Int,
        val idxMouthForm: Int,
        val idxMouthOpen: Int,
        val idxBreath: Int,
    )

    private object LegacySampleCache {
        @Volatile private var cached: LegacySampleEntry? = null

        fun forModel(model: RigPreviewModel): LegacySampleEntry {
            val current = cached
            if (current != null && current.model === model) return current
            val config = model.config
            val params = model.rig.puppet.parameters
            val indexByRaw = HashMap<String, Int>(params.size * 2)
            val keys = Array(params.size) { params[it].id }
            for (i in params.indices) indexByRaw[params[i].id.raw] = i
            val settings = MotionPresetSettings.of(config, "Idle")
            val idleEnabledConfig = config.motionBasic && config.motionIdle && !settings.deleted && !settings.disabled
            val blinkEnabledConfig = config.motionBasic && config.motionBlink &&
                config.rigEdits.motionPresets["Blink"]?.let { !it.deleted && !it.disabled } != false
            val overrideClip = if (idleEnabledConfig) MotionClips.overrideOf(config.rigEdits.motionClips, "Idle") else null
            val overrideSlots = if (overrideClip != null) {
                val curves = overrideClip.curves
                IntArray(curves.size) { k -> indexByRaw[curves[k].parameterId] ?: -1 }
            } else IntArray(0)
            val tracks = if (idleEnabledConfig && overrideClip == null) {
                SkeletonMotions.liveIdleTracks(config.rigEdits.skeleton, settings).toTypedArray()
            } else emptyArray()
            val trackSlots = IntArray(tracks.size) { k -> indexByRaw[tracks[k].parameterId] ?: -1 }
            fun slot(id: ParameterId): Int = indexByRaw[id.raw] ?: -1
            return LegacySampleEntry(
                model = model,
                settings = settings,
                idleEnabledConfig = idleEnabledConfig,
                blinkEnabledConfig = blinkEnabledConfig,
                idleOverrideClip = overrideClip,
                idleOverrideSlots = overrideSlots,
                idleTracks = tracks,
                idleTrackSlots = trackSlots,
                paramKeys = keys,
                indexByRaw = indexByRaw,
                idxAngleX = slot(StandardParameters.ANGLE_X),
                idxAngleY = slot(StandardParameters.ANGLE_Y),
                idxAngleZ = slot(StandardParameters.ANGLE_Z),
                idxBodyX = slot(StandardParameters.BODY_X),
                idxBodyY = slot(StandardParameters.BODY_Y),
                idxBodyZ = slot(StandardParameters.BODY_Z),
                idxEyeBallX = slot(StandardParameters.EYE_BALL_X),
                idxEyeBallY = slot(StandardParameters.EYE_BALL_Y),
                idxEyeLOpen = slot(StandardParameters.EYE_L_OPEN),
                idxEyeROpen = slot(StandardParameters.EYE_R_OPEN),
                idxMouthForm = slot(StandardParameters.MOUTH_FORM),
                idxMouthOpen = slot(StandardParameters.MOUTH_OPEN),
                idxBreath = slot(StandardParameters.BREATH),
            ).also { cached = it }
        }
    }
}
