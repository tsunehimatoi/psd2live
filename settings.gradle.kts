pluginManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
		google()
	}
}

dependencyResolutionManagement {
	repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
	repositories {
		mavenCentral()
		google()
	}
}

rootProject.name = "psd2live"

fun includeAt(projectPath: String, dir: String) {
	include(projectPath)
	project(projectPath).projectDir = file(dir)
}

includeAt(":app-core", "modules/app-core")

includeAt(":format-model", "modules/format/model")
includeAt(":format-compile", "modules/format/compile")
includeAt(":format-eval", "modules/format/eval")

includeAt(":algorithm-api", "modules/algorithms/api")
includeAt(":algorithm-worker", "modules/algorithms/worker")
includeAt(":algorithms", "modules/algorithms")
includeAt(":algorithms:physics", "modules/algorithms/physics")
includeAt(":algorithms:motion", "modules/algorithms/motion")
includeAt(":algorithms:swing", "modules/algorithms/swing")
includeAt(":algorithms:simulation", "modules/algorithms/simulation")
includeAt(":algorithms:geometry", "modules/algorithms/geometry")
includeAt(":algorithms:shadow", "modules/algorithms/shadow")
includeAt(":algorithms:binding", "modules/algorithms/binding")

includeAt(":targets", "modules/targets")
includeAt(":targets:cubism", "modules/targets/cubism")
includeAt(":targets:raster", "modules/targets/raster")
includeAt(":targets:psd", "modules/targets/psd")
includeAt(":targets:spine", "modules/targets/spine")
includeAt(":targets:runtime", "modules/targets/runtime")
includeAt(":targets:web", "modules/targets/web")
includeAt(":targets:gltf", "modules/targets/gltf")
includeAt(":targets:unity", "modules/targets/unity")
includeAt(":targets:dragonbones", "modules/targets/dragonbones")
