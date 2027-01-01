/** Infers per-layer part roles from multilingual names, folder paths, blending modes, and layout. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.art.LayerBlend
import java.text.Normalizer
import java.util.Locale


import io.github.psd2live.document.PartRole
import io.github.psd2live.document.SemanticTag

/**
 * Guesses each layer's [PartRole] from what the art shows: first its name and folder (Chinese, Japanese, English and
 * Korean words), then where it sits among the layers of its part and how it blends - a small screen or bright layer
 * inside the iris is a highlight, a lash layer below the eye's middle the lower lash. A role the user set wins, and
 * [PartRole.PLAIN] keeps the guess away. Only the rig's modules read roles; a legacy rig ignores them.
 */
object PartRoles {
	val lidSkinNames = listOf("眼皮", "上眼皮", "下眼皮", "眼睑", "上眼睑", "下眼睑", "眼瞼", "上眼瞼", "下眼瞼",
		"eyelid skin", "upper eyelid skin", "lower eyelid skin")
	val eyeDetailNames = listOf("眼角红晕", "上眼角红晕", "下眼角红晕", "眼眶红晕", "眼睑红晕", "眼瞼紅暈",
		"上眼睑红晕", "下眼睑红晕", "上眼瞼紅暈", "下眼瞼紅暈", "眼睑阴影", "眼瞼陰影", "眼角黑影", "眼窝高光", "眼窝阴影",
		"眼眶阴影", "下眼眶阴影", "眼眶陰影", "下眼眶陰影", "眼线高光", "眼線高光", "睫毛高光",
		"眼线遮盖", "眼線遮蓋", "eye corner tint", "eyelid tint", "eyelid makeup", "eyelid shadow",
		"eyeliner highlight", "lash highlight", "eyeliner cover", "eyelash detail", "eye-detail")
	val browCoverNames = setOf("eyebrow cover", "brow cover", "眉毛遮盖", "眉毛遮蓋")
	val browFrontNames = setOf("eyebrow front", "brow front", "眉前", "眉毛前")
	val browDetailNames = listOf("眉前阴影", "眉后阴影", "眉前陰影", "眉後陰影", "眉毛阴影", "眉毛陰影",
		"eyebrow shadow", "brow shadow", "eyebrow detail", "brow detail", "brow-detail")
	private val throughHairGroupNames = setOf("眼眉透发", "眼眉透髮", "眼透发", "眼透髮", "眉透发", "眉透髮",
		"eye and brow through hair", "eye through hair", "brow through hair")

	fun isThroughHairGroup(name: String): Boolean = normalize(name).trim() in throughHairGroupNames

	fun isAuthoredBrowCover(name: String): Boolean =
		LayerClassifier.classify(name).normalizedName.let { it in browCoverNames || it in browFrontNames }

