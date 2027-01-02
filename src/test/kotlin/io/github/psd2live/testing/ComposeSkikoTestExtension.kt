/**
 * JUnit Jupiter extension that registers Compose 1.13's Skiko platform graphics/text backend before desktop tests run.
 */
package io.github.psd2live.testing

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

/**
 * Ensures `PlatformGraphicsRegistry` and `PlatformTextRegistry` are initialized in desktop test JVMs
 * before unit tests construct Compose `Paint`/`Path`/`CanvasDrawScope` outside a `ComposeScene`.
 */
@OptIn(InternalComposeUiApi::class)
class ComposeSkikoTestExtension : BeforeAllCallback {
	override fun beforeAll(context: ExtensionContext) {
		registerSkikoComposeImplementation()
	}
}
