/** Operation registration, catalog builder, and schemas for rig areas, bases, and modules. */
package io.github.psd2live.application

import io.github.psd2live.core.recipe.of
import io.github.psd2live.core.recipe.measure
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.settings.ModuleCost
import io.github.psd2live.document.settings.RecipeKnob
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.document.settings.RigModule
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The rig's areas, bases and modules as data, and with a project open how its recipe uses them: what `settings.rig`
 * may choose. It needs no project; with one, each module also says whether it applies to the art, is on and costs.
 */
fun registerRigModuleOperations(registry: WorkspaceOperationRegistry, queries: WorkspaceQueries) {
	registry.register(WorkspaceOperationDefinition("module_catalog",
		"List the rig's areas (eye, brow, mouth, face, hair, body, outfit, expression, motion), each with its bases - mutually " +
			"exclusive ways to build the area, the first the legacy one - and its modules: capabilities that add up, each switched on " +
			"or off on its own (tier core/major/minor says how much it matters to the look; requires lists modules it builds on), with " +
			"their adjustable values (unit, range, default; percent of the measure the module names). With a project open: modern " +
			"(false for a project saved before modules, which generates as it did until upgraded with settings changes.rig {}), the " +
			"base each area builds with, and per module whether it applies to the art, is on, and its cost - the parameters it adds, " +
			"the keyforms and blend-shape forms, its physics groups; measured on the rig when on, estimated when off. Change with " +
			"settings changes.rig {bases: {area: {base, values}}, modules: {id: {on, values}}, moves: {feature: {handle: [dx, dy]}}}, " +
			"null entries back to the default, rig null back to legacy. moves shifts a fitted feature's handle by canvas pixels " +
			"(eye.L/eye.R inner, outer, upper, lower; brow.L/brow.R inner, outer, arch; mouth left, right, upper, lower). " +
			"eye_structure reports eye-local paths, material components, contact intervals and sourceStamp. Correct with " +
			"settings changes.rig.eyeParts[layerId][componentId] {sourceStamp, side, region, primitive, contacts, path}; " +
			"source mismatches remain stored but are not applied. Null resets a component or a layer.",
		schema(emptyMap()), WorkspaceOperationKind.QUERY, workspaceBound = false, resultSchema = RigModuleSchemas.catalog)) { _, _ ->
		WorkspaceOperationOutput(queries.rigModules())
	}
}

/** [RigModules] described for `module_catalog`, against [document] and its [model] when a project is open. */
object RigModuleCatalog {
	fun describe(document: WorkspaceDocument?, model: RigPreviewModel?): JsonObject = buildJsonObject {
		val config = document?.let { WorkspaceSettingsCodec.decode(it.settings) }
		val subject = RecipeSubject.of(model?.analysis)
		val physics = if (document != null && model != null) WorkspaceDocumentEdits.physicsCatalog(document, model).map { it.id }.toSet() else emptySet()
		config?.let { put("modern", it.recipe.modern) }
		model?.let { put("eye_structure", EyeStructureCatalog.describe(it)) }
		put("areas", JsonArray(RigModules.areas.map { area ->
			buildJsonObject {
				put("id", area.id)
				config?.let { put("base", it.recipe.base(area.id).id) }
				put("bases", JsonArray(area.bases.map { base ->
					buildJsonObject { put("id", base.id); put("version", base.version); put("values", knobs(base.knobs)) }
				}))
				put("modules", JsonArray(area.modules.map { module ->
					buildJsonObject {
						put("id", module.id); put("tier", module.tier.name.lowercase()); put("version", module.version)
						put("requires", JsonArray(module.requires.map(::JsonPrimitive)))
						put("values", knobs(module.knobs))
						if (config != null) {
							val applies = module.applies(subject)
							val on = config.recipe.switchedOn(module) { RigModules.setting(config, it) }
							put("applies", applies); put("on", on)
							if (applies) put("cost", cost(if (on && model != null) ModuleCost.measure(module, subject, model.rig.puppet, physics) else module.estimate(subject)))
						}
					}
				}))
			}
		}))
	}

