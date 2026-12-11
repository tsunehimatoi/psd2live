// PSD2Live runtime target (MIT): the compiled .p2lrt rig the Rust runtime plays.
// Must not depend on any GPL module.
plugins {
	kotlin("jvm")
}

kotlin {
	jvmToolchain(21)
	explicitApi()
}

dependencies {
	api(project(":format-compile"))
	implementation(project(":format-eval"))
	// zstd chunk compression, pure Java (Apache-2.0).
	implementation("io.airlift:aircompressor:0.27")
	testImplementation(kotlin("test"))
	testImplementation("net.java.dev.jna:jna:5.18.0")
}

tasks.withType<Test>().configureEach {
	mustRunAfter(":buildRuntime")
	// A runtime built with `cargo build --release` in runtime/; tests that need it skip without it.
	systemProperty("psd2live.runtime.dir", rootProject.file("runtime/target/release").absolutePath)
	inputs.property("nativeRequired", providers.environmentVariable("PSD2LIVE_NATIVE_REQUIRED").orElse("0"))
	inputs.files(rootProject.fileTree("runtime/target/release") { include(System.mapLibraryName("p2l_runtime")) })
}
