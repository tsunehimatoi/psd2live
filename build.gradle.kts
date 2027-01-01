import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
	kotlin("jvm") version "2.4.10"
	kotlin("plugin.serialization") version "2.4.10"
	id("org.jetbrains.compose") version "1.11.1"
	id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
}

group = "io.github.psd2live"
version = "4.1.4"

// Clean-room moc3/Cubism host layer in PSD2Live's embedded p2l_runtime (enabled by default so desktop users
// can one-click install their own downloaded official SDK without compiling anything; pass
// -Ppsd2live.cubismHost=false or PSD2LIVE_CUBISM_HOST=false to omit it when manually building from source):
val cubismHost: Boolean =
	findProperty("psd2live.cubismHost")?.toString()?.let { !it.equals("false", ignoreCase = true) }
		?: System.getenv("PSD2LIVE_CUBISM_HOST")?.let { !it.equals("false", ignoreCase = true) }
		?: true

val hostOs = System.getProperty("os.name").lowercase().let { os ->
	when {
		os.contains("mac") || os.contains("darwin") -> "macos"
		os.contains("linux") || os.contains("nix") -> "linux"
		else -> "windows"
	}
}
val hostArm = System.getProperty("os.arch").lowercase().let { it.startsWith("aarch64") || it.startsWith("arm") }

// Compose refuses to package on Homebrew's JDK unless this is set. The macOS app does not use the jpackage
// launcher (packaging/macos launches the bundled runtime itself), so that check does not apply here.
if (hostOs == "macos") {
	System.setProperty("compose.desktop.packaging.checkJdkVendor", "false")
	extensions.extraProperties.set("compose.desktop.packaging.checkJdkVendor", "false")
}

// Enable full Kotlin bytecode optimization for release packages via -Ppsd2live.releaseOptimize=true.
// Local dev and PR CI keep -Xno-optimize so FastAnalyzer does not slow down routine builds.
val releaseOptimize: Boolean =
	findProperty("psd2live.releaseOptimize")?.toString()?.equals("true", ignoreCase = true) == true

kotlin {
	jvmToolchain(25)
	// Kotlin's redundant-null-check bytecode pass can spend minutes in FastAnalyzer on the large
	// Compose/editor methods in this project, especially on a fresh Windows build. Skip it for fast
	// local iteration and PR CI; release workflows pass -Ppsd2live.releaseOptimize=true.
	compilerOptions {
		if (!releaseOptimize) {
			freeCompilerArgs.add("-Xno-optimize")
		}
	}
}

dependencies {
	implementation(project(":algorithm-api"))
	implementation(project(":algorithm-worker"))
	implementation(project(":algorithms:physics"))
	implementation(project(":algorithms:motion"))
	implementation(project(":algorithms:swing"))
	implementation(project(":algorithms:simulation"))
	implementation(project(":algorithms:geometry"))
	implementation(project(":algorithms:shadow"))
	implementation(project(":algorithms:binding"))
	implementation(platform("io.ktor:ktor-bom:3.5.1"))
	// Neutral rig IR, export framework and targets (see docs/zh/spec/EXPORT_TARGETS.md).
	implementation(project(":targets:cubism"))
	implementation(project(":targets:raster"))
	implementation(project(":targets:psd"))
	implementation(project(":targets:spine"))
	implementation(project(":targets:runtime"))
	implementation(project(":format-eval"))
	implementation(project(":targets:web"))
	implementation(project(":targets:gltf"))
	implementation(project(":targets:unity"))
	implementation(project(":targets:dragonbones"))

	// LWJGL (OpenGL rendering pipeline)
	val lwjglNatives = "natives-$hostOs" + if (hostArm) "-arm64" else ""
	implementation(platform("org.lwjgl:lwjgl-bom:3.4.2"))
	implementation("org.lwjgl:lwjgl")
	implementation("org.lwjgl:lwjgl-opengl")
	// The editing canvas renders on its own hidden-window GL context (io.github.psd2live.render).
	implementation("org.lwjgl:lwjgl-glfw")
	implementation("org.lwjgl:lwjgl-jawt")
	implementation("org.lwjgl:lwjgl-stb")
	implementation("org.lwjgl:lwjgl-nfd")
	runtimeOnly("org.lwjgl:lwjgl::$lwjglNatives")
	runtimeOnly("org.lwjgl:lwjgl-opengl::$lwjglNatives")
	runtimeOnly("org.lwjgl:lwjgl-glfw::$lwjglNatives")
	runtimeOnly("org.lwjgl:lwjgl-stb::$lwjglNatives")
	runtimeOnly("org.lwjgl:lwjgl-nfd::$lwjglNatives")
	implementation("com.github.weisj:jsvg:2.2.0")
	implementation("com.twelvemonkeys.imageio:imageio-webp:3.13.1")
	implementation("com.squareup.okio:okio:3.17.0")
	implementation("com.github.luben:zstd-jni:1.5.7-2")
	implementation("io.modelcontextprotocol:kotlin-sdk-server:0.15.0")
	implementation("io.ktor:ktor-server-cio")
	implementation("io.ktor:ktor-server-auth")
	implementation("io.ktor:ktor-server-content-negotiation")
	implementation("io.ktor:ktor-server-sse")
	implementation("io.ktor:ktor-serialization-kotlinx-json")
	runtimeOnly("org.slf4j:slf4j-nop:2.0.18")
	// The main window's custom title bar on the JetBrains Runtime (Compose already brings this version).
	implementation("org.jetbrains.runtime:jbr-api:1.12.0")
	implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
	// Tiny pure-JVM WebAssembly interpreter for sandboxed wasm-inprocess-v1 modifier plugins (zero native deps).
	implementation("com.dylibso.chicory:runtime:1.7.5")
	implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
	implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
	implementation(compose.desktop.currentOs) {
		exclude(group = "org.jetbrains.compose.material")
	}
	implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
	implementation("org.jetbrains.compose.foundation:foundation:1.11.1")
	implementation("org.jetbrains.compose.ui:ui:1.11.1")
	testImplementation(kotlin("test"))
}

// zstd-jni bundles native libraries for every platform. Resolve it with only the build
// host's, so run, tests and every Compose package (app image, Exe, Msi, Deb) carry just those.
abstract class KeepHostNatives : TransformAction<KeepHostNatives.Parameters> {
	interface Parameters : TransformParameters {
		@get:Input val zstdDir: Property<String>
	}

	@get:InputArtifact
	abstract val input: Provider<FileSystemLocation>

	override fun transform(outputs: TransformOutputs) {
		val jar = input.get().asFile
		if (!jar.name.startsWith("zstd-jni-")) {
			outputs.file(input)
			return
		}
		val zstdDir = "${parameters.zstdDir.get()}/"
		val zstdPlatform = Regex("(?:aix|darwin|freebsd|linux|win)/[^/]+/.*")
		fun keep(name: String) = when {
			name.matches(zstdPlatform) -> name.startsWith(zstdDir)
			else -> true
		}
		ZipFile(jar).use { zin ->
			ZipOutputStream(outputs.file(jar.name).outputStream().buffered()).use { zout ->
				for (entry in zin.entries()) {
					if (!keep(entry.name)) continue
					zout.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
					zin.getInputStream(entry).use { it.copyTo(zout) }
					zout.closeEntry()
				}
			}
		}
	}
}

val hostNativesOnly = Attribute.of("psd2live.hostNativesOnly", Boolean::class.javaObjectType)
dependencies {
	attributesSchema { attribute(hostNativesOnly) }
	artifactTypes.getByName("jar") { attributes.attribute(hostNativesOnly, false) }
	registerTransform(KeepHostNatives::class) {
		from.attribute(hostNativesOnly, false)
		to.attribute(hostNativesOnly, true)
		parameters {
			val zstdOs = when (hostOs) {
				"windows" -> "win"
				"macos" -> "darwin"
				else -> "linux"
			}
			val zstdArch = when {
				hostArm -> "aarch64"
				hostOs == "macos" -> "x86_64"
				else -> "amd64"
			}
			zstdDir.set("$zstdOs/$zstdArch")
		}
	}
}
configurations.runtimeClasspath { attributes.attribute(hostNativesOnly, true) }

allprojects {
	tasks.withType<Test>().configureEach {
		useJUnitPlatform()
		filter.isFailOnNoMatchingTests = false
		testLogging {
			exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
			warn {
				events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
				exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
				showExceptions = true
				showCauses = true
				showStackTraces = true
			}
			quiet {
				events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
				exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
				showExceptions = true
				showCauses = true
				showStackTraces = true
			}
		}
		val testTaskPath = path
		addTestListener(object : org.gradle.api.tasks.testing.TestListener {
			override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
			override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) {}
			override fun afterTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {}
			override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
				if (suite.parent == null && result.testCount > 0) {
					val tenths = ((result.endTime - result.startTime).coerceAtLeast(0L) + 50L) / 100L
					val skipped = if (result.skippedTestCount > 0) ", ${result.skippedTestCount} skipped" else ""
					println("[$testTaskPath] ${result.successfulTestCount} passed, ${result.failedTestCount} failed$skipped (${tenths / 10}.${tenths % 10}s)")
				}
			}
		})
		jvmArgs("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-XX:+UseCompactObjectHeaders")
	}
}

// Preserve the module-level quickTest entry points, keep subproject test JVMs lean and fast-starting,
// and keep algorithm module JARs reproducible so bundled plugin manifests can reference runtimeClasspath JARs.
subprojects {
	tasks.withType<Test>().configureEach {
		// Subproject suites are small (10-500ms); skip C2 JIT and cap threads/heap so parallel module
		// test runs do not spawn hundreds of GC/compiler threads on modest developer machines or CI runners.
		maxHeapSize = "512m"
		maxParallelForks = 1
		jvmArgs("-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2")
	}
	if (path.startsWith(":format-") || path.startsWith(":targets:")) {
		plugins.withId("org.jetbrains.kotlin.jvm") {
			tasks.register("quickTest") {
				group = "verification"
				dependsOn("test")
			}
		}
	}
	if (path.startsWith(":algorithms:")) {
		tasks.withType<Jar>().configureEach {
			isPreserveFileTimestamps = false
			isReproducibleFileOrder = true
			duplicatesStrategy = DuplicatesStrategy.EXCLUDE
		}
	}
}

// Size root test forks from both CPU count and host RAM (budgeting ~3 GB per fork for JVM heap plus
// native/Skiko memory, leaving headroom for the OS, Gradle daemon, and Kotlin compiler). Capped at 6
// by default to avoid JVM boot overhead and OOM thrashing on laptops and 2-4 core CI runners; override
// with -Ppsd2live.testForks=N.
val testForks = providers.gradleProperty("psd2live.testForks").map(String::toInt)
	.orElse(providers.provider {
		val cpus = Runtime.getRuntime().availableProcessors()
		val byCpu = (cpus / 2).coerceIn(if (cpus >= 4) 2 else 1, 6)
		val totalBytes = (ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean)
			?.totalMemorySize ?: 0L
		val totalGb = (totalBytes / (1024L * 1024L * 1024L)).toInt()
		val byRam = if (totalGb > 0) ((totalGb - 2) / 3).coerceAtLeast(1) else 2
		minOf(byCpu, byRam).coerceIn(1, 6)
	})

