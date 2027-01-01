/** Applies and replays ordered rig structure and parameter-panel edits on a PuppetModel. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.edit.ParameterPanelRef
import io.github.psd2live.rig.edit.withDeformerDeleted
import io.github.psd2live.rig.edit.withDeformerMoved
import io.github.psd2live.rig.edit.withDeformerMultiplyColor
import io.github.psd2live.rig.edit.withDeformerName
import io.github.psd2live.rig.edit.withDeformerOpacity
import io.github.psd2live.rig.edit.withDeformerPart
import io.github.psd2live.rig.edit.withDeformerQuadTransform
import io.github.psd2live.rig.edit.withDeformerScreenColor
import io.github.psd2live.rig.edit.withDeformerSelectable
import io.github.psd2live.rig.edit.withDrawableBlendMode
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.edit.withDrawableCulling
import io.github.psd2live.rig.edit.withDrawableDrawOrder
import io.github.psd2live.rig.edit.withDrawableInvertMask
import io.github.psd2live.rig.edit.withDrawableMaskedBy
import io.github.psd2live.rig.edit.withDrawableMultiplyColor
import io.github.psd2live.rig.edit.withDrawableName
import io.github.psd2live.rig.edit.withDrawableOpacity
import io.github.psd2live.rig.edit.withDrawableScreenColor
import io.github.psd2live.rig.edit.withDrawableSelectable
import io.github.psd2live.rig.edit.withDrawableUserData
import io.github.psd2live.rig.edit.withOrgChildMoved
import io.github.psd2live.rig.edit.withParameterGroupCreated
import io.github.psd2live.rig.edit.withParameterGroupDeleted
import io.github.psd2live.rig.edit.withParameterGroupLabelColor
import io.github.psd2live.rig.edit.withParameterGroupOpen
import io.github.psd2live.rig.edit.withParameterGroupRenamed
import io.github.psd2live.rig.edit.withParameterLink
import io.github.psd2live.rig.edit.withParameterPanelNodeMoved
import io.github.psd2live.rig.edit.withParameterRenamed
import io.github.psd2live.rig.edit.withPartName
import io.github.psd2live.rig.edit.withPartSelectable
import io.github.psd2live.rig.model.*

/** Ordered document edits. Stored verbatim in history and replayed after rig construction. */
object RigStructureEdits {
    fun apply(model: PuppetModel, edits: List<JsonObject>): PuppetModel = edits.fold(model, ::applyOne)

    /** A recorded mesh edit may outlive a temporarily removed source layer. Keep it for later rebuilds. */
    fun replay(model: PuppetModel, edits: List<JsonObject>): PuppetModel = edits.fold(model) { current, edit ->
        val missingMesh = edit["kind"]?.jsonPrimitive?.contentOrNull == "mesh" &&
            edit["id"]?.jsonPrimitive?.contentOrNull?.let { id -> current.drawables.none { it.id.raw == id } } == true
        if (missingMesh || vanishedParent(current, edit)) current else applyOne(current, edit)
    }

    /**
     * A recorded bind or deformer move into a deformer [model] lacks keeps the object where it is. Every deformer the
     * journal made before the edit exists again when it replays, so only the base generation can have dropped it: a
     * generation setting changed after the edit (an enabled skeleton drops the arm hang warps). New edits go through
     * [apply] and still fail on a missing parent.
     */
    private fun vanishedParent(model: PuppetModel, edit: JsonObject): Boolean {
        val action = edit["action"]?.jsonPrimitive?.contentOrNull
        val kind = edit["kind"]?.jsonPrimitive?.contentOrNull
        if (!(action == "bind" && kind == "mesh" || action == "move" && (kind == "warp" || kind == "rotation"))) return false
        val parent = edit["parent_id"]?.jsonPrimitive?.contentOrNull ?: return false
        return model.deformers.none { it.id.raw == parent }
    }

