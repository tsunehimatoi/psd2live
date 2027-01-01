/** Indexes CMO3 model graph entities by ID string and UUID for export reconciliation. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CAffecterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDeformerSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroupSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSourceSet

/** Lookup index over a CMO3 model graph for the export reconcile. */
public class Cmo3GraphIndex(public val modelSource: CModelSource) {
	public val parameterSources: List<CParameterSource> =
		Cmo3Import.elementsOf((modelSource.parameterSourceSet as? CParameterSourceSet)?._sources)
			.filterIsInstance<CParameterSource>()

	private val allPartSources: List<CPartSource> =
		Cmo3Import.elementsOf((modelSource.partSourceSet as? CPartSourceSet)?._sources)
			.filterIsInstance<CPartSource>()

	public val rootPartSource: CPartSource? = modelSource.rootPart as? CPartSource

	public val userPartSources: List<CPartSource> =
		allPartSources.filter { part -> Cmo3Import.uuidOf(part.guid) != Cmo3Import.uuidOf(rootPartSource?.guid) }

	public val deformerSources: List<ACDeformerSource> =
		Cmo3Import.elementsOf((modelSource.deformerSourceSet as? CDeformerSourceSet)?._sources)
			.filterIsInstance<ACDeformerSource>()

	public val drawableSources: List<CArtMeshSource> =
		Cmo3Import.elementsOf((modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources)
			.filterIsInstance<CArtMeshSource>()

	public val glueSources: List<CGlueSource> =
		Cmo3Import.elementsOf((modelSource.affecterSourceSet as? CAffecterSourceSet)?._sources)
			.filterIsInstance<CGlueSource>()

	public val groupSources: List<CParameterGroup> =
		Cmo3Import.elementsOf((modelSource.parameterGroupSet as? CParameterGroupSet)?._groups)
			.filterIsInstance<CParameterGroup>()

	public val rootParameterGroup: CParameterGroup? = modelSource.rootParameterGroup as? CParameterGroup

	public val parameterByIdStr: Map<String, CParameterSource> = byIdStr(parameterSources) { it.id }
	public val partByIdStr: Map<String, CPartSource> = byIdStr(userPartSources) { it.id }
	public val deformerByIdStr: Map<String, ACDeformerSource> = byIdStr(deformerSources) { it.id }
	public val drawableByIdStr: Map<String, CArtMeshSource> = byIdStr(drawableSources) { it.id }
	public val groupByIdStr: Map<String, CParameterGroup> = byIdStr(groupSources) { it.id }

	public val userPartUuids: Set<String> = userPartSources.mapNotNull { Cmo3Import.uuidOf(it.guid) }.toSet()
	public val drawableUuids: Set<String> = drawableSources.mapNotNull { Cmo3Import.uuidOf(it.guid) }.toSet()

	public val drawableIdStrByUuid: Map<String, String> =
		buildMap {
			for (source in drawableSources) {
				val uuid = Cmo3Import.uuidOf(source.guid) ?: continue
				val idStr = Cmo3Import.idStrOf(source.id) ?: continue
				put(uuid, idStr)
			}
		}

	private fun <TSource> byIdStr(sources: List<TSource>, idOf: (TSource) -> Any?): Map<String, TSource> =
		buildMap {
			for (source in sources) {
				Cmo3Import.idStrOf(idOf(source))?.let { idStr -> put(idStr, source) }
			}
		}
}