tasks.withType<Test>().configureEach {
	// Development tools measure this invocation and write artifacts outside test reports.
	// Never substitute a cached/skipped test task for an actual measurement.
	val toolsEnabled = providers.environmentVariable("PSD2LIVE_TOOLS").orNull == "1"
	inputs.property("developmentTools", toolsEnabled)
	if (toolsEnabled) {
		outputs.upToDateWhen { false }
		outputs.doNotCacheIf("Development tools require fresh execution") { true }
	} else {
		// Share CPU between forks instead of sizing each JVM's GC and coroutine pools for the whole host.
		val processors = (Runtime.getRuntime().availableProcessors() / testForks.get()).coerceAtLeast(1)
		jvmArgs("-XX:ActiveProcessorCount=$processors")
	}
	maxHeapSize = providers.gradleProperty("psd2live.testHeap").getOrElse("1536m")
	maxParallelForks = testForks.get()
	// App settings use Java Preferences, which the platform shares between processes (and with the
	// user's real settings); every test JVM gets its own in-memory store instead.
	systemProperty("java.util.prefs.PreferencesFactory", "io.github.psd2live.testing.MemoryPreferencesFactory")
	// Match CI's en-US default locale so locale-sensitive UI assertions don't break on non-English dev hosts.
	systemProperty("user.language", "en")
	systemProperty("user.country", "US")
	// Isolate dev-plugin artifact tests from the user's real ~/.psd2live/dev-artifacts directory.
	systemProperty("psd2live.devArtifacts.dir", layout.buildDirectory.dir("tmp/test-dev-artifacts").get().asFile.absolutePath)
	// Isolate worker AOT cache lookups from the user's real ~/.psd2live/cache/aot/workers directory.
	systemProperty("psd2live.worker.aotCacheDir", layout.buildDirectory.dir("tmp/test-worker-aot-cache").get().asFile.absolutePath)
	// The Rust runtime, when built with `cargo build --release` in runtime/; tests that need it skip without it.
	systemProperty("psd2live.runtime.dir", file("runtime/target/release").absolutePath)
	// The standalone desktop-host native library (Skiko probes + GPU vector overlays), when built in native/desktop-host/.
	systemProperty("psd2live.desktopHost.dir", file("native/desktop-host/target/release").absolutePath)
	// Where the app looks for what only a checkout has (SourceCheckout); it never searches the working directory.
	systemProperty("psd2live.sourceRoot", projectDir.absolutePath)
}

val toolsEnabledGlobal = providers.environmentVariable("PSD2LIVE_TOOLS").orNull == "1"
if (!toolsEnabledGlobal) {
	// Keep ~18k lines of manual development tools out of routine test compilation and discovery unless PSD2LIVE_TOOLS=1.
	sourceSets.test {
		kotlin.exclude {
			val rel = it.relativePath.pathString
			rel.startsWith("io/github/psd2live/tools/") && rel != "io/github/psd2live/tools/ToolSupport.kt"
		}
	}
}

