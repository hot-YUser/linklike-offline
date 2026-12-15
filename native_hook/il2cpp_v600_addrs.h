#pragma once

#include <cstdint>

namespace v65 {

// Verified v6.0.0 libil2cpp.so virtual addresses (base = dlsym("il2cpp_string_new") - kIl2CppStringNew)
namespace va {

// Exported anchor symbols for load-bias verification
constexpr uintptr_t kIl2CppStringNew           = 0x03DFC588;
constexpr uintptr_t kIl2CppDomainGet           = 0x03DFC148;

// Core Unity / TMPro / UI runtime calls
constexpr uintptr_t kObjectInstantiateParent   = 0x08AEC778; // Object.Instantiate(Object, Transform)
constexpr uintptr_t kObjectGetName             = 0x08AEBE8C;
constexpr uintptr_t kObjectSetName             = 0x08AEBF3C;
constexpr uintptr_t kGameObjectSetActive       = 0x08AE83A0;
constexpr uintptr_t kGameObjectGetActiveSelf   = 0x08AE83E4;
constexpr uintptr_t kGameObjectGetTransform    = 0x08AE82E4;
constexpr uintptr_t kGameObjectAddComponent    = 0x08AE82A0; // (GameObject, System.Type)
constexpr uintptr_t kGameObjectGetComponentT   = 0x08AE50C4; // (GameObject, System.Type)
constexpr uintptr_t kGameObjectGetCompInChild  = 0x08AE5330; // (GameObject, System.Type, bool includeInactive)
constexpr uintptr_t kComponentGetGameObject    = 0x08AE5010;
constexpr uintptr_t kComponentGetTransform     = 0x08AE4FD4;
constexpr uintptr_t kComponentGetComponentT    = 0x08AE504C; // (Component, System.Type)
constexpr uintptr_t kTransformFind             = 0x08AF45D8;
constexpr uintptr_t kTransformGetParent        = 0x08AF2E70;
constexpr uintptr_t kTransformGetChildCount    = 0x08AF4414;
constexpr uintptr_t kTransformGetChild         = 0x08AF4878;
constexpr uintptr_t kTransformSetSiblingIndex  = 0x08AF4504;
constexpr uintptr_t kTransformSetLocalScale    = 0x08AF3674;
constexpr uintptr_t kRectSetAnchoredPos        = 0x08AF2254;
constexpr uintptr_t kRectGetAnchoredPos        = 0x08AF21C4;
constexpr uintptr_t kRectSetSizeDelta          = 0x08AF2370;
constexpr uintptr_t kRectGetSizeDelta          = 0x08AF22E0;
constexpr uintptr_t kRectSetAnchorMin          = 0x08AF201C;
constexpr uintptr_t kRectSetAnchorMax          = 0x08AF2138;
constexpr uintptr_t kRectSetPivot              = 0x08AF248C;
constexpr uintptr_t kTmpTextGetText            = 0x08A253E8;
constexpr uintptr_t kTmpTextSetText            = 0x08A254D0;
constexpr uintptr_t kTmpTextSetTextBool        = 0x08A2A7BC;
constexpr uintptr_t kTmpTextGetFontSize        = 0x08A2614C;
constexpr uintptr_t kTmpTextGetEnableAutoSizing = 0x08A2637C;
constexpr uintptr_t kTmpTextSetEnableAutoSizing = 0x08A26384;
constexpr uintptr_t kTmpTextSetFontSizeMin     = 0x08A263D8;
constexpr uintptr_t kTmpTextSetFontSizeMax     = 0x08A26428;
constexpr uintptr_t kHookTmpUguiOnEnable       = 0x08A01BE8;
constexpr uintptr_t kHookTmp3dOnEnable         = 0x089FAA1C;
constexpr uintptr_t kUiTextGetText             = 0x08D49930;
constexpr uintptr_t kUiTextSetText             = 0x08D49938;
constexpr uintptr_t kHookUiTextOnEnable        = 0x08D4A03C;
constexpr uintptr_t kTmpSettingsGetFallbackFonts = 0x08A42D60;
constexpr uintptr_t kGraphicSetRaycastTarget   = 0x08BD3684;
constexpr uintptr_t kButtonGetOnClick          = 0x08BC85FC;
constexpr uintptr_t kUnityEventRemoveAll       = 0x08AF9C18;
constexpr uintptr_t kAnimatorSetBoolStr        = 0x08AA169C;
constexpr uintptr_t kAnimatorSetTriggerStr     = 0x08AA1894;
constexpr uintptr_t kAnimatorPlayStrLayer      = 0x08AA279C;
constexpr uintptr_t kAnimatorUpdate            = 0x08AA2FDC;

// SuperScrollView
constexpr uintptr_t kLoopListViewNewItem       = 0x07DDE694;
constexpr uintptr_t kLoopListViewMoveToIndex   = 0x07DDD814;
constexpr uintptr_t kLoopListViewCurSnapIndex  = 0x07DE1804;

// Game singletons / managers
constexpr uintptr_t kGlobalGetInstance         = 0x03F56320;
constexpr uintptr_t kSceneChangerChangeScene   = 0x03F55264;
constexpr uintptr_t kGameDefineGetHomeBGM      = 0x03F3B324;
constexpr uintptr_t kSoundManagerPlayBgmStr    = 0x041CDF40;
constexpr uintptr_t kSoundManagerPlaySystemSe  = 0x041CDE0C;
constexpr uintptr_t kBgmPlayManagerSuspendHome = 0x04D040E0;
constexpr uintptr_t kHomeMenuDispPlayAnim      = 0x04B88578;
constexpr uintptr_t kHomeMenuDispNoAnim        = 0x04B8849C;
constexpr uintptr_t kHomeMenuCheckButtonState  = 0x04B86194;
constexpr uintptr_t kHomeMenuSetSchoolBadges   = 0x04B86234;
constexpr uintptr_t kHomeMenuUpdateOnTime      = 0x04B87A54;
constexpr uintptr_t kTweenKill                 = 0x051698A8; // DG.Tweening.TweenExtensions.Kill(Tween, bool)
constexpr uintptr_t kProfileTabFriendCardInit  = 0x04DB3544;
constexpr uintptr_t kProfileTabProfileInit     = 0x04DB513C;
constexpr uintptr_t kProfileDetailOnSnap       = 0x04DB5BA8;
constexpr uintptr_t kFanLevelRankingInit       = 0x03F82B2C;
constexpr uintptr_t kFanLevelRankingUpdateView = 0x03F82C08;
constexpr uintptr_t kHeaderItemNormalSetRank   = 0x04B858B4; // HeaderItemNormal.<Init>b__2_1(int rankId)
constexpr uintptr_t kPointerChapterPointClick  = 0x04B93B10; // PointerSceneChangeMenuChapterPoint.OnPointerClick()
constexpr uintptr_t kHailstormCrc64CalcChar    = 0x04EE5594; // uint64_t Crc64.Calc(ReadOnlySpan<char>)
constexpr uintptr_t kServerTimeSetTime         = 0x04FCE3FC; // void Inspix.ServerTime.set_Time(DateTime utcDateData)

// Hook targets (all prologue-audited >= 16B)
constexpr uintptr_t kHookHeaderItemNormalInit          = 0x04B85698;
constexpr uintptr_t kHookCommonHeaderUpdate            = 0x04B80430;
constexpr uintptr_t kHookCommonFooterMenuActive        = 0x04B6FF08;
constexpr uintptr_t kHookButtonCommonOnPointerClick    = 0x044BA2C8;
constexpr uintptr_t kHookProfileDetailInit             = 0x04DB5818;
constexpr uintptr_t kHookProfileDetailOnUpdateListView = 0x04DB5A94;
constexpr uintptr_t kHookFanLevelDetailInitialize      = 0x03F84070;
constexpr uintptr_t kHookFanLevelDetailOnClickChara    = 0x03F849E4;
constexpr uintptr_t kHookFanLevelDetailActivePanel     = 0x03F844E8;
constexpr uintptr_t kHookTitleStartChangeSceneCb       = 0x04216F6C; // TitleSceneController.<>c::<OnClickStartButton>b__6_1
constexpr uintptr_t kHookHomeTopPanelInit              = 0x04D1E96C;
constexpr uintptr_t kHookMovieConfirmSetup             = 0x04B96210;
constexpr uintptr_t kHookBasePopupOpenAsync            = 0x0456D098;
constexpr uintptr_t kHookSettingMenuInit               = 0x04BA8B6C;
constexpr uintptr_t kHookSettingMenuOnClickInquiry     = 0x04BA9BE8;
constexpr uintptr_t kHookBgmPlayManagerPlayHome        = 0x04D04090;
constexpr uintptr_t kHookSoundManagerFadeOut           = 0x041CFAF4;
constexpr uintptr_t kHookSoundManagerForceMasterOut    = 0x041CCDCC;
constexpr uintptr_t kHookResourceMgrDeleteExceptCat    = 0x041C2148;
constexpr uintptr_t kHookCommonApiGetLauncherStatus    = 0x049BBD4C; // CommonApiCache.GetLauncherInfoStatus -> always Released(1)
constexpr uintptr_t kHookGachaCreateAssetBundleList    = 0x04C24934; // GachaSceneController.CreateAssetBundleList -> lazy skip .usm
constexpr uintptr_t kHookGachaSortComparator           = 0x04C2A9F8; // GachaSceneController.<>c.<SetGachaInfoList>b__13_0 -> pin & sort order
constexpr uintptr_t kHookAssetContainerLoadRealPath    = 0x04E8CB9C; // AssetContainer.LoadRealPath -> on-demand cache fallback

// Red badge suppression hooks
constexpr uintptr_t kHookSchoolBadgeSetActive          = 0x044BF064;
constexpr uintptr_t kHookSchoolBadgeMgrHasFlag         = 0x044C07E0;
constexpr uintptr_t kHookSchoolBadgeMgrCheckFlag       = 0x044BF968;
constexpr uintptr_t kHookHomeTopBeginnerBadge          = 0x04D26870;
constexpr uintptr_t kHookMusicSelectMissionBadge       = 0x0409C9C8;
constexpr uintptr_t kHookMusicSelectBeginnerBadge      = 0x040A22D8;
constexpr uintptr_t kHookCircleBadgeSetActive          = 0x04AE7354;
constexpr uintptr_t kHookGradePanelPrizeBadge          = 0x04C6A394;
constexpr uintptr_t kHookGachaTopUpdatePrizeBadge      = 0x04C37D70;
constexpr uintptr_t kHookNewRaidPanelSetItemBadge      = 0x042D0F6C;
constexpr uintptr_t kHookHomeMenuFriendBadge           = 0x04B895F4; // HomeMenu.<Start>b__82_3(bool) -> _freindListBatch

// Direct single-instruction patch targets inside v6.0.0 methods
// ProfileTopContainerDetail::Init:
//   0x04DB59A0: mov w1, wzr (_pageRightButton.SetActive(false)) -> mov w1, #1
//   0x04DB59C4: mov w1, wzr (_pageControl.SetActive(false))     -> mov w1, #1
//   0x04DB5A0C: mov w1, #1  (InitListView(1, ...))              -> mov w1, #2
constexpr uintptr_t kPatchProfileRightBtnActive        = 0x04DB59A0;
constexpr uintptr_t kPatchProfilePageCtrlActive        = 0x04DB59C4;
constexpr uintptr_t kPatchProfileInitListCount         = 0x04DB5A0C;
// TitleSceneController.<>c::<OnClickStartButton>b__6_1:
//   0x042170F8: mov w1, #3 (SceneId.Home) -> toggled dynamically to #35 (LoginBonus)
constexpr uintptr_t kPatchTitleLoginSceneId            = 0x042170F8;

} // namespace va

// Verified field offsets from v6.0.0 dump.cs
namespace off {

// Global
constexpr size_t kGlobalSceneChanger      = 0x28;
constexpr size_t kGlobalHeadFootCanvas    = 0x38;

// HeaderItemBase / HeaderItemNormal
constexpr size_t kHeaderButtonHelp        = 0x38;
constexpr size_t kHeaderButtonPlayerInfo  = 0x48;
constexpr size_t kHeaderButtonBgmPlayer   = 0x58;
constexpr size_t kHeaderTextName          = 0x70;
constexpr size_t kHeaderChapterRankText   = 0x78;

// CommonFooter
constexpr size_t kFooterAnimeMenuButton   = 0x58;
constexpr size_t kFooterSchoolBadge       = 0x60;
constexpr size_t kFooterHomeMenu          = 0x68;
constexpr size_t kFooterIsOpenMenu        = 0x90;

// HomeMenu
constexpr size_t kHomeMenuSeqAnime        = 0x178; // Sequence _aequenseMenuAnime
constexpr size_t kHomeMenuBannerDic       = 0x180; // Dictionary<eDisplayPosition, LauncherBannerImage>
constexpr size_t kHomeMenuStatusFirst     = 0x1B0; // 12 consecutive eLauncherInfoStatus int32 fields (0x1B0..0x1DC)
constexpr size_t kHomeMenuIsOpened        = 0x1EC; // bool <IsOpened>k__BackingField

// HomeTopPanel
constexpr size_t kHomeTopBeginnerBtn      = 0x38;
constexpr size_t kHomeTopBeginnerBadge    = 0x40;

// ProfileTopContainerDetail
constexpr size_t kProfileListView         = 0x38;
constexpr size_t kProfilePageControlList  = 0x48;
constexpr size_t kProfilePageLeftBtn      = 0x50;
constexpr size_t kProfilePageRightBtn     = 0x58;
constexpr size_t kProfilePageControl      = 0x60;
constexpr size_t kProfileInfoResCache     = 0x68;
constexpr size_t kLoopListViewScrollRect  = 0x50;
constexpr size_t kLoopListViewCurSnapIdx  = 0x120;

// TPopupFanLevelDetailView & FanLevelDetailPopRankingArea
constexpr size_t kFanLevelDetailArea      = 0x70;
constexpr size_t kFanLevelRankingArea     = 0x80;
constexpr size_t kFanLevelCharaList       = 0xA8;
constexpr size_t kFanRankingToDetailBtn   = 0x20;
constexpr size_t kFanCharaOrderId         = 0x20;

// TPopupSettingMenu
constexpr size_t kSettingMenuInquiryBtn   = 0x78;

// Badge GameObject offsets inside single-field badge components
constexpr size_t kSchoolBadgeGo           = 0x20;
constexpr size_t kMusicSelectMissionGo    = 0x68;
constexpr size_t kCircleBadgeGo           = 0x20;
constexpr size_t kNewRaidItemBadgeGo      = 0x30;

// TMPro.TMP_Text auto-sizing min/max fields (verified via /tmp/lovelive_re/dump.cs)
constexpr size_t kTmpFontSizeMin          = 0x250;
constexpr size_t kTmpFontSizeMax          = 0x254;

} // namespace off

// SceneDefine.SceneId constants
namespace scene {
constexpr int32_t kHome         = 3;
constexpr int32_t kChapterPoint = 32;
constexpr int32_t kLoginBonus   = 35;
} // namespace scene

struct V65Config {
    bool headerShowChapterRank        = true;
    bool headerShowBgmPlayer          = true;
    bool headerShowHelp               = true;
    bool headerShowOfflineBadge       = true;
    bool headerShowJewel              = false;
    bool headerOfflineBadgeOpensCon   = true;

    bool showBeginnerMission          = true;
    bool enableLoginBonus             = false;
    bool homeBgmUseV5                 = false; // false = v6 65-track player, true = v5 seasonal auto
    bool showMovieDownloadSize        = false;
    bool disableVolumeAutoProtect     = true;
    bool hideRedBadges                = true;

    bool titleShowCredits             = true;
    bool titleShowCopyright           = true;
    bool titleShowClearCache          = true;
    bool titleShowImportantNotice     = false;
    bool titleShowRefundInfo          = false;
    bool titleShowLegacyOnlineButtons = false;

    int32_t gachaPinSeriesId          = 0;
    bool gachaSortOldestFirst         = false;
    int64_t serverUtcTicks            = 0; // .NET UTC ticks (DateTimeKind.Utc = ticks | (1ULL << 62))
};

} // namespace v65
