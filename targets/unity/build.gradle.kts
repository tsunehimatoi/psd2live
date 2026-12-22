// Unity export target (MIT): a folder Unity imports as a prefab, Animator clips and blend shapes.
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
	implementation(project(":format-eval"))
	testImplementation(kotlin("test"))
	testImplementation(testFixtures(project(":targets:spine")))
}