tasks.test {
	if (!toolsEnabledGlobal) {
		// Short regression runs finish sooner without compiling long-lived optimized JVM code.
		jvmArgs("-XX:TieredStopAtLevel=1")
	}
	mustRunAfter("buildRuntime", "buildDesktopHost")
	useJUnitPlatform { excludeTags("plugin-build") }
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.property("gitPluginTest", providers.environmentVariable("PSD2LIVE_PLUGIN_GIT_TEST").orElse("0"))
	inputs.file("plugins/native-core/plugin.manifest.json")
	inputs.files(fileTree("plugins/native-core/target/release") { include("psd2live-native-core", "psd2live-native-core.exe") })
	inputs.files(fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
	inputs.files(fileTree("native/desktop-host/target/release") { include(System.mapLibraryName("psd2live_desktop_host")) })
}

// Fast local unit/contract suite: excludes scenario/integration (@Tag("integration")) and plugin-build tests.
val unitTest = tasks.register<Test>("unitTest") {
	group = "verification"
	description = "Runs fast unit and contract tests (excludes @Tag(\"integration\") and @Tag(\"plugin-build\"))."
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	jvmArgs("-XX:TieredStopAtLevel=1")
	useJUnitPlatform { excludeTags("plugin-build", "integration") }
}

// Scenario and external worker/plugin integration suite (exact complement of unitTest within :test).
val integrationTest = tasks.register<Test>("integrationTest") {
	group = "verification"
	description = "Runs @Tag(\"integration\") scenario and external worker/plugin integration tests."
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	jvmArgs("-XX:TieredStopAtLevel=1")
	mustRunAfter("buildRuntime", "buildDesktopHost")
	useJUnitPlatform {
		includeTags("integration")
		excludeTags("plugin-build")
	}
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.property("gitPluginTest", providers.environmentVariable("PSD2LIVE_PLUGIN_GIT_TEST").orElse("0"))
	inputs.file("plugins/native-core/plugin.manifest.json")
	inputs.files(fileTree("plugins/native-core/target/release") { include("psd2live-native-core", "psd2live-native-core.exe") })
	inputs.files(fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
	inputs.files(fileTree("native/desktop-host/target/release") { include(System.mapLibraryName("psd2live_desktop_host")) })
}

// A managed plugin build starts its own Gradle processes. Keep this acceptance suite in check and CI,
// serialized after :test so TestWorker heaps do not stack concurrently with nested Gradle builds.
val pluginBuildTest = tasks.register<Test>("pluginBuildTest") {
	group = "verification"
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	jvmArgs("-XX:TieredStopAtLevel=1")
	maxHeapSize = "768m"
	useJUnitPlatform { includeTags("plugin-build") }
	maxParallelForks = 1
	mustRunAfter(tasks.test, unitTest, integrationTest)
}
tasks.check { dependsOn(pluginBuildTest) }

// Never embed proprietary Cubism binaries in classpath resources.
tasks.processResources {
    dependsOn(":algorithms:binding:pluginPackages")
    val bindingPackagesDir = project(":algorithms:binding").layout.buildDirectory.dir("plugin-packages")
    from(bindingPackagesDir) {
        into("algorithm-plugins")
        exclude("index.txt", "**/*.jar")
    }
    val bundledAlgorithms = mutableListOf<String>()
    fun bundledAlgorithm(name: String, module: String, directory: String = "plugin") {
        bundledAlgorithms += name
        from(project(module).layout.buildDirectory.dir(directory)) {
            into("algorithm-plugins/$name")
            exclude("**/*.jar")
        }
    }
    dependsOn(":algorithms:physics:pluginPackage")
    bundledAlgorithm("physics", module = ":algorithms:physics")
    dependsOn(":algorithms:motion:pluginPackage")
    bundledAlgorithm("motion", module = ":algorithms:motion")
    dependsOn(":algorithms:swing:pluginPackage")
    bundledAlgorithm("swing", module = ":algorithms:swing")
    dependsOn(":algorithms:simulation:pluginPackage")
    bundledAlgorithm("simulation", module = ":algorithms:simulation")
    dependsOn(":algorithms:geometry:pluginPackage")
    bundledAlgorithm("geometry", module = ":algorithms:geometry")
    dependsOn(":algorithms:shadow:pluginPackages")
    val shadowPackagesDir = project(":algorithms:shadow").layout.buildDirectory.dir("plugin-packages")
    from(shadowPackagesDir) {
        into("algorithm-plugins")
        exclude("index.txt", "**/*.jar")
    }
    doLast {
        val bundle = destinationDir.resolve("algorithm-plugins")
        val bindingSlugs = bindingPackagesDir.get().asFile.resolve("index.txt").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val shadowSlugs = shadowPackagesDir.get().asFile.resolve("index.txt").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val packageNames = (bindingSlugs + shadowSlugs + bundledAlgorithms).sorted()
        require(packageNames.distinct() == packageNames) { "Duplicate bundled algorithm directory" }
        for (name in packageNames) {
            check(bundle.resolve("$name/plugin.json").isFile) { "Missing bundled algorithm manifest: $name" }
        }
        bundle.resolve("index.txt").writeText(packageNames.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }

	exclude("cubism/**")
	// The app reads its own version from here (AppVersion), so the about page cannot disagree with the build.
	val appVersion = project.version.toString()
	inputs.property("appVersion", appVersion)
	filesMatching("psd2live/version.properties") { expand("version" to appVersion) }
}

tasks.named<Jar>("jar") {
	exclude("cubism/**")
}

// The Rust runtime (runtime/), built when cargo is available: exports bake through it and packages ship
// it; without it the app falls back to the editor's evaluator.
val runtimeLibrary = file("runtime/target/release/" + System.mapLibraryName("p2l_runtime"))
// A rustc older than runtime/Cargo.toml's rust-version cannot build the dependencies, so it counts as no cargo at
// all: the build skips the runtime with a warning instead of failing `run`.
val runtimeRustVersion: String? = Regex("^rust-version\\s*=\\s*\"([0-9.]+)\"", RegexOption.MULTILINE)
	.find(file("runtime/Cargo.toml").readText())?.groupValues?.get(1)
val buildRuntime = tasks.register<Exec>("buildRuntime") {
	group = "build"
	description = "Builds the Rust runtime library with cargo (skipped without cargo or with a rustc older than the runtime needs)."
	val runtimeDir = file("runtime")
	val needRustVersion = runtimeRustVersion
	onlyIf {
		val cargoOk = runCatching { ProcessBuilder("cargo", "--version").start().waitFor() == 0 }.getOrDefault(false)
		if (!cargoOk) {
			logger.lifecycle("Skipping the Rust runtime: cargo was not found. The app falls back to the editor's evaluator.")
			return@onlyIf false
		}
		val have = runCatching {
			val process = ProcessBuilder("rustc", "--version").directory(runtimeDir).redirectErrorStream(true).start()
			val output = process.inputStream.bufferedReader().readText()
			if (process.waitFor() == 0) Regex("rustc (\\d+(\\.\\d+)*)").find(output)?.groupValues?.get(1) else null
		}.getOrNull()
		fun versionAtLeast(version: String, minimum: String): Boolean {
			val aParts = version.split('.').map { it.toIntOrNull() ?: 0 }
			val bParts = minimum.split('.').map { it.toIntOrNull() ?: 0 }
			for (i in 0 until maxOf(aParts.size, bParts.size)) {
				val a = aParts.getOrElse(i) { 0 }
				val b = bParts.getOrElse(i) { 0 }
				if (a != b) return a > b
			}
			return true
		}
		if (have != null && needRustVersion != null && !versionAtLeast(have, needRustVersion)) {
			logger.warn("Skipping the Rust runtime: rustc $have is older than $needRustVersion, which runtime/Cargo.toml needs. " +
				"Run `rustup update` to build it; until then the app falls back to the editor's evaluator.")
			return@onlyIf false
		}
		true
	}
	workingDir = runtimeDir
	inputs.property("cubismHost", cubismHost)
	if (cubismHost) {
		commandLine("cargo", "build", "--release", "--lib", "--features", "cubism-host")
	} else {
		commandLine("cargo", "build", "--release", "--lib")
	}
	if (hostOs == "macos") {
		val macosDeploymentTarget = System.getenv("MACOSX_DEPLOYMENT_TARGET")?.takeIf { it.isNotBlank() } ?: "13.0"
		inputs.property("macosDeploymentTarget", macosDeploymentTarget)
		environment("MACOSX_DEPLOYMENT_TARGET", macosDeploymentTarget)
	}
	// -Ppsd2live.fastRuntime=true trades the release profile's LTO and single codegen unit for a much quicker
	// build, for iterating on runtime/; the library is slower, so packages should not use it.
	val fastRuntime = findProperty("psd2live.fastRuntime")?.toString() == "true"
	inputs.property("fastRuntime", fastRuntime)
	if (fastRuntime) {
		environment("CARGO_PROFILE_RELEASE_LTO", "off")
		environment("CARGO_PROFILE_RELEASE_CODEGEN_UNITS", "16")
	}
	inputs.dir("runtime/src")
	inputs.files(fileTree("runtime") { include("build.rs") })
	inputs.file("runtime/Cargo.toml")
	inputs.file("runtime/Cargo.lock")
	outputs.file(runtimeLibrary)
}

// Without a usable cargo (none, or a rustc older than the runtime needs) a source build downloads the library CI
// built from the same runtime sources instead (.github/workflows/runtime-prebuilt.yml), so `run` and packages
// still get the Rust runtime without a Rust toolchain across Windows, Linux, and macOS (x86_64 & aarch64).
// The asset is named after a hash of those sources; a build whose sources have no published library, or no network,
// falls back to the editor's evaluator as before. Opt out with -Ppsd2live.prebuiltRuntime=false.
// `printRuntimeHash` is what CI names the asset with.
val runtimeStamp = file("runtime/target/release/p2l_runtime.source-hash")
tasks.register("printRuntimeHash") {
	group = "help"
	description = "Prints the hash of the runtime sources that names their prebuilt library."
	val runtimeDir = file("runtime")
	doLast {
		val srcDir = runtimeDir.resolve("src")
		val files = (srcDir.walkTopDown().filter { it.isFile }.toList() + listOfNotNull(runtimeDir.resolve("build.rs").takeIf { it.isFile }) + runtimeDir.resolve("Cargo.toml") + runtimeDir.resolve("Cargo.lock"))
			.sortedBy { it.relativeTo(runtimeDir).invariantSeparatorsPath }
		val digest = MessageDigest.getInstance("SHA-256")
		for (file in files) {
			digest.update(file.relativeTo(runtimeDir).invariantSeparatorsPath.toByteArray())
			digest.update(0.toByte())
			// Line endings differ between checkouts; the hash must not.
			digest.update(file.readBytes().filter { it != '\r'.code.toByte() }.toByteArray())
			digest.update(0.toByte())
		}
		println(digest.digest().joinToString("") { "%02x".format(it) }.take(16))
	}
}
val fetchPrebuiltRuntime = tasks.register("fetchPrebuiltRuntime") {
	group = "build"
	description = "Downloads the prebuilt Rust runtime library when cargo cannot build it (Windows, Linux, macOS)."
	val prebuiltOptOut = findProperty("psd2live.prebuiltRuntime")?.toString() == "false"
	val withCubismHost = cubismHost
	val os = hostOs
	val arm = hostArm
	val runtimeDir = file("runtime")
	val needRustVersion = runtimeRustVersion
	val libFile = runtimeLibrary
	val stampFile = runtimeStamp
	onlyIf {
		if (prebuiltOptOut || !withCubismHost) return@onlyIf false
		if (os != "linux" && os != "windows" && os != "macos") return@onlyIf false
		val cargoOk = runCatching { ProcessBuilder("cargo", "--version").start().waitFor() == 0 }.getOrDefault(false)
		if (!cargoOk) return@onlyIf true
		val have = runCatching {
			val process = ProcessBuilder("rustc", "--version").directory(runtimeDir).redirectErrorStream(true).start()
			val output = process.inputStream.bufferedReader().readText()
			if (process.waitFor() == 0) Regex("rustc (\\d+(\\.\\d+)*)").find(output)?.groupValues?.get(1) else null
		}.getOrNull()
		if (have == null || needRustVersion == null) return@onlyIf false
		val aParts = have.split('.').map { it.toIntOrNull() ?: 0 }
		val bParts = needRustVersion.split('.').map { it.toIntOrNull() ?: 0 }
		for (i in 0 until maxOf(aParts.size, bParts.size)) {
			val a = aParts.getOrElse(i) { 0 }
			val b = bParts.getOrElse(i) { 0 }
			if (a != b) return@onlyIf a < b
		}
		false
	}
	doLast {
		val srcDir = runtimeDir.resolve("src")
		val files = (srcDir.walkTopDown().filter { it.isFile }.toList() + listOfNotNull(runtimeDir.resolve("build.rs").takeIf { it.isFile }) + runtimeDir.resolve("Cargo.toml") + runtimeDir.resolve("Cargo.lock"))
			.sortedBy { it.relativeTo(runtimeDir).invariantSeparatorsPath }
		val digest = MessageDigest.getInstance("SHA-256")
		for (file in files) {
			digest.update(file.relativeTo(runtimeDir).invariantSeparatorsPath.toByteArray())
			digest.update(0.toByte())
			digest.update(file.readBytes().filter { it != '\r'.code.toByte() }.toByteArray())
			digest.update(0.toByte())
		}
		val hash = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
		// A library with no stamp was built here with cargo; one stamped with other sources is out of date.
		if (libFile.isFile && (!stampFile.isFile || stampFile.readText().trim() == hash)) return@doLast
		val name = "p2l_runtime-$hash-$os-${if (arm) "aarch64" else "x86_64"}.${libFile.extension}"
		val base = "https://github.com/tsunehimatoi/psd2live/releases/download/runtime-prebuilt/"
		val client = HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NORMAL)
			.connectTimeout(Duration.ofSeconds(15)).build()
		fun download(asset: String): ByteArray? {
			val request = HttpRequest.newBuilder(URI.create(base + asset))
				.timeout(Duration.ofSeconds(120)).build()
			val response: HttpResponse<ByteArray> = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
			return if (response.statusCode() == 200) response.body() else null
		}
		try {
			val library = download(name)
			val expected = download("$name.sha256")?.toString(Charsets.UTF_8)?.trim()?.substringBefore(' ')
			if (library == null || expected == null) {
				logger.lifecycle("No prebuilt Rust runtime for these sources ($name). Install Rust 1.87+ (rustup) to build it; " +
					"until then the app falls back to the editor's evaluator.")
				return@doLast
			}
			val actual = MessageDigest.getInstance("SHA-256").digest(library).joinToString("") { "%02x".format(it) }
			check(actual.equals(expected, ignoreCase = true)) { "checksum mismatch for $name" }
			libFile.parentFile.mkdirs()
			val part = File(libFile.path + ".part")
			part.writeBytes(library)
			Files.move(part.toPath(), libFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
			stampFile.writeText(hash)
			logger.lifecycle("Downloaded the prebuilt Rust runtime ($name); cargo was not available.")
		} catch (e: Exception) {
			logger.warn("Could not download the prebuilt Rust runtime ($name): ${e.message}. The app falls back to the editor's evaluator.")
		}
	}
}

// Standalone PSD2Live desktop-host native crate (native/desktop-host/): Skiko Metal/D3D12 interop probes,
// D3D12 tearing swapchain upgrade, and zero-copy GPU/software editor vector overlays. Built and staged for
// desktop runs, tests, and desktop distributables, and intentionally omitted from headless CLI/MCP distributions.
val desktopHostLibrary = file("native/desktop-host/target/release/" + System.mapLibraryName("psd2live_desktop_host"))
val desktopHostRustVersion: String? = file("native/desktop-host/Cargo.toml")
	.takeIf(File::isFile)
	?.let { Regex("^rust-version\\s*=\\s*\"([0-9.]+)\"", RegexOption.MULTILINE).find(it.readText())?.groupValues?.get(1) }
val buildDesktopHost = tasks.register<Exec>("buildDesktopHost") {
	group = "build"
	description = "Builds the standalone desktop-host native library (native/desktop-host) with cargo."
	val crateDir = file("native/desktop-host")
	val needRustVersion = desktopHostRustVersion
	onlyIf {
		if (!crateDir.resolve("Cargo.toml").isFile) {
			logger.lifecycle("Skipping desktop-host native build: native/desktop-host/Cargo.toml not found.")
			return@onlyIf false
		}
		val cargoOk = runCatching { ProcessBuilder("cargo", "--version").start().waitFor() == 0 }.getOrDefault(false)
		if (!cargoOk) {
			logger.lifecycle("Skipping desktop-host native build: cargo was not found.")
			return@onlyIf false
		}
		val have = runCatching {
			val process = ProcessBuilder("rustc", "--version").directory(crateDir).redirectErrorStream(true).start()
			val output = process.inputStream.bufferedReader().readText()
			if (process.waitFor() == 0) Regex("rustc (\\d+(\\.\\d+)*)").find(output)?.groupValues?.get(1) else null
		}.getOrNull()
		fun versionAtLeast(version: String, minimum: String): Boolean {
			val aParts = version.split('.').map { it.toIntOrNull() ?: 0 }
			val bParts = minimum.split('.').map { it.toIntOrNull() ?: 0 }
			for (i in 0 until maxOf(aParts.size, bParts.size)) {
				val a = aParts.getOrElse(i) { 0 }
				val b = bParts.getOrElse(i) { 0 }
				if (a != b) return a > b
			}
			return true
		}
		if (have != null && needRustVersion != null && !versionAtLeast(have, needRustVersion)) {
			logger.warn("Skipping desktop-host native build: rustc $have is older than $needRustVersion.")
			return@onlyIf false
		}
		true
	}
	workingDir = crateDir
	commandLine("cargo", "build", "--release", "--lib")
	if (hostOs == "macos") {
		val macosDeploymentTarget = System.getenv("MACOSX_DEPLOYMENT_TARGET")?.takeIf { it.isNotBlank() } ?: "13.0"
		inputs.property("macosDeploymentTarget", macosDeploymentTarget)
		environment("MACOSX_DEPLOYMENT_TARGET", macosDeploymentTarget)
	}
	val fastRuntime = findProperty("psd2live.fastRuntime")?.toString() == "true"
	inputs.property("fastRuntime", fastRuntime)
	if (fastRuntime) {
		environment("CARGO_PROFILE_RELEASE_LTO", "off")
		environment("CARGO_PROFILE_RELEASE_CODEGEN_UNITS", "16")
	}
	inputs.files(fileTree("native/desktop-host/src"))
	inputs.files(fileTree("native/desktop-host") { include("build.rs", "Cargo.toml", "Cargo.lock") })
	outputs.file(desktopHostLibrary)
}

val desktopHostStamp = file("native/desktop-host/target/release/psd2live_desktop_host.source-hash")
tasks.register("printDesktopHostHash") {
	group = "help"
	description = "Prints the hash of the desktop-host sources that names their prebuilt library."
	val crateDir = file("native/desktop-host")
	doLast {
		if (!crateDir.resolve("Cargo.toml").isFile) {
			throw GradleException("native/desktop-host/Cargo.toml not found")
		}
		val srcDir = crateDir.resolve("src")
		val files = (
			srcDir.walkTopDown().filter { it.isFile }.toList() +
				listOfNotNull(
					crateDir.resolve("build.rs").takeIf { it.isFile },
					crateDir.resolve("Cargo.toml").takeIf { it.isFile },
					crateDir.resolve("Cargo.lock").takeIf { it.isFile },
				)
			).sortedBy { it.relativeTo(crateDir).invariantSeparatorsPath }
		val digest = MessageDigest.getInstance("SHA-256")
		for (file in files) {
			digest.update(file.relativeTo(crateDir).invariantSeparatorsPath.toByteArray())
			digest.update(0.toByte())
			digest.update(file.readBytes().filter { it != '\r'.code.toByte() }.toByteArray())
			digest.update(0.toByte())
		}
		println(digest.digest().joinToString("") { "%02x".format(it) }.take(16))
	}
}
val fetchPrebuiltDesktopHost = tasks.register("fetchPrebuiltDesktopHost") {
	group = "build"
	description = "Downloads the prebuilt desktop-host native library when cargo cannot build it."
	val prebuiltOptOut = findProperty("psd2live.prebuiltRuntime")?.toString() == "false"
	val os = hostOs
	val arm = hostArm
	val crateDir = file("native/desktop-host")
	val needRustVersion = desktopHostRustVersion
	val libFile = desktopHostLibrary
	val stampFile = desktopHostStamp
	onlyIf {
		if (prebuiltOptOut || !crateDir.resolve("Cargo.toml").isFile) return@onlyIf false
		if (os != "linux" && os != "windows" && os != "macos") return@onlyIf false
		val cargoOk = runCatching { ProcessBuilder("cargo", "--version").start().waitFor() == 0 }.getOrDefault(false)
		if (!cargoOk) return@onlyIf true
		val have = runCatching {
			val process = ProcessBuilder("rustc", "--version").directory(crateDir).redirectErrorStream(true).start()
			val output = process.inputStream.bufferedReader().readText()
			if (process.waitFor() == 0) Regex("rustc (\\d+(\\.\\d+)*)").find(output)?.groupValues?.get(1) else null
		}.getOrNull()
		if (have == null || needRustVersion == null) return@onlyIf false
		val aParts = have.split('.').map { it.toIntOrNull() ?: 0 }
		val bParts = needRustVersion.split('.').map { it.toIntOrNull() ?: 0 }
		for (i in 0 until maxOf(aParts.size, bParts.size)) {
			val a = aParts.getOrElse(i) { 0 }
			val b = bParts.getOrElse(i) { 0 }
			if (a != b) return@onlyIf a < b
		}
		false
	}
	doLast {
		val srcDir = crateDir.resolve("src")
		val files = (
			srcDir.walkTopDown().filter { it.isFile }.toList() +
				listOfNotNull(
					crateDir.resolve("build.rs").takeIf { it.isFile },
					crateDir.resolve("Cargo.toml").takeIf { it.isFile },
					crateDir.resolve("Cargo.lock").takeIf { it.isFile },
				)
			).sortedBy { it.relativeTo(crateDir).invariantSeparatorsPath }
		val digest = MessageDigest.getInstance("SHA-256")
		for (file in files) {
			digest.update(file.relativeTo(crateDir).invariantSeparatorsPath.toByteArray())
			digest.update(0.toByte())
			digest.update(file.readBytes().filter { it != '\r'.code.toByte() }.toByteArray())
			digest.update(0.toByte())
		}
		val hash = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
		if (libFile.isFile && (!stampFile.isFile || stampFile.readText().trim() == hash)) return@doLast
		val name = "psd2live_desktop_host-$hash-$os-${if (arm) "aarch64" else "x86_64"}.${libFile.extension}"
		val base = "https://github.com/tsunehimatoi/psd2live/releases/download/runtime-prebuilt/"
		val client = HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NORMAL)
			.connectTimeout(Duration.ofSeconds(15)).build()
		fun download(asset: String): ByteArray? {
			val request = HttpRequest.newBuilder(URI.create(base + asset))
				.timeout(Duration.ofSeconds(120)).build()
			val response: HttpResponse<ByteArray> = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
			return if (response.statusCode() == 200) response.body() else null
		}
		try {
			val library = download(name)
			val expected = download("$name.sha256")?.toString(Charsets.UTF_8)?.trim()?.substringBefore(' ')
			if (library == null || expected == null) {
				logger.lifecycle("No prebuilt desktop-host library for these sources ($name). Install Rust 1.87+ (rustup) to build it.")
				return@doLast
			}
			val actual = MessageDigest.getInstance("SHA-256").digest(library).joinToString("") { "%02x".format(it) }
			check(actual.equals(expected, ignoreCase = true)) { "checksum mismatch for $name" }
			libFile.parentFile.mkdirs()
			val part = File(libFile.path + ".part")
			part.writeBytes(library)
			Files.move(part.toPath(), libFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
			stampFile.writeText(hash)
			logger.lifecycle("Downloaded the prebuilt desktop-host library ($name); cargo was not available.")
		} catch (e: Exception) {
			logger.warn("Could not download the prebuilt desktop-host library ($name): ${e.message}.")
		}
	}
}

// Compose registers `run` once the project is evaluated.
afterEvaluate {
	tasks.named<JavaExec>("run") {
		dependsOn(buildRuntime, fetchPrebuiltRuntime, buildDesktopHost, fetchPrebuiltDesktopHost)
		javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
		systemProperty("psd2live.runtime.dir", runtimeLibrary.parentFile.absolutePath)
		systemProperty("psd2live.desktopHost.dir", desktopHostLibrary.parentFile.absolutePath)
		systemProperty("psd2live.sourceRoot", projectDir.absolutePath)
	}
	// createDistributable does not track what prepareAppResources put together, so wire its inputs explicitly.
	tasks.named("createDistributable") { inputs.files(tasks.named("prepareAppResources")).withPropertyName("appResources") }
}

// License texts and the stdio MCP bridge ship inside every package, under the app's resources directory, beside the runtime.
tasks.withType<Sync>().matching { it.name == "prepareAppResources" }.configureEach {
	dependsOn(buildRuntime, fetchPrebuiltRuntime, buildDesktopHost, fetchPrebuiltDesktopHost)
	from("LICENSE", "THIRD_PARTY_NOTICES.md", "tools/mcp_proxy.py")
	from("licenses") { into("licenses") }
	from(runtimeLibrary.parentFile) { include(runtimeLibrary.name) }
	from(desktopHostLibrary.parentFile) { include(desktopHostLibrary.name) }
}

// Saved algorithm plugins run in separate JVMs through $JAVA = java.home/bin/java.
// Compose 1.11.1 strips that executable by default and exposes the switch only on its jlink task.
// Configure the pinned task directly: freeArgs precede Compose's --strip-native-commands, so a
// --disable-plugin override there is undone. The packaged-worker smoke test guards this integration.
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
fun org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask.retainWorkerJavaLauncher() {
	stripNativeCommands.set(false)
}
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
	retainWorkerJavaLauncher()
	mustRunAfter(tasks.test, unitTest, integrationTest, pluginBuildTest)
}
// Serialize jlink/jpackage + JDK 25 AOT training after JVM test suites so TestWorker heaps exit before packaging.
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
	mustRunAfter(tasks.test, unitTest, integrationTest, pluginBuildTest)
}

compose.desktop {
	application {
		mainClass = "io.github.psd2live.MainKt"
		// Half the machine's memory rather than a fixed 8 GB: a fixed cap left no room for the canvas's native
		// (GPU, Skia) memory on 8 and 16 GB machines, where the system killed the app instead of it running out of heap.
		jvmArgs += listOf(
			"-XX:+UseG1GC",
			"-XX:MaxGCPauseMillis=15",
			"-XX:+UseCompactObjectHeaders",
			"-XX:MaxRAMPercentage=50",
			"--enable-native-access=ALL-UNNAMED",
			"--sun-misc-unsafe-memory-access=allow",
			"-Dfile.encoding=UTF-8",
			"-Dsun.java2d.uiScale.enabled=true",
		)
		nativeDistributions {
			// ModelDownloader uses HttpClient. Compose's automatic
			// runtime module scan can miss this API because it is only loaded when
			// the optional texture-upscale workflow is opened.
			// LWJGL (the canvas GPU renderer) reaches native memory through sun.misc.Unsafe.
			// FreezeWatchdog needs ManagementFactory even when no freeze occurs during module scanning.
			modules("java.net.http", "jdk.unsupported", "java.management")
			// Compose only packages formats supported on the build host; Deb is for Linux. The Windows
			// installer is built below from the app image instead, with Inno Setup.
			targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb)
			packageName = "PSD2Live"
			// One place bumps the version: the packages and the resource-stamped version.properties follow it.
			packageVersion = project.version.toString()
			description = "PSD2Live - Automated Live2D Rigging Pipeline"
			copyright = "© 2026 PSD2Live. Licensed under GPL-3.0."
			vendor = "PSD2Live"

			windows {
				iconFile.set(project.file("src/main/resources/icons/psd2live.ico"))
				menuGroup = "PSD2Live"
				upgradeUuid = "8e9c4b1a-2d3e-4f5a-6b7c-8d9e0f1a2b3c"
			}

			linux {
				iconFile.set(project.file("src/main/resources/icons/psd2live.png"))
				menuGroup = "Graphics"
				appCategory = "Graphics"
				debMaintainer = "PSD2Live Maintainers <psd2live@users.noreply.github.com>"
			}
		}
	}
}

