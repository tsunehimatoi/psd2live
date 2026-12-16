// PSD2Live web player target (MIT): the runtime as WebAssembly, a WebGL player and the rig.
// Must not depend on any GPL module.
plugins {
	kotlin("jvm")
}

kotlin {
	jvmToolchain(25)
	explicitApi()
}

dependencies {
	api(project(":format-compile"))
	implementation(project(":targets:runtime"))
	testImplementation(kotlin("test"))
}

// The player ships the runtime built for WebAssembly (with the clean-room cubism-host layer enabled) as a
// resource, so building PSD2Live needs no Rust toolchain; after changing runtime/, refresh it
// (needs `rustup target add wasm32-unknown-unknown`).
tasks.register<Exec>("updateWasm") {
	group = "build"
	description = "Rebuilds the runtime for WebAssembly into the web player's resources."
	val runtimeDir = rootProject.layout.projectDirectory.dir("runtime").asFile
	val builtWasm = runtimeDir.resolve("target/wasm32-unknown-unknown/release/p2l_runtime.wasm")
	val bundledWasm = layout.projectDirectory.file("src/main/resources/io/github/psd2live/targets/web/p2l_runtime.wasm").asFile
	workingDir = runtimeDir
	commandLine("cargo", "build", "--release", "--target", "wasm32-unknown-unknown", "--lib", "--features", "cubism-host")
	doLast {
		builtWasm.copyTo(bundledWasm, overwrite = true)
	}
}
