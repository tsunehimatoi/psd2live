/** Runtime pool and isolation helpers for external-service modifier plugins and cached artifacts. */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

/**
 * Resolved heavy external artifact (AI weights, ONNX model, Python/CUDA runtime) located in
 * the global shared cache pool (`~/.psd2live/models/` or `~/.psd2live/runtimes/`).
 */
data class ResolvedExternalArtifact(
    val ref: ExternalArtifactRef,
    val path: Path,
    val poolName: String,
)

/** Raised when a required declarative [ExternalArtifactRef] is missing or fails SHA-256 verification. */
class MissingExternalArtifactException(
    val ref: ExternalArtifactRef,
    val expectedPath: Path,
    reason: String,
) : IllegalStateException(
    "Missing or invalid external artifact '${ref.artifactId}' (kind=${ref.kind}, sha256=${ref.sha256}) at $expectedPath: $reason",
)

/**
 * Raised when an isolated `external-service-v1` plugin process crashes, exits unexpectedly,
 * or hits a native/GPU OOM — contained cleanly so the host JVM never crashes.
 */
class ExternalServiceCrashException(
    val pluginId: String,
    val details: String,
    cause: Throwable? = null,
) : IllegalStateException("External service plugin '$pluginId' crashed (isolated from host): $details", cause)

/**
 * Resolves declarative [ExternalArtifactRef] entries against the global shared cache pools:
 * - `<rootDir>/models/` for AI models, weights, ONNX/checkpoint files
 * - `<rootDir>/runtimes/` for Python environments, CUDA/ROCm/ORT runtimes
 *
 * `rootDir` defaults to `~/.psd2live` and is injectable for deterministic tests.
 */
class ExternalArtifactPool(
    val rootDir: Path = defaultRootDir(),
) {
    val modelsDir: Path get() = rootDir.resolve("models")
    val runtimesDir: Path get() = rootDir.resolve("runtimes")

    companion object {
        private val runtimeKinds = setOf("runtime", "python", "venv", "conda", "cuda", "rocm", "ort-runtime")

        fun defaultRootDir(): Path = Path.of(System.getProperty("user.home"), ".psd2live")
    }

    fun poolNameFor(kind: String): String =
        if (kind.lowercase() in runtimeKinds) "runtimes" else "models"

    fun poolDirectoryFor(kind: String): Path =
        if (poolNameFor(kind) == "runtimes") runtimesDir else modelsDir

    fun resolve(ref: ExternalArtifactRef): ResolvedExternalArtifact {
        val poolName = poolNameFor(ref.kind)
        val poolDir = poolDirectoryFor(ref.kind)
        val safeRelative = ModifierPluginStore.inside(poolDir, ref.artifactId)
        val contentAddressed = ModifierPluginStore.inside(poolDir.resolve(ref.sha256), ref.artifactId)

        val candidate = when {
            Files.isRegularFile(contentAddressed) -> contentAddressed
            Files.isRegularFile(safeRelative) -> safeRelative
            else -> throw MissingExternalArtifactException(
                ref = ref,
                expectedPath = contentAddressed,
                reason = "file not found in shared $poolName pool (also checked $safeRelative)",
            )
        }

        if (ref.sizeBytes > 0L) {
            val actualSize = Files.size(candidate)
            if (actualSize != ref.sizeBytes) {
                throw MissingExternalArtifactException(
                    ref = ref,
                    expectedPath = candidate,
                    reason = "size mismatch (expected ${ref.sizeBytes} bytes, found $actualSize bytes)",
                )
            }
        }

        val actualSha = ModifierPluginStore.hash(candidate)
        if (!actualSha.equals(ref.sha256, ignoreCase = true)) {
            throw MissingExternalArtifactException(
                ref = ref,
                expectedPath = candidate,
                reason = "SHA-256 mismatch (expected ${ref.sha256}, found $actualSha)",
            )
        }

        return ResolvedExternalArtifact(ref, candidate.toAbsolutePath().normalize(), poolName)
    }

    fun resolveAll(refs: List<ExternalArtifactRef>): List<ResolvedExternalArtifact> =
        refs.map(::resolve)
}

