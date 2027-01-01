/** Per-workspace preview physics clock wrapping PhysicsEngine with zero-boxing array fast paths. */
package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.abs

/** One process-owned preview clock, shared by desktop frames and explicit agent steps. */
class WorkspacePreviewPhysics {
    private var lastModel: RigPreviewModel? = null
    private var key: List<Any?>? = null
    private var engine: PhysicsEngine? = null
    private var playing: Boolean? = null
    private var released = emptyMap<String, Float>()
    private var stillFor = 0f
    private var touchedParamIds: Array<ParameterId> = emptyArray()
    private var touchedDefaults = FloatArray(0)
    private var touchedMins = FloatArray(0)
    private var touchedMaxs = FloatArray(0)
    private var touchedHasRange = BooleanArray(0)
    private var inputArr = FloatArray(0)
    private var outArr = FloatArray(0)
    private var outWritten = BooleanArray(0)
    private var lastArr = FloatArray(0)
    private var lastValid = BooleanArray(0)
    private var activeOutSlots = IntArray(0)
    private var activeOutKeys: Array<ParameterId> = emptyArray()
    private var activeOutIndex: Map<String, Int> = emptyMap()
    private var cachedInputKeyArray: Array<ParameterId>? = null
    private var touchedInputSlots = IntArray(0)
    private var cachedDefaultKeyArray: Array<ParameterId>? = null
    private var touchedDefaultSlots = IntArray(0)
    private val paramIdCache = HashMap<String, ParameterId>(64)
    private var cachedOutMap: Map<ParameterId, Float> = emptyMap()
    var settled: Boolean = true
        private set

    fun reset() {
        engine?.reset()
        playing = null
        lastValid.fill(false)
        cachedOutMap = emptyMap()
        stillFor = 0f
        settled = true
    }

    private fun cachedParamId(raw: String): ParameterId =
        paramIdCache[raw] ?: ParameterId(raw).also { paramIdCache[raw] = it }

    private fun syncTouchedArrays(eng: PhysicsEngine, parameters: List<io.github.psd2live.rig.model.Parameter>) {
        val names = eng.touchedParameterNames
        val n = names.size
        val byRaw = HashMap<String, io.github.psd2live.rig.model.Parameter>(parameters.size * 2)
        for (i in parameters.indices) byRaw[parameters[i].id.raw] = parameters[i]
        touchedParamIds = Array(n) { cachedParamId(names[it]) }
        touchedDefaults = FloatArray(n) { eng.defaultValueAt(it) }
        touchedMins = FloatArray(n)
        touchedMaxs = FloatArray(n)
        touchedHasRange = BooleanArray(n)
        for (i in 0 until n) {
            val def = byRaw[names[i]]
            if (def != null) {
                touchedMins[i] = def.min
                touchedMaxs[i] = def.max
                touchedHasRange[i] = true
            }
        }
        inputArr = FloatArray(n)
        outArr = FloatArray(n)
        outWritten = BooleanArray(n)
        lastArr = FloatArray(n)
        lastValid = BooleanArray(n)
        activeOutSlots = IntArray(0)
        activeOutKeys = emptyArray()
        activeOutIndex = emptyMap()
        cachedInputKeyArray = null
        touchedInputSlots = IntArray(0)
        cachedDefaultKeyArray = null
        touchedDefaultSlots = IntArray(0)
        cachedOutMap = emptyMap()
    }

