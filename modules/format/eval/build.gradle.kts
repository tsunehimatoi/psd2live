// PSD2Live runtime bindings (MIT): the Rust runtime (runtime/) through the JDK Foreign Function & Memory API,
// as a GeometryEvaluator and a player. Must not depend on any GPL module.
plugins {
	kotlin("jvm")
}

kotlin {
	jvmToolchain(25)
	explicitApi()
}

dependencies {
	api(project(":format-compile"))
	testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
	mustRunAfter(":buildRuntime")
	// A runtime built with `cargo build --release` in runtime/; tests that need it skip without it.
	systemProperty("psd2live.runtime.dir", rootProject.file("runtime/target/release").absolutePath)
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.files(rootProject.fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
}
