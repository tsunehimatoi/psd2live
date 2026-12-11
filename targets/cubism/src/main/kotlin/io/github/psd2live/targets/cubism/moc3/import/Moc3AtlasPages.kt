package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.targets.cubism.AtlasPageSet
import io.github.psd2live.targets.cubism.moc3.format.MocDocument

/** Collects a MOC3-imported puppet's atlas pages from its sidecar page bytes. */
public fun moc3AtlasPages(mocDocument: MocDocument, pageBytes: List<ByteArray>): AtlasPageSet =
	AtlasPageSet(
		pageBytes,
		mocDocument.artMeshes.associate { artMesh -> artMesh.id to artMesh.textureIndex },
		premultipliedAlpha = false,
	)
