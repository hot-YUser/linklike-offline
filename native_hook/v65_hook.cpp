#include "arm64_hook.h"
#include "il2cpp_v600_addrs.h"
#include "v65_i18n.h"

#include <algorithm>
#include <android/log.h>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <mutex>
#include <string>
#include <unistd.h>
#include <unordered_map>
#include <vector>

using namespace v65;

namespace {

static constexpr const char* kTag = "LinkLikeV65";

struct Vec2 { float x; float y; };
struct Vec3 { float x; float y; float z; };
struct UniTask { void* source; int64_t token; };

// Runtime state
static uintptr_t g_base = 0;
static void* g_il2cpp_handle = nullptr;
static std::atomic<bool> g_hooks_installed{false};
static std::mutex g_cfg_mutex;
static V65Config g_cfg{};
static std::atomic<bool> g_header_dirty{false};
static std::atomic<bool> g_home_dirty{false};
static std::atomic<bool> g_time_dirty{false};
static std::atomic<bool> g_login_bonus_shown{false};
static v65::I18nEngine g_i18n;
static std::atomic<bool> g_i18n_dirty{false};
static std::atomic<bool> g_tmp_fallback_logged{false};
static thread_local bool t_in_i18n = false;

// JNI bridge globals
static JavaVM* g_jvm = nullptr;
static jclass g_bridge_cls = nullptr;
static jmethodID g_mid_open_console = nullptr;
static jmethodID g_mid_get_asset_size = nullptr;
static jmethodID g_mid_ensure_asset_cached = nullptr;

// Exported IL2CPP C API pointers
using fn_il2cpp_string_new = void* (*)(const char*);
using fn_il2cpp_domain_get = void* (*)();
using fn_il2cpp_domain_get_assemblies = void** (*)(void*, size_t*);
using fn_il2cpp_assembly_get_image = void* (*)(void*);
using fn_il2cpp_class_from_name = void* (*)(void*, const char*, const char*);
using fn_il2cpp_class_get_type = void* (*)(void*);
using fn_il2cpp_type_get_object = void* (*)(void*);
using fn_il2cpp_gchandle_new_weakref = uint32_t (*)(void*, bool);
using fn_il2cpp_gchandle_get_target = void* (*)(uint32_t);
using fn_il2cpp_gchandle_free = void (*)(uint32_t);

static fn_il2cpp_string_new p_il2cpp_string_new = nullptr;
static fn_il2cpp_domain_get p_il2cpp_domain_get = nullptr;
static fn_il2cpp_domain_get_assemblies p_il2cpp_domain_get_assemblies = nullptr;
static fn_il2cpp_assembly_get_image p_il2cpp_assembly_get_image = nullptr;
static fn_il2cpp_class_from_name p_il2cpp_class_from_name = nullptr;
static fn_il2cpp_class_get_type p_il2cpp_class_get_type = nullptr;
static fn_il2cpp_type_get_object p_il2cpp_type_get_object = nullptr;
static fn_il2cpp_gchandle_new_weakref p_il2cpp_gchandle_new_weakref = nullptr;
static fn_il2cpp_gchandle_get_target p_il2cpp_gchandle_get_target = nullptr;
static fn_il2cpp_gchandle_free p_il2cpp_gchandle_free = nullptr;

inline bool is_unity_alive(void* obj) {
    if (!obj) return false;
    // UnityEngine.Object.m_CachedPtr sits at +0x10 and is cleared on Unity Destroy()
    return *reinterpret_cast<const uintptr_t*>(reinterpret_cast<const uint8_t*>(obj) + 0x10) != 0;
}

// GC-safe weak reference to scene-local UnityEngine.Object* (Unity main thread only)
struct WeakUnityRef {
    uint32_t handle = 0;

    void clear() {
        if (handle && p_il2cpp_gchandle_free) {
            p_il2cpp_gchandle_free(handle);
        }
        handle = 0;
    }

    void set(void* obj) {
        clear();
        if (obj && p_il2cpp_gchandle_new_weakref) {
            handle = p_il2cpp_gchandle_new_weakref(obj, false);
        }
    }

    void* get_alive() {
        if (!handle || !p_il2cpp_gchandle_get_target) return nullptr;
        void* obj = p_il2cpp_gchandle_get_target(handle);
        if (!obj) {
            clear();
            return nullptr;
        }
        if (!is_unity_alive(obj)) {
            clear();
            return nullptr;
        }
        return obj;
    }
};

// Live Unity object tracking (accessed on Unity main thread only)
static WeakUnityRef g_header_normal_ref;
static void* g_chapter_point_go = nullptr;
static void* g_chapter_point_btn = nullptr;
static void* g_chapter_point_trigger = nullptr;
static void* g_offline_badge_go = nullptr;
static void* g_offline_badge_btn = nullptr;
static WeakUnityRef g_home_top_panel_ref;
static void* g_sound_manager = nullptr;

static WeakUnityRef g_profile_detail_ref;
static void* g_profile_left_btn = nullptr;
static void* g_profile_right_btn = nullptr;

static WeakUnityRef g_fan_level_view_ref;
static void* g_fan_ranking_back_btn = nullptr;
static void* g_fan_current_chara_data = nullptr;

static void* g_title_console_btn = nullptr;
static WeakUnityRef g_pending_setting_menu_ref;

// Cached System.Type* objects
static void* g_type_button_common = nullptr;
static void* g_type_tmp_text = nullptr;
static void* g_type_ui_text = nullptr;
static void* g_type_ui_graphic = nullptr;
static void* g_type_profile_friend_card = nullptr;
static void* g_type_pointer_chapter_point = nullptr;

// Helper to resolve function pointer inside libil2cpp.so
template <typename Fn>
inline Fn fn_at(uintptr_t vaddr) {
    return reinterpret_cast<Fn>(g_base + vaddr);
}

inline void* mk_str(const char* utf8) {
    return p_il2cpp_string_new ? p_il2cpp_string_new(utf8) : nullptr;
}

inline std::string il2cpp_str_to_utf8(void* str_obj) {
    if (!str_obj) return {};
    int32_t len = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(str_obj) + 0x10);
    if (len <= 0 || len > 16384) return {};
    const uint16_t* chars = reinterpret_cast<const uint16_t*>(reinterpret_cast<const uint8_t*>(str_obj) + 0x14);
    std::string out;
    out.reserve(static_cast<size_t>(len));
    for (int32_t i = 0; i < len; ++i) {
        uint16_t c = chars[i];
        if (c >= 0xD800 && c <= 0xDBFF && (i + 1) < len) {
            uint16_t c2 = chars[i + 1];
            if (c2 >= 0xDC00 && c2 <= 0xDFFF) {
                uint32_t cp = 0x10000u + (((static_cast<uint32_t>(c) - 0xD800u) << 10) |
                                          (static_cast<uint32_t>(c2) - 0xDC00u));
                out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
                out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
                out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                ++i;
                continue;
            }
        }
        if (c < 0x80) {
            out.push_back(static_cast<char>(c));
        } else if (c < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (c >> 6)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xE0 | (c >> 12)));
            out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        }
    }
    return out;
}

inline jstring utf8_to_jni_string(JNIEnv* env, const std::string& utf8) {
    if (utf8.empty()) return env->NewStringUTF("");
    std::vector<jchar> utf16;
    utf16.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        uint8_t b = static_cast<uint8_t>(utf8[i]);
        uint32_t cp = 0xFFFDu;
        if (b < 0x80) {
            cp = b;
            i += 1;
        } else if ((b & 0xE0) == 0xC0 && i + 1 < n) {
            cp = ((b & 0x1Fu) << 6) | (static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu);
            i += 2;
        } else if ((b & 0xF0) == 0xE0 && i + 2 < n) {
            cp = ((b & 0x0Fu) << 12) |
                 ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 6) |
                 (static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu);
            i += 3;
        } else if ((b & 0xF8) == 0xF0 && i + 3 < n) {
            cp = ((b & 0x07u) << 18) |
                 ((static_cast<uint8_t>(utf8[i + 1]) & 0x3Fu) << 12) |
                 ((static_cast<uint8_t>(utf8[i + 2]) & 0x3Fu) << 6) |
                 (static_cast<uint8_t>(utf8[i + 3]) & 0x3Fu);
            i += 4;
        } else {
            i += 1;
        }
        if (cp <= 0xFFFFu) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000u;
            utf16.push_back(static_cast<jchar>(0xD800u | (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00u | (cp & 0x3FFu)));
        }
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

inline void* find_system_type(const char* ns, const char* name) {
    if (!p_il2cpp_domain_get || !p_il2cpp_domain_get_assemblies ||
        !p_il2cpp_assembly_get_image || !p_il2cpp_class_from_name ||
        !p_il2cpp_class_get_type || !p_il2cpp_type_get_object) {
        return nullptr;
    }
    void* domain = p_il2cpp_domain_get();
    if (!domain) return nullptr;
    size_t count = 0;
    void** assemblies = p_il2cpp_domain_get_assemblies(domain, &count);
    if (!assemblies) return nullptr;
    for (size_t i = 0; i < count; ++i) {
        void* img = p_il2cpp_assembly_get_image(assemblies[i]);
        if (!img) continue;
        void* klass = p_il2cpp_class_from_name(img, ns, name);
        if (klass) {
            void* ty = p_il2cpp_class_get_type(klass);
            if (ty) return p_il2cpp_type_get_object(ty);
        }
    }
    return nullptr;
}

inline void ensure_unity_types() {
    if (!g_type_button_common) g_type_button_common = find_system_type("", "ButtonCommon");
    if (!g_type_tmp_text) g_type_tmp_text = find_system_type("TMPro", "TMP_Text");
    if (!g_type_ui_text) g_type_ui_text = find_system_type("UnityEngine.UI", "Text");
    if (!g_type_ui_graphic) g_type_ui_graphic = find_system_type("UnityEngine.UI", "Graphic");
    if (!g_type_profile_friend_card) g_type_profile_friend_card = find_system_type("Tecotec", "ProfileTabFriendCardView");
    if (!g_type_pointer_chapter_point) g_type_pointer_chapter_point = find_system_type("Tecotec", "PointerSceneChangeMenuChapterPoint");
}

