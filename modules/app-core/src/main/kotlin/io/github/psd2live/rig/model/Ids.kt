/** Strongly typed inline value-class identifiers for rig model entities. */
package io.github.psd2live.rig.model

import kotlin.jvm.JvmInline

@JvmInline
value class PartId(val raw: String)

@JvmInline
value class DrawableId(val raw: String)

@JvmInline
value class DeformerId(val raw: String)

@JvmInline
value class BoneId(val raw: String)

@JvmInline
value class ParameterId(val raw: String)

@JvmInline
value class ParameterGroupId(val raw: String)

@JvmInline
value class AtlasTileId(val raw: String)

@JvmInline
value class ArtSourceId(val raw: String)