// JDK-8380085: Linux's jpackage launcher can read only part of its startup data from a pipe when the
// expanded classpath is long, then crash in setenv before starting Java. Keep the native launcher's
// classpath short; the JVM reads the original, ordered dependencies from a standard JAR manifest.
// https://github.com/openjdk/jdk/commit/54c5e41cbaabcd21d7bbf8f5667b2e35cfe12dd7
if (hostOs == "linux") afterEvaluate {
	val packageName = compose.desktop.application.nativeDistributions.packageName!!
	val linuxMimeXml = file("packaging/linux/psd2live-mime.xml")
	val linuxInstallDesktopSh = file("packaging/linux/install-desktop.sh")
	for (variant in listOf("", "Release")) {
		val image = tasks.named<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>("create${variant}Distributable")
		tasks.named<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>("package${variant}Deb") {
			// Use the patched image as jpackage's --app-image input for the Debian installer.
			appImage.set(image.flatMap { it.destinationDir.dir(packageName) })
			inputs.file(linuxMimeXml)
			doLast {
				// Add /usr/bin/psd2live symlink, .psd2live/.p2l MIME XML, StartupWMClass, and cache refresh hooks.
				val debFile = destinationDir.get().asFile.walkTopDown().firstOrNull { it.isFile && it.extension == "deb" }
					?: return@doLast
				val workDir = temporaryDir.resolve("deb-repack").apply { deleteRecursively(); mkdirs() }
				fun runDpkg(vararg args: String) {
					val process = ProcessBuilder(listOf("dpkg-deb") + args).redirectErrorStream(true).start()
					val out = process.inputStream.bufferedReader().readText()
					val exit = process.waitFor()
					if (exit != 0) throw GradleException("dpkg-deb ${args.joinToString(" ")} failed (exit $exit): $out")
				}
				runDpkg("-R", debFile.absolutePath, workDir.absolutePath)
				fun setPosixMode(file: File, mode: String) {
					val path = file.toPath()
					if (Files.exists(path) && !Files.isSymbolicLink(path) && Files.getFileStore(path).supportsFileAttributeView("posix")) {
						Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
					}
				}
				fun ensureDir(relPath: String): File {
					var cur = workDir
					for (segment in relPath.split('/').filter { it.isNotEmpty() }) {
						cur = cur.resolve(segment)
						if (!cur.exists()) {
							cur.mkdir()
							setPosixMode(cur, "rwxr-xr-x")
						}
					}
					return cur
				}
				// Portable archive helpers should not be duplicated into /opt inside the system .deb package.
				workDir.resolve("opt").walkTopDown()
					.filter { it.isFile && it.name in setOf("install-desktop.sh", "psd2live-mime.xml") }
					.forEach { it.delete() }
				val optBin = workDir.resolve("opt").walkTopDown()
					.firstOrNull { it.isFile && it.name == packageName && it.parentFile?.name == "bin" }
				if (optBin != null) {
					val targetPath = "/" + optBin.relativeTo(workDir).invariantSeparatorsPath
					val usrBin = ensureDir("usr/bin")
					for (cmdName in listOf("p2l", "psd2live")) {
						val cliLink = usrBin.resolve(cmdName).toPath()
						Files.deleteIfExists(cliLink)
						Files.createSymbolicLink(cliLink, File(targetPath).toPath())
					}
				}

				val mimeDir = ensureDir("usr/share/mime/packages")
				val mimeFile = mimeDir.resolve("psd2live.xml")
				linuxMimeXml.copyTo(mimeFile, overwrite = true)
				setPosixMode(mimeFile, "rw-r--r--")

				workDir.walkTopDown().filter { it.isFile && it.extension == "desktop" }.forEach { desktop ->
					val lines = desktop.readLines().toMutableList()
					fun upsert(key: String, value: String) {
						val idx = lines.indexOfFirst { it.startsWith("$key=") }
						if (idx >= 0) lines[idx] = "$key=$value" else lines.add("$key=$value")
					}
					val execIdx = lines.indexOfFirst { it.startsWith("Exec=") }
					if (execIdx >= 0) {
						val execVal = lines[execIdx].removePrefix("Exec=").trimEnd()
						val hasFieldCode = listOf("%f", "%F", "%u", "%U").any { code ->
							execVal.endsWith(" $code") || " $code " in execVal
						}
						if (!hasFieldCode) {
							lines[execIdx] = "Exec=$execVal %F"
						}
					}
					upsert("Categories", "Graphics;2DGraphics;")
					upsert("MimeType", "application/x-psd2live;")
					upsert("StartupWMClass", "io-github-psd2live-MainKt")
					desktop.writeText(lines.joinToString("\n", postfix = "\n"))
				}

				val refreshSnippet = """
					if command -v update-mime-database >/dev/null 2>&1; then
					    update-mime-database /usr/share/mime >/dev/null 2>&1 || true
					fi
					if command -v update-desktop-database >/dev/null 2>&1; then
					    update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
					fi
				""".trimIndent() + "\n"
				for (scriptName in listOf("postinst", "postrm")) {
					val script = workDir.resolve("DEBIAN/$scriptName")
					if (script.isFile) {
						val lines = script.readLines()
						if (lines.none { "update-mime-database" in it }) {
							val exitIdx = lines.indexOfLast { it.trim() == "exit 0" }
							val updated = if (exitIdx >= 0) {
								lines.take(exitIdx) + refreshSnippet.trimEnd().lines() + lines.drop(exitIdx)
							} else {
								lines + refreshSnippet.trimEnd().lines()
							}
							script.writeText(updated.joinToString("\n", postfix = "\n"))
						}
					} else {
						script.writeText("#!/bin/sh\nset -e\n$refreshSnippet")
					}
					script.setExecutable(true, false)
					setPosixMode(script, "rwxr-xr-x")
				}

				val rebuilt = temporaryDir.resolve("${debFile.name}.rebuilt")
				rebuilt.delete()
				runDpkg("--root-owner-group", "-b", workDir.absolutePath, rebuilt.absolutePath)
				Files.move(rebuilt.toPath(), debFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
		}
	}
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
		.matching { it.name in setOf("createDistributable", "createReleaseDistributable") }.configureEach {
			val name = packageName
			val image = destinationDir.dir(name)
			inputs.files(linuxMimeXml, linuxInstallDesktopSh)
			doLast {
				// Ship optional user-level integration helper in the portable .tar.gz archive.
				val rootDir = image.get().asFile
				linuxMimeXml.copyTo(rootDir.resolve("psd2live-mime.xml"), overwrite = true)
				val scriptOut = rootDir.resolve("install-desktop.sh")
				linuxInstallDesktopSh.copyTo(scriptOut, overwrite = true)
				scriptOut.setExecutable(true, false)

				val app = rootDir.resolve("lib/app")
				val config = app.resolve("$name.cfg")
				val lines = config.readLines()
				val entries = lines.filter { it.startsWith("app.classpath=") }
				if (entries.size <= 1) return@doLast
				val prefix = "app.classpath=\$APPDIR/"
				val paths = entries.map { entry ->
					check(entry.startsWith(prefix)) { "Unexpected Linux launcher classpath: $entry" }
					val relative = entry.removePrefix(prefix)
					check(app.resolve(relative).isFile) { "Packaged classpath entry is missing: $relative" }
					URI(null, null, "./$relative", null).toASCIIString()
				}
				val manifest = Manifest().apply {
					mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
					mainAttributes[Attributes.Name.CLASS_PATH] = paths.joinToString(" ")
				}
				val classpathJar = "psd2live-classpath.jar"
				JarOutputStream(app.resolve(classpathJar).outputStream()).use { jar ->
					jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF").apply { time = 0L })
					manifest.write(jar)
					jar.closeEntry()
				}
				val first = lines.indexOf(entries.first())
				config.writeText(lines.mapIndexedNotNull { index, line ->
					when {
						index == first -> "${prefix}$classpathJar"
						line.startsWith("app.classpath=") -> null
						else -> line
					}
				}.joinToString("\n", postfix = "\n"))
			}
		}
}

// Compose Desktop's macOS JAR processor rewrites every copied JAR through ZipOutputStream (for native-lib
// ad-hoc signing), altering ZIP metadata and changing SHA-256 digests even for pure-JVM JARs. Restore the
// exact original bytes for our pure-JVM bundled algorithm JARs (keeping Compose's mangled filenames so .cfg
// stays valid) before AOT cache training so BundledAlgorithmArtifacts SHA-256 lookup matches on macOS.
if (hostOs == "macos") afterEvaluate {
	val packageName = compose.desktop.application.nativeDistributions.packageName!!
	val algorithmPrefixes = setOf("binding-", "physics-", "motion-", "swing-", "simulation-", "geometry-", "shadow-")
	val runtimeElements = configurations.named("runtimeClasspath").flatMap { it.elements }
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
		.matching { it.name in setOf("createDistributable", "createReleaseDistributable") }.configureEach {
			val imageDir = destinationDir.dir("$packageName.app")
			val classpathElements = runtimeElements
			val prefixes = algorithmPrefixes
			doLast {
				val appDir = imageDir.get().asFile.resolve("Contents/app")
				if (!appDir.isDirectory) return@doLast
				val packaged = appDir.listFiles { f -> f.isFile && f.extension == "jar" }.orEmpty()
				val origJars = classpathElements.get()
					.map { it.asFile }
					.filter { f -> f.isFile && f.extension == "jar" && prefixes.any { f.name.startsWith(it) } }
				for (orig in origJars) {
					val stem = orig.nameWithoutExtension
					val target = packaged.firstOrNull { f ->
						f.name == orig.name || f.name.startsWith("$stem-")
					} ?: continue
					if (target.length() != orig.length() || !target.readBytes().contentEquals(orig.readBytes())) {
						Files.copy(orig.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
					}
				}
			}
		}
}

// Compact Windows packaged classpath into a single ordered manifest JAR before AOT training so
// PSD2Live.exe, JDK 25 AOT training, and bin/psd2live.cmd share the exact same ordered classpath
// without hitting cmd.exe's 8191-character command-line limit.
if (hostOs == "windows") afterEvaluate {
	val packageName = compose.desktop.application.nativeDistributions.packageName!!
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
		.matching { it.name in setOf("createDistributable", "createReleaseDistributable") }.configureEach {
			val name = packageName
			val image = destinationDir.dir(name)
			doLast {
				val app = image.get().asFile.resolve("app")
				val config = app.resolve("$name.cfg")
				if (!config.isFile) return@doLast
				val lines = config.readLines()
				val entries = lines.filter { it.startsWith("app.classpath=") }
				if (entries.size <= 1) return@doLast
				val firstRaw = entries.first().removePrefix("app.classpath=").trim().removeSurrounding("\"")
				val prefix = when {
					firstRaw.startsWith("\$APPDIR\\") -> "\$APPDIR\\"
					firstRaw.startsWith("\$APPDIR/") -> "\$APPDIR/"
					else -> error("Unexpected Windows launcher classpath: ${entries.first()}")
				}
				val paths = entries.map { entry ->
					val raw = entry.removePrefix("app.classpath=").trim().removeSurrounding("\"")
					val relative = when {
						raw.startsWith("\$APPDIR\\") -> raw.removePrefix("\$APPDIR\\").replace('\\', '/')
						raw.startsWith("\$APPDIR/") -> raw.removePrefix("\$APPDIR/")
						else -> error("Unexpected Windows launcher classpath: $entry")
					}
					check(app.resolve(relative).isFile) { "Packaged classpath entry is missing: $relative" }
					URI(null, null, "./$relative", null).toASCIIString()
				}
				val manifest = Manifest().apply {
					mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
					mainAttributes[Attributes.Name.CLASS_PATH] = paths.joinToString(" ")
				}
				val classpathJar = "psd2live-classpath.jar"
				JarOutputStream(app.resolve(classpathJar).outputStream()).use { jar ->
					jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF").apply { time = 0L })
					manifest.write(jar)
					jar.closeEntry()
				}
				val first = lines.indexOf(entries.first())
				config.writeText(lines.mapIndexedNotNull { index, line ->
					when {
						index == first -> "app.classpath=${prefix}$classpathJar"
						line.startsWith("app.classpath=") -> null
						else -> line
					}
				}.joinToString("\n", postfix = "\n"))
			}
		}
}

// JDK 25 AOT Cache (JEP 483 / 514 / 515): train a startup AOT cache on the packaged app image's own
// runtime and classpath so cold launches reuse pre-linked classes and method profiles. Runs with
// -XX:AOTMode=auto so any runtime mismatch falls back cleanly. Opt out with -Ppsd2live.aotCache=false.
afterEvaluate {
	val aotEnabled = providers.gradleProperty("psd2live.aotCache").map { it != "false" }.orElse(true)
	val packageName = compose.desktop.application.nativeDistributions.packageName!!
	val currentHostOs = hostOs
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
		.matching { it.name in setOf("createDistributable", "createReleaseDistributable") }.configureEach {
			val name = packageName
			val imageDir = destinationDir.dir(if (currentHostOs == "macos") "$name.app" else name)
			inputs.property("aotCache", aotEnabled)
			doLast {
				if (!aotEnabled.get()) return@doLast
				val root = imageDir.get().asFile
				val (javaBin, appDir) = when (currentHostOs) {
					"windows" -> root.resolve("runtime/bin/java.exe") to root.resolve("app")
					"macos" -> root.resolve("Contents/runtime/Contents/Home/bin/java") to root.resolve("Contents/app")
					else -> root.resolve("lib/runtime/bin/java") to root.resolve("lib/app")
				}
				val cfg = appDir.resolve("$name.cfg")
				if (!javaBin.isFile || !cfg.isFile) return@doLast
				fun expandCfgValue(raw: String): String {
					val unquoted = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
					return unquoted
						.replace("\$APPDIR", appDir.absolutePath)
						.replace("\$ROOTDIR", root.absolutePath)
				}
				val lines = cfg.readLines()
				val rawJavaOpts = lines.filter { it.startsWith("java-options=") }
					.map { expandCfgValue(it.removePrefix("java-options=")) }
					.filterNot { it.startsWith("-XX:AOT") }
				val classpath = lines.filter { it.startsWith("app.classpath=") }
					.map { expandCfgValue(it.removePrefix("app.classpath=")) }
					.filter { it.isNotBlank() }
					.joinToString(File.pathSeparator)
				val mainClass = lines.firstOrNull { it.startsWith("app.mainclass=") }
					?.removePrefix("app.mainclass=")?.let(::expandCfgValue)?.takeIf { it.isNotBlank() }
					?: return@doLast
				if (classpath.isBlank()) return@doLast
				val aotFile = appDir.resolve("psd2live.aot")
				aotFile.delete()
				val cmd = listOf(javaBin.absolutePath) + rawJavaOpts + listOf(
					"-XX:AOTCacheOutput=${aotFile.absolutePath}",
					"-cp", classpath,
					mainClass,
					"--aot-train",
				)
				val (exit, output) = try {
					val process = ProcessBuilder(cmd).directory(appDir).redirectErrorStream(true).start()
					val text = process.inputStream.bufferedReader().readText()
					process.waitFor() to text
				} catch (e: Exception) {
					aotFile.delete()
					logger.warn("Skipping AOT cache generation (could not run bundled java): ${e.message}")
					return@doLast
				}
				if (exit == 0 && aotFile.isFile && aotFile.length() > 0L) {
					val filtered = lines.filterNot { it.startsWith("java-options=-XX:AOT") }
					val updated = buildList {
						var inserted = false
						for (line in filtered) {
							add(line)
							if (!inserted && line == "[JavaOptions]") {
								add("java-options=-XX:AOTMode=auto")
								add("java-options=-XX:AOTCache=\$APPDIR/psd2live.aot")
								inserted = true
							}
						}
						if (!inserted) {
							add("[JavaOptions]")
							add("java-options=-XX:AOTMode=auto")
							add("java-options=-XX:AOTCache=\$APPDIR/psd2live.aot")
						}
					}
					cfg.writeText(updated.joinToString("\n", postfix = "\n"))
					logger.lifecycle("Generated JDK 25 AOT cache: ${aotFile.name} (${aotFile.length() / 1024} KB)")
				} else {
					aotFile.delete()
					logger.warn("Skipping AOT cache generation (exit $exit): ${output.take(400)}")
				}
			}
		}
}

// The released Windows app runs on the JetBrains Runtime: its custom title bar keeps the main window's native frame
// (maximize, Snap, resize edges) under the app's own title bar. Other JDKs still build, test and run it, with the bar
// drawn whole on an undecorated window, but a Windows package made on one would ship that.
// -Ppsd2live.allowNonJbr=true packages anyway. macOS packageDmg uses whatever JDK runs Gradle: the Swift shell keeps
// the system window frame, so the runtime does not have to be JBR.
afterEvaluate {
	val currentHostOs = hostOs
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
		val home = javaHome
		val allowed = providers.gradleProperty("psd2live.allowNonJbr").map { it == "true" }.orElse(false)
		doFirst {
			val release = File(home.get(), "release")
			val implementor = if (release.isFile) release.readLines().firstOrNull { it.startsWith("IMPLEMENTOR=") }.orEmpty() else ""
			if ("JetBrains" !in implementor && !allowed.get() && currentHostOs != "macos") throw GradleException(
				"Packaging needs the JetBrains Runtime 25 SDK (JBR with jpackage), not ${home.get()} ($implementor). " +
					"Point JAVA_HOME at one, or pass -Ppsd2live.allowNonJbr=true to package with this JDK.")
		}
	}
}

val windowsLauncherExe = file("packaging/windows/launcher/target/release/p2l-launcher.exe")
val buildWindowsLauncher = tasks.register<Exec>("buildWindowsLauncher") {
	group = "build"
	description = "Builds the zero-dependency native Windows console launcher for p2l / p2l-desktop / p2l-cli / p2l-mcp."
	val launcherDir = file("packaging/windows/launcher")
	val isWindowsHost = hostOs == "windows"
	onlyIf {
		isWindowsHost &&
			runCatching { ProcessBuilder("cargo", "--version").start().waitFor() == 0 }.getOrDefault(false)
	}
	workingDir = launcherDir
	commandLine("cargo", "build", "--release")
	inputs.file("packaging/windows/launcher/Cargo.toml")
	inputs.dir("packaging/windows/launcher/src")
	outputs.file(windowsLauncherExe)
}

// Windows installer (packageExe): Inno Setup packs the app image with packaging/windows/psd2live.iss, which installs
// in place, goes back to the installed folder on an upgrade and replaces the MSI packages of 3.1.x and earlier.
// ISCC.exe is found from -Ppsd2live.iscc, the ISCC environment variable or Inno Setup 6's default install folders.
if (hostOs == "windows") afterEvaluate {
	val distributions = compose.desktop.application.nativeDistributions
	val packageName = distributions.packageName!!
	val utf8Manifest = file("packaging/windows/utf8.manifest")
	val currentArch = if (hostArm) "arm64" else "x64"
	val launcherBinary = windowsLauncherExe
	tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
		.matching { it.name in setOf("createDistributable", "createReleaseDistributable") }.configureEach {
			dependsOn(buildWindowsLauncher)
			val image = destinationDir.dir(packageName)
			val name = packageName
			val manifestFile = utf8Manifest
			val arch = currentArch
			inputs.file(manifestFile)
			inputs.files(fileTree("packaging/windows/launcher/target/release") { include("p2l-launcher.exe") })
			doLast {
				// Both launchers locate DLLs via narrow Windows APIs before the JVM starts.
				val sdkBin = File(System.getenv("ProgramFiles(x86)"), "Windows Kits/10/bin")
				val mt = (System.getenv("PATH").split(File.pathSeparator).map { File(it, "mt.exe") } +
					sdkBin.listFiles().orEmpty().sortedByDescending { it.name }.flatMap {
						listOf(it.resolve("$arch/mt.exe"), it.resolve("x86/mt.exe"))
					}).firstOrNull { it.isFile } ?: error("Windows packaging requires mt.exe from the Windows SDK.")
				fun runMt(vararg args: String) {
					val process = ProcessBuilder(listOf(mt.absolutePath) + args).redirectErrorStream(true).start()
					val output = process.inputStream.bufferedReader().readText()
					val exit = process.waitFor()
					if (exit != 0) throw GradleException("mt.exe failed (exit $exit): $output")
				}
				for (relative in listOf("$name.exe", "runtime/bin/java.exe")) {
					val target = image.get().asFile.resolve(relative)
					val patched = temporaryDir.resolve("patched.exe")
					val existing = temporaryDir.resolve("launcher.manifest")
					target.copyTo(patched, overwrite = true)
					patched.setWritable(true)
					runMt("-nologo", "-inputresource:$patched;#1", "-out:$existing")
					runMt("-nologo", "-manifest", existing.absolutePath, manifestFile.absolutePath, "-outputresource:$patched;#1")
					target.setWritable(true)
					Files.move(patched.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
				}
				// Console CLI shim so `psd2live` on PATH attaches stdout/stderr/exit codes to terminals
				// (PSD2Live.exe is a GUI-subsystem launcher) while bare `psd2live` opens the GUI cleanly.
				// Derive JVM options and ordered classpath directly from app/PSD2Live.cfg so bundled
				// resources (p2l_runtime.dll, mcp_proxy.py), Skiko natives, and JDK 25 AOT
				// cache validation match the packaged GUI launcher identically.
				val rootDir = image.get().asFile
				val appDir = rootDir.resolve("app")
				val cfgFile = appDir.resolve("$name.cfg")
				fun unquoteCfg(raw: String): String =
					if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
				fun cfgToCmdOpt(raw: String): String =
					unquoteCfg(raw.trim())
						.replace("\$APPDIR/", "%APPDIR%\\")
						.replace("\$ROOTDIR/", "%ROOT%\\")
						.replace("\$APPDIR", "%APPDIR%")
						.replace("\$ROOTDIR", "%ROOT%")
				fun cfgToCmdPath(raw: String): String = cfgToCmdOpt(raw).replace('/', '\\')
				fun quoteCmdArg(arg: String): String =
					if (arg.any { it.isWhitespace() || it in "=;()&|<>^%" }) "\"$arg\"" else arg
				val cfgLines = if (cfgFile.isFile) cfgFile.readLines() else emptyList()
				val mainClass = cfgLines.firstOrNull { it.startsWith("app.mainclass=") }
					?.removePrefix("app.mainclass=")?.let(::unquoteCfg)?.takeIf { it.isNotBlank() }
					?: "io.github.psd2live.MainKt"
				val cfgClasspath = cfgLines.filter { it.startsWith("app.classpath=") }
					.map { cfgToCmdPath(it.removePrefix("app.classpath=")) }
					.filter { it.isNotBlank() }
				val cpExpr = when {
					cfgClasspath.isNotEmpty() -> cfgClasspath.joinToString(";")
					appDir.resolve("psd2live-classpath.jar").isFile -> "%APPDIR%\\psd2live-classpath.jar"
					else -> {
						val mainJar = appDir.listFiles { f -> f.isFile && f.name.startsWith("psd2live-") && f.extension == "jar" }
							?.map { it.name }?.sorted()?.firstOrNull()
						if (mainJar != null) "%APPDIR%\\$mainJar;%APPDIR%\\*" else "%APPDIR%\\*"
					}
				}
				val parsedJvmOpts = cfgLines.filter { it.startsWith("java-options=") }
					.map { cfgToCmdOpt(it.removePrefix("java-options=")) }
					.filter { it.isNotBlank() && !it.startsWith("-XX:AOT") && !it.startsWith("-Djpackage.app-path=") }
					.toMutableList()
				val requiredDefaults = listOf(
					"-XX:+UseG1GC",
					"-XX:MaxGCPauseMillis=15",
					"-XX:+UseCompactObjectHeaders",
					"-XX:MaxRAMPercentage=50",
					"--enable-native-access=ALL-UNNAMED",
					"--sun-misc-unsafe-memory-access=allow",
					"-Dfile.encoding=UTF-8",
					"-Dsun.java2d.uiScale.enabled=true",
					"-Dcompose.application.resources.dir=%APPDIR%\\resources",
					"-Dskiko.library.path=%APPDIR%",
					"-Dcompose.application.configure.swing.globals=true",
				)
				for (opt in requiredDefaults) {
					val prefix = opt.substringBefore('=')
					val exists = if ('=' in opt) parsedJvmOpts.any { it.startsWith("$prefix=") } else opt in parsedJvmOpts
					if (!exists) parsedJvmOpts.add(opt)
				}
				parsedJvmOpts.add("-Djpackage.app-path=%ROOT%\\$name.exe")
				val commonJvm = parsedJvmOpts.joinToString(" ", transform = ::quoteCmdArg)
				val binDir = rootDir.resolve("bin").apply { mkdirs() }
				val cmdBody = "@echo off\r\n" +
					"setlocal DisableDelayedExpansion\r\n" +
					"for %%I in (\"%~dp0..\") do set \"ROOT=%%~fI\"\r\n" +
					"if \"%~d1\"==\"\" goto :check_empty\r\n" +
					"goto :run_cli\r\n" +
					":check_empty\r\n" +
					"if [%1]==[] goto :launch_gui\r\n" +
					"goto :run_cli\r\n" +
					":launch_gui\r\n" +
					"start \"\" \"%ROOT%\\$name.exe\"\r\n" +
					"exit /b %ERRORLEVEL%\r\n" +
					":run_cli\r\n" +
					"set \"APPDIR=%ROOT%\\app\"\r\n" +
					"if exist \"%APPDIR%\\psd2live.aot\" goto :run_aot\r\n" +
					"\"%ROOT%\\runtime\\bin\\java.exe\" $commonJvm -cp \"$cpExpr\" $mainClass %*\r\n" +
					"exit /b %ERRORLEVEL%\r\n" +
					":run_aot\r\n" +
					"\"%ROOT%\\runtime\\bin\\java.exe\" $commonJvm \"-XX:AOTMode=auto\" \"-XX:AOTCache=%APPDIR%\\psd2live.aot\" -cp \"$cpExpr\" $mainClass %*\r\n" +
					"exit /b %ERRORLEVEL%\r\n"
				binDir.resolve("psd2live.cmd").writeText(cmdBody, Charsets.UTF_8)
				if (launcherBinary.isFile) {
					for (exeName in listOf("p2l.exe", "p2l-desktop.exe", "p2l-cli.exe", "p2l-mcp.exe")) {
						launcherBinary.copyTo(binDir.resolve(exeName), overwrite = true)
					}
				} else {
					binDir.resolve("p2l.cmd").writeText(cmdBody, Charsets.UTF_8)
					binDir.resolve("p2l-desktop.cmd").writeText(
						"@echo off\r\nsetlocal\r\nfor %%I in (\"%~dp0..\") do set \"ROOT=%%~fI\"\r\nstart \"\" \"%ROOT%\\$name.exe\" %*\r\n",
						Charsets.UTF_8,
					)
					binDir.resolve("p2l-cli.cmd").writeText(
						"@echo off\r\nsetlocal DisableDelayedExpansion\r\nfor %%I in (\"%~dp0..\") do set \"ROOT=%%~fI\"\r\nset \"APPDIR=%ROOT%\\app\"\r\n\"%ROOT%\\runtime\\bin\\java.exe\" $commonJvm -Djava.awt.headless=true -cp \"$cpExpr\" io.github.psd2live.HeadlessMainKt %*\r\nexit /b %ERRORLEVEL%\r\n",
						Charsets.UTF_8,
					)
					binDir.resolve("p2l-mcp.cmd").writeText(
						"@echo off\r\ncall \"%~dp0p2l.cmd\" mcp %*\r\nexit /b %ERRORLEVEL%\r\n",
						Charsets.UTF_8,
					)
				}
			}
		}
	val createDistributable = tasks.named<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>("createDistributable")
	val packageExe = tasks.register<Exec>("packageExe") {
		group = "compose desktop"
		description = "Builds the Windows .exe installer from the app image with Inno Setup."
		dependsOn(createDistributable)
		val appImage = createDistributable.get().destinationDir.dir(distributions.packageName!!)
		val script = file("packaging/windows/psd2live.iss")
		val dest = layout.buildDirectory.dir("compose/binaries/main/exe")
		inputs.dir(appImage); inputs.file(script)
		outputs.dir(dest)
		val iscc = sequenceOf(
			findProperty("psd2live.iscc")?.toString(),
			System.getenv("ISCC"),
			System.getenv("ProgramFiles(x86)")?.let { "$it/Inno Setup 6/ISCC.exe" },
			System.getenv("ProgramFiles")?.let { "$it/Inno Setup 6/ISCC.exe" },
			System.getenv("LOCALAPPDATA")?.let { "$it/Programs/Inno Setup 6/ISCC.exe" },
		).filterNotNull().map(::File).firstOrNull(File::isFile)
		executable = iscc?.path ?: "ISCC.exe"
		args("/Qp", "/DAppVersion=${distributions.packageVersion}", "/DAppImage=${appImage.get().asFile}",
			"/DOutputDir=${dest.get().asFile}", "/DIconFile=${distributions.windows.iconFile.get().asFile}",
			"/DArch=${if (hostArm) "arm64" else "x64"}", script)
		doFirst { dest.get().asFile.deleteRecursively() }
	}
	tasks.named("packageDistributionForCurrentOS") { dependsOn(packageExe) }
}

// macOS disk image (packageDmg): the Swift shell in packaging/macos replaces the jpackage launcher and keeps the
// runtime that createDistributable bundled. The image matches the machine that builds it (Apple silicon or Intel).
if (hostOs == "macos") afterEvaluate {
	val distributions = compose.desktop.application.nativeDistributions
	val createDistributable = tasks.named<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>("createDistributable")
	val packageDmg = tasks.register<Exec>("packageDmg") {
		group = "compose desktop"
		description = "Builds a macOS .dmg whose app is the Swift shell around the bundled runtime."
		dependsOn(createDistributable)
		val script = file("packaging/macos/build-dmg.sh")
		val image = createDistributable.get().destinationDir.dir("${distributions.packageName}.app")
		val arch = if (hostArm) "arm64" else "x86_64"
		val dmg = layout.buildDirectory.file("PSD2Live-${project.version}-macos-$arch.dmg")
		inputs.file(script)
		inputs.files("packaging/macos/launch.c", "packaging/macos/main.swift", "src/main/resources/icons/psd2live-macos.png")
		inputs.dir(image)
		outputs.file(dmg)
		commandLine("bash", script.absolutePath, "--image", image.get().asFile.absolutePath, "--version", project.version.toString())
	}
	tasks.named("packageDistributionForCurrentOS") { dependsOn(packageDmg) }
}

afterEvaluate {
	// The run-gui scripts build through Gradle but start the JVM themselves from these files. Under
	// `gradlew run` the app is a child of the daemon, outside the terminal's process group, so Ctrl+C
	// only reaches it through Gradle's cancellation (and cmd's "Terminate batch job" prompt on Windows).
	val run = tasks.getByName<JavaExec>("run")
	tasks.register("writeRunArgs") {
		group = "compose desktop"
		description = "Builds the app and writes the java launcher and argument file used by run-gui scripts."
		dependsOn(run.taskDependencies)
		val runDir = layout.buildDirectory.dir("run")
		val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
		val runClasspath = run.classpath
		val runMainClass = run.mainClass
		val runLauncher = run.javaLauncher
		// Gradle adds its daemon's locale; a direct launch should see the user's own.
		val runJvmArgs = run.allJvmArgs.filterNot { arg -> listOf("-Duser.country", "-Duser.language", "-Duser.variant").any(arg::startsWith) }
		doLast {
			val dir = runDir.get().asFile.apply { mkdirs() }
			fun quote(arg: String) = "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
			// Launch from a content-named copy of the app jar: a build while the app runs rewrites
			// build/libs, and classes loaded lazily from the rewritten jar fail (Windows refuses the
			// rewrite instead). Old copies go once nothing holds them; Windows keeps the open one.
			val jar = jarFile.get().asFile
			val hash = MessageDigest.getInstance("SHA-256").digest(jar.readBytes())
				.joinToString("") { "%02x".format(it) }.take(16)
			val snapshot = dir.resolve("app-$hash.jar")
			if (!snapshot.exists()) {
				val partial = dir.resolve("${snapshot.name}.${ProcessHandle.current().pid()}.tmp")
				jar.copyTo(partial, overwrite = true)
				Files.move(partial.toPath(), snapshot.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
			dir.listFiles { file -> file.name.startsWith("app-") && file != snapshot }?.forEach { it.delete() }
			val classpath = runClasspath.files.map { if (it == jar) snapshot else it }
			val args = runJvmArgs + listOf("-cp", classpath.joinToString(File.pathSeparator), runMainClass.get())
			dir.resolve("jvm.args").writeText(args.joinToString("\n", postfix = "\n") { quote(it) })
			dir.resolve("java").writeText(runLauncher.get().executablePath.asFile.absolutePath)
		}
	}

	tasks.findByName("compileTestKotlin")?.enabled = true
	tasks.findByName("test")?.enabled = true
}

// A standalone worker example; only the explicit task builds/distributes this source set.
val pluginExample = sourceSets.create("pluginExample")
kotlin.sourceSets.getByName("pluginExample").kotlin.srcDir("examples/plugins/kotlin")
configurations[pluginExample.implementationConfigurationName].extendsFrom(configurations["implementation"])
tasks.register<Jar>("buildPluginExample") {
    dependsOn(tasks.named(pluginExample.classesTaskName))
    archiveFileName.set("worker.jar")
    destinationDirectory.set(layout.buildDirectory.dir("plugin-example"))
    manifest { attributes["Main-Class"] = "examples.plugins.Worker" }
    from(pluginExample.output)
    from({ configurations[pluginExample.runtimeClasspathConfigurationName].filter {
        it.name.startsWith("kotlin-stdlib") || it.name.startsWith("kotlinx-serialization-") || it.name.startsWith("annotations-")
    }.map { zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}

// ---------------------------------------------------------------------------
// Headless CLI / MCP distribution (no Compose, Skiko, LWJGL, or desktop UI)
// ---------------------------------------------------------------------------
fun Configuration.excludeDesktopUiDeps() {
	exclude(group = "org.jetbrains.compose")
	exclude(group = "org.jetbrains.compose.runtime")
	exclude(group = "org.jetbrains.compose.foundation")
	exclude(group = "org.jetbrains.compose.ui")
	exclude(group = "org.jetbrains.compose.material")
	exclude(group = "org.jetbrains.compose.material3")
	exclude(group = "org.jetbrains.compose.animation")
	exclude(group = "org.jetbrains.compose.desktop")
	exclude(group = "org.jetbrains.skiko")
	exclude(group = "org.lwjgl")
	exclude(group = "org.jetbrains.runtime", module = "jbr-api")
	exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-swing")
	exclude(group = "androidx.compose.runtime")
	exclude(group = "androidx.compose.ui")
	exclude(group = "androidx.compose.foundation")
	exclude(group = "androidx.collection")
	exclude(group = "androidx.annotation")
	exclude(group = "androidx.lifecycle")
}

fun Configuration.configureHeadlessRuntime(keepOnlyHostNatives: Boolean) {
	extendsFrom(configurations.runtimeClasspath.get())
	isCanBeConsumed = false
	isCanBeResolved = true
	attributes {
		attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
		attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
		attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
		attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM))
		attribute(hostNativesOnly, keepOnlyHostNatives)
	}
	excludeDesktopUiDeps()
}

val headlessFatRuntime = configurations.create("headlessFatRuntime") {
	configureHeadlessRuntime(keepOnlyHostNatives = false)
}

val headlessHostRuntime = configurations.create("headlessHostRuntime") {
	configureHeadlessRuntime(keepOnlyHostNatives = true)
}

abstract class BuildHeadlessFatJar : DefaultTask() {
	@get:InputFile
	abstract val appJar: RegularFileProperty

	@get:InputFiles
	@get:Classpath
	abstract val dependencyJars: ConfigurableFileCollection

	@get:OutputFile
	abstract val outputJar: RegularFileProperty

	@TaskAction
	fun buildJar() {
		val outFile = outputJar.get().asFile
		outFile.parentFile.mkdirs()
		val manifest = Manifest().apply {
			mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
			mainAttributes[Attributes.Name.MAIN_CLASS] = "io.github.psd2live.HeadlessMainKt"
			mainAttributes[Attributes.Name("Enable-Native-Access")] = "ALL-UNNAMED"
		}
		val excludedPrefixes = listOf(
			"io/github/psd2live/ui/",
			"io/github/psd2live/render/",
			"io/github/psd2live/MainKt",
			"io/github/psd2live/ExitWatchdog",
			"io/github/psd2live/FreezeWatchdog",
			"io/github/psd2live/application/RenderPreviewBridge",
			"icons/",
			"manual/",
		)
		val zstdNativePattern = Regex("(?:aix|darwin|freebsd|linux|win)/[^/]+/.*")
		val keptZstdNativePrefixes = listOf(
			"win/amd64/",
			"win/aarch64/",
			"linux/amd64/",
			"linux/aarch64/",
			"darwin/x86_64/",
			"darwin/aarch64/",
		)
		val services = LinkedHashMap<String, LinkedHashSet<String>>()
		val written = HashSet<String>()
		val appJarFile = appJar.get().asFile
		val depJarFiles = dependencyJars.files.filter { it.isFile && it.name.endsWith(".jar") }.sortedBy { it.name }
		val allJars = listOf(appJarFile) + depJarFiles

		// Map dependency JARs by SHA-256 so every bundled algorithm-plugins/*/plugin.json payload
		// (whose standalone thin JAR disappears once merged into a single fat JAR) is embedded once
		// under algorithm-plugins/blobs/<sha256> and verified at build time.
		val hex = HexFormat.of()
		val jarsBySha256 = LinkedHashMap<String, File>(depJarFiles.size)
		for (depJar in depJarFiles) {
			val digest = hex.formatHex(MessageDigest.getInstance("SHA-256").digest(depJar.readBytes()))
			jarsBySha256.putIfAbsent(digest, depJar)
		}
		val requiredPluginBlobs = LinkedHashMap<String, File>()
		ZipFile(appJarFile).use { appZip ->
			val indexEntry = appZip.getEntry("algorithm-plugins/index.txt")
				?: throw GradleException("Missing algorithm-plugins/index.txt in ${appJarFile.name}")
			val slugs = appZip.getInputStream(indexEntry).bufferedReader(Charsets.UTF_8).readLines()
				.map { it.trim() }.filter { it.isNotEmpty() }
			if (slugs.isEmpty()) {
				throw GradleException("Empty algorithm-plugins/index.txt in ${appJarFile.name}")
			}
			val slurper = groovy.json.JsonSlurper()
			for (slug in slugs) {
				val manifestPath = "algorithm-plugins/$slug/plugin.json"
				val manifestEntry = appZip.getEntry(manifestPath)
					?: throw GradleException("Missing bundled plugin manifest $manifestPath in ${appJarFile.name}")
				val manifestJson = appZip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
				val parsed = slurper.parseText(manifestJson) as? Map<*, *>
					?: throw GradleException("Invalid JSON object in $manifestPath")
				val files = (parsed["files"] as? Map<*, *>).orEmpty()
				if (files.isEmpty()) {
					throw GradleException("Bundled plugin manifest $manifestPath declares no files")
				}
				for ((rawName, rawDigest) in files) {
					val relName = rawName.toString()
					val expectedDigest = rawDigest.toString().lowercase()
					val embeddedDirectly = appZip.getEntry("algorithm-plugins/$slug/$relName") != null ||
						appZip.getEntry("algorithm-plugins/shared/$relName") != null
					if (!embeddedDirectly) {
						val sourceJar = jarsBySha256[expectedDigest]
							?: throw GradleException(
								"Bundled algorithm plugin '$slug' references '$relName' (sha256=$expectedDigest), " +
									"which is absent from both app resources and headless dependencyJars"
							)
						requiredPluginBlobs[expectedDigest] = sourceJar
					}
				}
			}
		}

		JarOutputStream(outFile.outputStream().buffered(), manifest).use { jos ->
			for (jarFile in allJars) {
				if (!jarFile.isFile || !jarFile.name.endsWith(".jar")) continue
				val isApp = jarFile == appJarFile
				val isZstd = jarFile.name.startsWith("zstd-jni-")
				ZipFile(jarFile).use { zip ->
					val entries = zip.entries()
					while (entries.hasMoreElements()) {
						val entry = entries.nextElement()
						val name = entry.name
						if (entry.isDirectory) continue
						if (name == "META-INF/MANIFEST.MF" || name == "module-info.class" || name.endsWith("/module-info.class")) continue
						if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA"))) continue
						if (isApp && excludedPrefixes.any { name.startsWith(it) }) continue
						if (isZstd && zstdNativePattern.matches(name) && keptZstdNativePrefixes.none { name.startsWith(it) }) continue
						if (name.startsWith("META-INF/services/")) {
							val lines = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readLines()
								.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
							if (lines.isNotEmpty()) {
								services.getOrPut(name) { LinkedHashSet() }.addAll(lines)
							}
							continue
						}
						if (!written.add(name)) continue
						val outEntry = JarEntry(name).apply { time = 0L }
						jos.putNextEntry(outEntry)
						zip.getInputStream(entry).use { it.copyTo(jos) }
						jos.closeEntry()
					}
				}
			}
			for ((digest, blobJar) in requiredPluginBlobs.toSortedMap()) {
				val blobEntryName = "algorithm-plugins/blobs/$digest"
				if (!written.add(blobEntryName)) continue
				val outEntry = JarEntry(blobEntryName).apply { time = 0L }
				jos.putNextEntry(outEntry)
				blobJar.inputStream().buffered().use { it.copyTo(jos) }
				jos.closeEntry()
			}
			for ((serviceName, providers) in services.toSortedMap()) {
				val outEntry = JarEntry(serviceName).apply { time = 0L }
				jos.putNextEntry(outEntry)
				jos.write((providers.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
				jos.closeEntry()
			}
		}
	}
}

val headlessFatJar = tasks.register<BuildHeadlessFatJar>("headlessFatJar") {
	group = "distribution"
	description = "Builds a cross-platform headless CLI/MCP fat JAR without Compose, Skiko, or LWJGL."
	dependsOn(tasks.named("jar"))
	appJar.set(tasks.named<Jar>("jar").flatMap { it.archiveFile })
	dependencyJars.from(headlessFatRuntime)
	outputJar.set(layout.buildDirectory.file("distributions/PSD2Live-${project.version}-headless.jar"))
}

val headlessHostJar = tasks.register<BuildHeadlessFatJar>("headlessHostJar") {
	group = "distribution"
	description = "Builds a host-native headless CLI/MCP JAR for portable bundling."
	dependsOn(tasks.named("jar"))
	appJar.set(tasks.named<Jar>("jar").flatMap { it.archiveFile })
	dependencyJars.from(headlessHostRuntime)
	outputJar.set(layout.buildDirectory.file("headless/psd2live-headless.jar"))
}

val headlessRuntime = tasks.register<Exec>("headlessRuntime") {
	group = "distribution"
	description = "Creates a minimal jlink JRE image for the headless CLI/MCP portable distribution."
	val runtimeDir = layout.buildDirectory.dir("headless/runtime")
	val jdkHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }.map { it.metadata.installationPath }
	val jlinkRel = if (hostOs == "windows") "bin/jlink.exe" else "bin/jlink"
	outputs.dir(runtimeDir)
	doFirst {
		runtimeDir.get().asFile.deleteRecursively()
		val jlink = jdkHome.get().file(jlinkRel).asFile.absolutePath
		commandLine(
			jlink,
			"--add-modules",
			"java.base,java.desktop,java.logging,java.management,java.net.http,java.prefs,java.xml,jdk.crypto.ec,jdk.unsupported",
			"--strip-debug",
			"--no-header-files",
			"--no-man-pages",
			"--compress=zip-9",
			"--output",
			runtimeDir.get().asFile.absolutePath,
		)
	}
}

val headlessStage = tasks.register("headlessStage") {
	group = "distribution"
	description = "Stages the headless portable directory (runtime, headless JAR, native p2l_runtime, launcher scripts, mcp_proxy.py)."
	dependsOn(headlessHostJar, headlessRuntime, buildWindowsLauncher, buildRuntime, fetchPrebuiltRuntime)
	val stageDir = layout.buildDirectory.dir("headless/stage/PSD2Live-headless")
	val jarFile = headlessHostJar.flatMap { it.outputJar }
	val runtimeDir = layout.buildDirectory.dir("headless/runtime")
	val proxyFile = layout.projectDirectory.file("tools/mcp_proxy.py")
	val launcherBinary = windowsLauncherExe
	val nativeRuntimeLib = runtimeLibrary
	val currentOs = hostOs
	inputs.file(jarFile)
	inputs.dir(runtimeDir)
	inputs.file(proxyFile)
	if (hostOs == "windows") {
		inputs.files(fileTree("packaging/windows/launcher/target/release") { include("p2l-launcher.exe") })
	}
	outputs.dir(stageDir)
	doLast {
		val root = stageDir.get().asFile
		root.deleteRecursively()
		root.mkdirs()
		runtimeDir.get().asFile.copyRecursively(root.resolve("runtime"), overwrite = true)
		val appDir = root.resolve("app").apply { mkdirs() }
		jarFile.get().asFile.copyTo(appDir.resolve("psd2live-headless.jar"), overwrite = true)
		if (nativeRuntimeLib.isFile) {
			nativeRuntimeLib.copyTo(appDir.resolve(nativeRuntimeLib.name), overwrite = true)
		}
		proxyFile.asFile.copyTo(root.resolve("mcp_proxy.py"), overwrite = true)
		val binDir = root.resolve("bin").apply { mkdirs() }
		val batBody = "@echo off\r\n" +
			"setlocal\r\n" +
			"set \"DIR=%~dp0..\"\r\n" +
			"\"%DIR%\\runtime\\bin\\java.exe\" -Djava.awt.headless=true -Dpsd2live.runtime.dir=\"%DIR%\\app\" --enable-native-access=ALL-UNNAMED -jar \"%DIR%\\app\\psd2live-headless.jar\" %*\r\n"
		binDir.resolve("psd2live-headless.bat").writeText(batBody, Charsets.UTF_8)
		if (currentOs == "windows" && launcherBinary.isFile) {
			for (exeName in listOf("p2l.exe", "p2l-cli.exe", "p2l-mcp.exe")) {
				launcherBinary.copyTo(binDir.resolve(exeName), overwrite = true)
			}
		} else if (currentOs == "windows") {
			binDir.resolve("p2l.cmd").writeText(batBody, Charsets.UTF_8)
			binDir.resolve("p2l-cli.cmd").writeText(batBody, Charsets.UTF_8)
			binDir.resolve("p2l-mcp.cmd").writeText(
				"@echo off\r\nsetlocal\r\nset \"DIR=%~dp0..\"\r\n\"%DIR%\\runtime\\bin\\java.exe\" -Djava.awt.headless=true -Dpsd2live.runtime.dir=\"%DIR%\\app\" --enable-native-access=ALL-UNNAMED -jar \"%DIR%\\app\\psd2live-headless.jar\" mcp %*\r\n",
				Charsets.UTF_8,
			)
		}
		val shBody = "#!/usr/bin/env sh\n" +
			"set -eu\n" +
			"DIR=\"\$(CDPATH= cd -- \"\$(dirname -- \"\$0\")/..\" && pwd)\"\n" +
			"exec \"\$DIR/runtime/bin/java\" -Djava.awt.headless=true -Dpsd2live.runtime.dir=\"\$DIR/app\" --enable-native-access=ALL-UNNAMED -jar \"\$DIR/app/psd2live-headless.jar\" \"\$@\"\n"
		for (shName in listOf("psd2live-headless", "p2l", "p2l-cli")) {
			val sh = binDir.resolve(shName)
			sh.writeText(shBody, Charsets.UTF_8)
			sh.setExecutable(true, false)
		}
		val mcpSh = binDir.resolve("p2l-mcp")
		mcpSh.writeText(
			"#!/usr/bin/env sh\n" +
				"set -eu\n" +
				"DIR=\"\$(CDPATH= cd -- \"\$(dirname -- \"\$0\")/..\" && pwd)\"\n" +
				"exec \"\$DIR/runtime/bin/java\" -Djava.awt.headless=true -Dpsd2live.runtime.dir=\"\$DIR/app\" --enable-native-access=ALL-UNNAMED -jar \"\$DIR/app/psd2live-headless.jar\" mcp \"\$@\"\n",
			Charsets.UTF_8,
		)
		mcpSh.setExecutable(true, false)
		// Ensure bundled java binaries remain executable on Unix.
		root.resolve("runtime/bin").listFiles()?.forEach { it.setExecutable(true, false) }
	}
}

val headlessPortable = if (hostOs == "windows") {
	val arch = if (hostArm) "arm64" else "x64"
	tasks.register<Zip>("headlessPortable") {
		group = "distribution"
		description = "Packages the headless CLI/MCP portable ZIP for Windows."
		dependsOn(headlessStage)
		from(layout.buildDirectory.dir("headless/stage"))
		destinationDirectory.set(layout.buildDirectory.dir("distributions"))
		archiveFileName.set("PSD2Live-${project.version}-windows-$arch-headless.zip")
	}
} else {
	val arch = when {
		hostArm -> "arm64"
		hostOs == "macos" -> "x86_64"
		else -> "x64"
	}
	tasks.register<Tar>("headlessPortable") {
		group = "distribution"
		description = "Packages the headless CLI/MCP portable tar.gz for $hostOs."
		dependsOn(headlessStage)
		compression = Compression.GZIP
		from(layout.buildDirectory.dir("headless/stage")) {
			eachFile {
				if (path.endsWith("/bin/psd2live-headless") ||
					path.endsWith("/bin/p2l") ||
					path.endsWith("/bin/p2l-cli") ||
					path.endsWith("/bin/p2l-mcp") ||
					path.contains("/runtime/bin/")) {
					permissions { unix("rwxr-xr-x") }
				}
			}
		}
		destinationDirectory.set(layout.buildDirectory.dir("distributions"))
		archiveFileName.set("PSD2Live-${project.version}-$hostOs-$arch-headless.tar.gz")
	}
}
