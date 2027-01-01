/**
 * Builds blank CMO3 model skeletons, root part/parameter groups,
 * and shared sentinel GUID, color, and label-color helpers.
 */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.GroupLabel
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3TargetVersion
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CFloatColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLabelColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.AlphaComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CAffecterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtPathBrushSetting
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDeformerSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CEffectParameterGroups
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGameMotionSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGuidesSetting
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageCanvas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CLabelColorType
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelInfo
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelStateSetSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CMotionSyncSettingSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroupSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPhysicsSettingsSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPoint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CRandomPoseSettingManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ColorComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.EditorEdition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyFormMorphTargetSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridAccessKey
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformOnGrid
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelViewerSetting
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetBlendWeightConstraintSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.TextureImageGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CColor
import io.github.psd2live.targets.cubism.cmo3.format.type.CArrayList
import io.github.psd2live.targets.cubism.cmo3.format.type.CHashMap
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import java.util.UUID
import kotlin.math.roundToInt

internal object Cmo3SkeletonBuilder {
	internal const val ROOT_PARAMETER_GROUP_UUID: String = "e9fe6eff-953b-4ce2-be7c-4a7c3913686b"
	internal const val ROOT_PART_ID_STR: String = "__RootPart__"
	internal const val ROOT_PARAMETER_GROUP_ID_STR: String = "ParamGroupRoot"
	internal const val ROOT_DEFORMER_SENTINEL_UUID: String = "71fae776-e218-4aee-873e-78e8ac0cb48a"

	internal fun rootDeformerSentinel(): Guid =
		Guid("CDeformerGuid").apply {
			uuid = ROOT_DEFORMER_SENTINEL_UUID
			note = "ROOT"
		}

	internal class IconEntry(val path: String, val pngBytes: ByteArray)

	internal class BlankSkeleton(val root: CModelSource, val iconEntries: List<IconEntry>)

	internal fun buildBlank(
		modelName: String,
		canvasWidth: Int,
		canvasHeight: Int,
		targetVersionNo: Int,
		modelThumbnail: RasterImage? = null,
		pixelsPerUnit: Float? = null,
		originX: Float? = null,
		originY: Float? = null,
	): BlankSkeleton {
		val rootPart = buildRootPart(targetVersionNo.supportsCmo3ExtendedBlend)
		val rootGroup = buildRootParameterGroup()
		val iconPaths = listOf("image.png", "image_0.png", "image_1.png")
		val icons =
			Cmo3Icons.MODEL_ICON_SIZES.mapIndexed { sizeIndex, size ->
				IconEntry(iconPaths[sizeIndex], if (modelThumbnail == null) blankPng(size) else Cmo3Icons.iconPngOf(modelThumbnail, size))
			}
		val root =
			CModelSource().apply {
				guid = freshGuid("CModelGuid")
				name = modelName
				editorEdition = EditorEdition().apply { edition = 11 }
				canvas =
					CImageCanvas().apply {
						pixelWidth = canvasWidth
						pixelHeight = canvasHeight
						background = CColor()
					}
				parameterSourceSet = CParameterSourceSet().apply { _sources = CArrayList<Any?>() }
				textureManager =
					CTextureManager().apply {
						textureList = TextureImageGroup().apply { children = CArrayList<Any?>() }
						_rawImages = CArrayList<Any?>()
						_modelImageGroups = CArrayList<Any?>()
						_textureAtlases = CArrayList<Any?>()
						isTextureInputModelImageMode = true
						previewReductionRatio = 1
						artPathBrushUsingLayeredImageIds = CArrayList<Any?>()
					}
				useLegacyDrawOrder__testImpl = false
				drawableSourceSet = CDrawableSourceSet().apply { _sources = CArrayList<Any?>() }
				deformerSourceSet = CDeformerSourceSet().apply { _sources = CArrayList<Any?>() }
				affecterSourceSet = CAffecterSourceSet().apply { _sources = CArrayList<Any?>() }
				partSourceSet = CPartSourceSet().apply { _sources = CArrayList<Any?>(mutableListOf(rootPart)) }
				physicsSettingsSourceSet =
					CPhysicsSettingsSourceSet().apply {
						_sourceCubismPhysics = CArrayList<Any?>()
						settingFPS = 120
					}
				this.rootPart = rootPart
				parameterGroupSet = CParameterGroupSet().apply { _groups = CArrayList<Any?>(mutableListOf(rootGroup)) }
				rootParameterGroup = rootGroup
				modelInfo =
					CModelInfo().apply {
						this.pixelsPerUnit =
							pixelsPerUnit?.takeIf { it.isFinite() && it > 0f }
								?: canvasWidth.takeIf { it > 0 }?.toFloat()
								?: 1f
						originInPixels =
							CPoint().apply {
								x = (originX?.takeIf { it.isFinite() } ?: (canvasWidth / 2f)).roundToInt()
								y = (originY?.takeIf { it.isFinite() } ?: (canvasHeight / 2f)).roundToInt()
							}
						_effectParameterGroups = CEffectParameterGroups().apply { _parameterGroups = CHashMap<Any?, Any?>() }
					}
				modelOptions = CHashMap<String, Any?>()
				_icon64 = Cmo3Icons.iconReferencing(64, icons[0].path)
				_icon32 = Cmo3Icons.iconReferencing(32, icons[1].path)
				_icon16 = Cmo3Icons.iconReferencing(16, icons[2].path)
				gameMotionSet =
					CGameMotionSet().apply {
						gameMotions = CArrayList<Any?>()
						gameMotionGroups = CArrayList<Any?>()
					}
				modelViewerSetting = ModelViewerSetting().apply { trackCursorSettings = ArrayList<Any?>() }
				guides = CGuidesSetting().apply { guidesModeling = CArrayList<Any?>() }
				this.targetVersionNo = targetVersionNo
				latestVersionOfLastModelerNo =
					if (targetVersionNo == Cmo3TargetVersion.LATEST_VERSION_NO) {
						5_000_000
					} else {
						targetVersionNo
					}
				artPathBrushesSetting = CArtPathBrushSetting().apply { brushes = CArrayList<Any?>() }
				randomPoseSetting =
					CRandomPoseSettingManager().apply {
						_settings = ArrayList<Any?>()
					}
				motionSyncSettingsSet =
					CMotionSyncSettingSourceSet().apply {
						_settingSourceSetMotionSync = LinkedHashSet<Any?>()
					}
				if (targetVersionNo.supportsCmo3V54Classes) {
					modelStateSetSet = CModelStateSetSet().apply {
						_modelStateSets = CArrayList<Any?>()
					}
				}
			}
		return BlankSkeleton(root, icons)
	}

