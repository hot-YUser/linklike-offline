#include "v65_i18n.h"

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <fstream>
#include <vector>

namespace v65 {

namespace {

std::atomic<uint64_t> g_hits{0};
std::atomic<uint64_t> g_misses{0};

std::string tsv_unescape(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '\\' && i + 1 < s.size()) {
            char n = s[++i];
            if (n == 't') out.push_back('\t');
            else if (n == 'n') out.push_back('\n');
            else if (n == '\\') out.push_back('\\');
            else {
                out.push_back('\\');
                out.push_back(n);
            }
        } else {
            out.push_back(s[i]);
        }
    }
    return out;
}

bool split_placeholder_template(const std::string& tmpl,
                                std::vector<std::string>& segs,
                                std::vector<int>& slots) {
    segs.clear();
    slots.clear();
    size_t start = 0;
    size_t i = 0;
    while (i + 2 < tmpl.size()) {
        if (tmpl[i] == '{' && tmpl[i + 1] >= '0' && tmpl[i + 1] <= '9' && tmpl[i + 2] == '}') {
            segs.push_back(tmpl.substr(start, i - start));
            slots.push_back(tmpl[i + 1] - '0');
            i += 3;
            start = i;
        } else {
            ++i;
        }
    }
    segs.push_back(tmpl.substr(start));
    return !slots.empty();
}

std::string prefix_bucket_key(const std::string& lit0) {
    return lit0.substr(0, std::min<size_t>(3, lit0.size()));
}

bool starts_with_at(const std::string& hay, size_t pos, const std::string& needle) {
    return pos + needle.size() <= hay.size() && hay.compare(pos, needle.size(), needle) == 0;
}

std::string json_escape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        if (c == '"') out += "\\\"";
        else if (c == '\\') out += "\\\\";
        else if (c == '\n') out += "\\n";
        else if (c == '\r') out += "\\r";
        else if (c == '\t') out += "\\t";
        else if (c < 0x20) {
            char buf[8];
            std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
            out += buf;
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

} // namespace

bool I18nEngine::has_cjk_or_kana(const std::string& s) {
    const size_t n = s.size();
    for (size_t i = 0; i < n; ++i) {
        unsigned char b0 = static_cast<unsigned char>(s[i]);
        if (b0 < 0x80) continue;
        if ((b0 & 0xF0) == 0xE0 && i + 2 < n) {
            unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
            unsigned char b2 = static_cast<unsigned char>(s[i + 2]);
            if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80) {
                uint32_t cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
                if ((cp >= 0x3040 && cp <= 0x30FF) ||
                    (cp >= 0x3400 && cp <= 0x9FFF) ||
                    (cp >= 0xF900 && cp <= 0xFAFF) ||
                    (cp >= 0xFF65 && cp <= 0xFF9F)) {
                    return true;
                }
            }
            i += 2;
        } else if ((b0 & 0xE0) == 0xC0 && i + 1 < n) {
            i += 1;
        } else if ((b0 & 0xF8) == 0xF0 && i + 3 < n) {
            i += 3;
        }
    }
    return false;
}

void I18nEngine::split_outer_ws(const std::string& raw,
                                std::string& lead,
                                std::string& core,
                                std::string& trail) {
    lead.clear();
    trail.clear();

    std::string tmp;
    const std::string* src = &raw;
    if (raw.find('\r') != std::string::npos) {
        tmp.reserve(raw.size());
        for (char c : raw) {
            if (c != '\r') tmp.push_back(c);
        }
        src = &tmp;
    }

    const std::string& s = *src;
    size_t l = 0;
    size_t r = s.size();

    while (l < r) {
        char c = s[l];
        if (c == ' ' || c == '\t' || c == '\n') {
            l += 1;
        } else if (l + 3 <= r &&
                   static_cast<unsigned char>(s[l]) == 0xE3 &&
                   static_cast<unsigned char>(s[l + 1]) == 0x80 &&
                   static_cast<unsigned char>(s[l + 2]) == 0x80) {
            l += 3;
        } else {
            break;
        }
    }

    while (r > l) {
        char c = s[r - 1];
        if (c == ' ' || c == '\t' || c == '\n') {
            r -= 1;
        } else if (r - 3 >= l &&
                   static_cast<unsigned char>(s[r - 3]) == 0xE3 &&
                   static_cast<unsigned char>(s[r - 2]) == 0x80 &&
                   static_cast<unsigned char>(s[r - 1]) == 0x80) {
            r -= 3;
        } else {
            break;
        }
    }

    lead = s.substr(0, l);
    core = s.substr(l, r - l);
    trail = s.substr(r);
}