    fun step(model: RigPreviewModel, inputs: Map<ParameterId, Float>, locked: Set<ParameterId>, dt: Float,
             isPlaying: Boolean, poseDefaults: Map<ParameterId, Float> = emptyMap(),
             paramDefs: Map<ParameterId, io.github.psd2live.rig.model.Parameter> = emptyMap()): Map<ParameterId, Float> {
        require(dt.isFinite() && dt in 0f..1f) { "Physics delta must lie within 0..1 seconds" }
        if (model !== lastModel || engine == null) {
            val config = model.config
            val groups = PhysicsCatalog.active(model)
            val parameters = model.rig.puppet.parameters
            for (i in parameters.indices) {
                val p = parameters[i]
                paramIdCache[p.id.raw] = p.id
            }
            val nextKey = listOf(groups, parameters, config.rigEdits.physicsFps)
            if (nextKey != key) {
                val before = engine?.strands.orEmpty().flatMap { it.setting.outputParameters }.toSet()
                key = nextKey
                val nextEng = PhysicsEngine(groups, PhysicsEngine.ranges(RigIrMapper.parametersToIr(parameters)), config.rigEdits.physicsFps.toFloat()).also { it.carryOver(engine) }
                engine = nextEng
                syncTouchedArrays(nextEng, parameters)
                val now = groups.flatMap { it.outputParameters }.toSet()
                released = parameters.filter { it.id.raw in before - now }.associate { it.id.raw to it.default }
            }
            lastModel = model
        }
        val eng = engine!!
        if (playing != isPlaying) { eng.reset(); playing = isPlaying; stillFor = 0f; lastValid.fill(false) }
        val ids = touchedParamIds
        val n = ids.size
        val fastInputs = inputs as? io.github.psd2live.rig.model.ParameterFloatMap
        val fastPoseDefaults = poseDefaults as? io.github.psd2live.rig.model.ParameterFloatMap
        val inSlots = if (fastInputs != null) {
            if (cachedInputKeyArray !== fastInputs.keyArray || touchedInputSlots.size != n) {
                cachedInputKeyArray = fastInputs.keyArray
                touchedInputSlots = IntArray(n) { fastInputs.indexOfRaw(ids[it].raw) }
            }
            touchedInputSlots
        } else null
        val defSlots = if (fastPoseDefaults != null) {
            if (cachedDefaultKeyArray !== fastPoseDefaults.keyArray || touchedDefaultSlots.size != n) {
                cachedDefaultKeyArray = fastPoseDefaults.keyArray
                touchedDefaultSlots = IntArray(n) { fastPoseDefaults.indexOfRaw(ids[it].raw) }
            }
            touchedDefaultSlots
        } else null
        val fastInVals = fastInputs?.valuesArray
        val fastDefVals = fastPoseDefaults?.valuesArray
        for (i in 0 until n) {
            val raw = if (inSlots != null && fastInVals != null) {
                val slot = inSlots[i]
                if (slot >= 0) fastInVals[slot] else Float.NaN
            } else {
                inputs[ids[i]] ?: Float.NaN
            }
            val v = if (raw.isFinite()) {
                if (touchedHasRange[i]) raw.coerceIn(touchedMins[i], touchedMaxs[i])
                else {
                    val def = paramDefs[ids[i]]
                    if (def != null) raw.coerceIn(def.min, def.max) else raw
                }
            } else {
                val fallback = if (defSlots != null && fastDefVals != null) {
                    val slot = defSlots[i]
                    if (slot >= 0) fastDefVals[slot] else Float.NaN
                } else {
                    poseDefaults[ids[i]] ?: Float.NaN
                }
                if (fallback.isFinite()) fallback else touchedDefaults[i]
            }
            inputArr[i] = v
        }
        eng.stepIntoArray(inputArr, dt, outArr, outWritten)
        var writtenCount = 0
        var moved = false
        var exactSame = released.isEmpty() && cachedOutMap.isNotEmpty()
        val hasLocked = locked.isNotEmpty()
        for (i in 0 until n) {
            if (!outWritten[i]) {
                if (lastValid[i]) {
                    lastValid[i] = false
                    exactSame = false
                }
                continue
            }
            if (hasLocked && ids[i] in locked) {
                if (lastValid[i]) {
                    lastValid[i] = false
                    exactSame = false
                }
                continue
            }
            writtenCount++
            val v = outArr[i]
            if (!lastValid[i] || abs(v - lastArr[i]) > 1e-4f) moved = true
            if (!lastValid[i] || v != lastArr[i]) exactSame = false
        }
        if (writtenCount == 0 && released.isEmpty()) {
            stillFor += dt
            settled = true
            lastValid.fill(false)
            cachedOutMap = emptyMap()
            return emptyMap()
        }
        stillFor = if (moved) 0f else stillFor + dt
        settled = writtenCount == 0 || (!isPlaying && stillFor >= 0.5f)
        if (exactSame && cachedOutMap.size == writtenCount) {
            return cachedOutMap
        }
        if (released.isEmpty()) {
            // Fast path: reuse pre-indexed keys/map and allocate only one dense FloatArray (zero HashMap$Node / Float boxing).
            var slotsMatch = activeOutSlots.size == writtenCount
            if (slotsMatch) {
                var k = 0
                for (i in 0 until n) {
                    if (outWritten[i] && (locked.isEmpty() || ids[i] !in locked)) {
                        if (activeOutSlots[k] != i) { slotsMatch = false; break }
                        k++
                    }
                }
                if (k != writtenCount) slotsMatch = false
            }
            if (!slotsMatch) {
                val slots = IntArray(writtenCount)
                val keys = Array(writtenCount) { ids[0] }
                val index = HashMap<String, Int>(writtenCount * 2)
                var k = 0
                for (i in 0 until n) {
                    if (outWritten[i] && (locked.isEmpty() || ids[i] !in locked)) {
                        val pid = ids[i]
                        slots[k] = i
                        keys[k] = pid
                        index[pid.raw] = k
                        k++
                    }
                }
                activeOutSlots = slots
                activeOutKeys = keys
                activeOutIndex = index
            }
            val slots = activeOutSlots
            val vals = FloatArray(slots.size)
            for (k in slots.indices) {
                val slot = slots[k]
                val v = outArr[slot]
                vals[k] = v
                lastArr[slot] = v
                lastValid[slot] = true
            }
            val outMap = io.github.psd2live.rig.model.ParameterFloatMap(activeOutKeys, vals, activeOutIndex)
            cachedOutMap = outMap
            return outMap
        }
        val result = HashMap<ParameterId, Float>((writtenCount + released.size) * 2)
        for ((rawId, v) in released) {
            val pid = cachedParamId(rawId)
            if (pid !in locked) result[pid] = v
        }
        released = emptyMap()
        for (i in 0 until n) {
            if (outWritten[i]) {
                val pid = ids[i]
                if (pid !in locked) {
                    val v = outArr[i]
                    result[pid] = v
                    lastArr[i] = v
                    lastValid[i] = true
                }
            }
        }
        cachedOutMap = result
        return result
    }
}
