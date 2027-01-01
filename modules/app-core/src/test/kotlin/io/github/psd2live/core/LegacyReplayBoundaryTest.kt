/** Verifies legacy rigs authored before the skin modifier preserve their original evaluation path. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.modifier.RigModifierStack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Loading a rig authored before the skin modifier must preserve its original evaluation path. */
class LegacyReplayBoundaryTest {
    private val bone = SkeletonBone("prop", "Prop", null, BoneRole.CUSTOM, headX = 0f, headY = 0f,
        tailX = 20f, tailY = 10f, drawableIds = listOf("art"))

    @Test fun legacySpecAndStacklessOverlayRoundTripWithoutMigration() {
        val json = SkeletonSpec(bones = listOf(bone)).toJson()
        assertFalse("attachment" in json)
        assertFalse("rigPoses" in json)
        val spec = SkeletonSpec.fromJson(json)
        assertEquals(BoneAttachment.SemanticSlot(), spec.attachment)
        assertTrue(spec.rigPoses)
        assertEquals(json, spec.toJson())
        val overlay = RigEditOverlay.Empty.copy(skeleton = spec)
        assertSame(overlay, overlay.withSkeletonNode())
    }

    @Test fun oldExplicitStacksAcquireOneSkinAndRespectItsRemoval() {
        val spec = SkeletonSpec(bones = listOf(bone))
        val stack = RigModifierStack()
        val migrated = stack.withSkeleton(spec)
        assertEquals(listOf("skeleton.skin"), migrated.instances.map { it.type })
        assertSame(migrated, migrated.withSkeleton(spec))
        assertTrue(stack.instances.isEmpty())
        val removed = migrated.remove(migrated.instances.single().id)
        assertSame(removed, removed.withSkeleton(spec))
    }
}
