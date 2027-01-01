/** Provides an unchecked cast helper for mutable CMO3 graph list fields. */
package io.github.psd2live.targets.cubism.cmo3

@Suppress("UNCHECKED_CAST")
internal fun mutableGraphListOf(field: Any?): MutableList<Any?>? = field as? MutableList<Any?>