/**
 * Isolated external-process / service runtime (`runtimeMode = "external-service-v1"`) for heavy
 * AI, Python, and GPU plugins.
 *
 * Key guarantees:
 * 1. **Declarative shared artifact resolution**: Resolves `manifest.externalArtifacts` against
 *    `~/.psd2live/models/` and `~/.psd2live/runtimes/` (with SHA-256 verification) and injects
 *    the resolved paths via `PSD2LIVE_EXTERNAL_ARTIFACTS`, `PSD2LIVE_MODELS_DIR`, and
 *    `PSD2LIVE_RUNTIMES_DIR`.
 * 2. **Process/crash containment**: Runs plugins in an isolated child process; native crashes,
 *    segfaults, Python tracebacks, or GPU OOMs never crash the host JVM and are surfaced as
 *    [ExternalServiceCrashException] (caught by `RigModifierEvaluator`'s failure isolation).
 */
class ExternalServicePluginRuntime(
    val artifactPool: ExternalArtifactPool = ExternalArtifactPool(),
) : ModifierPluginRuntimeBackend {
    override val runtimeMode: String = RUNTIME_MODE

    companion object {
        const val RUNTIME_MODE: String = ModifierPluginRuntimeModes.EXTERNAL_SERVICE_V1
        const val ENV_RUNTIME_MODE: String = "PSD2LIVE_RUNTIME_MODE"
        const val ENV_MODELS_DIR: String = "PSD2LIVE_MODELS_DIR"
        const val ENV_RUNTIMES_DIR: String = "PSD2LIVE_RUNTIMES_DIR"
        const val ENV_EXTERNAL_ARTIFACTS: String = "PSD2LIVE_EXTERNAL_ARTIFACTS"

        val shared: ExternalServicePluginRuntime by lazy { ExternalServicePluginRuntime() }

        fun isExternalService(manifest: ModifierPluginManifest): Boolean =
            manifest.runtimeMode == RUNTIME_MODE
    }

    override fun evaluate(
        entry: InstalledModifierPlugin,
        algorithm: ModifierPluginAlgorithm,
        rig: RigIR,
        instance: RigModifierInstance,
        checkpoint: () -> Unit,
        store: ModifierPluginStore,
        timeoutMillis: Long,
        context: ModifierAlgorithmContext,
        declaredParameters: List<Parameter>,
        resolveRasters: ModifierRasterResolver,
        session: ModifierPluginWorkers.Session?,
        executionGeneration: Long,
    ): RigIR {
        require(isExternalService(entry.manifest)) {
            "Plugin ${entry.reference.id}@${entry.reference.version} does not declare runtimeMode=$RUNTIME_MODE"
        }
        store.requireAvailable(entry.reference)
        checkpoint()

        val resolvedArtifacts = RigBuildProfile.stage("plugin external artifacts resolve") {
            artifactPool.resolveAll(entry.manifest.externalArtifacts)
        }
        val artifactsJson = buildJsonObject {
            for (resolved in resolvedArtifacts) {
                put(resolved.ref.artifactId, resolved.path.toString())
            }
        }.toString()

        val extraEnv = linkedMapOf(
            ENV_RUNTIME_MODE to RUNTIME_MODE,
            ENV_MODELS_DIR to artifactPool.modelsDir.toAbsolutePath().normalize().toString(),
            ENV_RUNTIMES_DIR to artifactPool.runtimesDir.toAbsolutePath().normalize().toString(),
            ENV_EXTERNAL_ARTIFACTS to artifactsJson,
        )

        return try {
            RigBuildProfile.count("plugin external-service evaluations")
            ModifierPluginWorkers.evaluateProcess(
                entry = entry,
                algorithm = algorithm,
                rig = rig,
                instance = instance,
                checkpoint = checkpoint,
                store = store,
                timeoutMillis = timeoutMillis,
                context = context,
                declaredParameters = declaredParameters,
                resolveRasters = resolveRasters,
                session = session,
                executionGeneration = executionGeneration,
                extraEnvironment = extraEnv,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("External service plugin evaluation interrupted").apply {
                initCause(interrupted)
            }
        } catch (missing: MissingExternalArtifactException) {
            throw missing
        } catch (failure: Throwable) {
            if (failure is Error) throw failure
            // Ensure the crashed worker is stopped and evicted so subsequent calls start clean.
            runQuietly { ModifierPluginWorkers.stop(entry.reference) }
            throw ExternalServiceCrashException(
                pluginId = entry.reference.id,
                details = failure.message ?: failure.javaClass.simpleName,
                cause = failure,
            )
        }
    }

    override fun evict(reference: ModifierPluginReference) {
        // Worker process lifecycle is managed by ModifierPluginWorkers.
    }

    override fun evictByPluginId(pluginId: String): Int = 0

    override fun releaseCaches() {
        // No host-side resident state retained for external service processes.
    }

    override fun close() {
        // Worker process retirement is handled by ModifierPluginWorkers shutdown hook.
    }
}
