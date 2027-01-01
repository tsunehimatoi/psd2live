/** Conversions between RuntimeTarget, MocVersion, and Cmo3TargetVersion. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.targets.cubism.cmo3.format.Cmo3TargetVersion
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion

public fun RuntimeTarget.mocVersion(): MocVersion =
	when (this) {
		RuntimeTarget.NoTarget -> MocVersion.V53
		RuntimeTarget.Ayagami -> MocVersion.V50
		RuntimeTarget.Cubism30 -> MocVersion.V30
		RuntimeTarget.Cubism33 -> MocVersion.V33
		RuntimeTarget.Cubism40 -> MocVersion.V40
		RuntimeTarget.Cubism42 -> MocVersion.V42
		RuntimeTarget.Cubism50 -> MocVersion.V50
		RuntimeTarget.Cubism53 -> MocVersion.V53
	}

public fun RuntimeTarget.cmo3TargetVersion(): Cmo3TargetVersion? =
	when (this) {
		RuntimeTarget.NoTarget -> null
		RuntimeTarget.Ayagami -> Cmo3TargetVersion.V50
		RuntimeTarget.Cubism30 -> Cmo3TargetVersion.V30
		RuntimeTarget.Cubism33 -> Cmo3TargetVersion.V33
		RuntimeTarget.Cubism40 -> Cmo3TargetVersion.V40
		RuntimeTarget.Cubism42 -> Cmo3TargetVersion.V42
		RuntimeTarget.Cubism50 -> Cmo3TargetVersion.V50
		RuntimeTarget.Cubism53 -> Cmo3TargetVersion.V53
	}

public fun RuntimeTarget.cmo3TargetVersionNo(): Int =
	cmo3TargetVersion()?.versionNo ?: Cmo3TargetVersion.LATEST_VERSION_NO

public fun RuntimeTarget.cmo3FileFormatVersion(): String =
	when (this) {
		RuntimeTarget.NoTarget -> "504000000"
		RuntimeTarget.Cubism53 -> Cmo3TargetVersion.V53.fileFormatVersion
		else -> Cmo3TargetVersion.V50.fileFormatVersion
	}

public fun runtimeTargetOfCmo3Target(version: Cmo3TargetVersion?): RuntimeTarget =
	when (version) {
		null -> RuntimeTarget.NoTarget
		Cmo3TargetVersion.V30 -> RuntimeTarget.Cubism30
		Cmo3TargetVersion.V33 -> RuntimeTarget.Cubism33
		Cmo3TargetVersion.V40 -> RuntimeTarget.Cubism40
		Cmo3TargetVersion.V42 -> RuntimeTarget.Cubism42
		Cmo3TargetVersion.V50 -> RuntimeTarget.Cubism50
		Cmo3TargetVersion.V53 -> RuntimeTarget.Cubism53
	}

public fun runtimeTargetOfMocVersion(version: MocVersion): RuntimeTarget =
	when (version) {
		MocVersion.V30 -> RuntimeTarget.Cubism30
		MocVersion.V33 -> RuntimeTarget.Cubism33
		MocVersion.V40 -> RuntimeTarget.Cubism40
		MocVersion.V42 -> RuntimeTarget.Cubism42
		MocVersion.V50 -> RuntimeTarget.Cubism50
		MocVersion.V53 -> RuntimeTarget.Cubism53
	}