// Convenience Unity wrappers
inline void* u_comp_go(void* comp) {
    if (!comp) return nullptr;
    return fn_at<void* (*)(void*, void*)>(va::kComponentGetGameObject)(comp, nullptr);
}
inline void* u_comp_tf(void* comp) {
    if (!comp) return nullptr;
    return fn_at<void* (*)(void*, void*)>(va::kComponentGetTransform)(comp, nullptr);
}
inline void* u_go_tf(void* go) {
    if (!go) return nullptr;
    return fn_at<void* (*)(void*, void*)>(va::kGameObjectGetTransform)(go, nullptr);
}
inline void u_go_set_active(void* go, bool act) {
    if (!go) return;
    fn_at<void (*)(void*, bool, void*)>(va::kGameObjectSetActive)(go, act, nullptr);
}
inline bool u_go_get_active(void* go) {
    if (!go) return false;
    return fn_at<bool (*)(void*, void*)>(va::kGameObjectGetActiveSelf)(go, nullptr);
}
inline void* u_tf_find(void* tf, const char* path) {
    if (!tf) return nullptr;
    return fn_at<void* (*)(void*, void*, void*)>(va::kTransformFind)(tf, mk_str(path), nullptr);
}
inline void* u_tf_parent(void* tf) {
    if (!tf) return nullptr;
    return fn_at<void* (*)(void*, void*)>(va::kTransformGetParent)(tf, nullptr);
}
inline void u_tf_set_sibling(void* tf, int32_t idx) {
    if (!tf) return;
    fn_at<void (*)(void*, int32_t, void*)>(va::kTransformSetSiblingIndex)(tf, idx, nullptr);
}
inline void u_tf_set_scale(void* tf, float x, float y, float z) {
    if (!tf) return;
    fn_at<void (*)(void*, Vec3, void*)>(va::kTransformSetLocalScale)(tf, Vec3{x, y, z}, nullptr);
}
inline void u_rect_set_pos(void* rt, float x, float y) {
    if (!rt) return;
    fn_at<void (*)(void*, Vec2, void*)>(va::kRectSetAnchoredPos)(rt, Vec2{x, y}, nullptr);
}
inline void u_rect_set_size(void* rt, float x, float y) {
    if (!rt) return;
    fn_at<void (*)(void*, Vec2, void*)>(va::kRectSetSizeDelta)(rt, Vec2{x, y}, nullptr);
}
inline void u_rect_set_anchor(void* rt, float minx, float miny, float maxx, float maxy) {
    if (!rt) return;
    fn_at<void (*)(void*, Vec2, void*)>(va::kRectSetAnchorMin)(rt, Vec2{minx, miny}, nullptr);
    fn_at<void (*)(void*, Vec2, void*)>(va::kRectSetAnchorMax)(rt, Vec2{maxx, maxy}, nullptr);
}
inline void u_rect_set_pivot(void* rt, float x, float y) {
    if (!rt) return;
    fn_at<void (*)(void*, Vec2, void*)>(va::kRectSetPivot)(rt, Vec2{x, y}, nullptr);
}
inline void* u_go_get_comp(void* go, void* sys_type) {
    if (!go || !sys_type) return nullptr;
    return fn_at<void* (*)(void*, void*, void*)>(va::kGameObjectGetComponentT)(go, sys_type, nullptr);
}
inline void* u_go_get_comp_in_children(void* go, void* sys_type, bool include_inactive = true) {
    if (!go || !sys_type) return nullptr;
    return fn_at<void* (*)(void*, void*, bool, void*)>(va::kGameObjectGetCompInChild)(go, sys_type, include_inactive, nullptr);
}
inline void* u_go_add_comp(void* go, void* sys_type) {
    if (!go || !sys_type) return nullptr;
    return fn_at<void* (*)(void*, void*, void*)>(va::kGameObjectAddComponent)(go, sys_type, nullptr);
}
inline void* u_obj_instantiate(void* orig, void* parent_tf) {
    if (!orig || !parent_tf) return nullptr;
    return fn_at<void* (*)(void*, void*, void*)>(va::kObjectInstantiateParent)(orig, parent_tf, nullptr);
}
inline void u_obj_set_name(void* obj, const char* name) {
    if (!obj) return;
    fn_at<void (*)(void*, void*, void*)>(va::kObjectSetName)(obj, mk_str(name), nullptr);
}
inline std::string u_obj_get_name(void* obj) {
    if (!obj) return {};
    void* s = fn_at<void* (*)(void*, void*)>(va::kObjectGetName)(obj, nullptr);
    return il2cpp_str_to_utf8(s);
}
inline void u_tmp_set_text(void* tmp, const char* utf8) {
    if (!tmp) return;
    fn_at<void (*)(void*, void*, void*)>(va::kTmpTextSetText)(tmp, mk_str(utf8), nullptr);
}
inline void u_ui_text_set_text(void* txt, const char* utf8) {
    if (!txt) return;
    fn_at<void (*)(void*, void*, void*)>(va::kUiTextSetText)(txt, mk_str(utf8), nullptr);
}
inline void u_clear_button_onclick(void* btn) {
    if (!btn) return;
    void* evt = fn_at<void* (*)(void*, void*)>(va::kButtonGetOnClick)(btn, nullptr);
    if (evt) {
        fn_at<void (*)(void*, void*)>(va::kUnityEventRemoveAll)(evt, nullptr);
    }
}

// Snapshot config safely
inline V65Config get_cfg() {
    std::lock_guard<std::mutex> lk(g_cfg_mutex);
    return g_cfg;
}

// JNI callbacks to Java
static void jni_open_offline_console() {
    if (!g_jvm || !g_bridge_cls || !g_mid_open_console) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint st = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (st != JNI_OK) {
        return;
    }
    env->CallStaticVoidMethod(g_bridge_cls, g_mid_open_console);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_jvm->DetachCurrentThread();
}

struct SpanChar { const uint16_t* ptr; int32_t length; int32_t pad; };

static int64_t jni_get_asset_size_by_crc(int64_t crc) {
    if (!g_jvm || !g_bridge_cls || !g_mid_get_asset_size || crc == 0) return -1;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint st = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return -1;
        attached = true;
    } else if (st != JNI_OK) {
        return -1;
    }
    jlong sz = env->CallStaticLongMethod(g_bridge_cls, g_mid_get_asset_size, static_cast<jlong>(crc));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        sz = -1;
    }
    if (attached) g_jvm->DetachCurrentThread();
    return static_cast<int64_t>(sz);
}

static uint64_t calc_il2cpp_str_crc64(void* addr_str_obj) {
    if (!addr_str_obj) return 0;
    int32_t len = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(addr_str_obj) + 0x10);
    if (len <= 0 || len > 1024) return 0;
    const uint16_t* chars = reinterpret_cast<const uint16_t*>(reinterpret_cast<const uint8_t*>(addr_str_obj) + 0x14);
    SpanChar span{chars, len, 0};
    return fn_at<uint64_t (*)(SpanChar, void*)>(va::kHailstormCrc64CalcChar)(span, nullptr);
}

static int64_t lookup_il2cpp_asset_size(void* addr_str_obj) {
    uint64_t crc = calc_il2cpp_str_crc64(addr_str_obj);
    if (crc == 0) return -1;
    return jni_get_asset_size_by_crc(static_cast<int64_t>(crc));
}

static std::string jni_ensure_asset_cached_by_crc(int64_t crc) {
    if (!g_jvm || !g_bridge_cls || !g_mid_ensure_asset_cached || crc == 0) return {};
    JNIEnv* env = nullptr;
    bool attached = false;
    jint st = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return {};
        attached = true;
    } else if (st != JNI_OK) {
        return {};
    }
    std::string out;
    jstring jpath = reinterpret_cast<jstring>(
        env->CallStaticObjectMethod(g_bridge_cls, g_mid_ensure_asset_cached, static_cast<jlong>(crc)));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jpath) {
        const char* chars = env->GetStringUTFChars(jpath, nullptr);
        if (chars) {
            out.assign(chars);
            env->ReleaseStringUTFChars(jpath, chars);
        }
        env->DeleteLocalRef(jpath);
    }
    if (attached) g_jvm->DetachCurrentThread();
    return out;
}

static void change_scene(int32_t scene_id) {
    void* global = fn_at<void* (*)(void*)>(va::kGlobalGetInstance)(nullptr);
    if (!global) return;
    void* sc = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(global) + off::kGlobalSceneChanger);
    if (!sc) return;
    fn_at<void (*)(void*, int32_t, void*, void*, bool, bool, bool, void*)>(va::kSceneChangerChangeScene)(
        sc, scene_id, nullptr, nullptr, false, false, false, nullptr);
}

// ============================================================================
// 1. Header v5/v6 Fusion Layout Engine (live-updatable)
// ============================================================================
static void apply_header_layout() {
    void* header_normal = g_header_normal_ref.get_alive();
    if (!header_normal) return;
    ensure_unity_types();
    V65Config cfg = get_cfg();

    uint8_t* h = reinterpret_cast<uint8_t*>(header_normal);
    void* help_btn = *reinterpret_cast<void**>(h + off::kHeaderButtonHelp);
    void* player_btn = *reinterpret_cast<void**>(h + off::kHeaderButtonPlayerInfo);
    void* bgm_btn = *reinterpret_cast<void**>(h + off::kHeaderButtonBgmPlayer);
    if (!bgm_btn || !player_btn) return;

    void* bgm_go = u_comp_go(bgm_btn);
    void* bgm_tf = u_comp_tf(bgm_btn);
    void* player_win_tf = u_comp_tf(player_btn);
    void* player_info_tf = u_tf_parent(bgm_tf);
    void* header_content_tf = u_tf_parent(player_info_tf);
    if (!player_info_tf || !header_content_tf) return;

    // 1. Ensure cloned ChapterPointButton exists inside PlayerInfo
    if (!g_chapter_point_go) {
        void* existing = u_tf_find(player_info_tf, "ChapterPointButton");
        if (existing) {
            g_chapter_point_go = u_comp_go(existing);
        } else {
            g_chapter_point_go = u_obj_instantiate(bgm_go, player_info_tf);
            if (g_chapter_point_go) {
                u_obj_set_name(g_chapter_point_go, "ChapterPointButton");
                void* cp_tf = u_go_tf(g_chapter_point_go);
                u_tf_set_sibling(cp_tf, 0);

                // Give Title and Icon generous horizontal room inside compact 174px capsule
                void* title_tf = u_tf_find(cp_tf, "Title");
                if (title_tf && g_type_tmp_text) {
                    u_rect_set_size(title_tf, -28.0f, 25.0f);
                    void* tmp = u_go_get_comp(u_comp_go(title_tf), g_type_tmp_text);
                    u_tmp_set_text(tmp, "Chapter RANK");
                }
                void* icon_tf = u_tf_find(cp_tf, "Icon");
                if (icon_tf) u_rect_set_size(icon_tf, -36.0f, 65.0f);
                // Hide MusicIcon, show RankText and bind to HeaderItemNormal._ChapterPointRankText
                void* music_tf = u_tf_find(cp_tf, "Icon/MusicIcon");
                if (music_tf) u_go_set_active(u_comp_go(music_tf), false);
                void* rank_tf = u_tf_find(cp_tf, "Icon/RankText");
                if (rank_tf && g_type_tmp_text) {
                    void* rank_go = u_comp_go(rank_tf);
                    u_go_set_active(rank_go, true);
                    void* rank_tmp = u_go_get_comp(rank_go, g_type_tmp_text);
                    if (rank_tmp) {
                        *reinterpret_cast<void**>(h + off::kHeaderChapterRankText) = rank_tmp;
                        u_tmp_set_text(rank_tmp, "SS");
                        fn_at<void (*)(void*, int32_t, void*)>(va::kHeaderItemNormalSetRank)(header_normal, 6, nullptr);
                    }
                }
                // Repurpose cloned ButtonCommon & attach native PointerSceneChangeMenuChapterPoint
                u_go_set_active(g_chapter_point_go, false); // defer Awake until btnMove is wired
                if (g_type_button_common) {
                    g_chapter_point_btn = u_go_get_comp(g_chapter_point_go, g_type_button_common);
                    u_clear_button_onclick(g_chapter_point_btn);
                }
                if (g_type_pointer_chapter_point && g_chapter_point_btn) {
                    g_chapter_point_trigger = u_go_add_comp(g_chapter_point_go, g_type_pointer_chapter_point);
                    if (g_chapter_point_trigger) {
                        *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(g_chapter_point_trigger) + 0x20) = g_chapter_point_btn;
                    }
                }
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "Cloned ChapterPointButton go=%p btn=%p trig=%p",
                                    g_chapter_point_go, g_chapter_point_btn, g_chapter_point_trigger);
            }
        }
    }

    // 2. Toggle LeftContents/? , RightContents (Jewel) , LLSystemIcon (OFF-LINE)
    if (help_btn) u_go_set_active(u_comp_go(help_btn), cfg.headerShowHelp);

    void* right_tf = u_tf_find(header_content_tf, "RightContents");
    if (right_tf) {
        u_go_set_active(u_comp_go(right_tf), cfg.headerShowJewel);
        void* jewel_tf = u_tf_find(right_tf, "Jewel");
        if (jewel_tf) u_go_set_active(u_comp_go(jewel_tf), cfg.headerShowJewel);
    }

    void* ll_tf = u_tf_find(header_content_tf, "LLSystemIcon");
    if (ll_tf) {
        g_offline_badge_go = u_comp_go(ll_tf);
        u_go_set_active(g_offline_badge_go, cfg.headerShowOfflineBadge);
        if (!g_offline_badge_btn && g_type_button_common) {
            void* existing_btn = u_go_get_comp(g_offline_badge_go, g_type_button_common);
            if (!existing_btn) {
                existing_btn = u_go_add_comp(g_offline_badge_go, g_type_button_common);
            }
            g_offline_badge_btn = existing_btn;
            if (g_type_ui_graphic) {
                void* graphic = u_go_get_comp(g_offline_badge_go, g_type_ui_graphic);
                if (graphic) {
                    fn_at<void (*)(void*, bool, void*)>(va::kGraphicSetRaycastTarget)(graphic, true, nullptr);
                }
            }
        }
    }

    // 3. Position ChapterPointButton, BgmPlayerButton, and shrunk PlayerInfoWidow inside PlayerInfo
    const bool show_cp = cfg.headerShowChapterRank && g_chapter_point_go != nullptr;
    const bool show_bgm = cfg.headerShowBgmPlayer;
    if (g_chapter_point_go) u_go_set_active(g_chapter_point_go, show_cp);
    u_go_set_active(bgm_go, show_bgm);

    // Compact geometry: when Jewel is also visible, shrink capsules slightly to prevent overlap
    const float capsule_scale = (show_cp && show_bgm && cfg.headerShowJewel) ? 0.78f : 1.0f;
    const float cp_w = (show_cp && show_bgm) ? 174.0f : 190.0f;
    const float bgm_w = (show_cp && show_bgm) ? 174.0f : 190.0f;
    const float gap = (show_cp && show_bgm) ? 8.0f : 14.0f;

    float cursor_x = 0.0f;
    if (show_cp) {
        void* cp_tf = u_go_tf(g_chapter_point_go);
        u_rect_set_anchor(cp_tf, 0.0f, 0.5f, 0.0f, 0.5f);
        u_rect_set_pivot(cp_tf, 0.0f, 0.5f);
        u_rect_set_pos(cp_tf, cursor_x, 0.0f);
        u_rect_set_size(cp_tf, cp_w, 130.0f);
        u_tf_set_scale(cp_tf, capsule_scale, capsule_scale, 1.0f);
        cursor_x += cp_w * capsule_scale + gap;
    }
    if (show_bgm) {
        u_rect_set_anchor(bgm_tf, 0.0f, 0.5f, 0.0f, 0.5f);
        u_rect_set_pivot(bgm_tf, 0.0f, 0.5f);
        u_rect_set_pos(bgm_tf, cursor_x, 0.0f);
        u_rect_set_size(bgm_tf, bgm_w, 130.0f);
        u_tf_set_scale(bgm_tf, capsule_scale, capsule_scale, 1.0f);
        void* bgm_title_tf = u_tf_find(bgm_tf, "Title");
        if (bgm_title_tf) u_rect_set_size(bgm_title_tf, -28.0f, 25.0f);
        void* bgm_icon_tf = u_tf_find(bgm_tf, "Icon");
        if (bgm_icon_tf) u_rect_set_size(bgm_icon_tf, -36.0f, 65.0f);
        cursor_x += bgm_w * capsule_scale + gap;
    }

    // PlayerInfoWidow stretches from cursor_x to right edge of PlayerInfo (with small right margin)
    const float right_margin = 6.0f;
    u_rect_set_anchor(player_win_tf, 0.0f, 0.5f, 1.0f, 0.5f);
    u_rect_set_pivot(player_win_tf, 0.0f, 0.5f);
    u_rect_set_pos(player_win_tf, cursor_x, 0.0f);
    u_rect_set_size(player_win_tf, -(cursor_x + right_margin), 130.0f);

    // Adjust inner PlayerName box and active TMP _TextName directly so long names never overlap icon
    void* pname_wrap = u_tf_find(player_win_tf, "PlayerName");
    if (pname_wrap) {
        float left_pad = (show_cp && show_bgm) ? 20.0f : 30.0f;
        u_rect_set_pos(pname_wrap, left_pad, 0.0f);
    }
    void* text_name = *reinterpret_cast<void**>(h + off::kHeaderTextName);
    if (text_name) {
        float text_w = 297.6f;
        if (cfg.headerShowJewel) {
            text_w = (show_cp && show_bgm) ? 130.0f : ((show_cp || show_bgm) ? 195.0f : 297.6f);
        } else if (show_cp && show_bgm) {
            text_w = 230.0f;
        }
        u_rect_set_size(u_comp_tf(text_name), text_w, 40.0f);
    }
}

