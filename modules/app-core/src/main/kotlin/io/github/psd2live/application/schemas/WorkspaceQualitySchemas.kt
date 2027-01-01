/** JSON schemas for observation quality reports exposed via workspace_inspect. */
package io.github.psd2live.application

import io.github.psd2live.core.GeneratedOverrideIssueKind
import io.github.psd2live.core.GeneratedOverrideOrphanReason
import io.github.psd2live.core.quality.GeneratedOverrideQuality
import io.github.psd2live.core.quality.GeneratedOverrideRule
import kotlinx.serialization.json.JsonObject

/** Strict transport contract of the observation quality reports read through workspace_inspect. */
object WorkspaceQualitySchemas {
    private val s = WorkspaceResultSchema
    private val severity = s.choices("info", "warning", "error")
    private val category = s.choices("quality", "validity", "coverage")
    private val evidence = s.obj(mapOf(
        "kind" to s.choices(*GeneratedOverrideIssueKind.entries.map { it.wire }.toTypedArray()),
        "generator" to s.string(), "key" to s.dictionary(s.number()),
        "points" to s.integer(0), "total" to s.integer(0),
        "reason" to s.choices(*GeneratedOverrideOrphanReason.entries.map { it.wire }.toTypedArray()),
        "channel" to s.choices("opacity", "draw_order", "multiply_color", "screen_color"),
    ), setOf("kind", "generator", "key", "points", "total"))
    private val skipped = s.obj(mapOf(
        "kind" to s.constant(GeneratedOverrideQuality.SUPERSEDED_KIND), "index" to s.integer(0), "op" to s.string(),
        "targets" to s.array(s.handle()), "detail" to s.string(),
    ))
    private val seeThrough = s.obj(mapOf(
        "kind" to s.constant(GeneratedOverrideQuality.SEE_THROUGH_KIND),
        "reason" to s.choices(*GeneratedOverrideQuality.SEE_THROUGH_REASONS.toTypedArray()),
    ))
    private fun finding(codes: List<GeneratedOverrideRule>, evidence: JsonObject) = s.obj(mapOf(
        "code" to s.choices(*codes.map { it.name }.toTypedArray()),
        "severity" to severity, "category" to category,
        "domain" to s.constant(GeneratedOverrideQuality.DOMAIN), "target" to s.handle(), "evidence" to evidence,
    ))
    private val finding = s.union(listOf(
        finding(GeneratedOverrideRule.entries - GeneratedOverrideRule.SUPERSEDED_ENTRY_SKIPPED - GeneratedOverrideRule.UNCHECKPOINTED_MESH_DRIFT_DROPPED - GeneratedOverrideRule.SEE_THROUGH_DROPPED, evidence),
        finding(listOf(GeneratedOverrideRule.SUPERSEDED_ENTRY_SKIPPED, GeneratedOverrideRule.UNCHECKPOINTED_MESH_DRIFT_DROPPED), skipped),
        finding(listOf(GeneratedOverrideRule.SEE_THROUGH_DROPPED), seeThrough),
    ))
    private val check = s.obj(mapOf("id" to s.handle(), "scope" to s.string(), "complete" to s.boolean()))
    private fun report(version: Int, domain: String, checkCount: Int, finding: JsonObject) = s.obj(mapOf(
        "version" to s.integer(version, version), "domain" to s.constant(domain), "fence" to s.constant("observation"),
        "decision" to s.choices("accept", "accept_with_diagnostics"), "can_proceed" to s.constant(true),
        "complete" to s.boolean(), "scope" to s.string(), "checks" to s.array(check, checkCount, checkCount),
        "findings" to s.array(finding),
    ))

    /** [io.github.psd2live.core.quality.RegenerationQuality.report]. */
    val regeneration = report(io.github.psd2live.core.quality.RegenerationQuality.VERSION,
        io.github.psd2live.core.quality.RegenerationQuality.DOMAIN, 2, s.obj(mapOf(
            "code" to s.choices(*io.github.psd2live.core.quality.RegenerationRule.entries.map { it.name }.toTypedArray()),
            "severity" to severity, "category" to category,
            "domain" to s.constant(io.github.psd2live.core.quality.RegenerationQuality.DOMAIN), "target" to s.string(),
            "evidence" to s.obj(mapOf("kind" to s.choices(*io.github.psd2live.core.RigRegeneration.IssueKind.entries.map { it.code }.toTypedArray()), "detail" to s.string()), setOf("kind")),
        )))

    /** [io.github.psd2live.core.quality.SkeletonBindingQuality.report]. */
    val skeleton = report(io.github.psd2live.core.quality.SkeletonBindingQuality.VERSION,
        io.github.psd2live.core.quality.SkeletonBindingQuality.DOMAIN, 1, s.obj(mapOf(
            "code" to s.choices(*io.github.psd2live.core.quality.SkeletonBindingRule.entries.map { it.name }.toTypedArray()),
            "severity" to severity, "category" to category,
            "domain" to s.constant(io.github.psd2live.core.quality.SkeletonBindingQuality.DOMAIN), "target" to s.handle(),
            "evidence" to s.obj(mapOf("bone" to s.handle()), emptySet()),
        )))

    /** [GeneratedOverrideQuality.report]. */
    val generatedOverrides = report(GeneratedOverrideQuality.VERSION, GeneratedOverrideQuality.DOMAIN, 3, finding)
}
