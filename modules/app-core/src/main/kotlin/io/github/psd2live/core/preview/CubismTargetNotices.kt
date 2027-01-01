/** Adapters mapping rig RuntimeTarget and PuppetModel to Cubism target versions and feature-strip notices. */
package io.github.psd2live.core

import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.ExportNotice as CubismExportNotice
import io.github.psd2live.targets.cubism.RuntimeTarget as CubismRuntimeTarget
import io.github.psd2live.targets.cubism.cmo3FileFormatVersion
import io.github.psd2live.targets.cubism.cmo3TargetVersionNo
import io.github.psd2live.targets.cubism.moc3.export.Moc3VersionDowngrade
import io.github.psd2live.targets.cubism.mocVersion

private fun RuntimeTarget.toCubismTarget(): CubismRuntimeTarget = CubismRuntimeTarget.valueOf(name)

fun RuntimeTarget.mocVersionRig() = toCubismTarget().mocVersion()
fun RuntimeTarget.cmo3TargetVersionNoRig(): Int = toCubismTarget().cmo3TargetVersionNo()
fun RuntimeTarget.cmo3FileFormatVersionRig(): String = toCubismTarget().cmo3FileFormatVersion()

class RigFeatureNotice(val feature: RuntimeFeature, val subjects: List<String>)

fun stripForMoc3NoticesRig(puppet: PuppetModel, target: RuntimeTarget): List<RigFeatureNotice> =
	Moc3VersionDowngrade.strip(RigIrMapper.toIr(puppet), target.mocVersionRig()).notices
		.filterIsInstance<CubismExportNotice.FeatureStripped>()
		.map { RigFeatureNotice(RuntimeFeature.valueOf(it.feature.name), it.subjects) }

fun stripForCmo3NoticesRig(puppet: PuppetModel, target: RuntimeTarget): List<RigFeatureNotice> =
	Moc3VersionDowngrade.stripForCmo3(RigIrMapper.toIr(puppet), target.toCubismTarget()).notices
		.filterIsInstance<CubismExportNotice.FeatureStripped>()
		.map { RigFeatureNotice(RuntimeFeature.valueOf(it.feature.name), it.subjects) }