static void relabel_setting_menu_inquiry(void* popup);
static void refresh_all_live_texts();
static void log_tmp_settings_fallback_once();

using fn_HeaderItemNormal_Init = void (*)(void*, void*);
static fn_HeaderItemNormal_Init orig_HeaderItemNormal_Init = nullptr;
static void hook_HeaderItemNormal_Init(void* self, void* mi) {
    orig_HeaderItemNormal_Init(self, mi);
    g_header_normal_ref.set(self);
    g_chapter_point_go = nullptr;
    g_chapter_point_btn = nullptr;
    g_chapter_point_trigger = nullptr;
    g_offline_badge_btn = nullptr;
    apply_header_layout();
    log_tmp_settings_fallback_once();
}

using fn_CommonHeader_Update = void (*)(void*, void*);
static fn_CommonHeader_Update orig_CommonHeader_Update = nullptr;
static void hook_CommonHeader_Update(void* self, void* mi) {
    orig_CommonHeader_Update(self, mi);
    if (g_i18n_dirty.exchange(false)) {
        refresh_all_live_texts();
    }
    if (g_header_dirty.exchange(false)) {
        apply_header_layout();
    }
    if (g_time_dirty.exchange(false)) {
        int64_t utc_ticks = get_cfg().serverUtcTicks;
        if (utc_ticks > 621355968000000000LL) {
            uint64_t date_data = static_cast<uint64_t>(utc_ticks) | (1ULL << 62); // DateTimeKind.Utc
            fn_at<void (*)(uint64_t, void*)>(va::kServerTimeSetTime)(date_data, nullptr);
            __android_log_print(ANDROID_LOG_INFO, kTag, "Synced live ServerTime UTC ticks=%lld",
                                static_cast<long long>(utc_ticks));
        }
    }
    if (void* sm = g_pending_setting_menu_ref.get_alive()) {
        g_pending_setting_menu_ref.clear();
        relabel_setting_menu_inquiry(sm);
    }
    if (g_home_dirty.exchange(false)) {
        if (void* home_panel = g_home_top_panel_ref.get_alive()) {
            V65Config cfg = get_cfg();
            uint8_t* hp = reinterpret_cast<uint8_t*>(home_panel);
            void* beg_btn = *reinterpret_cast<void**>(hp + off::kHomeTopBeginnerBtn);
            void* beg_badge = *reinterpret_cast<void**>(hp + off::kHomeTopBeginnerBadge);
            if (is_unity_alive(beg_btn)) u_go_set_active(u_comp_go(beg_btn), cfg.showBeginnerMission);
            if (is_unity_alive(beg_badge) && cfg.hideRedBadges) u_go_set_active(beg_badge, false);
        }
    }
}

// ============================================================================
// 2. CommonFooter::MenuActive & CommonApiCache::GetLauncherInfoStatus
//    Fixes hamburger getting stuck after 1 press (SetActive(false) + DOTween Kill)
//    and eliminates all "メンテ中" states across all 17 GetLauncherInfoStatus callers.
// ============================================================================
static int32_t hook_CommonApiCache_GetLauncherInfoStatus(void* /*self*/, void* /*name*/, void* /*mi*/) {
    return 1; // GameDefine.eLauncherInfoStatus.Released
}

static void hook_CommonFooter_MenuActive(void* self, bool active, bool isAnimation, void* /*mi*/) {
    if (!self) return;
    uint8_t* f = reinterpret_cast<uint8_t*>(self);
    *(f + off::kFooterIsOpenMenu) = active ? 1 : 0;

    void* home_menu = *reinterpret_cast<void**>(f + off::kFooterHomeMenu);
    if (home_menu) {
        uint8_t* hm = reinterpret_cast<uint8_t*>(home_menu);
        // Always kill any lingering DOTween sequence so HomeMenu.get_IsAnimation() never jams
        void* seq = *reinterpret_cast<void**>(hm + off::kHomeMenuSeqAnime);
        if (seq) {
            fn_at<void (*)(void*, bool, void*)>(va::kTweenKill)(seq, false, nullptr);
            *reinterpret_cast<void**>(hm + off::kHomeMenuSeqAnime) = nullptr;
        }
        void* hm_go = u_comp_go(home_menu);
        if (active) {
            // Force all 12 cached launcher status fields to Released(1)
            int32_t* statuses = reinterpret_cast<int32_t*>(hm + off::kHomeMenuStatusFirst);
            for (int i = 0; i < 12; ++i) statuses[i] = 1;

            u_go_set_active(hm_go, true);
            fn_at<void (*)(void*, bool, void*)>(va::kHomeMenuDispNoAnim)(home_menu, true, nullptr);
            if (*reinterpret_cast<void**>(hm + off::kHomeMenuBannerDic) != nullptr) {
                fn_at<void (*)(void*, void*)>(va::kHomeMenuUpdateOnTime)(home_menu, nullptr);
            }
            fn_at<void (*)(void*, void*)>(va::kHomeMenuCheckButtonState)(home_menu, nullptr);
            fn_at<void (*)(void*, void*)>(va::kHomeMenuSetSchoolBadges)(home_menu, nullptr);
            *(hm + off::kHomeMenuIsOpened) = 1;
        } else {
            *(hm + off::kHomeMenuIsOpened) = 0;
            fn_at<void (*)(void*, bool, void*)>(va::kHomeMenuDispNoAnim)(home_menu, false, nullptr);
            // Critical: deactivate HomeMenu GameObject so next toggle (!activeSelf) re-opens cleanly
            u_go_set_active(hm_go, false);
        }
    }

    // Drive v5 hamburger button Animator ("IsFooterOn" / "TrigPlay" / skip states)
    void* anim = *reinterpret_cast<void**>(f + off::kFooterAnimeMenuButton);
    if (anim) {
        void* anim_go = u_comp_go(anim);
        if (anim_go && u_go_get_active(anim_go)) {
            fn_at<void (*)(void*, void*, bool, void*)>(va::kAnimatorSetBoolStr)(anim, mk_str("IsFooterOn"), active, nullptr);
            if (isAnimation) {
                fn_at<void (*)(void*, void*, void*)>(va::kAnimatorSetTriggerStr)(anim, mk_str("TrigPlay"), nullptr);
            } else {
                const char* st = active ? "FooterMenuBtn_InSkip" : "FooterMenuBtn_OutSkip";
                fn_at<void (*)(void*, void*, int32_t, void*)>(va::kAnimatorPlayStrLayer)(anim, mk_str(st), 0, nullptr);
                fn_at<void (*)(void*, float, void*)>(va::kAnimatorUpdate)(anim, 0.0f, nullptr);
            }
        }
    }

    // Update launcher red badge (always hidden when hideRedBadges=true)
    void* badge = *reinterpret_cast<void**>(f + off::kFooterSchoolBadge);
    if (badge) {
        bool show_badge = false;
        if (!get_cfg().hideRedBadges && !active) {
            void* global = fn_at<void* (*)(void*)>(va::kGlobalGetInstance)(nullptr);
            if (global) {
                void* mgr = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(global) + 0x108);
                if (mgr) {
                    show_badge = fn_at<bool (*)(void*, void*)>(va::kHookSchoolBadgeMgrHasFlag)(mgr, nullptr);
                }
            }
        }
        fn_at<void (*)(void*, bool, void*)>(va::kHookSchoolBadgeSetActive)(badge, show_badge, nullptr);
    }
}

