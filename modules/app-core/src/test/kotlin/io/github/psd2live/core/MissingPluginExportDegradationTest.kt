/** Integration test verifying export rejects missing external plugins by default and degrades with losses when allowed. */
package io.github.psd2live.core

import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class MissingPluginExportDegradationTest {
	@Test
	fun `export rejects missing external plugin by default and succeeds with losses when allowMissingPlugins is true`() {
		val document = Characters.head(physics = false)
		val missingPlugin = ModifierPluginReference(
			id = "external.custom-rig",
			version = "1.0.0",
			digest = "0".repeat(64),
		)
		val stack = RigModifierStack(
			instances = listOf(
				RigModifierInstance(
					id = "m1",
					type = "external/custom_deform",
					version = 1,
					targets = listOf(ModifierTarget("mesh", "face")),
					plugin = missingPlugin,
				),
			),
		)
		val baseConfig = document.rawConfig()
		val config = baseConfig.copy(
			rigEdits = baseConfig.rigEdits.copy(modifierStack = stack.toJson()),
		)
		val pipeline = PSD2LivePipeline()
		val preview = pipeline.buildPreview(document.source, config)
		val target = ExportService.registry(config)["moc3"]
		val options = ExportService.options(target, "hero", config)
		val outDir = Files.createTempDirectory("psd2live-missing-plugin-export-")
		try {
			// Default strict mode rejects export when external plugin is missing.
			val err = assertFailsWith<IllegalArgumentException> {
				ExportService.export(preview, target, options, outDir, allowMissingPlugins = false)
			}
			assertTrue("Missing or disabled algorithm plugins" in err.message.orEmpty())
			assertTrue("m1" in err.message.orEmpty())

			// Read-only degraded re-export succeeds and records the missing plugin in losses.
			val report = ExportService.export(preview, target, options, outDir, allowMissingPlugins = true)
			assertTrue(report.files.isNotEmpty(), "Degraded export should still produce target files")
			val pluginLoss = report.losses.firstOrNull { it.objectId == "m1" && it.feature == Feature.STRUCTURE }
			assertTrue(pluginLoss != null, "Missing plugin should be recorded in export losses: ${report.losses}")
			assertEquals(Handling.DROPPED, pluginLoss.handling)
		} finally {
			outDir.toFile().deleteRecursively()
		}
	}
}
