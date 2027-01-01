import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory

plugins {
	kotlin("jvm")
	kotlin("plugin.serialization")
	`java-test-fixtures`
}

group = rootProject.group
version = rootProject.version

val releaseOptimize: Boolean =
	findProperty("psd2live.releaseOptimize")?.toString()?.equals("true", ignoreCase = true) == true

kotlin {
	jvmToolchain(25)
	compilerOptions {
		if (!releaseOptimize) {
			freeCompilerArgs.add("-Xno-optimize")
		}
	}
}

dependencies {
	api(project(":format-model"))
	api(project(":format-compile"))
	api(project(":format-eval"))
	api(project(":algorithm-api"))
	api(project(":algorithm-worker"))
	api(project(":algorithms:physics"))
	api(project(":algorithms:motion"))
	api(project(":algorithms:swing"))
	api(project(":algorithms:simulation"))
	api(project(":algorithms:geometry"))
	api(project(":algorithms:shadow"))
	api(project(":algorithms:binding"))

	// Neutral rig IR, export framework and targets (see docs/zh/spec/EXPORT_TARGETS.md).
	api(project(":targets:cubism"))
	api(project(":targets:raster"))
	api(project(":targets:psd"))
	api(project(":targets:spine"))
	api(project(":targets:runtime"))
	api(project(":targets:web"))
	api(project(":targets:gltf"))
	api(project(":targets:unity"))
	api(project(":targets:dragonbones"))

	implementation(platform("io.ktor:ktor-bom:3.5.1"))
	implementation("com.github.weisj:jsvg:2.2.0")
	implementation("com.twelvemonkeys.imageio:imageio-webp:3.13.1")
	implementation("com.squareup.okio:okio:3.17.0")
	implementation("com.github.luben:zstd-jni:1.5.7-2")
	api("io.modelcontextprotocol:kotlin-sdk-server:0.15.0")
	implementation("io.ktor:ktor-server-cio")
	implementation("io.ktor:ktor-server-auth")
	implementation("io.ktor:ktor-server-content-negotiation")
	implementation("io.ktor:ktor-server-sse")
	implementation("io.ktor:ktor-serialization-kotlinx-json")
	runtimeOnly("org.slf4j:slf4j-nop:2.0.18")
	api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
	// Tiny pure-JVM WebAssembly interpreter for sandboxed wasm-inprocess-v1 modifier plugins (zero native deps).
	implementation("com.dylibso.chicory:runtime:1.7.5")
	api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

	testFixturesApi(kotlin("test-junit5"))
	testImplementation(kotlin("test"))
}

// Assemble bundled algorithm plugin manifests/resources into :app-core classpath and never embed Cubism binaries.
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
	val appVersion = project.version.toString()
	inputs.property("appVersion", appVersion)
	filesMatching("psd2live/version.properties") { expand("version" to appVersion) }
}

tasks.named<Jar>("jar") {
	exclude("cubism/**")
}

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

val repoRootDir = rootProject.projectDir
tasks.withType<Test>().configureEach {
	workingDir = repoRootDir
	val processors = (Runtime.getRuntime().availableProcessors() / testForks.get()).coerceAtLeast(1)
	jvmArgs("-XX:ActiveProcessorCount=$processors")
	maxHeapSize = providers.gradleProperty("psd2live.testHeap").getOrElse("1536m")
	maxParallelForks = testForks.get()
	systemProperty("java.util.prefs.PreferencesFactory", "io.github.psd2live.testing.MemoryPreferencesFactory")
	systemProperty("user.language", "en")
	systemProperty("user.country", "US")
	systemProperty("psd2live.devArtifacts.dir", layout.buildDirectory.dir("tmp/test-dev-artifacts").get().asFile.absolutePath)
	systemProperty("psd2live.worker.aotCacheDir", layout.buildDirectory.dir("tmp/test-worker-aot-cache").get().asFile.absolutePath)
	systemProperty("psd2live.runtime.dir", rootProject.file("runtime/target/release").absolutePath)
	systemProperty("psd2live.desktopHost.dir", rootProject.file("native/desktop-host/target/release").absolutePath)
	systemProperty("psd2live.sourceRoot", rootProject.projectDir.absolutePath)
}

tasks.test {
	jvmArgs("-XX:TieredStopAtLevel=1")
	mustRunAfter(":buildRuntime", ":buildDesktopHost")
	useJUnitPlatform { excludeTags("plugin-build") }
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.property("gitPluginTest", providers.environmentVariable("PSD2LIVE_PLUGIN_GIT_TEST").orElse("0"))
	inputs.file(rootProject.file("extensions/native-core/plugin.manifest.json"))
	inputs.files(rootProject.fileTree("extensions/native-core/target/release") { include("psd2live-native-core", "psd2live-native-core.exe") })
	inputs.files(rootProject.fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
	inputs.files(rootProject.fileTree("native/desktop-host/target/release") { include(System.mapLibraryName("psd2live_desktop_host")) })
}

val unitTest = tasks.register<Test>("unitTest") {
	group = "verification"
	description = "Runs fast headless unit and contract tests (excludes @Tag(\"integration\") and @Tag(\"plugin-build\"))."
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	jvmArgs("-XX:TieredStopAtLevel=1")
	useJUnitPlatform { excludeTags("plugin-build", "integration") }
}

val integrationTest = tasks.register<Test>("integrationTest") {
	group = "verification"
	description = "Runs @Tag(\"integration\") headless scenario and external worker/plugin integration tests."
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	jvmArgs("-XX:TieredStopAtLevel=1")
	mustRunAfter(":buildRuntime", ":buildDesktopHost")
	useJUnitPlatform {
		includeTags("integration")
		excludeTags("plugin-build")
	}
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.property("gitPluginTest", providers.environmentVariable("PSD2LIVE_PLUGIN_GIT_TEST").orElse("0"))
	inputs.file(rootProject.file("extensions/native-core/plugin.manifest.json"))
	inputs.files(rootProject.fileTree("extensions/native-core/target/release") { include("psd2live-native-core", "psd2live-native-core.exe") })
	inputs.files(rootProject.fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
	inputs.files(rootProject.fileTree("native/desktop-host/target/release") { include(System.mapLibraryName("psd2live_desktop_host")) })
}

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
