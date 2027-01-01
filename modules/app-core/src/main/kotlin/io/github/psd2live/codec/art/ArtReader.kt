/** Read-only codec specialization whose decoded model is the neutral [SourceArt] representation. */
package io.github.psd2live.codec.art

import io.github.psd2live.codec.ReadOnlyCodec
import io.github.psd2live.document.art.SourceArt

/**
 * A [io.github.psd2live.codec.FormatCodec] whose in-memory model is the neutral [SourceArt].
 */
interface ArtReader : ReadOnlyCodec<SourceArt>
