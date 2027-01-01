/**
 * Verifies that XmlCodec rejects DOCTYPE and external entity declarations.
 */
package io.github.psd2live.targets.cubism.cmo3.format.xml

import kotlin.test.Test
import kotlin.test.assertFailsWith

class XmlCodecEntitiesTest {

	@Test
	fun doctypeIsRejected() {
		val xml = """<!DOCTYPE root [<!ENTITY xxe "no">]><root>&xxe;</root>"""
		assertFailsWith<Exception> { XmlCodec.parse(xml.toByteArray()) }
	}
}