	private val names: List<Pair<PartRole, List<String>>> = listOf(
		PartRole.EYE_DETAIL to eyeDetailNames,
		PartRole.BROW_DETAIL to (browDetailNames + browCoverNames),
		PartRole.PUPIL to listOf("瞳孔", "pupil", "동공"),
		// Highlights and shadows before lips so lip highlights/shadows do not collapse to lip skin.
		PartRole.HIGHLIGHT to listOf("高光", "高亮", "反光", "光点", "ハイライト", "ﾊｲﾗｲﾄ", "highlight", "shine", "gloss", "sparkle", "glint", "하이라이트", "반사광"),
		PartRole.SHADOW to listOf("阴影", "陰影", "暗部", "投影", "影", "かげ", "シャドウ", "shadow", "shade", "그림자", "음영"),
		// Before the lips: a lip's line names the lip too.
		PartRole.UPPER_LINE to listOf("上唇线", "上唇線", "上嘴线", "上嘴唇线", "上嘴唇線", "上唇ライン", "上唇の線", "upper lip line", "upper lipline", "upperline", "윗입술 선", "윗입술선"),
		PartRole.LOWER_LINE to listOf("下唇线", "下唇線", "下嘴线", "下嘴唇线", "下嘴唇線", "下唇ライン", "下唇の線", "lower lip line", "lower lipline", "lowerline", "아랫입술 선", "아랫입술선"),
		PartRole.CLOSED_LINE to listOf("闭嘴线", "閉嘴線", "闭合嘴线", "閉合嘴線", "嘴唇中线", "嘴唇中線", "嘴唇缝", "嘴唇縫", "唇缝", "唇縫", "嘴缝", "嘴縫", "微笑嘴线", "默认嘴线", "默認嘴線", "closed line", "closedline", "mouth seam", "lip seam"),
		PartRole.UPPER_LIP to listOf("上唇", "上嘴唇", "上くちびる", "上嘴皮", "upper lip", "upperlip", "윗입술"),
		PartRole.LOWER_LIP to listOf("下唇", "下嘴唇", "下くちびる", "下嘴皮", "lower lip", "lowerlip", "아랫입술"),
		PartRole.LOWER to listOf("下睫毛", "下まつ毛", "下まつげ", "下睫", "下眼线", "下まぶた", "lower lash", "lowerlash", "under lash", "bottom lash", "lower eyelash",
			"아랫속눈썹", "아래 속눈썹", "하안검"),
		PartRole.LID to listOf("双眼皮", "雙眼皮", "二重", "眼皮线", "眼睑线", "眼瞼線", "まぶた線",
			"double eyelid", "eyelid line", "lid line", "eyelid crease", "쌍꺼풀", "쌍커풀"),
		PartRole.BLUSH to listOf("腮红", "腮紅", "红晕", "紅暈", "脸红", "頬", "ほほ", "ほお", "チーク", "照れ", "赤面", "blush", "cheek", "볼터치", "홍조", "블러셔"),
		PartRole.AHOGE to listOf("呆毛", "アホ毛", "あほ毛", "あほげ", "ahoge", "cowlick", "바보털", "더듬이"),
		PartRole.SIDE to listOf("侧发", "側髪", "侧髮", "鬓发", "鬓角", "鬢", "横髪", "もみあげ", "サイド", "side hair", "sidehair", "side lock", "옆머리", "구레나룻"),
		PartRole.TAIL to listOf("马尾", "馬尾", "双马尾", "雙馬尾", "ポニーテール", "ポニテ", "ツインテール", "ツインテ", "ponytail", "twintail", "twin tail", "포니테일", "트윈테일", "양갈래"),
		PartRole.BRAID to listOf("辫", "辮", "三つ編み", "みつあみ", "おさげ", "braid", "plait", "땋은", "땋은머리"),
		PartRole.ANIMAL to listOf("猫耳", "兽耳", "獸耳", "獣耳", "狐耳", "兔耳", "うさ耳", "犬耳", "ケモミミ", "けもみみ", "animal ear", "cat ear", "fox ear", "bunny ear",
			"kemomimi", "고양이귀", "동물귀", "여우귀", "토끼귀"),
		PartRole.RIBBON to listOf("蝴蝶结", "蝴蝶結", "丝带", "絲帶", "缎带", "緞帶", "领结", "領結", "飘带", "飄帶", "リボン", "ribbon", "bow", "리본", "나비넥타이"),
		PartRole.PENDANT to listOf("吊坠", "吊墜", "挂件", "掛件", "坠子", "耳坠", "流苏", "流蘇", "铃铛", "鈴鐺", "鈴", "ペンダント", "チャーム", "タッセル", "pendant",
			"charm", "tassel", "bell", "dangle", "펜던트", "방울", "술장식"),
		PartRole.REAR_HEADWEAR to listOf("headwear rear", "rear headwear", "rear-headwear", "后置头饰", "後置頭飾"),
		PartRole.RIGID to listOf("纽扣", "鈕扣", "扣子", "徽章", "胸针", "胸針", "ボタン", "バッジ", "ブローチ", "button", "badge", "brooch", "단추", "배지", "브로치"),
		PartRole.SLEEVE to listOf("袖子", "袖口", "袖", "そで", "sleeve", "cuff", "소매"),
		PartRole.SKIRT to listOf("裙", "スカート", "skirt", "치마", "스커트"),
	)

	private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

	/** The role a layer's [name] and its folder [groupPath] name, if one fits [tag]; the layer's own name wins over its folder's. */
	fun fromName(name: String, groupPath: String, tag: SemanticTag): PartRole? {
		fun find(text: String): PartRole? {
			val value = normalize(text)
			if (tag == SemanticTag.EYELASH && LayerClassifier.classify(value).normalizedName in lidSkinNames) return PartRole.EYE_DETAIL
			return names.firstOrNull { (role, words) -> role.fits(tag) && words.any { it in value } }?.first
		}
		return find(name) ?: groupPath.split('/').asReversed().firstNotNullOfOrNull { if (it.isEmpty()) null else find(it) }
	}

