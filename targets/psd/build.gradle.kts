// Layered PSD target (GPL-3, self-contained PSD writer): one posed layer per mesh, for returning
// a pose to the art workflow.
plugins {
	kotlin("jvm")
}

kotlin {
	jvmToolchain(21)
	compilerOptions {
		freeCompilerArgs.add("-Xno-optimize")
	}
}

dependencies {
	api(project(":format-compile"))
	testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
	maxHeapSize = "2g"
}
