/** Verifies material folder context menu actions include nested items and exclude siblings. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.pointer.*
import io.github.psd2live.project.*
import kotlinx.coroutines.*
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class MaterialsContextMenuTest {

    @Test fun folderActionsIncludeNestedMaterialsAndExcludeSiblingFolders() {
        fun item(id: String, folder: String?) = ImageAsset(
            AssetId(id), id, folder, AssetKind.BITMAP, AssetOrigin.USER_IMPORT,
            DirectRasterPixelData(LayerRaster(1, 1, byteArrayOf(0, 0, 0, -1))),
        )
        val direct = item("direct", "folder")
        val nested = item("nested", "child")
        val sibling = item("sibling", "other")
        val loose = item("loose", null)
        val library = AssetPool(listOf(AssetFolder("folder", "Folder", null), AssetFolder("child", "Child", "folder"),
            AssetFolder("other", "Other", null), AssetFolder("empty", "Empty", null)), listOf(direct, nested, sibling, loose))
        assertEquals(listOf(direct, nested), materialMenuItems(library, "folder"))
        assertEquals(listOf(nested), materialMenuItems(library, "child"))
        assertEquals(listOf(loose), materialMenuItems(library, "loose"))
        assertTrue(materialMenuItems(library, "empty").isEmpty())
        assertTrue(materialMenuItems(library, "missing").isEmpty())
    }
}
