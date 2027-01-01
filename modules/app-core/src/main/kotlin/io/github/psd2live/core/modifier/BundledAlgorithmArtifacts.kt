/** Loader and digest resolver for bundled algorithm plugin packages shipped with the application. */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarFile

/** Full executable packages shipped with the app. Preserve exact payloads used by a project or worker. */
object BundledAlgorithmArtifacts {
    private val classpathJarsBySha256: Map<String, Path> by lazy {
        val candidates = LinkedHashSet<Path>()
        fun addJar(path: Path) {
            val normalized = path.toAbsolutePath().normalize()
            if (!Files.isRegularFile(normalized) || !normalized.fileName.toString().endsWith(".jar", ignoreCase = true)) return
            if (!candidates.add(normalized)) return
            runBestEffort("BundledAlgorithmArtifacts.scanJarManifest") {
                JarFile(normalized.toFile()).use { jar ->
                    val cp = jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).orEmpty()
                    val parent = normalized.parent ?: return@use
                    for (token in cp.split(' ').filter { it.isNotBlank() }) {
                        val target = runCatching { Path.of(parent.toUri().resolve(URI(token))) }.getOrNull() ?: continue
                        addJar(target)
                    }
                }
            }
        }
        System.getProperty("java.class.path").orEmpty()
            .split(File.pathSeparatorChar)
            .filter { it.isNotBlank() }
            .forEach { addJar(Path.of(it)) }
        runBestEffort("BundledAlgorithmArtifacts.scanSelfDirectory") {
            val self = Path.of(BundledAlgorithmArtifacts::class.java.protectionDomain.codeSource.location.toURI())
            val dir = if (Files.isDirectory(self)) self else self.parent
            if (dir != null && Files.isDirectory(dir)) {
                Files.list(dir).use { stream -> stream.forEach { addJar(it) } }
            }
        }
        val byDigest = LinkedHashMap<String, Path>(candidates.size)
        for (jar in candidates) {
            runCatching { ModifierPluginStore.hash(jar) }.getOrNull()?.let { digest ->
                byDigest.putIfAbsent(digest, jar)
            }
        }
        byDigest
    }

    private fun openFromClasspath(entrypointClass: String?, expectedDigest: String?): InputStream? {
        if (expectedDigest == null) return null
        if (!entrypointClass.isNullOrBlank()) {
            val direct = runCatching {
                val url = Class.forName(entrypointClass, false, BundledAlgorithmArtifacts::class.java.classLoader)
                    .protectionDomain?.codeSource?.location ?: return@runCatching null
                val path = Path.of(url.toURI())
                if (Files.isRegularFile(path) && ModifierPluginStore.hash(path) == expectedDigest) path else null
            }.getOrNull()
            if (direct != null) return Files.newInputStream(direct)
        }
        val matched = classpathJarsBySha256[expectedDigest] ?: return null
        return Files.newInputStream(matched)
    }

    data class Artifact(
        val resource: String,
        val bytes: ByteArray,
        val manifest: ModifierPluginManifest,
        private val resourceOpener: (String) -> InputStream? = BundledAlgorithmArtifacts::class.java::getResourceAsStream,
        private val allowClasspathFallback: Boolean = true,
    ) {
        val reference = ModifierPluginReference(manifest.id, manifest.version, ModifierPluginStore.hash(
            buildString {
                append(ModifierPluginStore.hash(bytes))
                manifest.files.toSortedMap().forEach { (path, hash) -> append('\n').append(path).append(':').append(hash) }
            }.encodeToByteArray()))

        fun openDirect(name: String): InputStream? = resourceOpener(resource + name)

        /** Opens one bundled package file from embedded resources, content-addressed fat-JAR blobs, or the matching runtime classpath JAR. */
        fun open(name: String): InputStream? {
            val expectedDigest = manifest.files[name]?.lowercase()
            return resourceOpener(resource + name)
                ?: resourceOpener("/algorithm-plugins/shared/$name")
                ?: expectedDigest?.let { resourceOpener("/algorithm-plugins/blobs/$it") }
                ?: if (allowClasspathFallback) openFromClasspath(manifest.entrypointClass, expectedDigest) else null
        }
    }

    fun loadArtifacts(
        resourceOpener: (String) -> InputStream? = BundledAlgorithmArtifacts::class.java::getResourceAsStream,
        allowClasspathFallback: Boolean = true,
    ): List<Artifact> {
        val index = requireNotNull(resourceOpener("/algorithm-plugins/index.txt")) {
            "Missing bundled algorithm index"
        }.bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotBlank() }
        require(index.isNotEmpty() && index.distinct() == index) { "Invalid bundled algorithm index" }
        return index.map { name ->
            val resource = "/algorithm-plugins/$name/"
            val bytes = requireNotNull(resourceOpener(resource + "plugin.json")) { "Missing bundled algorithm: $name" }.use { it.readAllBytes() }
            Artifact(
                resource = resource,
                bytes = bytes,
                manifest = Json.decodeFromString(ModifierPluginManifest.serializer(), bytes.decodeToString()),
                resourceOpener = resourceOpener,
                allowClasspathFallback = allowClasspathFallback,
            )
        }
    }

    val artifacts: List<Artifact> by lazy { loadArtifacts() }
    fun find(type: String, version: Int): Artifact? = artifacts.singleOrNull { artifact ->
        artifact.manifest.algorithms.any { it.version == version && type in it.aliases }
    }
    fun retain(store: ModifierPluginStore, requested: List<Artifact> = artifacts) {
        val retained = store.snapshot().mapTo(HashSet()) { it.reference }
        val missing = requested.filterNot { it.reference in retained }
        if (missing.isEmpty()) return
        RigBuildProfile.stage("plugin load: retain bundled packages") {
            val sharedRuntime = HashMap<String, ByteArray>()
            for (artifact in missing) {
                Files.createDirectories(store.root)
                val staging = Files.createTempDirectory(store.root, ".bundled-")
                try {
                    Files.write(staging.resolve("plugin.json"), artifact.bytes)
                    for ((name, digest) in artifact.manifest.files) {
                        val path = ModifierPluginStore.inside(staging, name)
                        Files.createDirectories(path.parent)
                        val local = artifact.openDirect(name)
                        if (local != null) {
                            local.use { Files.copy(it, path) }
                        } else {
                            val bytes = sharedRuntime.getOrPut("$name:$digest") {
                                requireNotNull(artifact.open(name)) { "Missing bundled file ${artifact.resource}$name" }.use { it.readAllBytes() }
                            }
                            Files.write(path, bytes)
                        }
                    }
                    store.installBundled(staging, artifact.reference)
                    RigBuildProfile.count("plugin load: bundled packages retained")
                } finally { ModifierPluginStore.deleteTree(staging) }
            }
        }
    }
}
