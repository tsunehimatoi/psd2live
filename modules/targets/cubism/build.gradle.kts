// Cubism export target (GPL-3): target lowering and moc3/cmo3 writers behind the neutral export interface.
plugins {
	kotlin("jvm")
	kotlin("plugin.serialization")
}

kotlin {
	jvmToolchain(25)
	compilerOptions {
		freeCompilerArgs.add("-Xno-optimize")
	}
}

dependencies {
	api(project(":format-compile"))
	implementation(project(":format-eval"))
	implementation(kotlin("reflect"))
	implementation("org.jdom:jdom:1.1.3")
	implementation("com.squareup.okio:okio:3.17.0")
	api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
	testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
	maxHeapSize = "2g"
}