	private fun buildRootPart(includeExtendedBlend: Boolean): CPartSource {
		val part = CPartSource()
		val formGuid = freshGuid("CFormGuid")
		val form =
			CPartForm().apply {
				guid = formGuid
				_source = part
				notes = ""
				drawOrder = 500
				opacity = 1f
				multiplyColor = identityMultiplyColor()
				screenColor = identityScreenColor()
			}
		return part.apply {
			localName = "Root Part"
			isVisible = true
			keyformGridSource =
				KeyformGridSource().apply {
					keyformsOnGrid =
						ArrayList<Any?>(
							mutableListOf(
								KeyformOnGrid().apply {
									accessKey = KeyformGridAccessKey().apply { _keyOnParameterList = ArrayList<Any?>() }
									keyformGuid = formGuid
								},
							),
						)
					keyformBindings = ArrayList<Any?>()
				}
			keyformMorphTargetSet = emptyMorphTargetSet()
			_extensions = CArrayList<Any?>()
			labelColor = undefinedLabelColor()
			guid = freshGuid("CPartGuid")
			id = Id("CPartId").apply { idstr = ROOT_PART_ID_STR }
			keyforms = CArrayList<Any?>(mutableListOf(form))
			defaultOrder_forEditor = 500
			partsEditColor = CColor()
			_childGuids = CArrayList<Any?>()
			clipGuidList = CArrayList<Any?>()
			colorComposition = ColorComposition.NORMAL
			if (includeExtendedBlend) alphaComposition = AlphaComposition.OVER
		}
	}

	private fun buildRootParameterGroup(): CParameterGroup =
		CParameterGroup().apply {
			name = "Root Parameter Group"
			description = ""
			folderIsOpened = false
			guid =
				Guid("CParameterGroupGuid").apply {
					uuid = ROOT_PARAMETER_GROUP_UUID
					note = "Root Parameter Group"
				}
			_childGuids = CArrayList<Any?>()
			id = Id("CParameterGroupId").apply { idstr = ROOT_PARAMETER_GROUP_ID_STR }
			labelColor = undefinedLabelColor()
		}

	internal fun freshGuid(kind: String): Guid =
		Guid(kind).apply {
			uuid = UUID.randomUUID().toString()
			note = "(no debug info)"
		}

	internal fun emptyMorphTargetSet(): Any =
		KeyFormMorphTargetSet().apply {
			_morphTargets = CArrayList<Any?>()
			blendWeightConstraintSet =
				MorphTargetBlendWeightConstraintSet().apply { _constraints = CArrayList<Any?>() }
		}

	internal fun identityMultiplyColor(): CFloatColor =
		CFloatColor().apply {
			red = 1f
			green = 1f
			blue = 1f
			alpha = 1f
		}

	internal fun identityScreenColor(): CFloatColor =
		CFloatColor().apply { alpha = 1f }

	internal fun undefinedLabelColor(): CLabelColor =
		CLabelColor().apply {
			customizedColorInt = -1
			labelType = CLabelColorType.UNDEFINED
		}

	internal fun parameterLabelColorOf(label: CLabelColor?): GroupLabel {
		if (label == null) return GroupLabel.None
		return when (label.labelType as? CLabelColorType) {
			null, CLabelColorType.UNDEFINED -> GroupLabel.None
			CLabelColorType.CUSTOM -> GroupLabel.Custom(label.customizedColorInt)
			CLabelColorType.RED -> GroupLabel.Preset("RED")
			CLabelColorType.ORANGE -> GroupLabel.Preset("ORANGE")
			CLabelColorType.YELLOW -> GroupLabel.Preset("YELLOW")
			CLabelColorType.GREEN -> GroupLabel.Preset("GREEN")
			CLabelColorType.BLUE -> GroupLabel.Preset("BLUE")
			CLabelColorType.PURPLE -> GroupLabel.Preset("PURPLE")
		}
	}

	internal fun cLabelColorOf(color: GroupLabel): CLabelColor =
		when (color) {
			GroupLabel.None -> undefinedLabelColor()
			is GroupLabel.Custom ->
				CLabelColor().apply {
					customizedColorInt = color.argb
					labelType = CLabelColorType.CUSTOM
				}
			is GroupLabel.Preset ->
				CLabelColor().apply {
					customizedColorInt = 0
					labelType = when (color.name) {
						"RED" -> CLabelColorType.RED
						"ORANGE" -> CLabelColorType.ORANGE
						"YELLOW" -> CLabelColorType.YELLOW
						"GREEN" -> CLabelColorType.GREEN
						"BLUE" -> CLabelColorType.BLUE
						"PURPLE" -> CLabelColorType.PURPLE
						else -> CLabelColorType.UNDEFINED
					}
				}
		}

	internal fun blankPng(size: Int): ByteArray = PngCodec.write(RasterImage(size, size, ByteArray(size * size * 4)))
}