// ============================================================================
// 2b. Lazy Gacha Top .usm Preload Skip + On-Demand Local Cache Extraction
//     Prevents 215 historical Gacha banners from pre-downloading 4.26 GB up front;
//     each banner's .usm (~28 MB) is lazily extracted on-demand when viewed.
// ============================================================================
using fn_Gacha_CreateAssetBundleList = void* (*)(void*, void*, void*);
static fn_Gacha_CreateAssetBundleList orig_Gacha_CreateAssetBundleList = nullptr;
static void* hook_Gacha_CreateAssetBundleList(void* self, void* gacha_info, void* mi) {
    void* list_obj = orig_Gacha_CreateAssetBundleList(self, gacha_info, mi);
    if (!list_obj) return list_obj;

    uint8_t* l = reinterpret_cast<uint8_t*>(list_obj);
    void* items_arr = *reinterpret_cast<void**>(l + 0x10);
    int32_t size = *reinterpret_cast<int32_t*>(l + 0x18);
    if (!items_arr || size <= 0 || size > 4096) return list_obj;

    void** elems = reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(items_arr) + 0x20);
    int32_t write_idx = 0;
    int32_t skipped = 0;
    for (int32_t i = 0; i < size; ++i) {
        void* s = elems[i];
        bool drop = false;
        if (s) {
            std::string u8 = il2cpp_str_to_utf8(s);
            if (u8.size() > 4 && u8.compare(u8.size() - 4, 4, ".usm") == 0) {
                drop = true;
                skipped++;
            }
        }
        if (!drop) {
            elems[write_idx++] = s;
        }
    }
    for (int32_t i = write_idx; i < size; ++i) {
        elems[i] = nullptr;
    }
    *reinterpret_cast<int32_t*>(l + 0x18) = write_idx;
    if (skipped > 0) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Gacha lazy preload: deferred %d top .usm video(s) (%d -> %d bundles)",
                            skipped, size, write_idx);
    }
    return list_obj;
}

using fn_AssetContainer_LoadRealPath = void* (*)(void*, void*, void*);
static fn_AssetContainer_LoadRealPath orig_AssetContainer_LoadRealPath = nullptr;
static std::mutex g_raw_cache_mutex;
static std::unordered_map<uint64_t, std::string> g_raw_cache_paths;
static void* hook_AssetContainer_LoadRealPath(void* self, void* address, void* mi) {
    void* res = orig_AssetContainer_LoadRealPath(self, address, mi);
    if (res) {
        std::string p = il2cpp_str_to_utf8(res);
        if (!p.empty() && access(p.c_str(), R_OK) == 0) {
            return res;
        }
    }
    if (address) {
        uint64_t crc = calc_il2cpp_str_crc64(address);
        if (crc != 0) {
            std::string hit;
            {
                std::lock_guard<std::mutex> lk(g_raw_cache_mutex);
                auto it = g_raw_cache_paths.find(crc);
                if (it != g_raw_cache_paths.end()) hit = it->second;
            }
            if (!hit.empty() && access(hit.c_str(), R_OK) == 0) {
                return mk_str(hit.c_str());
            }
            std::string cached = jni_ensure_asset_cached_by_crc(static_cast<int64_t>(crc));
            if (!cached.empty()) {
                {
                    std::lock_guard<std::mutex> lk(g_raw_cache_mutex);
                    g_raw_cache_paths[crc] = cached;
                }
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "Lazy-cached raw asset %s -> %s",
                                    il2cpp_str_to_utf8(address).c_str(), cached.c_str());
                return mk_str(cached.c_str());
            }
        }
    }
    return res;
}

// ============================================================================
// 2c. Gacha Banner Comparator Hook (pinned series first + newest/oldest toggle)
//     Replaces GachaSceneController.<>c::<SetGachaInfoList>b__13_0 (0x4C2A9F8).
// ============================================================================
static int32_t get_gacha_info_series_id(void* info) {
    if (!info) return 0;
    uint8_t* p = reinterpret_cast<uint8_t*>(info);
    int32_t info_type = *reinterpret_cast<const int32_t*>(p + 0x10);
    if (info_type != 0) return 0;
    void* rec = *reinterpret_cast<void* const*>(p + 0x28); // GachaSeriesRecord
    if (!rec) return 0;
    return *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(rec) + 0x10); // <Id>
}

static int32_t hook_Gacha_SortComparator(void* /*self*/, void* x, void* y, void* /*mi*/) {
    if (!x || !y || x == y) return 0;
    V65Config cfg = get_cfg();

    if (cfg.gachaPinSeriesId > 0) {
        int32_t xid = get_gacha_info_series_id(x);
        int32_t yid = get_gacha_info_series_id(y);
        bool xpin = (xid == cfg.gachaPinSeriesId);
        bool ypin = (yid == cfg.gachaPinSeriesId);
        if (xpin != ypin) return xpin ? -1 : 1;
    }

    int32_t xord = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(x) + 0x1C);
    int32_t yord = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(y) + 0x1C);
    if (xord != yord) {
        int32_t cmp = (xord < yord) ? -1 : 1;
        return cfg.gachaSortOldestFirst ? -cmp : cmp;
    }

    int32_t xt = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(x) + 0x10);
    int32_t yt = *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(y) + 0x10);
    if (xt == 0 && yt == 1) return -1;
    if (xt == 1 && yt == 0) return 1;
    return 0;
}

// ============================================================================
// 3. ButtonCommon::OnPointerClick unified zero-delegate click dispatcher
// ============================================================================
using fn_ButtonCommon_OnPointerClick = void (*)(void*, void*, void*);
static fn_ButtonCommon_OnPointerClick orig_ButtonCommon_OnPointerClick = nullptr;
static void hook_ButtonCommon_OnPointerClick(void* self, void* event_data, void* mi) {
    if (self && self == g_chapter_point_btn) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "ChapterPointButton clicked -> PointerSceneChangeMenuChapterPoint");
        if (g_chapter_point_trigger) {
            fn_at<void (*)(void*, void*)>(va::kPointerChapterPointClick)(g_chapter_point_trigger, nullptr);
        } else {
            change_scene(scene::kChapterPoint);
        }
        return;
    }
    if (self && self == g_offline_badge_btn) {
        if (get_cfg().headerOfflineBadgeOpensCon) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "OFF-LINE badge clicked -> Open Offline Console");
            jni_open_offline_console();
        }
        return;
    }
    if (self && self == g_title_console_btn) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "TitleMenu OfflineConsole clicked -> Open Offline Console");
        jni_open_offline_console();
        return;
    }
    if (self && (self == g_profile_left_btn || self == g_profile_right_btn)) {
        if (void* pd = g_profile_detail_ref.get_alive()) {
            void* list_view = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(pd) + off::kProfileListView);
            if (is_unity_alive(list_view)) {
                int32_t target = (self == g_profile_left_btn) ? 0 : 1;
                fn_at<void (*)(void*, int32_t, float, void*)>(va::kLoopListViewMoveToIndex)(list_view, target, 0.0f, nullptr);
                *reinterpret_cast<int32_t*>(reinterpret_cast<uint8_t*>(list_view) + off::kLoopListViewCurSnapIdx) = target;
                fn_at<void (*)(void*, void*, void*, void*)>(va::kProfileDetailOnSnap)(pd, list_view, nullptr, nullptr);
            }
        }
        return;
    }
    if (self && self == g_fan_ranking_back_btn) {
        if (void* flv = g_fan_level_view_ref.get_alive()) {
            fn_at<void (*)(void*, bool, void*)>(va::kHookFanLevelDetailActivePanel)(flv, true, nullptr);
        }
        return;
    }
    orig_ButtonCommon_OnPointerClick(self, event_data, mi);
}

// ============================================================================
// 4. Profile Multi-Page & FriendCard Restoration
// ============================================================================
using fn_ProfileDetail_Init = void (*)(void*, void*, bool, void*, void*);
static fn_ProfileDetail_Init orig_ProfileDetail_Init = nullptr;
static void hook_ProfileDetail_Init(void* self, void* info_res, bool is_popup, void* on_refresh, void* mi) {
    orig_ProfileDetail_Init(self, info_res, is_popup, on_refresh, mi);
    if (!self) return;
    uint8_t* p = reinterpret_cast<uint8_t*>(self);
    g_profile_detail_ref.set(self);
    g_profile_left_btn = *reinterpret_cast<void**>(p + off::kProfilePageLeftBtn);
    g_profile_right_btn = *reinterpret_cast<void**>(p + off::kProfilePageRightBtn);
    void* page_ctrl = *reinterpret_cast<void**>(p + off::kProfilePageControl);
    if (page_ctrl) u_go_set_active(page_ctrl, true);
    void* list_view = *reinterpret_cast<void**>(p + off::kProfileListView);
    if (list_view) {
        *reinterpret_cast<int32_t*>(reinterpret_cast<uint8_t*>(list_view) + off::kLoopListViewCurSnapIdx) = 0;
        fn_at<void (*)(void*, void*, void*, void*)>(va::kProfileDetailOnSnap)(self, list_view, nullptr, nullptr);
    } else {
        if (g_profile_left_btn) u_go_set_active(u_comp_go(g_profile_left_btn), false);
        if (g_profile_right_btn) u_go_set_active(u_comp_go(g_profile_right_btn), true);
    }
}

using fn_ProfileDetail_OnUpdate = void* (*)(void*, void*, int32_t, void*);
static fn_ProfileDetail_OnUpdate orig_ProfileDetail_OnUpdate = nullptr;
static void* hook_ProfileDetail_OnUpdateListView(void* self, void* view, int32_t index, void* mi) {
    if (self && view && index == 0) {
        ensure_unity_types();
        void* item = fn_at<void* (*)(void*, void*, void*)>(va::kLoopListViewNewItem)(
            view, mk_str("TabProfileFriendCardView"), nullptr);
        if (item) {
            void* item_go = u_comp_go(item);
            if (item_go && g_type_profile_friend_card) {
                void* fc = u_go_get_comp_in_children(item_go, g_type_profile_friend_card, true);
                void* info_res = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kProfileInfoResCache);
                if (fc && info_res) {
                    fn_at<void (*)(void*, void*, void*)>(va::kProfileTabFriendCardInit)(fc, info_res, nullptr);
                }
            }
            return item;
        }
    }
    return orig_ProfileDetail_OnUpdate(self, view, 0, mi);
}

// ============================================================================
// 5. FanLevel Detail & Ranking Restoration
// ============================================================================
using fn_FanLevel_Init = void (*)(void*, int32_t, void*, bool, bool, bool, void*);
static fn_FanLevel_Init orig_FanLevel_Init = nullptr;
static void hook_FanLevelDetail_Initialize(void* self, int32_t order_id, void* chara_list,
                                           bool graduate, bool show_dropdown, bool is_back_scene, void* mi) {
    g_fan_level_view_ref.set(self);
    g_fan_ranking_back_btn = nullptr;
    g_fan_current_chara_data = nullptr;
    if (self) {
        void* ranking_area = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kFanLevelRankingArea);
        if (ranking_area) {
            fn_at<void (*)(void*, bool, void*)>(va::kFanLevelRankingInit)(ranking_area, is_back_scene, nullptr);
            g_fan_ranking_back_btn = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(ranking_area) + off::kFanRankingToDetailBtn);
        }
    }
    orig_FanLevel_Init(self, order_id, chara_list, graduate, show_dropdown, is_back_scene, mi);
}

using fn_FanLevel_OnClickChara = void (*)(void*, int32_t, void*);
static fn_FanLevel_OnClickChara orig_FanLevel_OnClickChara = nullptr;
static void hook_FanLevelDetail_OnClickChara(void* self, int32_t chara_order_id, void* mi) {
    orig_FanLevel_OnClickChara(self, chara_order_id, mi);
    if (!self) return;
    // Locate selected FanLevelCharaData inside List<FanLevelCharaData> (_items @ +0x10, _size @ +0x18)
    void* list_obj = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kFanLevelCharaList);
    if (!list_obj) return;
    void* items_arr = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(list_obj) + 0x10);
    int32_t size = *reinterpret_cast<int32_t*>(reinterpret_cast<uint8_t*>(list_obj) + 0x18);
    if (!items_arr || size <= 0 || size > 64) return;
    void** elems = reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(items_arr) + 0x20);
    for (int32_t i = 0; i < size; ++i) {
        void* cd = elems[i];
        if (!cd) continue;
        int32_t oid = *reinterpret_cast<int32_t*>(reinterpret_cast<uint8_t*>(cd) + off::kFanCharaOrderId);
        if (oid == chara_order_id) {
            g_fan_current_chara_data = cd;
            break;
        }
    }
}