	/** [module]'s cost on [model] when on, else its estimate; null when it does not apply. */
	fun cost(module: RigModule, config: io.github.psd2live.document.PipelineConfig, model: RigPreviewModel?, physics: Set<String>): ModuleCost? {
		val subject = RecipeSubject.of(model?.analysis)
		if (!module.applies(subject)) return null
		val on = config.recipe.switchedOn(module) { RigModules.setting(config, it) }
		return if (on && model != null) ModuleCost.measure(module, subject, model.rig.puppet, physics) else module.estimate(subject)
	}

	private fun knobs(knobs: List<RecipeKnob>) = JsonArray(knobs.map { knob ->
		buildJsonObject {
			put("id", knob.id); put("unit", knob.unit.name.lowercase()); put("minimum", knob.range.start)
			put("maximum", knob.range.endInclusive); put("default", knob.default); put("advanced", knob.advanced)
		}
	})

	private fun cost(cost: ModuleCost) = buildJsonObject {
		put("parameters", JsonArray(cost.parameters.map(::JsonPrimitive))); put("keyforms", cost.keyforms)
		put("blend_shapes", cost.blendShapes); put("physics_groups", cost.physicsGroups); put("estimated", cost.estimated)
	}
}

private fun schema(fields: Map<String, JsonObject>, required: List<String> = fields.keys.toList()) =
	WorkspaceResultSchema.obj(fields, required.toSet())

/** The schemas of the module catalogue and of a project's recipe, derived from the registry. */
object RigModuleSchemas {
	private val eyePoint = schemaArray(schemaNumber(), minItems = 2, maxItems = 2)
	private val eyeContact = schema(mapOf("region" to schemaEnum(listOf("upper", "lower")), "from" to schemaNumber(),
		"to" to schemaNumber(), "centre" to eyePoint))
	private fun eyePart(stored: Boolean) = schema(mapOf(
		"sourceStamp" to schemaString(), "side" to schemaNullable(schemaEnum(listOf("left", "right"))),
		"region" to schemaNullable(schemaEnum(listOf("upper", "lower"))),
		"primitive" to schemaNullable(schemaEnum(listOf("line", "tuft", "side", "skin", "auto"))),
		"contacts" to schemaNullable(schemaArray(eyeContact, maxItems = 64)),
		"path" to schemaNullable(schemaArray(eyePoint, minItems = 2, maxItems = 1024)),
	), if (stored) listOf("sourceStamp") else emptyList())
	private val eyePartsChange = schemaNullable(schemaMap(schemaNullable(schemaMap(schemaNullable(eyePart(false))))))
	private val eyePartsStored = schemaMap(schemaMap(eyePart(true)))

