#pragma once

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace v65 {

// Pure C++17 runtime translation engine (zero external deps, -fno-exceptions -fno-rtti).
// Thread-safe reads via immutable snapshot swap on live language switch / hot-reload.
class I18nEngine {
public:
    static bool has_cjk_or_kana(const std::string& s);

    // Strips \r and splits leading/trailing ASCII space, \t, \n, and Japanese fullwidth U+3000.
    static void split_outer_ws(const std::string& raw,
                               std::string& lead,
                               std::string& core,
                               std::string& trail);

    // Reloads exact and pattern TSVs off-lock, then atomically swaps active dictionary snapshot.
    void reload(const std::string& lang,
                const std::string& exact_tsv_path,
                const std::string& pattern_tsv_path,
                bool collect_missing);

    // Returns true and writes translated UTF-8 to `out` when a match is found; otherwise false.
    bool translate(const std::string& utf8_in, std::string& out);

    std::string active_lang() const;
    std::string export_missing_json() const;
    std::string get_stats_json() const;

private:
    struct CompiledPattern {
        std::vector<std::string> lit_segs;  // length == slots.size() + 1
        std::vector<int> slots;             // placeholder index {0}, {1}, ... in order
        std::vector<std::string> val_segs;  // length == val_slots.size() + 1
        std::vector<int> val_slots;
        size_t total_lit_bytes = 0;
    };

    struct Dict {
        std::string lang = "ja";
        std::unordered_map<std::string, std::string> exact;
        std::unordered_map<std::string, std::vector<CompiledPattern>> prefix_buckets;
        std::vector<CompiledPattern> infix_patterns;
        size_t pattern_count = 0;
    };

    static bool match_and_render(const CompiledPattern& pat,
                                 const std::string& input,
                                 const std::unordered_map<std::string, std::string>& exact_map,
                                 std::string& out);
    static bool translate_core(const Dict& d, const std::string& core, std::string& out);
    static bool translate_multiline(const Dict& d, const std::string& core, std::string& out);
    void record_missing(const std::string& core);

    mutable std::mutex dict_mutex_;
    std::shared_ptr<const Dict> active_dict_ = std::make_shared<Dict>();
    bool collect_missing_ = false;

    mutable std::mutex miss_mutex_;
    std::unordered_set<std::string> missing_set_;
};

} // namespace v65