using fn_FanLevel_ActivePanel = void (*)(void*, bool, void*);
static fn_FanLevel_ActivePanel orig_FanLevel_ActivePanel = nullptr;
static void hook_FanLevelDetail_ActivePanel(void* self, bool is_detail_active, void* mi) {
    orig_FanLevel_ActivePanel(self, is_detail_active, mi);
    if (!is_detail_active && self && g_fan_current_chara_data) {
        void* ranking_area = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kFanLevelRankingArea);
        if (ranking_area) {
            fn_at<UniTask (*)(void*, void*, void*)>(va::kFanLevelRankingUpdateView)(
                ranking_area, g_fan_current_chara_data, nullptr);
        }
    }
}

// ============================================================================
// 6. LoginBonus Dynamic Scene Transition
// ============================================================================
using fn_TitleStartCb = void (*)(void*, void*);
static fn_TitleStartCb orig_TitleStartCb = nullptr;
static void hook_TitleStartChangeSceneCb(void* self, void* mi) {
    bool want_lb = get_cfg().enableLoginBonus && !g_login_bonus_shown.exchange(true);
    // Patch single mov w1, #3 (0x52800061) <-> mov w1, #35 (0x52800461) right before SceneChanger.ChangeScene
    uint32_t insn = want_lb ? 0x52800461u : 0x52800061u;
    arm64hook::patch_u32(g_base + va::kPatchTitleLoginSceneId, 0, insn, "TitleLoginSceneId");
    orig_TitleStartCb(self, mi);
}

// ============================================================================
// 7. HomeTopPanel BeginnerMission Toggle & Zero Red Badge
// ============================================================================
using fn_HomeTopPanel_Init = void (*)(void*, void*, void*, void*, int32_t, void*);
static fn_HomeTopPanel_Init orig_HomeTopPanel_Init = nullptr;
static void hook_HomeTopPanel_Init(void* self, void* loader, void* back_view, void* on_long_tap,
                                   int32_t beg_status, void* mi) {
    orig_HomeTopPanel_Init(self, loader, back_view, on_long_tap, beg_status, mi);
    g_home_top_panel_ref.set(self);
    if (!self) return;
    V65Config cfg = get_cfg();
    uint8_t* hp = reinterpret_cast<uint8_t*>(self);
    void* beg_btn = *reinterpret_cast<void**>(hp + off::kHomeTopBeginnerBtn);
    void* beg_badge = *reinterpret_cast<void**>(hp + off::kHomeTopBeginnerBadge);
    if (beg_btn) u_go_set_active(u_comp_go(beg_btn), cfg.showBeginnerMission);
    if (beg_badge && cfg.hideRedBadges) u_go_set_active(beg_badge, false);
}

// ============================================================================
// 8. Home BGM Dual-Mode (v6 65-track Player vs v5 Seasonal Auto) + SoundManager Capture
// ============================================================================
using fn_SoundManager_FadeOut = void (*)(void*, int32_t, void*, float, void*, void*);
static fn_SoundManager_FadeOut orig_SoundManager_FadeOut = nullptr;
static void hook_SoundManager_FadeOut(void* self, int32_t source_type, void* cue_name,
                                      float fade_dur, void* on_finish, void* mi) {
    if (self) g_sound_manager = self;
    orig_SoundManager_FadeOut(self, source_type, cue_name, fade_dur, on_finish, mi);
}

using fn_SoundManager_ForceMaster = bool (*)(void*, void*, void*);
static fn_SoundManager_ForceMaster orig_SoundManager_ForceMaster = nullptr;
static bool hook_SoundManager_ForceMasterOut(void* self, void* volume_data, void* mi) {
    if (self) g_sound_manager = self;
    if (get_cfg().disableVolumeAutoProtect) {
        return false;
    }
    return orig_SoundManager_ForceMaster(self, volume_data, mi);
}

using fn_BgmPlayHome = void (*)(void*);
static fn_BgmPlayHome orig_BgmPlayHome = nullptr;
static void hook_BgmPlayManager_PlayHome(void* mi) {
    if (get_cfg().homeBgmUseV5 && g_sound_manager) {
        // Suspend v6 BgmPlayer controller so it never fights v5 seasonal Home BGM
        fn_at<void (*)(void*)>(va::kBgmPlayManagerSuspendHome)(nullptr);
        void* cue = fn_at<void* (*)(void*)>(va::kGameDefineGetHomeBGM)(nullptr);
        if (cue) {
            fn_at<void (*)(void*, void*, bool, void*)>(va::kSoundManagerPlayBgmStr)(g_sound_manager, cue, true, nullptr);
            return;
        }
    }
    orig_BgmPlayHome(mi);
}

// ============================================================================
// 9. Movie Download Confirm Size Display Toggle
// ============================================================================
using fn_MovieConfirm_Setup = void (*)(void*, void*, void*, void*, void*);
static fn_MovieConfirm_Setup orig_MovieConfirm_Setup = nullptr;
static void hook_MovieConfirm_Setup(void* self, void* movie_addr, void* movie_name, void* ok_act, void* mi) {
    orig_MovieConfirm_Setup(self, movie_addr, movie_name, ok_act, mi);
    if (!self) return;
    ensure_unity_types();
    V65Config cfg = get_cfg();

    void* root_tf = u_comp_tf(self);
    if (!root_tf) return;
    void* dl_tf = u_tf_find(root_tf, "ScenerioCheckDialog/Message/DownloadSize");
    void* sup_tf = u_tf_find(root_tf, "ScenerioCheckDialog/Message/Supplement");
    void* dir_tf = u_tf_find(root_tf, "ScenerioCheckDialog/Message/Direction");

    if (cfg.showMovieDownloadSize) {
        u_rect_set_size(root_tf, 990.0f, 960.0f);
        if (dir_tf) u_rect_set_pos(dir_tf, 0.0f, -25.0f);
        if (dl_tf) {
            void* dl_go = u_comp_go(dl_tf);
            u_go_set_active(dl_go, true);
            if (g_type_ui_text) {
                void* txt = u_go_get_comp(dl_go, g_type_ui_text);
                if (txt) {
                    int64_t bytes = lookup_il2cpp_asset_size(movie_addr);
                    char buf[128];
                    if (bytes > 0) {
                        double mb = static_cast<double>(bytes) / (1024.0 * 1024.0);
                        std::snprintf(buf, sizeof(buf), "データ容量：約 %.1f MB", mb);
                    } else {
                        std::snprintf(buf, sizeof(buf), "ローカルパック収録済");
                    }
                    u_ui_text_set_text(txt, buf);
                }
            }
        }
        if (sup_tf) {
            void* sup_go = u_comp_go(sup_tf);
            u_go_set_active(sup_go, true);
            if (g_type_ui_text) {
                void* txt = u_go_get_comp(sup_go, g_type_ui_text);
                if (txt) {
                    u_ui_text_set_text(txt, "※ローカルパック(.llpack)から直接再生されます");
                }
            }
        }
    } else {
        u_rect_set_size(root_tf, 990.0f, 740.0f);
        if (dir_tf) u_rect_set_pos(dir_tf, 0.0f, 55.0f);
        if (dl_tf) u_go_set_active(u_comp_go(dl_tf), false);
        if (sup_tf) u_go_set_active(u_comp_go(sup_tf), false);
    }
}

// ============================================================================
// 10. TitleMenuPopup Dynamic Buttons & Offline Console Button (via BasePopup::OpenAsync)
// ============================================================================
static void configure_title_menu_popup(void* popup) {
    ensure_unity_types();
    V65Config cfg = get_cfg();

    void* root_tf = u_comp_tf(popup);
    void* menu_btns = u_tf_find(root_tf, "MenuButtons");
    if (!menu_btns) return;

    // Clone ImportantNotice once to create a native-styled top button "オフライン設定"
    void* con_tf = u_tf_find(menu_btns, "OfflineConsoleBtn");
    if (!con_tf) {
        void* tmpl_tf = u_tf_find(menu_btns, "ImportantNotice");
        if (tmpl_tf) {
            void* con_go = u_obj_instantiate(u_comp_go(tmpl_tf), menu_btns);
            if (con_go) {
                u_obj_set_name(con_go, "OfflineConsoleBtn");
                con_tf = u_go_tf(con_go);
                u_tf_set_sibling(con_tf, 0);
                if (g_type_tmp_text) {
                    void* tmp = u_go_get_comp_in_children(con_go, g_type_tmp_text, true);
                    u_tmp_set_text(tmp, "オフライン設定");
                }
                if (g_type_button_common) {
                    g_title_console_btn = u_go_get_comp(con_go, g_type_button_common);
                    u_clear_button_onclick(g_title_console_btn);
                }
            }
        }
    } else if (g_type_button_common) {
        g_title_console_btn = u_go_get_comp(u_comp_go(con_tf), g_type_button_common);
    }
    if (con_tf) u_go_set_active(u_comp_go(con_tf), true);

    auto set_child = [&](const char* path, bool active) {
        void* c = u_tf_find(menu_btns, path);
        if (c) u_go_set_active(u_comp_go(c), active);
    };

    set_child("ImportantNotice", cfg.titleShowImportantNotice);
    set_child("RefundInfo", cfg.titleShowRefundInfo);
    set_child("Row/Credits", cfg.titleShowCredits);
    set_child("Row/CopyRight", cfg.titleShowCopyright);
    set_child("Row", cfg.titleShowCredits || cfg.titleShowCopyright);
    set_child("ClearCache", cfg.titleShowClearCache);

    const bool legacy = cfg.titleShowLegacyOnlineButtons;
    set_child("Notice", legacy);
    set_child("Inquiry", legacy);
    set_child("DataLinkage", legacy);
    set_child("Login", legacy);
    set_child("Logout", legacy);
    set_child("DeleteUser", legacy);
}

using fn_BasePopup_OpenAsync = UniTask (*)(void*, void*);
static fn_BasePopup_OpenAsync orig_BasePopup_OpenAsync = nullptr;
static UniTask hook_BasePopup_OpenAsync(void* self, void* mi) {
    if (g_i18n_dirty.exchange(false)) {
        refresh_all_live_texts();
    }
    if (self) {
        std::string name = u_obj_get_name(self);
        if (name.rfind("TitleMenuPopup", 0) == 0) {
            configure_title_menu_popup(self);
        } else if (name.rfind("TPopupSettingMenu", 0) == 0) {
            relabel_setting_menu_inquiry(self);
            g_pending_setting_menu_ref.set(self);
        }
    }
    return orig_BasePopup_OpenAsync(self, mi);
}

// ============================================================================
// 11. In-Game TPopupSettingMenu "オフライン設定" Entrypoint
// ============================================================================
static void relabel_setting_menu_inquiry(void* popup) {
    if (!popup) return;
    ensure_unity_types();
    void* inq_btn = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(popup) + off::kSettingMenuInquiryBtn);
    if (inq_btn) {
        void* go = u_comp_go(inq_btn);
        u_go_set_active(go, true);
        if (g_type_tmp_text) {
            void* tmp = u_go_get_comp_in_children(go, g_type_tmp_text, true);
            if (tmp) u_tmp_set_text(tmp, "オフライン設定");
        }
        if (g_type_ui_text) {
            void* txt = u_go_get_comp_in_children(go, g_type_ui_text, true);
            if (txt) u_ui_text_set_text(txt, "オフライン設定");
        }
    }
}

using fn_SettingMenu_Init = void (*)(void*, void*);
static fn_SettingMenu_Init orig_SettingMenu_Init = nullptr;
static void hook_SettingMenu_Init(void* self, void* mi) {
    orig_SettingMenu_Init(self, mi);
    relabel_setting_menu_inquiry(self);
    g_pending_setting_menu_ref.set(self);
}