void I18nEngine::reload(const std::string& lang,
                        const std::string& exact_tsv_path,
                        const std::string& pattern_tsv_path,
                        bool collect_missing) {
    auto d = std::make_shared<Dict>();
    d->lang = lang.empty() ? "ja" : lang;

    if (!exact_tsv_path.empty() && d->lang != "ja") {
        std::ifstream ifs(exact_tsv_path, std::ios::binary);
        std::string line;
        while (std::getline(ifs, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            size_t tab = line.find('\t');
            if (tab == std::string::npos || tab == 0) continue;
            std::string k = tsv_unescape(line.substr(0, tab));
            std::string v = tsv_unescape(line.substr(tab + 1));
            if (!k.empty() && !v.empty()) {
                d->exact[std::move(k)] = std::move(v);
            }
        }
    }

    if (!pattern_tsv_path.empty() && d->lang != "ja") {
        std::ifstream ifs(pattern_tsv_path, std::ios::binary);
        std::string line;
        while (std::getline(ifs, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            size_t tab = line.find('\t');
            if (tab == std::string::npos || tab == 0) continue;
            std::string k = tsv_unescape(line.substr(0, tab));
            std::string v = tsv_unescape(line.substr(tab + 1));
            if (k.empty() || v.empty()) continue;

            CompiledPattern cp;
            if (!split_placeholder_template(k, cp.lit_segs, cp.slots)) continue;
            if (!split_placeholder_template(v, cp.val_segs, cp.val_slots)) continue;

            bool bad_empty_mid = false;
            size_t lit_sum = 0;
            for (size_t i = 0; i < cp.lit_segs.size(); ++i) {
                lit_sum += cp.lit_segs[i].size();
                if (i > 0 && i + 1 < cp.lit_segs.size() && cp.lit_segs[i].empty()) {
                    bad_empty_mid = true;
                    break;
                }
            }
            if (bad_empty_mid || lit_sum < 3) continue;
            cp.total_lit_bytes = lit_sum;

            if (!cp.lit_segs[0].empty()) {
                std::string bkey = prefix_bucket_key(cp.lit_segs[0]);
                d->prefix_buckets[std::move(bkey)].push_back(std::move(cp));
                d->pattern_count++;
            } else if (cp.lit_segs.size() >= 2 && !cp.lit_segs[1].empty()) {
                d->infix_patterns.push_back(std::move(cp));
                d->pattern_count++;
            }
        }

        auto by_spec_desc = [](const CompiledPattern& a, const CompiledPattern& b) {
            return a.total_lit_bytes > b.total_lit_bytes;
        };
        for (auto& kv : d->prefix_buckets) {
            std::sort(kv.second.begin(), kv.second.end(), by_spec_desc);
        }
        std::sort(d->infix_patterns.begin(), d->infix_patterns.end(), by_spec_desc);
    }

    {
        std::lock_guard<std::mutex> lk(dict_mutex_);
        active_dict_ = std::move(d);
        collect_missing_ = collect_missing;
    }
    if (!collect_missing) {
        std::lock_guard<std::mutex> lk(miss_mutex_);
        missing_set_.clear();
    }
    g_hits.store(0, std::memory_order_relaxed);
    g_misses.store(0, std::memory_order_relaxed);
}

bool I18nEngine::match_and_render(const CompiledPattern& pat,
                                  const std::string& input,
                                  const std::unordered_map<std::string, std::string>& exact_map,
                                  std::string& out) {
    const std::string& pfx = pat.lit_segs[0];
    const std::string& sfx = pat.lit_segs.back();
    if (input.size() < pat.total_lit_bytes) return false;
    if (!pfx.empty() && !starts_with_at(input, 0, pfx)) return false;
    if (!sfx.empty() && !starts_with_at(input, input.size() - sfx.size(), sfx)) return false;

    const size_t n_slots = pat.slots.size();
    const size_t end_limit = input.size() - sfx.size();
    size_t pos = pfx.size();

    std::string cap_vals[10];
    for (size_t i = 0; i < n_slots; ++i) {
        int slot_id = pat.slots[i];
        if (slot_id < 0 || slot_id > 9) return false;
        size_t cap_end = end_limit;
        if (i + 1 < n_slots) {
            const std::string& sep = pat.lit_segs[i + 1];
            size_t found = input.find(sep, pos);
            if (found == std::string::npos || found > end_limit) return false;
            cap_end = found;
            cap_vals[slot_id] = input.substr(pos, cap_end - pos);
            pos = found + sep.size();
        } else {
            cap_vals[slot_id] = input.substr(pos, end_limit - pos);
            pos = end_limit;
        }
    }

    // Translate captured arguments if an exact entry exists (single-level only)
    for (int i = 0; i < 10; ++i) {
        if (!cap_vals[i].empty() && has_cjk_or_kana(cap_vals[i])) {
            auto it = exact_map.find(cap_vals[i]);
            if (it != exact_map.end()) {
                cap_vals[i] = it->second;
            }
        }
    }

    out.clear();
    out.reserve(input.size() + 32);
    for (size_t i = 0; i < pat.val_slots.size(); ++i) {
        out += pat.val_segs[i];
        int slot_id = pat.val_slots[i];
        if (slot_id >= 0 && slot_id <= 9) {
            out += cap_vals[slot_id];
        }
    }
    out += pat.val_segs.back();
    return true;
}

bool I18nEngine::translate_core(const Dict& d, const std::string& core, std::string& out) {
    if (core.empty()) return false;

    auto it = d.exact.find(core);
    if (it != d.exact.end()) {
        out = it->second;
        return true;
    }

    if (!d.prefix_buckets.empty()) {
        std::string bkey = prefix_bucket_key(core);
        auto bit = d.prefix_buckets.find(bkey);
        if (bit != d.prefix_buckets.end()) {
            for (const auto& pat : bit->second) {
                if (match_and_render(pat, core, d.exact, out)) return true;
            }
        }
    }

    for (const auto& pat : d.infix_patterns) {
        if (core.find(pat.lit_segs[1]) != std::string::npos) {
            if (match_and_render(pat, core, d.exact, out)) return true;
        }
    }

    return false;
}

bool I18nEngine::translate_multiline(const Dict& d, const std::string& core, std::string& out) {
    if (core.find('\n') == std::string::npos) return false;
    std::string res;
    res.reserve(core.size() + 32);
    bool any_translated = false;

    size_t start = 0;
    while (start <= core.size()) {
        size_t nl = core.find('\n', start);
        std::string line = (nl == std::string::npos) ? core.substr(start) : core.substr(start, nl - start);
        std::string ll, lc, lt, tr;
        split_outer_ws(line, ll, lc, lt);
        if (!lc.empty() && has_cjk_or_kana(lc) && translate_core(d, lc, tr)) {
            res += ll;
            res += tr;
            res += lt;
            any_translated = true;
        } else {
            res += line;
        }
        if (nl == std::string::npos) break;
        res.push_back('\n');
        start = nl + 1;
    }

    if (!any_translated) return false;
    out = std::move(res);
    return true;
}

void I18nEngine::record_missing(const std::string& core) {
    if (core.empty() || core.size() > 512) return;
    std::lock_guard<std::mutex> lk(miss_mutex_);
    if (missing_set_.size() < 4096) {
        missing_set_.insert(core);
    }
}

bool I18nEngine::translate(const std::string& utf8_in, std::string& out) {
    if (!has_cjk_or_kana(utf8_in)) return false;

    std::shared_ptr<const Dict> d;
    bool collect = false;
    {
        std::lock_guard<std::mutex> lk(dict_mutex_);
        d = active_dict_;
        collect = collect_missing_;
    }
    if (!d || d->lang == "ja" || (d->exact.empty() && d->pattern_count == 0)) {
        return false;
    }

    std::string lead, core, trail;
    split_outer_ws(utf8_in, lead, core, trail);
    if (core.empty() || !has_cjk_or_kana(core)) return false;

    std::string body;
    if (translate_core(*d, core, body) || translate_multiline(*d, core, body)) {
        g_hits.fetch_add(1, std::memory_order_relaxed);
        out.clear();
        out.reserve(lead.size() + body.size() + trail.size());
        out += lead;
        out += body;
        out += trail;
        return true;
    }

    g_misses.fetch_add(1, std::memory_order_relaxed);
    if (collect) {
        record_missing(core);
    }
    return false;
}

std::string I18nEngine::active_lang() const {
    std::lock_guard<std::mutex> lk(dict_mutex_);
    return active_dict_ ? active_dict_->lang : "ja";
}

std::string I18nEngine::export_missing_json() const {
    std::vector<std::string> sorted;
    {
        std::lock_guard<std::mutex> lk(miss_mutex_);
        sorted.assign(missing_set_.begin(), missing_set_.end());
    }
    std::sort(sorted.begin(), sorted.end());
    std::string out = "{\n";
    for (size_t i = 0; i < sorted.size(); ++i) {
        out += "  \"";
        out += json_escape(sorted[i]);
        out += "\": \"\"";
        if (i + 1 < sorted.size()) out += ",";
        out += "\n";
    }
    out += "}\n";
    return out;
}

std::string I18nEngine::get_stats_json() const {
    std::shared_ptr<const Dict> d;
    {
        std::lock_guard<std::mutex> lk(dict_mutex_);
        d = active_dict_;
    }
    size_t miss_sz = 0;
    {
        std::lock_guard<std::mutex> lk(miss_mutex_);
        miss_sz = missing_set_.size();
    }
    char buf[256];
    std::snprintf(
        buf, sizeof(buf),
        "{\"lang\":\"%s\",\"exact_count\":%zu,\"pattern_count\":%zu,"
        "\"hits\":%llu,\"misses\":%llu,\"missing_collected\":%zu}",
        json_escape(d ? d->lang : "ja").c_str(),
        d ? d->exact.size() : 0u,
        d ? d->pattern_count : 0u,
        static_cast<unsigned long long>(g_hits.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(g_misses.load(std::memory_order_relaxed)),
        miss_sz);
    return std::string(buf);
}

} // namespace v65