	private val knob = schema(mapOf("id" to schemaString(), "unit" to schemaString(), "minimum" to schemaNumber(),
		"maximum" to schemaNumber(), "default" to schemaNumber(), "advanced" to schemaBool()))
	private val base = schema(mapOf("id" to schemaString(), "version" to schemaInt(), "values" to schemaArray(knob)))
	private val cost = schema(mapOf("parameters" to schemaArray(schemaString()), "keyforms" to schemaInt(), "blend_shapes" to schemaInt(),
		"physics_groups" to schemaInt(), "estimated" to schemaBool()))
	private val module = schema(mapOf("id" to schemaString(), "tier" to schemaEnum(listOf("core", "major", "minor")), "version" to schemaInt(),
		"requires" to schemaArray(schemaString()), "values" to schemaArray(knob), "applies" to schemaBool(), "on" to schemaBool(), "cost" to cost),
		listOf("id", "tier", "version", "requires", "values"))
	private val area = schema(mapOf("id" to schemaString(), "base" to schemaString(), "bases" to schemaArray(base), "modules" to schemaArray(module)),
		listOf("id", "bases", "modules"))
	private val eyeBranch = schema(mapOf("root" to eyePoint, "tip" to eyePoint, "path" to schemaArray(eyePoint)))
	private val eyeComponent = schema(mapOf("id" to schemaString(), "layerId" to schemaString(), "sourceStamp" to schemaString(),
		"region" to schemaEnum(listOf("upper", "lower")), "primitive" to schemaEnum(listOf("line", "tuft", "side", "skin", "auto")),
		"confidence" to schemaNumber(), "contacts" to schemaArray(eyeContact), "branches" to schemaArray(eyeBranch)))
	private val eyeStructure = schema(mapOf("side" to schemaEnum(listOf("left", "right")), "width" to schemaNumber(),
		"origin" to eyePoint, "axis" to eyePoint, "upper" to schemaArray(eyePoint), "lower" to schemaArray(eyePoint),
		"openingLayers" to schemaArray(schemaString()), "components" to schemaArray(eyeComponent)))
	val catalog: JsonObject = schema(mapOf("modern" to schemaBool(), "areas" to schemaArray(area), "eye_structure" to schemaArray(eyeStructure)), listOf("areas"))

	private fun values(knobs: List<RecipeKnob>, owner: String) = schema(knobs.associate { knob ->
		val description = "$owner: ${knob.unit.name.lowercase().replace('_', ' ')}, default ${knob.default}${if (knob.advanced) " (advanced)" else ""}"
		knob.id to JsonObject(WorkspaceResultSchema.number(knob.range.start, knob.range.endInclusive) + ("description" to JsonPrimitive(description)))
	}, emptyList())

	/** What `settings` accepts under `changes.rig`: the bases and modules to change, null entries for their defaults; null for legacy. */
	val change: JsonObject = schemaNullable(schema(mapOf(
		"eyeParts" to eyePartsChange,
		"moves" to schema(io.github.psd2live.document.settings.FeatureHandles.features.mapValues { (_, handles) ->
			schemaNullable(schema(handles.associateWith { schemaNullable(eyePoint) }, emptyList()))
		}, emptyList()),
		"bases" to schema(RigModules.areas.associate { area ->
			area.id to schemaNullable(schema(mapOf("base" to schemaEnum(area.bases.map { it.id }), "version" to schemaInt(),
				"values" to values(area.bases.flatMap { it.knobs }.distinctBy { it.id }, area.id)), emptyList()))
		}, emptyList()),
		"modules" to schema(RigModules.modules.associate { module ->
			module.id to schemaNullable(schema(buildMap {
				put("on", schemaBool()); put("version", schemaInt())
				if (module.setting == null) put("values", values(module.knobs, module.id))
			}, emptyList()))
		}, emptyList()),
	), emptyList()))

	/** A project's stored recipe, as inspect scope=settings reports it: present for a modern project. */
	val stored: JsonObject = schema(mapOf(
		"eyeParts" to eyePartsStored,
		"bases" to schema(RigModules.areas.associate { area ->
			area.id to schema(mapOf("base" to schemaEnum(area.bases.map { it.id }), "version" to schemaInt(),
				"values" to schemaMap(schemaNumber())), listOf("base", "version"))
		}, emptyList()),
		"modules" to schema(RigModules.modules.filter { it.setting == null }.associate { module ->
			module.id to schema(mapOf("on" to schemaBool(), "version" to schemaInt(),
				"values" to schemaMap(schemaNumber())), listOf("version"))
		}, emptyList()),
		// Moved feature handles: [dx, dy] canvas pixels by feature and handle.
		"moves" to schema(io.github.psd2live.document.settings.FeatureHandles.features.mapValues { (_, handles) ->
			schema(handles.associateWith { eyePoint }, emptyList())
		}, emptyList()),
	), emptyList())
}