static void hook_SettingMenu_OnClickInquiry(void* /*self*/, void* /*mi*/) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "In-game SettingMenu OfflineConsole clicked");
    jni_open_offline_console();
}

// ============================================================================
// 12. Block v6 Destructive Cache Deletion (DeleteAssetsExceptCategoriesAsync)
// ============================================================================
static UniTask hook_DeleteAssetsExceptCategories(void* /*self*/, void* /*strategy*/, void* /*mi*/) {
    return UniTask{nullptr, 0};
}

// ============================================================================
// 13. Universal Zero-Red-Badge Suppression (default ON, toggleable)
// ============================================================================
static void hook_SchoolBadge_SetActive(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kSchoolBadgeGo);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

static bool hook_SchoolBadgeMgr_HasFlag(void* self, void* /*mi*/) {
    if (get_cfg().hideRedBadges || !self) return false;
    uint32_t flags = *reinterpret_cast<uint32_t*>(reinterpret_cast<uint8_t*>(self) + 0x10);
    return (flags & 0xFFF9FFFFu) != 0;
}

static bool hook_SchoolBadgeMgr_CheckFlag(void* self, uint32_t mask, void* /*mi*/) {
    if (get_cfg().hideRedBadges || !self) return false;
    uint32_t flags = *reinterpret_cast<uint32_t*>(reinterpret_cast<uint8_t*>(self) + 0x10);
    return (mask & ~flags) == 0;
}

static void hook_HomeTop_BeginnerBadge(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kHomeTopBeginnerBadge);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

static void hook_MusicSelect_MissionBadge(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kMusicSelectMissionGo);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

using fn_MusicSelect_BegBadge = void (*)(void*, bool, void*);
static fn_MusicSelect_BegBadge orig_MusicSelect_BegBadge = nullptr;
static void hook_MusicSelect_BeginnerBadge(void* self, bool is_active, void* mi) {
    orig_MusicSelect_BegBadge(self, get_cfg().hideRedBadges ? false : is_active, mi);
}

static void hook_CircleBadge_SetActive(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kCircleBadgeGo);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

using fn_VoidObj = void (*)(void*, void*);
static fn_VoidObj orig_GradePanel_PrizeBadge = nullptr;
static void hook_GradePanel_PrizeBadge(void* self, void* mi) {
    if (get_cfg().hideRedBadges) return;
    orig_GradePanel_PrizeBadge(self, mi);
}

static fn_VoidObj orig_GachaTop_UpdatePrizeBadge = nullptr;
static void hook_GachaTop_UpdatePrizeBadge(void* self, void* mi) {
    if (get_cfg().hideRedBadges) return;
    orig_GachaTop_UpdatePrizeBadge(self, mi);
}

static void hook_NewRaidPanel_SetItemBadge(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + off::kNewRaidItemBadgeGo);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

static void hook_HomeMenu_FriendBadge(void* self, bool is_active, void* /*mi*/) {
    if (!self) return;
    void* go = *reinterpret_cast<void**>(reinterpret_cast<uint8_t*>(self) + 0x60);
    if (go) u_go_set_active(go, get_cfg().hideRedBadges ? false : is_active);
}

// ============================================================================
// 12. Live Text Localization (TMP_Text & UnityEngine.UI.Text hooks)
// ============================================================================
struct ScopedI18nGuard {
    bool prev;
    ScopedI18nGuard() : prev(t_in_i18n) { t_in_i18n = true; }
    ~ScopedI18nGuard() { t_in_i18n = prev; }
};

struct TrackedText {
    WeakUnityRef ref;
    bool is_tmp = true;
    std::string orig_ja;
    std::string last_applied;
    bool auto_sized_by_us = false;
    bool orig_auto_sizing = false;
    float orig_min = 0.0f;
    float orig_max = 0.0f;
};
static std::unordered_map<void*, TrackedText> g_live_texts;

using fn_TmpText_SetText = void (*)(void*, void*, void*);
using fn_TmpText_SetTextBool = void (*)(void*, void*, bool, void*);
using fn_TmpUgui_OnEnable = void (*)(void*, void*);
using fn_Tmp3d_OnEnable = void (*)(void*, void*);
using fn_UiText_SetText = void (*)(void*, void*, void*);
using fn_UiText_OnEnable = void (*)(void*, void*);

static fn_TmpText_SetText orig_TmpText_SetText = nullptr;
static fn_TmpText_SetTextBool orig_TmpText_SetTextBool = nullptr;
static fn_TmpUgui_OnEnable orig_TmpUgui_OnEnable = nullptr;
static fn_Tmp3d_OnEnable orig_Tmp3d_OnEnable = nullptr;
static fn_UiText_SetText orig_UiText_SetText = nullptr;
static fn_UiText_OnEnable orig_UiText_OnEnable = nullptr;

static void prune_live_texts_if_needed() {
    if (g_live_texts.size() <= 1024) return;
    for (auto it = g_live_texts.begin(); it != g_live_texts.end(); ) {
        if (!it->second.ref.get_alive()) {
            it->second.ref.clear();
            it = g_live_texts.erase(it);
        } else {
            ++it;
        }
    }
    for (auto it = g_live_texts.begin(); g_live_texts.size() > 1024 && it != g_live_texts.end(); ) {
        it->second.ref.clear();
        it = g_live_texts.erase(it);
    }
}

static void apply_tmp_autosize_for_lang(void* comp, TrackedText& entry,
                                        const std::string& lang, bool translated_hit,
                                        const std::string& final_text) {
    if (!entry.is_tmp || !comp || !is_unity_alive(comp)) return;
    const bool want_auto = (lang == "en") && translated_hit && !final_text.empty() &&
                           (final_text.find('\n') == std::string::npos) &&
                           (final_text != entry.orig_ja);
    if (want_auto) {
        if (!entry.auto_sized_by_us) {
            bool cur_auto = fn_at<bool (*)(void*, void*)>(va::kTmpTextGetEnableAutoSizing)(comp, nullptr);
            if (!cur_auto) {
                float cur_sz = fn_at<float (*)(void*, void*)>(va::kTmpTextGetFontSize)(comp, nullptr);
                if (cur_sz > 1.0f) {
                    const uint8_t* p = reinterpret_cast<const uint8_t*>(comp);
                    entry.orig_auto_sizing = false;
                    entry.orig_min = *reinterpret_cast<const float*>(p + off::kTmpFontSizeMin);
                    entry.orig_max = *reinterpret_cast<const float*>(p + off::kTmpFontSizeMax);
                    entry.auto_sized_by_us = true;
                    float min_sz = std::max(10.0f, cur_sz * 0.65f);
                    if (min_sz > cur_sz) min_sz = cur_sz;
                    ScopedI18nGuard g;
                    fn_at<void (*)(void*, float, void*)>(va::kTmpTextSetFontSizeMin)(comp, min_sz, nullptr);
                    fn_at<void (*)(void*, float, void*)>(va::kTmpTextSetFontSizeMax)(comp, cur_sz, nullptr);
                    fn_at<void (*)(void*, bool, void*)>(va::kTmpTextSetEnableAutoSizing)(comp, true, nullptr);
                }
            }
        }
    } else if (entry.auto_sized_by_us) {
        ScopedI18nGuard g;
        fn_at<void (*)(void*, bool, void*)>(va::kTmpTextSetEnableAutoSizing)(comp, entry.orig_auto_sizing, nullptr);
        fn_at<void (*)(void*, float, void*)>(va::kTmpTextSetFontSizeMin)(comp, entry.orig_min, nullptr);
        fn_at<void (*)(void*, float, void*)>(va::kTmpTextSetFontSizeMax)(comp, entry.orig_max, nullptr);
        entry.auto_sized_by_us = false;
    }
}

static bool process_live_text(void* self, bool is_tmp, const std::string& incoming,
                              bool from_on_enable, std::string& out_applied) {
    if (!self || incoming.empty()) return false;
    auto existing = g_live_texts.find(self);
    if (existing == g_live_texts.end() && !v65::I18nEngine::has_cjk_or_kana(incoming)) {
        return false;
    }
    prune_live_texts_if_needed();
    auto& entry = g_live_texts[self];
    if (entry.ref.get_alive() != self) {
        entry.ref.clear();
        entry = TrackedText{};
        entry.is_tmp = is_tmp;
        entry.ref.set(self);
    } else {
        entry.is_tmp = is_tmp;
    }

    if (from_on_enable && !entry.orig_ja.empty() &&
        (incoming == entry.last_applied || incoming == entry.orig_ja)) {
        // Reuse preserved original Japanese string across disable/re-enable cycles
    } else {
        entry.orig_ja = incoming;
    }

    std::string translated;
    bool hit = g_i18n.translate(entry.orig_ja, translated);
    out_applied = hit ? translated : entry.orig_ja;
    entry.last_applied = out_applied;
    apply_tmp_autosize_for_lang(self, entry, g_i18n.active_lang(), hit, out_applied);
    return out_applied != incoming;
}

static void refresh_all_live_texts() {
    if (g_live_texts.empty()) return;
    const std::string lang = g_i18n.active_lang();
    ScopedI18nGuard g;
    for (auto it = g_live_texts.begin(); it != g_live_texts.end(); ) {
        void* comp = it->second.ref.get_alive();
        if (!comp || comp != it->first) {
            it->second.ref.clear();
            it = g_live_texts.erase(it);
            continue;
        }
        TrackedText& entry = it->second;
        if (!entry.orig_ja.empty()) {
            std::string translated;
            bool hit = g_i18n.translate(entry.orig_ja, translated);
            std::string next = hit ? translated : entry.orig_ja;
            if (next != entry.last_applied || entry.auto_sized_by_us) {
                apply_tmp_autosize_for_lang(comp, entry, lang, hit, next);
                if (next != entry.last_applied) {
                    entry.last_applied = next;
                    if (entry.is_tmp && orig_TmpText_SetText) {
                        orig_TmpText_SetText(comp, mk_str(next.c_str()), nullptr);
                    } else if (!entry.is_tmp && orig_UiText_SetText) {
                        orig_UiText_SetText(comp, mk_str(next.c_str()), nullptr);
                    }
                }
            }
        }
        ++it;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "Refreshed %zu live text components (lang=%s)",
                        g_live_texts.size(), lang.c_str());
}

static void log_tmp_settings_fallback_once() {
    if (g_tmp_fallback_logged.exchange(true)) return;
    void* list = fn_at<void* (*)(void*)>(va::kTmpSettingsGetFallbackFonts)(nullptr);
    int32_t count = list ? *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(list) + 0x18) : -1;
    __android_log_print(ANDROID_LOG_INFO, kTag, "TMP_Settings fallbackFontAssets count=%d", count);
}

static void hook_TmpText_SetText(void* self, void* value, void* mi) {
    if (t_in_i18n || !self || !value) {
        orig_TmpText_SetText(self, value, mi);
        return;
    }
    std::string incoming = il2cpp_str_to_utf8(value);
    if (incoming.empty()) {
        orig_TmpText_SetText(self, value, mi);
        return;
    }
    std::string applied;
    bool changed = process_live_text(self, true, incoming, false, applied);
    ScopedI18nGuard g;
    orig_TmpText_SetText(self, changed ? mk_str(applied.c_str()) : value, mi);
}

static void hook_TmpText_SetTextBool(void* self, void* sourceText, bool syncTextInputBox, void* mi) {
    if (t_in_i18n || !self || !sourceText) {
        orig_TmpText_SetTextBool(self, sourceText, syncTextInputBox, mi);
        return;
    }
    std::string incoming = il2cpp_str_to_utf8(sourceText);
    if (incoming.empty()) {
        orig_TmpText_SetTextBool(self, sourceText, syncTextInputBox, mi);
        return;
    }
    std::string applied;
    bool changed = process_live_text(self, true, incoming, false, applied);
    ScopedI18nGuard g;
    orig_TmpText_SetTextBool(self, changed ? mk_str(applied.c_str()) : sourceText, syncTextInputBox, mi);
}

