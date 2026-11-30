<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/DEPTH_SPLIT.md) · **English** · [한국어](../../ko/guide/DEPTH_SPLIT.md) · [日本語](../../ja/guide/DEPTH_SPLIT.md)

# Depth Split Tutorial

[Documentation](../README.md) · [User Guide](USER_GUIDE.md) · [Canvas Editor](CANVAS_EDITOR.md)

Sometimes different parts of a single layer need to sit both in front of and behind another part. **Depth Split** duplicates the layer into front and back copies, sets their draw order around the middle part, and glues them together so they deform as one. All you need to do is erase the back portion from the new front layer.

This tutorial walks through a collar wrapping around a neck, then shows a second example with hair and shoulder accessories. It works on models generated from PSDs or images; imported CMO3 models are not yet supported.

## 1. Identify the Front/Back Overlap

In the image below, the back of the collar covers the neck. Because the entire collar lives on one layer, moving it wholly in front of or behind the neck leaves one side wrong.

![Before: the back of the collar sits in front of the neck](../../imgs/depth-split/collar-before.webp)

*Before: the back collar that should sit behind the neck renders in front of it.*

We want the back collar tucked behind the neck while the front flaps stay in front of the lower neck:

![Target: the neck sits between the back collar and front flaps](../../imgs/depth-split/collar-target.webp)

*Target: the neck emerges naturally from the collar.*

The desired stacking order is:

| Position | Part | Role |
| --- | --- | --- |
| Front | Collar layer · Front | Back collar erased; keeps only what belongs in front of the neck |
| Middle | Neck | Hides the back collar and is covered by the front flaps |
| Back | Collar layer · Back | Keeps the full original layer to supply the rear portion |

Here the collar is part of the full `topwear` layer, so we split `topwear` directly—no need to cut the collar out beforehand.

## 2. Select Both Topwear and Neck

Switch the edit canvas to **Object** mode, select the `topwear` layer containing the collar, then hold **Shift** and add the neck to the selection. You can also multi-select them in the hierarchy tree.

![Both topwear and neck selected, showing two bounding boxes on canvas](../../imgs/depth-split/select-layers.webp)

*Two selection boxes for topwear and neck: topwear will be split into front and back, with the neck sandwiched between them.*

You can include multiple middle ArtMeshes in the selection, but only one ArtMesh is split at a time. All other selected objects are placed between the front and back layers while preserving their relative draw order.

## 3. Right-Click Topwear and Run Depth Split

Keeping the multi-selection, right-click **topwear** and choose **Depth Split "topwear"**. The menu label updates to match your layer name—confirm it names the layer you want to duplicate before clicking.

![Context menu highlighting Depth Split topwear](../../imgs/depth-split/context-menu.webp)

*The highlighted menu item creates the front and back layers immediately and enters Paint mode with the Eraser on the front layer.*

The original layer is replaced by `topwear · Back` and `topwear · Front`, both starting with the original layer's full pixels. PSD2Live automatically arranges their draw order around the neck, copies meshes and deformations, and glues matching vertices so the front layer follows the back layer. The original layer is removed from the list; undo if you need to revert.

**If only topwear is selected:** Right-click it in the hierarchy tree, choose **Depth Split…**, pick the neck under **Between Objects**, verify the Front / Middle / Back order, and click **Create & Erase**.

## 4. Erase the Back Collar on the Front Layer

After creation, PSD2Live automatically selects the new front layer and switches to **Paint** mode with the **Eraser**. Verify the canvas top bar displays `topwear · Front`.

Zoom in on the collar and erase the rear collar area that belongs behind the neck, following the neck's edge. The arrows below mark the region to erase.

![Erasing the back collar on the topwear front layer](../../imgs/depth-split/erase-front.webp)

*Erase only the back collar on the front layer. The back layer keeps those pixels, revealing the neck in between.*

Use a larger eraser to clear the interior first, then a smaller brush to clean up the edge. Keep the front flaps and anything else that belongs in front of the neck—there is no need to erase the rest of the topwear.

If you erase too much, use **Undo** in the paint session bar. Other parts dim while painting to keep the active layer clear.

## 5. Apply and Check Poses

When finished erasing, click **Apply** on the canvas top bar or tool panel. Front layers created by Depth Split keep their existing mesh and deformations automatically, so no mesh rebuild is needed.

![Collar after applying: neck is visible while front flaps stay in front](../../imgs/depth-split/collar-result.webp)

*Result: the back collar sits behind the neck and the front flaps sit in front.*

Next, test head turns, tilts, and body rotation in the Parameters panel, paying close attention to the collar seam. If any pose still lets the back collar poke over the neck, return to Paint mode on the front layer, trim the edge further, and apply again.

Front and back layers deform together, while you control which pixels are erased. Save your `.psd2live` project to preserve the split, texture edits, and undo history.

## 6. Same Technique for Hair & Shoulder Accessories

In the example below, shoulder accessories and hair also need to weave in front of and behind each other. Identify the accessory layer to split and the hair layer that belongs in between.

![Before: hair and shoulder accessory occlusion needs adjustment](../../imgs/depth-split/shoulder-before.webp)

*Decide which parts of the accessory should appear in front of the hair and which should hide behind it.*

Multi-select the accessory layer and the hair, right-click the **accessory layer**, and run Depth Split. Then erase the parts of the accessory that should sit behind the hair on the new front layer.

![Erasing the front layer of the shoulder accessory](../../imgs/depth-split/shoulder-erase.webp)

*Trim only the hidden portions on the front layer; the back layer retains the complete artwork.*

Apply the edits, inspect the boundary between hair and accessory, and scrub parameters to verify occlusion in motion.

![After: hair and shoulder accessory interleave cleanly](../../imgs/depth-split/shoulder-result.webp)

*Result: a single accessory layer now supplies both foreground and background occlusion cleanly.*

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| Quick Depth Split menu not shown on canvas | Switch to Object mode and select both the mesh to split and at least one middle object; or open the dialog via **Depth Split…** in the hierarchy tree |
| Menu names the wrong layer | Right-click the layer to duplicate (topwear in the collar example, not the neck) |
| Looks unchanged right after splitting | The new front layer starts as a full copy—erase the parts that should be hidden behind the middle object |
| Prompted to apply or discard paint first | Commit or discard the active paint session before running Depth Split |
| Looks right from the front, clips when turning | Check multiple parameter poses, then return to the front layer to trim the edge further |