    private fun applyOne(model: PuppetModel, edit: JsonObject): PuppetModel {
        val action = edit.string("action")
        if(action == "create_warp") return RigWarpEdit.fromJson(JsonObject(edit - "action")).applyTo(model)
        val kind = edit.string("kind")
        if (kind == "parameter" || kind == "param_group") {
            return applyParameterPanel(model, action, kind, edit)
        }
        val id = edit.string("id")
        require(kind in setOf("mesh", "warp", "rotation", "part")) { "Expected mesh, warp, rotation or part" }
        val allowed = when (action) {
            "rename" -> setOf("name")
            "visibility" -> setOf("visible")
            "move" -> setOf("parent_id", "before_id", "before_kind", "space")
            "bind" -> setOf("parent_id", "space")
            "static" -> setOf("opacity", "draw_order", "multiply_color", "screen_color", "blend_mode", "masked_by", "invert_mask", "culling", "selectable", "quad", "user_data")
            // A deformer's organizational part. Distinct from `move`, which walks the deformer parent
            // chain: this is only the Parts-panel membership, and meshes use `move` instead because they
            // are org children in a way a deformer is not.
            "part" -> setOf("part_id")
            "delete" -> setOf("mode")
            else -> error("Unknown structure action: $action")
        }
        require((edit.keys - allowed - setOf("action", "kind", "id")).isEmpty()) { "Unexpected field for $action" }
        val mesh = model.drawables.singleOrNull { it.id.raw == id }
        val part = model.parts.singleOrNull { it.id.raw == id }
        val deformer = model.deformers.singleOrNull { it.id.raw == id }
        require(when(kind) {
            "mesh" -> mesh != null; "part" -> part != null
            "warp" -> deformer is Deformer.Warp; else -> deformer is Deformer.Rotation
        }) { "Object not found: $kind $id" }
        fun parent(): String? {
            require("parent_id" in edit) { "Specify parent_id; null means root" }
            return edit["parent_id"]?.jsonPrimitive?.contentOrNull
        }
        return when(action) {
            "delete" -> {
                val mode = edit["mode"]?.jsonPrimitive?.contentOrNull?.lowercase()
                when (kind) {
                    "warp", "rotation" -> {
                        if (mode == "delete_subtree") {
                            val subDeformers = model.deformerSelfAndDescendants(deformer!!.id)
                            val subMeshIds = model.drawables.filter { it.parentDeformerId in subDeformers }.mapTo(HashSet()) { it.id }
                            model.copy(
                                deformers = model.deformers.filterNot { it.id in subDeformers },
                                drawables = model.drawables.filterNot { it.id in subMeshIds }.map { d ->
                                    if (d.maskedBy.any { it in subMeshIds }) d.copy(maskedBy = d.maskedBy.filterNot { it in subMeshIds }) else d
                                },
                                parts = model.parts.map { p -> p.copy(children = p.children.filterNot { it is OrgChild.Drawable && it.id in subMeshIds }) },
                                rootChildren = model.rootChildren.filterNot { it is OrgChild.Drawable && it.id in subMeshIds },
                                glues = model.glues.filterNot { it.meshA in subMeshIds || it.meshB in subMeshIds },
                                deformPaths = model.deformPaths.filterNot { it.drawableId in subMeshIds },
                                vertexGroups = model.vertexGroups.filterNot { it.drawableId in subMeshIds },
                            ).withDerivedRenderRoot()
                        } else {
                            model.withDeformerDeleted(deformer!!.id)
                        }
                    }
                    "part" -> {
                        val targetPart = part!!
                        if (mode == "delete_subtree") {
                            val subParts = model.partSelfAndDescendants(targetPart.id)
                            val subDeformers = model.deformers.filter { it.partId in subParts }
                                .flatMapTo(HashSet()) { model.deformerSelfAndDescendants(it.id) }
                            val subMeshIds = HashSet<DrawableId>().apply {
                                for (p in model.parts) if (p.id in subParts) {
                                    p.children.filterIsInstance<OrgChild.Drawable>().forEach { add(it.id) }
                                }
                                for (d in model.drawables) if (d.parentDeformerId in subDeformers) add(d.id)
                            }
                            model.copy(
                                parts = model.parts.filterNot { it.id in subParts }.map { p ->
                                    p.copy(children = p.children.filterNot {
                                        (it is OrgChild.Part && it.id in subParts) || (it is OrgChild.Drawable && it.id in subMeshIds)
                                    })
                                },
                                rootChildren = model.rootChildren.filterNot {
                                    (it is OrgChild.Part && it.id in subParts) || (it is OrgChild.Drawable && it.id in subMeshIds)
                                },
                                deformers = model.deformers.filterNot { it.id in subDeformers },
                                drawables = model.drawables.filterNot { it.id in subMeshIds }.map { d ->
                                    if (d.maskedBy.any { it in subMeshIds }) d.copy(maskedBy = d.maskedBy.filterNot { it in subMeshIds }) else d
                                },
                                glues = model.glues.filterNot { it.meshA in subMeshIds || it.meshB in subMeshIds },
                                deformPaths = model.deformPaths.filterNot { it.drawableId in subMeshIds },
                                vertexGroups = model.vertexGroups.filterNot { it.drawableId in subMeshIds },
                            ).withDerivedRenderRoot()
                        } else {
                            // Ungroup: lift children to parent part or root.
                            val parentPart = model.parts.firstOrNull { p -> p.children.any { it is OrgChild.Part && it.id == targetPart.id } }
                            fun replace(children: List<OrgChild>): List<OrgChild> = buildList {
                                for (c in children) {
                                    if (c is OrgChild.Part && c.id == targetPart.id) addAll(targetPart.children) else add(c)
                                }
                            }
                            model.copy(
                                parts = model.parts.filterNot { it.id == targetPart.id }.map { p ->
                                    if (p.id == parentPart?.id) p.copy(children = replace(p.children)) else p
                                },
                                rootChildren = if (parentPart == null) replace(model.rootChildren) else model.rootChildren,
                                deformers = model.deformers.map { d ->
                                    if (d.partId == targetPart.id) when (d) {
                                        is Deformer.Warp -> d.copy(partId = parentPart?.id)
                                        is Deformer.Rotation -> d.copy(partId = parentPart?.id)
                                    } else d
                                },
                            )
                        }
                    }
                    else -> throw IllegalArgumentException("Only a deformer or part can be deleted via structure delete")
                }
            }
            "rename" -> {
                val name = edit.string("name").trim()
                when(kind) {
                    "mesh" -> model.withDrawableName(mesh!!.id, name)
                    "part" -> model.withPartName(part!!.id, name)
                    else -> model.withDeformerName(deformer!!.id, name)
                }
            }
            // The values a channel track falls back to when it keys nothing. Writing one never touches the
            // track, so this is a plain overwrite of the model field — the same edit the inspector's own
            // helpers made directly, now recorded in the document so it survives a rebuild and a reload.
            "static" -> {
                var next = model
                edit["opacity"]?.jsonPrimitive?.floatOrNull?.let { value ->
                    require(kind != "part") { "A part has no opacity of its own" }
                    next = if (kind == "mesh") next.withDrawableOpacity(mesh!!.id, value)
                           else next.withDeformerOpacity(deformer!!.id, value)
                }
                edit["draw_order"]?.jsonPrimitive?.floatOrNull?.let { value ->
                    require(kind == "mesh") { "Draw order belongs to a mesh; parts order through move" }
                    next = next.withDrawableDrawOrder(mesh!!.id, value)
                }
                edit["multiply_color"]?.jsonArray?.let { value ->
                    val color = value.toColorRgb("multiply_color")
                    next = if (kind == "mesh") next.withDrawableMultiplyColor(mesh!!.id, color)
                           else next.withDeformerMultiplyColor(deformer!!.id, color)
                }
                edit["screen_color"]?.jsonArray?.let { value ->
                    val color = value.toColorRgb("screen_color")
                    next = if (kind == "mesh") next.withDrawableScreenColor(mesh!!.id, color)
                           else next.withDeformerScreenColor(deformer!!.id, color)
                }
                edit["blend_mode"]?.jsonPrimitive?.contentOrNull?.let { value ->
                    require(kind == "mesh") { "Blend mode belongs to a mesh" }
                    val mode = BlendMode.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
                        ?: throw IllegalArgumentException("Unknown blend mode: $value")
                    next = next.withDrawableBlendMode(mesh!!.id, mode)
                }
                edit["masked_by"]?.jsonArray?.let { value ->
                    require(kind == "mesh") { "Only a mesh is masked" }
                    next = next.withDrawableMaskedBy(mesh!!.id, value.map { DrawableId(it.jsonPrimitive.content) })
                }
                edit["invert_mask"]?.jsonPrimitive?.booleanOrNull?.let { value ->
                    require(kind == "mesh") { "Only a mesh is masked" }
                    next = next.withDrawableInvertMask(mesh!!.id, value)
                }
                edit["culling"]?.jsonPrimitive?.booleanOrNull?.let { value ->
                    require(kind == "mesh") { "Culling belongs to a mesh" }
                    next = next.withDrawableCulling(mesh!!.id, value)
                }
                edit["user_data"]?.jsonPrimitive?.contentOrNull?.let { value ->
                    require(kind == "mesh") { "User data belongs to a mesh" }
                    next = next.withDrawableUserData(mesh!!.id, value)
                }
                edit["selectable"]?.jsonPrimitive?.booleanOrNull?.let { value ->
                    next = when (kind) {
                        "mesh" -> next.withDrawableSelectable(mesh!!.id, value)
                        "part" -> next.withPartSelectable(part!!.id, value)
                        else -> next.withDeformerSelectable(deformer!!.id, value)
                    }
                }
                edit["quad"]?.jsonPrimitive?.booleanOrNull?.let { value ->
                    require(kind == "warp") { "Quad transform belongs to a warp" }
                    next = next.withDeformerQuadTransform(deformer!!.id, value)
                }
                next
            }
            "part" -> {
                require(kind in setOf("warp", "rotation")) { "A mesh moves through the org tree, not into a part" }
                val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId)
                require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }
                model.withDeformerPart(deformer!!.id, partId)
            }
            "visibility" -> {
                val visible = edit.getValue("visible").jsonPrimitive.boolean
                require(kind in setOf("mesh", "part")) { "Visibility belongs to mesh or part" }
                if(kind == "mesh") model.copy(drawables = model.drawables.map { if(it.id == mesh!!.id) it.copy(isVisible = visible) else it })
                else model.copy(parts = model.parts.map { if(it.id == part!!.id) it.copy(isVisible = visible) else it })
            }
            "bind" -> {
                require(kind == "mesh") { "bind changes a mesh's deformer; use move for deformers" }
                val space = edit["space"]?.jsonPrimitive?.contentOrNull
                require(space == "local" || space == "canvas") {
                    "Specify space=local (retains local geometry and keys, changes inherited appearance) or space=canvas (keeps the mesh where it shows at the default pose)"
                }
                val p = parent()?.let(::DeformerId)
                require(p == null || model.deformers.any { it.id == p }) { "Parent deformer not found" }
                val rebound = model.copy(drawables = model.drawables.map { if(it.id == mesh!!.id) it.copy(parentDeformerId = p) else it }).withDerivedRenderRoot()
                if (space == "canvas" && mesh!!.parentDeformerId != p) carriedToParent(model, rebound, mesh.id) else rebound
            }
            else -> {
                val p = parent()
                val before = edit["before_id"]?.jsonPrimitive?.contentOrNull
                require(before != id) { "Cannot insert an object before itself" }
                if(kind in setOf("warp", "rotation")) {
                    require(edit["space"]?.jsonPrimitive?.content == "local") { "Specify space=local: inherited appearance changes" }
                    val parentId = p?.let(::DeformerId)
                    require(parentId == null || model.deformers.any { it.id == parentId }) { "Parent deformer not found" }
                    require(parentId == null || parentId !in model.deformerSelfAndDescendants(deformer!!.id)) { "Deformer cycle" }
                    require(before == null || model.deformers.any { it.id.raw == before && it.parent == parentId }) { "before_id must be a destination sibling" }
                    model.withDeformerMoved(deformer!!.id, parentId, before?.let(::DeformerId)).withDerivedRenderRoot()
                } else {
                    require("space" !in edit) { "Organizational moves do not change deformation space" }
                    val parentId = p?.let(::PartId)
                    require(parentId == null || model.parts.any { it.id == parentId }) { "Parent part not found" }
                    require(kind != "part" || parentId == null || parentId !in model.partSelfAndDescendants(part!!.id)) { "Part cycle" }
                    val child = if(kind == "mesh") OrgChild.Drawable(mesh!!.id) else OrgChild.Part(part!!.id)
                    val siblings = parentId?.let { model.partById.getValue(it).children } ?: model.rootChildren
                    val next = before?.let { b ->
                        when(edit.string("before_kind")) {
                            "mesh" -> OrgChild.Drawable(DrawableId(b))
                            "part" -> OrgChild.Part(PartId(b))
                            else -> error("before_kind must be mesh or part")
                        }.also { require(it in siblings) { "before_id must be a destination sibling" } }
                    }
                    model.withOrgChildMoved(child, parentId, next)
                }
            }
        }
    }

    fun carriedToParent(before: PuppetModel, after: PuppetModel, id: DrawableId): PuppetModel =
        RigIrMapper.fromIr(io.github.psd2live.algorithms.binding.BindingFrames.carriedToParent(RigIrMapper.toIr(before), RigIrMapper.toIr(after), id.raw))

    /**
     * Parameter-panel layout: folders, reorder / recategorize, and LINKED (combined) pairs.
     * Same payload shape as org-tree structure edits so history / rebuild replay stays uniform.
     */
    private fun applyParameterPanel(model: PuppetModel, action: String, kind: String, edit: JsonObject): PuppetModel {
        val id = edit.string("id")
        val allowed = when (action) {
            "rename" -> setOf("name")
            "move" -> setOf("parent_id", "before_id", "before_kind")
            "create" -> setOf("name", "parent_id", "before_id", "before_kind", "open", "min", "max", "default", "parameter_kind", "repeat")
            "update" -> setOf("name", "min", "max", "default", "parameter_kind", "repeat")
            "delete" -> emptySet()
            "link" -> setOf("partner_id", "linked")
            "open" -> setOf("open")
            "color" -> setOf("label_type", "color")
            else -> error("Unknown parameter-panel action: $action")
        }
        require((edit.keys - allowed - setOf("action", "kind", "id")).isEmpty()) { "Unexpected field for $action" }
		fun parentId(): ParameterGroupId? {
            require("parent_id" in edit) { "Specify parent_id; null means panel root" }
            return edit["parent_id"]?.jsonPrimitive?.contentOrNull?.let(::ParameterGroupId)
        }
        fun beforeRef(): ParameterPanelRef? {
            val beforeId = edit["before_id"]?.jsonPrimitive?.contentOrNull ?: return null
            return when (edit.string("before_kind")) {
                "parameter" -> ParameterPanelRef.Param(ParameterId(beforeId))
                "param_group" -> ParameterPanelRef.Group(ParameterGroupId(beforeId))
                else -> error("before_kind must be parameter or param_group")
            }
        }
		if (kind == "parameter" && action in setOf("create", "update", "delete")) {
            val parameterId = ParameterId(id)
            require(id.isNotBlank()) { "Parameter ID is required" }
            val existing = model.parameters.find { it.id == parameterId }
            if (action == "delete") {
                require(existing != null) { "Parameter not found: $id" }
                return model.withParameterDeleted(parameterId)
            }
            require((existing == null) == (action == "create")) { "Parameter ID already exists or is missing: $id" }
            val name = edit.string("name").trim()
            val min = edit.getValue("min").jsonPrimitive.float
            val max = edit.getValue("max").jsonPrimitive.float
            val default = edit.getValue("default").jsonPrimitive.float
            require(name.isNotEmpty()) { "Parameter name is required" }
            require(min.isFinite() && max.isFinite() && default.isFinite() && min < max && default in min..max) {
                "Use a finite range with minimum < maximum and default inside the range"
            }
            val parameterKind = edit["parameter_kind"]?.jsonPrimitive?.content?.let(ParameterKind::valueOf)
                ?: existing?.kind ?: ParameterKind.NORMAL
            if (parameterKind == ParameterKind.BLEND_SHAPE) {
                require(0f in min..max) {
                    "Blend shape parameter ${parameterId.raw} range must include 0 (neutral base)"
                }
            }
            if (existing != null && existing.kind != parameterKind) {
                if (parameterKind == ParameterKind.NORMAL) {
                    require(!hasBlendBindings(model, parameterId)) {
                        "Cannot change blend shape parameter ${parameterId.raw} to normal while blend shapes are bound to it"
                    }
                } else {
                    require(!hasKeyformAxes(model, parameterId) && !hasBlendBindings(model, parameterId)) {
                        "Cannot change normal parameter ${parameterId.raw} to blend_shape while keyforms are bound to it"
                    }
                }
            }
            val repeat = edit["repeat"]?.jsonPrimitive?.boolean ?: existing?.repeat ?: false
            var next = if (action == "create") {
				model.withParameterCreated(
					parameterId,
					name,
					parameterKind,
				)
			} else {
				model.withParameterRenamed(parameterId, name)
			}
			next = next.withParameterRange(parameterId, min, default, max)
            next = next.copy(
                parameters = next.parameters.map { parameter ->
                    if (parameter.id == parameterId) {
                        val seededKeys = if (parameterKind == ParameterKind.BLEND_SHAPE && parameter.keys.isNullOrEmpty()) {
                            listOf(0f, if (max > 0f) max else min).distinct().sorted()
                        } else {
                            parameter.keys
                        }
                        parameter.copy(kind = parameterKind, repeat = repeat, keys = seededKeys)
                    } else parameter
                },
                parameterLinks = if (parameterKind == ParameterKind.BLEND_SHAPE) {
                    next.parameterLinks.filterNot { it.horizontal == parameterId || it.vertical == parameterId }
                } else {
                    next.parameterLinks
                },
            )
			if (action == "create" && "parent_id" in edit) {
				val parent = parentId()
				require(parent == null || next.parameterTree.anyGroup(parent)) { "Parent folder not found: $parent" }
				next = next.withParameterPanelNodeMoved(ParameterPanelRef.Param(parameterId), parent, beforeRef())
			}
			return next
        }
        return when (action) {
            "create" -> {
                require(kind == "param_group") { "Only a parameter folder can be created here" }
                val name = edit.string("name")
                val open = edit["open"]?.jsonPrimitive?.booleanOrNull ?: true
                val parent = if ("parent_id" in edit) parentId() else null
                require(parent == null || model.parameterTree.anyGroup(parent)) { "Parent folder not found: $parent" }
                model.withParameterGroupCreated(
                    id = ParameterGroupId(id),
                    name = name,
                    parentId = parent,
                    before = beforeRef(),
                    initiallyOpen = open,
                )
            }
            "rename" -> {
                val name = edit.string("name")
                when (kind) {
                    "parameter" -> model.withParameterRenamed(ParameterId(id), name)
                    "param_group" -> model.withParameterGroupRenamed(ParameterGroupId(id), name)
                    else -> error("rename requires parameter or param_group")
                }
            }
            "delete" -> {
                require(kind == "param_group") { "Only a parameter folder can be deleted here" }
                model.withParameterGroupDeleted(ParameterGroupId(id))
            }
            "open" -> {
                require(kind == "param_group") { "open belongs to a parameter folder" }
                val open = edit.getValue("open").jsonPrimitive.boolean
                model.withParameterGroupOpen(ParameterGroupId(id), open)
            }
            "color" -> {
                require(kind == "param_group") { "color belongs to a parameter folder" }
                val labelType = edit.string("label_type").uppercase()
                val color = when (labelType) {
                    "UNDEFINED", "NONE" -> ParameterLabelColor.None
                    "CUSTOM" -> {
                        val argb = edit.getValue("color").jsonPrimitive.int
                        ParameterLabelColor.Custom(argb)
                    }
                    else -> {
                        val kind = ParameterLabelColor.Preset.Kind.entries.firstOrNull { it.cmo3Name == labelType }
                            ?: error("Unknown label_type: $labelType")
                        ParameterLabelColor.Preset(kind)
                    }
                }
                model.withParameterGroupLabelColor(ParameterGroupId(id), color)
            }
            "link" -> {
                require(kind == "parameter") { "link belongs to a parameter" }
                val first = ParameterId(id)
                val partner = ParameterId(edit.string("partner_id"))
                val linked = edit.getValue("linked").jsonPrimitive.boolean
                if (linked) {
                    val blendInPair = model.parameters.any {
                        (it.id == first || it.id == partner) && it.kind == ParameterKind.BLEND_SHAPE
                    }
                    require(!blendInPair) { "Blend shape parameters cannot be linked into a 2D pair" }
                }
                model.withParameterLink(first, partner, linked)
            }
            "move" -> {
                val node = when (kind) {
                    "parameter" -> ParameterPanelRef.Param(ParameterId(id))
                    "param_group" -> ParameterPanelRef.Group(ParameterGroupId(id))
                    else -> error("move requires parameter or param_group")
                }
                val parent = parentId()
                require(parent == null || model.parameterTree.anyGroup(parent)) { "Parent folder not found: $parent" }
                model.withParameterPanelNodeMoved(node, parent, beforeRef())
            }
            else -> error("Unknown parameter-panel action: $action")
        }
    }

    private fun hasBlendBindings(model: PuppetModel, id: ParameterId): Boolean =
        model.drawables.any { d -> d.blendShapes.any { it.parameterId == id } } ||
            model.deformers.any { d ->
                when (d) {
                    is Deformer.Warp -> d.blendShapes.any { it.parameterId == id }
                    is Deformer.Rotation -> d.blendShapes.any { it.parameterId == id }
                }
            } ||
            model.parts.any { p -> p.blendShapes.any { it.parameterId == id } }

    private fun hasKeyformAxes(model: PuppetModel, id: ParameterId): Boolean {
        fun KeyformGrid<*>?.uses() = this?.axes?.any { it.parameterId == id } == true
        fun ChannelGrids.uses() = gridsByChannel.values.any { it.uses() }
        return model.drawables.any { it.geometryGrid.uses() || it.channelGrids.uses() } ||
            model.deformers.any { d ->
                when (d) {
                    is Deformer.Warp -> d.geometryGrid.uses() || d.channelGrids.uses()
                    is Deformer.Rotation -> d.geometryGrid.uses() || d.channelGrids.uses()
                }
            } ||
            model.parts.any { it.channelGrids.uses() } ||
            model.glues.any { it.channelGrids.uses() }
    }

    private fun List<ParameterNode>.anyGroup(id: ParameterGroupId): Boolean {
        for (node in this) {
            if (node is ParameterNode.Group) {
                if (node.id == id || node.children.anyGroup(id)) return true
            }
        }
        return false
    }

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content.also {
        require(it.isNotBlank() && it.none(Char::isISOControl)) { "$key must be nonblank text" }
    }

    private fun JsonArray.toColorRgb(key: String): ColorRgb {
        require(size == 3) { "$key must be [r, g, b]" }
        val channels = map { it.jsonPrimitive.float }
        require(channels.all { it in 0f..1f }) { "$key channels must be within 0..1" }
        return ColorRgb(channels[0], channels[1], channels[2])
    }
}