static void handle_tmp_on_enable(void* self) {
    if (t_in_i18n || !self || !is_unity_alive(self)) return;
    void* cur_s = fn_at<void* (*)(void*, void*)>(va::kTmpTextGetText)(self, nullptr);
    std::string cur = il2cpp_str_to_utf8(cur_s);
    if (cur.empty()) return;
    std::string applied;
    if (orig_TmpText_SetText && process_live_text(self, true, cur, true, applied)) {
        ScopedI18nGuard g;
        orig_TmpText_SetText(self, mk_str(applied.c_str()), nullptr);
    }
}

static void hook_TmpUgui_OnEnable(void* self, void* mi) {
    orig_TmpUgui_OnEnable(self, mi);
    handle_tmp_on_enable(self);
}

static void hook_Tmp3d_OnEnable(void* self, void* mi) {
    orig_Tmp3d_OnEnable(self, mi);
    handle_tmp_on_enable(self);
}

static void hook_UiText_SetText(void* self, void* value, void* mi) {
    if (t_in_i18n || !self || !value) {
        orig_UiText_SetText(self, value, mi);
        return;
    }
    std::string incoming = il2cpp_str_to_utf8(value);
    if (incoming.empty()) {
        orig_UiText_SetText(self, value, mi);
        return;
    }
    std::string applied;
    bool changed = process_live_text(self, false, incoming, false, applied);
    ScopedI18nGuard g;
    orig_UiText_SetText(self, changed ? mk_str(applied.c_str()) : value, mi);
}

static void hook_UiText_OnEnable(void* self, void* mi) {
    orig_UiText_OnEnable(self, mi);
    if (t_in_i18n || !self || !is_unity_alive(self)) return;
    void* cur_s = fn_at<void* (*)(void*, void*)>(va::kUiTextGetText)(self, nullptr);
    std::string cur = il2cpp_str_to_utf8(cur_s);
    if (cur.empty()) return;
    std::string applied;
    if (orig_UiText_SetText && process_live_text(self, false, cur, true, applied)) {
        ScopedI18nGuard g;
        orig_UiText_SetText(self, mk_str(applied.c_str()), nullptr);
    }
}

// ============================================================================
// Hook Installer
// ============================================================================
static bool install_all_hooks() {
    if (g_hooks_installed.exchange(true)) return true;

    g_il2cpp_handle = dlopen("libil2cpp.so", RTLD_NOW | RTLD_GLOBAL);
    if (!g_il2cpp_handle) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "dlopen(libil2cpp.so) failed: %s", dlerror());
        g_hooks_installed.store(false);
        return false;
    }

    p_il2cpp_string_new = reinterpret_cast<fn_il2cpp_string_new>(dlsym(g_il2cpp_handle, "il2cpp_string_new"));
    p_il2cpp_domain_get = reinterpret_cast<fn_il2cpp_domain_get>(dlsym(g_il2cpp_handle, "il2cpp_domain_get"));
    p_il2cpp_domain_get_assemblies = reinterpret_cast<fn_il2cpp_domain_get_assemblies>(dlsym(g_il2cpp_handle, "il2cpp_domain_get_assemblies"));
    p_il2cpp_assembly_get_image = reinterpret_cast<fn_il2cpp_assembly_get_image>(dlsym(g_il2cpp_handle, "il2cpp_assembly_get_image"));
    p_il2cpp_class_from_name = reinterpret_cast<fn_il2cpp_class_from_name>(dlsym(g_il2cpp_handle, "il2cpp_class_from_name"));
    p_il2cpp_class_get_type = reinterpret_cast<fn_il2cpp_class_get_type>(dlsym(g_il2cpp_handle, "il2cpp_class_get_type"));
    p_il2cpp_type_get_object = reinterpret_cast<fn_il2cpp_type_get_object>(dlsym(g_il2cpp_handle, "il2cpp_type_get_object"));
    p_il2cpp_gchandle_new_weakref = reinterpret_cast<fn_il2cpp_gchandle_new_weakref>(dlsym(g_il2cpp_handle, "il2cpp_gchandle_new_weakref"));
    p_il2cpp_gchandle_get_target = reinterpret_cast<fn_il2cpp_gchandle_get_target>(dlsym(g_il2cpp_handle, "il2cpp_gchandle_get_target"));
    p_il2cpp_gchandle_free = reinterpret_cast<fn_il2cpp_gchandle_free>(dlsym(g_il2cpp_handle, "il2cpp_gchandle_free"));

    if (!p_il2cpp_string_new || !p_il2cpp_domain_get) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Missing il2cpp anchor exports");
        g_hooks_installed.store(false);
        return false;
    }

    uintptr_t str_addr = reinterpret_cast<uintptr_t>(p_il2cpp_string_new);
    uintptr_t dom_addr = reinterpret_cast<uintptr_t>(p_il2cpp_domain_get);
    g_base = str_addr - va::kIl2CppStringNew;
    if (dom_addr - g_base != va::kIl2CppDomainGet) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "libil2cpp.so version mismatch: dom diff=0x%lx expected 0x%lx",
                            static_cast<unsigned long>(dom_addr - g_base),
                            static_cast<unsigned long>(va::kIl2CppDomainGet));
        g_hooks_installed.store(false);
        return false;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "Verified libil2cpp.so load bias = %p", reinterpret_cast<void*>(g_base));

    int ok = 0;
    auto H = [&](uintptr_t vaddr, void* repl, void** orig, uint32_t exp, const char* name) {
        if (arm64hook::install(g_base + vaddr, repl, orig, exp, name)) ok++;
    };

    // Single-instruction Profile multi-page fixes inside ProfileTopContainerDetail::Init
    arm64hook::patch_u32(g_base + va::kPatchProfileRightBtnActive, 0x2A1F03E1u, 0x52800021u, "ProfileRightBtnActive");
    arm64hook::patch_u32(g_base + va::kPatchProfilePageCtrlActive, 0x2A1F03E1u, 0x52800021u, "ProfilePageCtrlActive");
    arm64hook::patch_u32(g_base + va::kPatchProfileInitListCount,  0x52800021u, 0x52800041u, "ProfileInitListCount=2");

    // 1. Header fusion & live refresh
    H(va::kHookHeaderItemNormalInit, reinterpret_cast<void*>(hook_HeaderItemNormal_Init),
      reinterpret_cast<void**>(&orig_HeaderItemNormal_Init), 0xA9BC67FEu, "HeaderItemNormal::Init");
    H(va::kHookCommonHeaderUpdate, reinterpret_cast<void*>(hook_CommonHeader_Update),
      reinterpret_cast<void**>(&orig_CommonHeader_Update), 0xD100C3FFu, "CommonHeader::Update");

    // 2. Footer hamburger animation + launcher status Released(1) + lazy Gacha .usm
    H(va::kHookCommonApiGetLauncherStatus, reinterpret_cast<void*>(hook_CommonApiCache_GetLauncherInfoStatus),
      nullptr, 0xF81D0FFEu, "CommonApiCache::GetLauncherInfoStatus");
    H(va::kHookCommonFooterMenuActive, reinterpret_cast<void*>(hook_CommonFooter_MenuActive),
      nullptr, 0xF81D0FFEu, "CommonFooter::MenuActive");
    H(va::kHookGachaCreateAssetBundleList, reinterpret_cast<void*>(hook_Gacha_CreateAssetBundleList),
      reinterpret_cast<void**>(&orig_Gacha_CreateAssetBundleList), 0xD10283FFu, "GachaSceneController::CreateAssetBundleList");
    H(va::kHookGachaSortComparator, reinterpret_cast<void*>(hook_Gacha_SortComparator),
      nullptr, 0xF81F0FFEu, "GachaSceneController::SortComparator");
    H(va::kHookAssetContainerLoadRealPath, reinterpret_cast<void*>(hook_AssetContainer_LoadRealPath),
      reinterpret_cast<void**>(&orig_AssetContainer_LoadRealPath), 0xA9BE57FEu, "AssetContainer::LoadRealPath");

    // 3. ButtonCommon unified click dispatcher
    H(va::kHookButtonCommonOnPointerClick, reinterpret_cast<void*>(hook_ButtonCommon_OnPointerClick),
      reinterpret_cast<void**>(&orig_ButtonCommon_OnPointerClick), 0xF81E0FFEu, "ButtonCommon::OnPointerClick");

    // 4. Profile multi-page & FriendCard
    H(va::kHookProfileDetailInit, reinterpret_cast<void*>(hook_ProfileDetail_Init),
      reinterpret_cast<void**>(&orig_ProfileDetail_Init), 0xF81B0FFEu, "ProfileTopContainerDetail::Init");
    H(va::kHookProfileDetailOnUpdateListView, reinterpret_cast<void*>(hook_ProfileDetail_OnUpdateListView),
      reinterpret_cast<void**>(&orig_ProfileDetail_OnUpdate), 0xA9BE57FEu, "ProfileTopContainerDetail::OnUpdateListView");

    // 5. FanLevel detail & ranking
    H(va::kHookFanLevelDetailInitialize, reinterpret_cast<void*>(hook_FanLevelDetail_Initialize),
      reinterpret_cast<void**>(&orig_FanLevel_Init), 0xF81A0FFEu, "TPopupFanLevelDetailView::Initialize");
    H(va::kHookFanLevelDetailOnClickChara, reinterpret_cast<void*>(hook_FanLevelDetail_OnClickChara),
      reinterpret_cast<void**>(&orig_FanLevel_OnClickChara), 0xF81D0FFEu, "TPopupFanLevelDetailView::OnClickCharaIcon");
    H(va::kHookFanLevelDetailActivePanel, reinterpret_cast<void*>(hook_FanLevelDetail_ActivePanel),
      reinterpret_cast<void**>(&orig_FanLevel_ActivePanel), 0xF81E0FFEu, "TPopupFanLevelDetailView::ActivePanel");

    // 6. LoginBonus dynamic transition
    H(va::kHookTitleStartChangeSceneCb, reinterpret_cast<void*>(hook_TitleStartChangeSceneCb),
      reinterpret_cast<void**>(&orig_TitleStartCb), 0xF81E0FFEu, "TitleStartChangeSceneCb");

    // 7. HomeTopPanel BeginnerMission toggle
    H(va::kHookHomeTopPanelInit, reinterpret_cast<void*>(hook_HomeTopPanel_Init),
      reinterpret_cast<void**>(&orig_HomeTopPanel_Init), 0xD101C3FFu, "HomeTopPanel::Init");

    // 8. Home BGM dual mode & SoundManager capture + volume auto-protect toggle
    H(va::kHookSoundManagerFadeOut, reinterpret_cast<void*>(hook_SoundManager_FadeOut),
      reinterpret_cast<void**>(&orig_SoundManager_FadeOut), 0xD102C3FFu, "SoundManager::FadeOut");
    H(va::kHookSoundManagerForceMasterOut, reinterpret_cast<void*>(hook_SoundManager_ForceMasterOut),
      reinterpret_cast<void**>(&orig_SoundManager_ForceMaster), 0xD10283FFu, "SoundManager::ForceMasterOut");
    H(va::kHookBgmPlayManagerPlayHome, reinterpret_cast<void*>(hook_BgmPlayManager_PlayHome),
      reinterpret_cast<void**>(&orig_BgmPlayHome), 0xF81E0FFEu, "BgmPlayManager::PlayHome");

    // 9. Movie download size display toggle
    H(va::kHookMovieConfirmSetup, reinterpret_cast<void*>(hook_MovieConfirm_Setup),
      reinterpret_cast<void**>(&orig_MovieConfirm_Setup), 0xFC1A0FE8u, "MovieConfirm::Setup");

    // 10. TitleMenuPopup dynamic toggles & console button
    H(va::kHookBasePopupOpenAsync, reinterpret_cast<void*>(hook_BasePopup_OpenAsync),
      reinterpret_cast<void**>(&orig_BasePopup_OpenAsync), 0xD101C3FFu, "BasePopup::OpenAsync");

    // 11. In-game SettingMenu console button
    H(va::kHookSettingMenuInit, reinterpret_cast<void*>(hook_SettingMenu_Init),
      reinterpret_cast<void**>(&orig_SettingMenu_Init), 0xFC1B0FE8u, "TPopupSettingMenu::Init");
    H(va::kHookSettingMenuOnClickInquiry, reinterpret_cast<void*>(hook_SettingMenu_OnClickInquiry),
      nullptr, 0xF81E0FFEu, "TPopupSettingMenu::OnClickInquiryButton");

    // 12. Block destructive cache deletion
    H(va::kHookResourceMgrDeleteExceptCat, reinterpret_cast<void*>(hook_DeleteAssetsExceptCategories),
      nullptr, 0xA9BE57FEu, "ResourceManager::DeleteAssetsExceptCategoriesAsync");

    // 13. Universal red badge suppression
    H(va::kHookSchoolBadgeSetActive, reinterpret_cast<void*>(hook_SchoolBadge_SetActive),
      nullptr, 0xF81F0FFEu, "SchoolBadge::SetBadgeActive");
    H(va::kHookSchoolBadgeMgrHasFlag, reinterpret_cast<void*>(hook_SchoolBadgeMgr_HasFlag),
      nullptr, 0xB9401008u, "SchoolBadgeManager::HasSchoolBadgeFlag");
    H(va::kHookSchoolBadgeMgrCheckFlag, reinterpret_cast<void*>(hook_SchoolBadgeMgr_CheckFlag),
      nullptr, 0xB9401008u, "SchoolBadgeManager::CheckSchoolBadgeFlag");
    H(va::kHookHomeTopBeginnerBadge, reinterpret_cast<void*>(hook_HomeTop_BeginnerBadge),
      nullptr, 0xF81F0FFEu, "HomeTopPanel::SetBeginnerMissionBadgeActive");
    H(va::kHookMusicSelectMissionBadge, reinterpret_cast<void*>(hook_MusicSelect_MissionBadge),
      nullptr, 0xF81F0FFEu, "MusicSelect::SetActiveMissionButtonBadge");
    H(va::kHookMusicSelectBeginnerBadge, reinterpret_cast<void*>(hook_MusicSelect_BeginnerBadge),
      reinterpret_cast<void**>(&orig_MusicSelect_BegBadge), 0xF81E0FFEu, "MusicSelect::SetBeginnerMissionButtonBadge");
    H(va::kHookCircleBadgeSetActive, reinterpret_cast<void*>(hook_CircleBadge_SetActive),
      nullptr, 0xF81F0FFEu, "CircleBadge::SetCircleBadgeActive");
    H(va::kHookGradePanelPrizeBadge, reinterpret_cast<void*>(hook_GradePanel_PrizeBadge),
      reinterpret_cast<void**>(&orig_GradePanel_PrizeBadge), 0xA9BE57FEu, "GradePanel::SetNotReceivedGradePrizeBadge");
    H(va::kHookGachaTopUpdatePrizeBadge, reinterpret_cast<void*>(hook_GachaTop_UpdatePrizeBadge),
      reinterpret_cast<void**>(&orig_GachaTop_UpdatePrizeBadge), 0xA9BD5FFEu, "GachaTopUI::UpdatePrizeBadge");
    H(va::kHookNewRaidPanelSetItemBadge, reinterpret_cast<void*>(hook_NewRaidPanel_SetItemBadge),
      nullptr, 0xF81F0FFEu, "NewRaidPanel::SetItemBadge");
    H(va::kHookHomeMenuFriendBadge, reinterpret_cast<void*>(hook_HomeMenu_FriendBadge),
      nullptr, 0xF81F0FFEu, "HomeMenu::SetFriendBadge");

    // 12. Live text localization hooks (TMP_Text + UI.Text)
    H(va::kTmpTextSetText, reinterpret_cast<void*>(hook_TmpText_SetText),
      reinterpret_cast<void**>(&orig_TmpText_SetText), 0xF81E0FFEu, "TMP_Text::set_text");
    H(va::kTmpTextSetTextBool, reinterpret_cast<void*>(hook_TmpText_SetTextBool),
      reinterpret_cast<void**>(&orig_TmpText_SetTextBool), 0xF81E0FFEu, "TMP_Text::SetText(string,bool)");
    H(va::kHookTmpUguiOnEnable, reinterpret_cast<void*>(hook_TmpUgui_OnEnable),
      reinterpret_cast<void**>(&orig_TmpUgui_OnEnable), 0xF81E0FFEu, "TextMeshProUGUI::OnEnable");
    H(va::kHookTmp3dOnEnable, reinterpret_cast<void*>(hook_Tmp3d_OnEnable),
      reinterpret_cast<void**>(&orig_Tmp3d_OnEnable), 0xF81E0FFEu, "TextMeshPro::OnEnable");
    H(va::kUiTextSetText, reinterpret_cast<void*>(hook_UiText_SetText),
      reinterpret_cast<void**>(&orig_UiText_SetText), 0xA9BE57FEu, "UI.Text::set_text");
    H(va::kHookUiTextOnEnable, reinterpret_cast<void*>(hook_UiText_OnEnable),
      reinterpret_cast<void**>(&orig_UiText_OnEnable), 0xF81E0FFEu, "UI.Text::OnEnable");

    __android_log_print(ANDROID_LOG_INFO, kTag, "v6.5 native hooks installed: %d active", ok);
    return ok >= 20;
}

} // namespace

