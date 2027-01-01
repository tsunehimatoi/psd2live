/** Feature-capability predicates for CMO3 target schema versions. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.Cmo3TargetVersion

internal val Int.supportsCmo3ExtendedBlend: Boolean
	get() = this == Cmo3TargetVersion.LATEST_VERSION_NO || this == Cmo3TargetVersion.V53.versionNo

internal val Int.supportsCmo3V54Classes: Boolean
	get() = this == Cmo3TargetVersion.LATEST_VERSION_NO
