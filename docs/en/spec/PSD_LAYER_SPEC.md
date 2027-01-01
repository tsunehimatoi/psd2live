<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PSD_LAYER_SPEC.md) · **English** · [한국어](../../ko/spec/PSD_LAYER_SPEC.md) · [日本語](../../ja/spec/PSD_LAYER_SPEC.md)

# PSD Assets and Naming

[Documentation](../README.md) · [User Guide](../guide/USER_GUIDE.md)

This page covers asset preparation. Automatic classification is only a starting point — you can edit tags and variants in the layer table anytime after import (see [Semantic Tags](#semantic-tags)).

## Preparing Artwork

An 8-bit RGB layered PSD with a transparent background is recommended for automatic rigging, though strict naming or folder structure is not required beforehand. The reader also supports 16-bit RGB/grayscale, indexed color, and 1-bit bitmap; flattened PSDs import their composite image as a single layer. Text, vector shapes, layer styles, and adjustment effects rely on rasterized pixels already stored in the file and do not retain full Photoshop editing semantics. A mostly upright pose with separated parts improves auto-rigging, but is not an import gate.

## Import Tolerance and Limits

- Unknown names, duplicate layer names, and duplicate group names never block import; duplicate groups receive distinct internal paths while preserving display names.
- If a single layer's pixel channels fail to decode, the layer retains its name and bounds with empty pixels and emits a warning while remaining layers continue loading. Empty pixels do not mean corrupted data was recovered — always keep the original PSD.
- PSD parsing and RLE decoding support cancellation checkpoints; preset builds report their active stage. Large canvases, many layers, and simulation bakes can still take time, and successful import does not guarantee production-ready motion without review.
- Unsupported formats: PSB, 32-bit float, CMYK, Lab, multichannel, and duotone. Severely corrupted files or those exceeding available memory fail cleanly with an explicit error.

The layering and naming guidelines below improve automatic recognition and deformation quality and can be refined after import.

Unnamed pixel layers inherit the nearest specific part folder (such as "face", "mouth", "brow"); broad folders like "body" or "eye" do not assign pixel roles directly. Explicit layer names take precedence, and generic layer numbers are not treated as variant switch IDs for inherited parts. Un-sided single eyebrows infer their side from eye positions; manual classifications always take priority.

Linear Dodge (Add), Glow Dodge, and Linear Light map to Additive; Multiply, Linear Burn, and Color Burn map to Multiply. Screen stays Screen (downgraded to Additive with a loss entry when exporting to runtimes older than Cubism 5.3). All other blend modes render as Normal. Auto-rigging preserves source folder visibility. Unclipped Multiply groups composite internally first, then multiply against lower layers at group opacity. Independently compositable Normal groups also preserve group opacity (Pass-Through groups require Normal unclipped children).

Pre-drawn translucent brows/eyes over hair can be placed in an `眼眉透发` group; auto-rigging clips the composited group to visible front hair below while preserving group opacity. Multiply hair shadows in a `刘海脸部投影` group clip to the main face layer below. Shadow layers named `front hair shadow fringe 1` pair with `front hair fringe 1` (verifying source alpha overlap) to share the same strand's head-turn trajectory. Headbands turning with the back of the head can be named `headwear rear` or `后置头饰`.

## Without PSD: Layout Manifest

Programmatically split parts (such as AI layer separation outputs) can skip PSD and use a [Layout Manifest](LAYOUT_MANIFEST.md): a JSON file (or a zip containing it at root) listing each layer's image, canvas rect, stacking order, group, tags, variants, and reference flag (e.g., original unsplit art shown on canvas but excluded from rigging and export). Small parts can carry higher pixel density than the canvas and open directly as a laid-out ungenerated project. Layers without tags follow the naming rules on this page.

## Part Layering

### Eyes and Eyelashes
- **Recommended separation**: Separate sclera (eye white), iris/pupil, and eyelashes; draw the full iris including the portion covered by eyelids.
- **Eyelash detail**: May contain multiple main strokes, tips, and side wraps (numeric suffixes denote coexisting layers by default); mark independent lower lashes as `lower`, eyelid crease lines as `lid`, and shadows as `shadow`.
- **Head-turn friendly**: Separate upper lash line (outer lash wing optionally separate), sclera (drawn large with edges hidden by lashes), iris (full circle clipped to sclera), pupil, and highlights. Irises and highlights barely deform on head turn while the eyelid opening deforms around them.

### Mouth and Oral Cavity
- **Baseline**: Provide maximum open-mouth artwork; the cavity may be one layer or separated into upper teeth, lower teeth, and tongue (closed-mouth art cannot synthesize a missing interior).
- **Painted lips / fine articulation (two groups recommended)**:
  - **Cavity group**: `口腔` (full open-mouth fill, may have opacity 0 as a pure clipping mask), `口腔底` (drawn larger than the opening and clipped to `口腔`), `上牙` / `下牙` / `舌` (drawn as natural arches, flat or gentle U-shape rather than clipped ∩), and interior shadow layers.
  - **Lip group**: `上唇`, `下唇` (including a ring of face-colored skin around the lips), and lineart `上唇线`, `下唇线` (closed curves meeting cleanly at left and right mouth corners).
- **Auto-outline**: Generated only for single-cavity mouths lacking lip artwork. Suppressed whenever lip lines, lip skin, closed mouth seam, or overlapping full mouth-shape variants exist; interior clipped layers, highlights, and shadows do not count as outlines. Hidden lip layers with pixels still count.
- **Tongue out**: Enabling tongue-out automatically generates an extended tongue copy (unclipped from cavity, placed above lower lip and below upper lip) — no extra art layer needed.

### Face, Features, and Hair
- **Face skin**: Draw as one continuous piece (or clean contour band) with clear chin, jaw angle, cheeks, and temples so head turn preserves the character's silhouette from detected landmarks.
- **Nose and ears**: Nose may be painted on the face or on its own layer (separate nose leads head turn most; complex noses can split bridge, base, and side shadow). Draw full ears so they tuck behind hair during head turn.
- **Hair**: Separate front hair, side hair (`side`), and back hair; leave generous overlap behind occluded areas for motion.

## Name Reference

Known classifier tags and representative aliases (excluding `UNKNOWN`; see source for the full list):

| Tag | Names / Aliases |
| --- | --- |
| `BACK_HAIR` | `back hair`, `后发`, `后髪`, `后脑勺`, `뒷머리` |
| `FRONT_HAIR` | `front hair`, `前发`, `前髪`, `刘海`, `앞머리` |
| `HEADWEAR` | `headwear`, `帽子`, `头饰`, `頭飾`, `모자` |
| `FACE` | `face`, `脸`, `臉`, `脸部`, `얼굴` |
| `FACE_DETAIL` | `facedetail`, `脸部细节`, `面部细节`, `腮红`, `볼터치` |
| `IRIDES` | `irides`, `瞳孔`, `虹膜`, `眼珠`, `눈동자` |
| `EYEBROW` | `eyebrow`, `眉毛`, `眉`, `まゆ毛`, `눈썹` |
| `EYEWHITE` | `eyewhite`, `眼白`, `白眼`, `白目`, `흰자` |
| `EYELASH` | `eyelash`, `睫毛`, `まつ毛`, `まつげ`, `속눈썹` |
| `EYE_CLOSE` | `eye close`, `闭眼`, `閉眼`, `目閉じ`, `감은 눈` |
| `EYEWEAR` | `eyewear`, `眼镜`, `眼鏡`, `めがね`, `안경` |
| `EARS` | `ears`, `耳朵`, `耳`, `みみ`, `귀` |
| `EARWEAR` | `earwear`, `耳环`, `耳環`, `耳饰`, `귀걸이` |
| `NOSE` | `nose`, `鼻子`, `鼻`, `はな`, `코` |
| `MOUTH` | `mouth`, `口`, `嘴`, `嘴巴`, `입`, `上唇`, `下唇`, `上唇线`, `下唇线`, `upper lip`, `lower lip line` |
| `MOUTH_OPEN` | `mouth open`, `张嘴`, `張嘴`, `开口`, `벌린 입` |
| `MOUTH_CLOSE` | `mouth close`, `闭嘴`, `閉嘴`, `闭口`, `다문 입` |
| `TOOTH_T` | `tooth-t`, `上牙`, `上歯`, `上齿`, `윗니` |
| `TOOTH_B` | `tooth-b`, `下牙`, `下歯`, `下齿`, `아랫니` |
| `TONGUE` | `tongue`, `舌头`, `舌頭`, `舌`, `혀` |
| `NECK` | `neck`, `脖子`, `颈部`, `頸部`, `목` |
| `NECKWEAR` | `neckwear`, `领饰`, `領飾`, `围巾`, `목도리` |
| `TOPWEAR` | `topwear`, `上衣`, `衣服`, `服装`, `상의` |
| `HANDWEAR` | `handwear`, `手臂`, `手`, `腕`, `팔` |
| `BOTTOMWEAR` | `bottomwear`, `下装`, `下裝`, `裤子`, `치마` |
| `LEGWEAR` | `legwear`, `腿`, `大腿`, `小腿`, `다리` |
| `FOOTWEAR` | `footwear`, `脚`, `腳`, `鞋`, `신발` |
| `TAIL` | `tail`, `尾巴`, `尾`, `しっぽ`, `꼬리` |
| `WINGS` | `wings`, `翅膀`, `翼`, `つばさ`, `날개` |
| `OBJECTS` | `objects`, `道具`, `物件`, `소품` |

## Semantic Tags

Recognized parts and sides appear in the editor as editable tag sets. Generator-recognized combinations are listed below; any other text is a user tag and does not affect generation. `left` / `right` indicate side. See [LayerTags.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/analysis/LayerTags.kt) for the full vocabulary and matching rules.

| Tag | Semantic Tags | Tag | Semantic Tags |
| --- | --- | --- | --- |
| `BACK_HAIR` | `hair` `back` | `MOUTH` | `mouth` |
| `FRONT_HAIR` | `hair` `front` | `MOUTH_OPEN` | `mouth` `open` |
| `HEADWEAR` | `headwear` | `MOUTH_CLOSE` | `mouth` `closed` |
| `FACE` | `face` | `TOOTH_T` | `teeth` `upper` |
| `FACE_DETAIL` | `face` `detail` | `TOOTH_B` | `teeth` `lower` |
| `IRIDES` | `eye` `iris` | `TONGUE` | `tongue` |
| `EYEBROW` | `brow` | `NECK` | `neck` |
| `EYEWHITE` | `eye` `white` | `NECKWEAR` | `neck` `accessory` |
| `EYELASH` | `eye` `lash` | `TOPWEAR` | `top` |
| `EYE_CLOSE` | `eye` `closed` | `HANDWEAR` | `arm` |
| `EYEWEAR` | `eyewear` | `BOTTOMWEAR` | `bottom` |
| `EARS` | `ear` | `LEGWEAR` | `leg` |
| `EARWEAR` | `ear` `accessory` | `FOOTWEAR` | `foot` |
| `NOSE` | `nose` | `TAIL` / `WINGS` / `OBJECTS` | `tail` / `wings` / `object` |

## Left/Right Sides and Splitting

Left and right refer to the character's own sides (character left is usually on the viewer's right). Supported markers include `eyelash-l`, `eyelash-r`, `eyelash_left`, `左睫毛`, `왼쪽 속눈썹`, `속눈썹_우`; single Korean syllables `좌` / `우` require separators or parentheses. Arrows `>` / `<` also work with separators or parentheses: `>` is character left (pointing toward screen right) and `<` is character right, e.g., `눈썹_>`, `흰자(<)`.

Eyelid blush, eyeliner highlights, and eyeliner overlays can use `eyelash eye-detail-l/r`; they deform with the surrounding eye skin while main lashes and see-through layers stay separate. Brow shadows can use `eyebrow brow-detail-l/r`. If artwork already provides brows drawn over bangs, mark them `eyebrow front-l/r` or `eyebrow cover-l/r` so auto see-through brows respect existing same-side coverage.

Un-sided bilateral layers (e.g., both eyes painted on one layer) are not auto-split on import and generate as one part; split them in PSD or split by mesh/polygon in the editor and verify classification. Legacy `:r` / `:l` auto-splits remain preserved in older projects.

## Numbers and Variants

Numbers like `front hair 1` distinguish layers; the classifier also strips common Photoshop copy suffixes. Numeric names alone do not create expression switches: toggle variants require a parameter, and switch variants require a shared parameter with distinct switch IDs.

## Unknown Layers and Verification

Unrecognized layers are never dropped solely for unknown names; they generate meshes with fallback ownership and can be reclassified in the Layers panel. Always verify neutral pose, eye/mouth articulation, head turns, and hair motion for draw order, left/right side, clipping masks, and gaps.

[LayerClassifier.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/analysis/LayerClassifier.kt) · [Parameters](DEFORMER_AND_PARAMETER_SPEC.md)