// ============================================================================
// JNI Exports for com.linklike.offline.NativeBridge
// ============================================================================
extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_linklike_offline_NativeBridge_nativeInit(JNIEnv* env, jclass clazz) {
    env->GetJavaVM(&g_jvm);
    if (!g_bridge_cls) {
        g_bridge_cls = reinterpret_cast<jclass>(env->NewGlobalRef(clazz));
    }
    g_mid_open_console = env->GetStaticMethodID(g_bridge_cls, "openOfflineConsole", "()V");
    g_mid_get_asset_size = env->GetStaticMethodID(g_bridge_cls, "getAssetSizeByCrc", "(J)J");
    g_mid_ensure_asset_cached = env->GetStaticMethodID(g_bridge_cls, "ensureAssetCachedByCrc", "(J)Ljava/lang/String;");
    return install_all_hooks() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_linklike_offline_NativeBridge_nativeUpdateConfig(
    JNIEnv* /*env*/, jclass /*clazz*/,
    jboolean headerShowChapterRank,
    jboolean headerShowBgmPlayer,
    jboolean headerShowHelp,
    jboolean headerShowOfflineBadge,
    jboolean headerShowJewel,
    jboolean headerOfflineBadgeOpensCon,
    jboolean showBeginnerMission,
    jboolean enableLoginBonus,
    jboolean homeBgmUseV5,
    jboolean showMovieDownloadSize,
    jboolean disableVolumeAutoProtect,
    jboolean hideRedBadges,
    jboolean titleShowCredits,
    jboolean titleShowCopyright,
    jboolean titleShowClearCache,
    jboolean titleShowImportantNotice,
    jboolean titleShowRefundInfo,
    jboolean titleShowLegacyOnlineButtons,
    jint gachaPinSeriesId,
    jboolean gachaSortOldestFirst,
    jlong serverUtcTicks
) {
    bool time_changed = false;
    {
        std::lock_guard<std::mutex> lk(g_cfg_mutex);
        g_cfg.headerShowChapterRank        = headerShowChapterRank != JNI_FALSE;
        g_cfg.headerShowBgmPlayer          = headerShowBgmPlayer != JNI_FALSE;
        g_cfg.headerShowHelp               = headerShowHelp != JNI_FALSE;
        g_cfg.headerShowOfflineBadge       = headerShowOfflineBadge != JNI_FALSE;
        g_cfg.headerShowJewel              = headerShowJewel != JNI_FALSE;
        g_cfg.headerOfflineBadgeOpensCon   = headerOfflineBadgeOpensCon != JNI_FALSE;
        g_cfg.showBeginnerMission          = showBeginnerMission != JNI_FALSE;
        g_cfg.enableLoginBonus             = enableLoginBonus != JNI_FALSE;
        g_cfg.homeBgmUseV5                 = homeBgmUseV5 != JNI_FALSE;
        g_cfg.showMovieDownloadSize        = showMovieDownloadSize != JNI_FALSE;
        g_cfg.disableVolumeAutoProtect     = disableVolumeAutoProtect != JNI_FALSE;
        g_cfg.hideRedBadges                = hideRedBadges != JNI_FALSE;
        g_cfg.titleShowCredits             = titleShowCredits != JNI_FALSE;
        g_cfg.titleShowCopyright           = titleShowCopyright != JNI_FALSE;
        g_cfg.titleShowClearCache          = titleShowClearCache != JNI_FALSE;
        g_cfg.titleShowImportantNotice     = titleShowImportantNotice != JNI_FALSE;
        g_cfg.titleShowRefundInfo          = titleShowRefundInfo != JNI_FALSE;
        g_cfg.titleShowLegacyOnlineButtons = titleShowLegacyOnlineButtons != JNI_FALSE;
        g_cfg.gachaPinSeriesId             = static_cast<int32_t>(gachaPinSeriesId);
        g_cfg.gachaSortOldestFirst         = gachaSortOldestFirst != JNI_FALSE;
        if (serverUtcTicks > 0 && g_cfg.serverUtcTicks != static_cast<int64_t>(serverUtcTicks)) {
            g_cfg.serverUtcTicks = static_cast<int64_t>(serverUtcTicks);
            time_changed = true;
        }
    }
    g_header_dirty.store(true);
    g_home_dirty.store(true);
    if (time_changed) {
        g_time_dirty.store(true);
    }
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Updated v6.5 config (cp=%d bgm=%d help=%d off=%d jewel=%d beg=%d lb=%d v5bgm=%d mvsz=%d nobadge=%d pin=%d oldest=%d)",
                        (int)headerShowChapterRank, (int)headerShowBgmPlayer, (int)headerShowHelp,
                        (int)headerShowOfflineBadge, (int)headerShowJewel, (int)showBeginnerMission,
                        (int)enableLoginBonus, (int)homeBgmUseV5, (int)showMovieDownloadSize,
                        (int)hideRedBadges, (int)gachaPinSeriesId, (int)gachaSortOldestFirst);
}

JNIEXPORT void JNICALL
Java_com_linklike_offline_NativeBridge_nativeReloadI18n(
    JNIEnv* env, jclass /*clazz*/,
    jstring jlang, jstring jexactPath, jstring jpatternPath, jboolean collectMissing
) {
    auto to_std = [env](jstring js) -> std::string {
        if (!js) return {};
        const char* p = env->GetStringUTFChars(js, nullptr);
        std::string s = p ? p : "";
        if (p) env->ReleaseStringUTFChars(js, p);
        return s;
    };
    std::string lang = to_std(jlang);
    std::string exact_path = to_std(jexactPath);
    std::string pattern_path = to_std(jpatternPath);
    g_i18n.reload(lang, exact_path, pattern_path, collectMissing != JNI_FALSE);
    g_i18n_dirty.store(true);
    __android_log_print(ANDROID_LOG_INFO, kTag, "Reloaded i18n dictionary: %s",
                        g_i18n.get_stats_json().c_str());
}

JNIEXPORT jstring JNICALL
Java_com_linklike_offline_NativeBridge_nativeExportMissingJson(JNIEnv* env, jclass /*clazz*/) {
    return utf8_to_jni_string(env, g_i18n.export_missing_json());
}

JNIEXPORT jstring JNICALL
Java_com_linklike_offline_NativeBridge_nativeGetI18nStats(JNIEnv* env, jclass /*clazz*/) {
    return utf8_to_jni_string(env, g_i18n.get_stats_json());
}

} // extern "C"