	/**
	 * [layers] with their roles: the user's ([overrides], by source layer ID) where set, else a guess from the name,
	 * else one from the layer's place among its part's layers. Layers whose role does not change keep their instance.
	 */
	fun infer(layers: List<ClassifiedLayer>, overrides: Map<String, LayerClassificationOverride>): List<ClassifiedLayer> {
		val roles = HashMap<ClassifiedLayer, PartRole?>()
		for (layer in layers) {
			val set = overrides[layer.source.id.raw]?.role
			roles[layer] = when {
				set == PartRole.PLAIN -> null
				set != null -> set.takeIf { it.fits(layer.semantic.tag) }
				else -> fromName(layer.source.name, layer.source.groupPath, layer.semantic.tag)
			}
		}
		val unset = layers.filter { overrides[it.source.id.raw]?.role == null && roles[it] == null && it.opaquePixels > 0 }
		for (layer in unset) roles[layer] = fromPlace(layer, layers.filter { it.opaquePixels > 0 }, roles)
		return layers.map { layer ->
			val role = roles[layer]
			if (role == layer.semantic.role) layer else layer.copy(semantic = layer.semantic.copy(role = role))
		}
	}

	/** A role guessed from where [layer] sits among [layers] and how it blends; null when nothing marks it. */
	private fun fromPlace(layer: ClassifiedLayer, layers: List<ClassifiedLayer>, roles: Map<ClassifiedLayer, PartRole?>): PartRole? {
		val tag = layer.semantic.tag
		val blend = layer.source.blend
		val lightening = blend == LayerBlend.Screen || blend == LayerBlend.ColorDodge || blend == LayerBlend.GlowDodge ||
			blend == LayerBlend.Lighten || blend == LayerBlend.Add || blend == LayerBlend.AddGlow || blend == LayerBlend.LighterColor
		val darkening = blend == LayerBlend.Multiply || blend == LayerBlend.LinearBurn || blend == LayerBlend.ColorBurn || blend == LayerBlend.Darken
		fun sameSide(other: ClassifiedLayer) = other !== layer && other.semantic.side == layer.semantic.side
		fun area(bounds: Bounds) = bounds.width.coerceAtLeast(0f) * bounds.height.coerceAtLeast(0f)
		fun inside(inner: Bounds, outer: Bounds, slack: Float) = inner.left >= outer.left - slack && inner.right <= outer.right + slack &&
			inner.top >= outer.top - slack && inner.bottom <= outer.bottom + slack
		return when (tag) {
			SemanticTag.IRIDES -> {
				// The iris is the largest iris layer of its side; a smaller one inside it that lightens or is bright is a highlight.
				val iris = layers.filter { (it === layer || sameSide(it)) && it.semantic.tag == SemanticTag.IRIDES && roles[it] == null }
					.maxByOrNull { area(it.bounds) } ?: return null
				if (iris === layer) return null
				val small = area(layer.bounds) < area(iris.bounds) * 0.45f
				val within = inside(layer.bounds, iris.bounds, iris.bounds.width * 0.15f)
				if (!small || !within) null
				else if (lightening || meanLuminance(layer) > 0.82f) PartRole.HIGHLIGHT
				else if (meanLuminance(layer) < 0.18f && area(layer.bounds) < area(iris.bounds) * 0.3f) PartRole.PUPIL
				else null
			}
			SemanticTag.EYELASH -> {
				if (darkening) return PartRole.SHADOW
				val white = layers.filter { (it.semantic.side == layer.semantic.side) && it.semantic.tag == SemanticTag.EYEWHITE }
					.maxByOrNull { area(it.bounds) }?.bounds
				val lashes = layers.filter { (it === layer || sameSide(it)) && it.semantic.tag == SemanticTag.EYELASH && roles[it] == null }
				val upper = lashes.maxByOrNull { area(it.bounds) } ?: return null
				if (upper === layer) return null
				val eye = white ?: upper.bounds
				val spanLeft = minOf(eye.left, upper.bounds.left)
				val spanRight = maxOf(eye.right, upper.bounds.right)
				val slackX = (spanRight - spanLeft) * 0.25f
				if (layer.bounds.right < spanLeft - slackX || layer.bounds.left > spanRight + slackX) return null
				when {
					// Below the eye's middle: the lower lash.
					layer.centroidY > eye.centerY + eye.height * 0.1f -> PartRole.LOWER
					// A thin line wholly above the upper lash's top edge: the double-eyelid line.
					layer.bounds.bottom <= upper.bounds.top + upper.bounds.height * 0.35f && layer.bounds.height < upper.bounds.height * 0.6f -> PartRole.LID
					else -> null
				}
			}
			SemanticTag.FACE_DETAIL -> when {
				darkening -> PartRole.SHADOW
				lightening -> PartRole.HIGHLIGHT
				else -> null
			}
			SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR -> when {
				darkening -> PartRole.SHADOW
				lightening -> PartRole.HIGHLIGHT
				tag == SemanticTag.FRONT_HAIR -> {
					// Front hair hanging beside the face, well past its middle, is a side lock.
					val face = layers.filter { it.semantic.tag == SemanticTag.FACE }.map { it.bounds }.reduceOrNull(Bounds::union) ?: return null
					val outside = layer.bounds.right < face.left + face.width * 0.3f || layer.bounds.left > face.right - face.width * 0.3f
					if (outside && layer.bounds.bottom > face.top + face.height * 0.7f && layer.bounds.width < face.width * 0.45f) PartRole.SIDE else null
				}
				else -> null
			}
			SemanticTag.BOTTOMWEAR -> if (darkening) PartRole.SHADOW else if (layer.semantic.side == io.github.psd2live.document.Side.NONE && skirtShaped(layer)) PartRole.SKIRT else null
			SemanticTag.NECK, SemanticTag.TOPWEAR -> if (darkening) PartRole.SHADOW else null
			SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN -> {
				val label = normalize(layer.source.name)
				if ("唇底色" in label || "嘴皮" in label || "唇皮" in label) {
					val mouthCenterY = layers.filter { it !== layer && it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN, SemanticTag.MOUTH_CLOSE) &&
						roles[it] in setOf(null, PartRole.CLOSED_LINE) }
						.map { it.bounds }.reduceOrNull(Bounds::union)?.centerY
					if (mouthCenterY != null) {
						if (layer.centroidY < mouthCenterY) PartRole.UPPER_LIP else PartRole.LOWER_LIP
					} else null
				} else null
			}
			else -> null
		}
	}

	/**
	 * Whether a bottom is a skirt: its hem at least about as wide as its waist and whole across its middle, where
	 * trousers part between the legs.
	 */
	private fun skirtShaped(layer: ClassifiedLayer): Boolean {
		val raster = layer.source.raster
		if (raster.width < 8 || raster.height < 8) return false
		fun opaque(x: Int, y: Int) = (raster.rgba[(y * raster.width + x) * 4 + 3].toInt() and 0xff) >= 128
		fun band(from: Float, to: Float): Pair<Float, Float> {
			var widths = 0f; var rows = 0; var middle = 0; var middleRows = 0
			for (y in (raster.height * from).toInt() until (raster.height * to).toInt()) {
				val xs = (0 until raster.width).filter { opaque(it, y) }
				if (xs.isEmpty()) continue
				widths += (xs.last() - xs.first()).toFloat(); rows++
				val mid = (xs.first() + xs.last()) / 2
				val reach = ((xs.last() - xs.first()) / 6).coerceAtLeast(1)
				middle += (mid - reach..mid + reach).count { opaque(it.coerceIn(0, raster.width - 1), y) }; middleRows += 2 * reach + 1
			}
			return (if (rows == 0) 0f else widths / rows) to (if (middleRows == 0) 0f else middle.toFloat() / middleRows)
		}
		val (waist, _) = band(0.05f, 0.15f)
		val (hem, whole) = band(0.8f, 0.9f)
		return waist > 0f && hem >= waist * 0.9f && whole > 0.7f
	}

	/** The mean luminance 0..1 of a layer's opaque pixels, sampled on a coarse grid. */
	private fun meanLuminance(layer: ClassifiedLayer): Float {
		val raster = layer.source.raster
		val rgba = raster.rgba
		val step = maxOf(1, maxOf(raster.width, raster.height) / 48)
		var sum = 0.0
		var count = 0
		for (y in 0 until raster.height step step) for (x in 0 until raster.width step step) {
			val i = (y * raster.width + x) * 4
			if ((rgba[i + 3].toInt() and 0xff) < 128) continue
			sum += (0.2126 * (rgba[i].toInt() and 0xff) + 0.7152 * (rgba[i + 1].toInt() and 0xff) + 0.0722 * (rgba[i + 2].toInt() and 0xff)) / 255.0
			count++
		}
		return if (count == 0) 0f else (sum / count).toFloat()
	}
}
