#include "steam_cloud.hpp"

#ifndef __ANDROID__

namespace machlator::frameworks {
void steam_cloud_before_start(const std::string&) {}
void set_cloud_choice_sink(CloudChoiceSink) {}
}  // namespace machlator::frameworks

#else

#include <fcntl.h>
#include <fnmatch.h>
#include <strings.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <cstdio>
#include <chrono>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <map>
#include <string>
#include <thread>
#include <vector>

#include "../core/logger.hpp"
#include "frameworks_core.hpp"
#include "steam_bridge.hpp"

namespace machlator::frameworks {
namespace {

namespace fs = std::filesystem;

constexpr const char* kTag = "MLR_CLOUD";
constexpr uint64_t kMaxFile = 1ull << 30;
constexpr int kStallSeconds = 60;  // a download with no byte moving for this long fails (Steam's HTTP client)
constexpr uint32_t kAllPlatforms = 0xffffffffu, kMacOS = 2;

using Clock = std::chrono::steady_clock;

bool same(const std::string& a, const char* b) { return strcasecmp(a.c_str(), b) == 0; }

// --- SHA-1: the cloud names a file's contents by it ------------------------------------------------------------------

class Sha1 {
public:
    void add(const uint8_t* p, size_t n) {
        bytes_ += n;
        while (n) {
            const size_t k = std::min(n, sizeof(buf_) - used_);
            std::memcpy(buf_ + used_, p, k);
            used_ += k;
            p += k;
            n -= k;
            if (used_ == sizeof(buf_)) block();
        }
    }
    std::string hex() {
        const uint64_t bits = bytes_ * 8;
        const uint8_t one = 0x80, zero = 0;
        add(&one, 1);
        while (used_ != 56) add(&zero, 1);
        for (int i = 7; i >= 0; --i) {
            const auto b = static_cast<uint8_t>(bits >> (i * 8));
            add(&b, 1);
        }
        static const char* digits = "0123456789abcdef";
        std::string s;
        for (int i = 0; i < 20; ++i) {
            const auto b = static_cast<uint8_t>(h_[i / 4] >> (24 - (i % 4) * 8));
            s += digits[b >> 4];
            s += digits[b & 15];
        }
        return s;
    }

private:
    static uint32_t rol(uint32_t v, int n) { return (v << n) | (v >> (32 - n)); }
    void block() {
        uint32_t w[80];
        for (int i = 0; i < 16; ++i) {
            w[i] = static_cast<uint32_t>(buf_[i * 4]) << 24 | static_cast<uint32_t>(buf_[i * 4 + 1]) << 16 |
                   static_cast<uint32_t>(buf_[i * 4 + 2]) << 8 | buf_[i * 4 + 3];
        }
        for (int i = 16; i < 80; ++i) w[i] = rol(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
        uint32_t a = h_[0], b = h_[1], c = h_[2], d = h_[3], e = h_[4];
        for (int i = 0; i < 80; ++i) {
            uint32_t f, k;
            if (i < 20) {
                f = (b & c) | (~b & d);
                k = 0x5a827999;
            } else if (i < 40) {
                f = b ^ c ^ d;
                k = 0x6ed9eba1;
            } else if (i < 60) {
                f = (b & c) | (b & d) | (c & d);
                k = 0x8f1bbcdc;
            } else {
                f = b ^ c ^ d;
                k = 0xca62c1d6;
            }
            const uint32_t t = rol(a, 5) + f + e + k + w[i];
            e = d;
            d = c;
            c = rol(b, 30);
            b = a;
            a = t;
        }
        h_[0] += a;
        h_[1] += b;
        h_[2] += c;
        h_[3] += d;
        h_[4] += e;
        used_ = 0;
    }
    uint32_t h_[5] = {0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0};
    uint8_t buf_[64] = {};
    size_t used_ = 0;
    uint64_t bytes_ = 0;
};

std::string sha1_hex(const std::string& data) {
    Sha1 s;
    s.add(reinterpret_cast<const uint8_t*>(data.data()), data.size());
    return s.hex();
}

bool read_whole(const fs::path& p, std::string& out) {
    std::error_code ec;
    const uint64_t size = fs::file_size(p, ec);
    if (ec || size > kMaxFile) return false;
    std::ifstream f(p, std::ios::binary);
    out.resize(size);
    return static_cast<bool>(f.read(out.data(), static_cast<std::streamsize>(size)));
}

bool write_whole(const fs::path& p, const std::string& data) {
    const int fd = ::open(p.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return false;
    size_t at = 0;
    while (at < data.size()) {
        const ssize_t n = ::write(fd, data.data() + at, data.size() - at);
        if (n <= 0) {
            ::close(fd);
            return false;
        }
        at += static_cast<size_t>(n);
    }
    const bool ok = ::fsync(fd) == 0;
    return ::close(fd) == 0 && ok;
}

// --- the game's Steam Cloud rules, as the launcher wrote them (text KeyValues: quoted keys and values, \\ \" \n \t) ---

struct Kv {
    std::string name, text;
    std::vector<Kv> kids;
    const Kv* get(const char* k) const {
        for (const Kv& c : kids) {
            if (same(c.name, k)) return &c;
        }
        return nullptr;
    }
    std::string str(const char* k) const {
        const Kv* v = get(k);
        return v ? v->text : std::string();
    }
};

class VdfText {
public:
    explicit VdfText(const std::string& s) : s_(s) {}
    bool parse(Kv& root) { return section(root, 0); }

private:
    enum Kind { kString, kOpen, kClose, kEnd, kBad };
    Kind token(std::string& out) {
        for (;;) {
            while (i_ < s_.size() && std::strchr(" \t\r\n", s_[i_])) ++i_;
            if (i_ + 1 < s_.size() && s_[i_] == '/' && s_[i_ + 1] == '/') {
                while (i_ < s_.size() && s_[i_] != '\n') ++i_;
                continue;
            }
            break;
        }
        if (i_ >= s_.size()) return kEnd;
        const char c = s_[i_];
        if (c == '{' || c == '}') {
            ++i_;
            return c == '{' ? kOpen : kClose;
        }
        out.clear();
        if (c != '"') {
            while (i_ < s_.size() && !std::strchr(" \t\r\n{}\"", s_[i_])) out += s_[i_++];
            return kString;
        }
        for (++i_; i_ < s_.size(); ++i_) {
            char ch = s_[i_];
            if (ch == '"') {
                ++i_;
                return kString;
            }
            if (ch == '\\' && i_ + 1 < s_.size()) {
                const char e = s_[++i_];
                if (e == 'n') ch = '\n';
                else if (e == 't') ch = '\t';
                else if (e == '\\' || e == '"') ch = e;
                else out += '\\', ch = e;
            }
            out += ch;
        }
        return kBad;
    }
    // The keys of a section up to its '}' (depth > 0) or the end of the text (depth 0).
    bool section(Kv& into, int depth) {
        for (;;) {
            Kv kv;
            const Kind k = token(kv.name);
            if (k == kEnd) return depth == 0;
            if (k == kClose) return depth > 0;
            if (k != kString) return false;
            const Kind v = token(kv.text);
            if (v == kOpen) {
                kv.text.clear();
                if (depth >= 32 || !section(kv, depth + 1)) return false;
            } else if (v != kString) {
                return false;
            }
            into.kids.push_back(std::move(kv));
        }
    }
    const std::string& s_;
    size_t i_ = 0;
};

// A rule's folder: its files are named "%<root>%<from>/<file>" in the cloud and are at `mac` in the Mac home.
struct Mapping {
    std::string prefix, mac, pattern;
    bool recursive;
    uint32_t platforms;
};

bool safe_rel(const std::string& rel) {
    if (rel.empty() || rel[0] == '/') return false;
    for (const auto& part : fs::path(rel)) {
        if (part == ".." || part == ".") return false;
    }
    return true;
}

// Where a Mac root of a rootoverride is in the Mac home; nullptr for roots not in the home (gameinstall).
const char* mac_root(const std::string& root) {
    if (same(root, "MacHome")) return "";
    if (same(root, "MacAppSupport")) return "Library/Application Support";
    if (same(root, "MacDocuments")) return "Documents";
    return nullptr;
}

std::string replace_all(std::string s, const std::string& from, const std::string& to) {
    for (size_t i = 0; !from.empty() && i + from.size() <= s.size();) {
        if (strncasecmp(s.c_str() + i, from.c_str(), from.size()) != 0) {
            ++i;
            continue;
        }
        s.replace(i, from.size(), to);
        i += to.size();
    }
    return s;
}

std::string slashes(std::string s) {
    std::replace(s.begin(), s.end(), '\\', '/');
    return s;
}

bool below_root(const std::string& s, std::string& out) {
    out.clear();
    for (const auto& part : fs::path(slashes(s))) {
        const std::string p = part.string();
        if (p.empty() || p == "/" || p == ".") continue;
        if (!out.empty()) out += '/';
        out += p;
    }
    return out.empty() || safe_rel(out);
}

bool exists_folded(const fs::path& home, const std::string& rel);

// A Unity game's saves without a rule for macOS (Saleblazers, 0.4.77: its developer gave the cloud only the Windows
// folder, so Steam's Mac client would not bring them down either): Unity keeps them on Windows in
// %LocalLow%/<company>/<product>/... and on macOS in Application Support/<bundle id>/... (or <company>/<product> in older
// Unity versions); the folder the game already has in the home decides, the bundle id's when it has neither.
bool unity_fallback(const std::string& root, const std::string& from, const fs::path& home, const std::string& bundle_id,
                    std::string& mac) {
    if (!same(root, "WinAppDataLocalLow")) return false;
    std::vector<std::string> parts;
    for (const auto& p : fs::path(from)) parts.push_back(p.string());
    if (parts.size() < 2) return false;
    std::string rest;
    for (size_t i = 2; i < parts.size(); ++i) rest += "/" + parts[i];
    const std::string by_company = "Library/Application Support/" + parts[0] + "/" + parts[1];
    const std::string by_id = bundle_id.empty() ? std::string() : "Library/Application Support/" + bundle_id;
    if (!by_id.empty() && exists_folded(home, by_id)) mac = by_id + rest;
    else if (exists_folded(home, by_company)) mac = by_company + rest;
    else if (!by_id.empty()) mac = by_id + rest;
    else return false;
    return true;
}

// The rules for macOS (savefiles with a MacOS rootoverride into the home), as Steam's Mac client reads them; the same
// reading as the Linux build's cloud_rules (linux/host/host_cloud.cpp). A Unity game's Windows saves without one go
// where its Mac build keeps them (unity_fallback).
std::vector<Mapping> mac_mappings(const Kv& ufs, uint32_t account, const fs::path& home, const std::string& bundle_id) {
    std::vector<Mapping> out;
    const Kv* files = ufs.get("savefiles");
    const Kv* overs = ufs.get("rootoverrides");
    // The rules as they came, for the log: what the game's developer gave the cloud.
    if (files) {
        for (const Kv& r : files->kids) {
            std::string platforms;
            if (const Kv* only = r.get("platforms")) {
                for (const Kv& k : only->kids) platforms += (platforms.empty() ? "" : ",") + k.text;
            }
            MLR_LOGI(kTag, "Steam Cloud: the game's rule %s: root %s, path '%s', pattern '%s'%s%s%s", r.name.c_str(),
                     r.str("root").c_str(), r.str("path").c_str(), r.str("pattern").c_str(),
                     r.str("recursive") == "1" ? ", with subfolders" : "", platforms.empty() ? "" : ", only ",
                     platforms.c_str());
        }
    }
    if (overs) {
        for (const Kv& o : overs->kids) {
            MLR_LOGI(kTag, "Steam Cloud: the game's root override %s: %s on %s (%s) -> %s, add '%s'%s", o.name.c_str(),
                     o.str("root").c_str(), o.str("os").c_str(), o.str("oscompare").c_str(),
                     o.str("useinstead").c_str(), o.str("addpath").c_str(),
                     o.get("pathtransforms") ? ", with path transforms" : "");
        }
    }
    if (!files) return out;
    static const Kv no_overrides;
    if (!overs) overs = &no_overrides;
    const std::string acc = std::to_string(account);
    const std::string steam64 = std::to_string(76561197960265728ull + account);
    auto tokens = [&](std::string s) {
        return replace_all(replace_all(std::move(s), "{64BitSteamID}", steam64), "{Steam3AccountID}", acc);
    };
    for (const Kv& rule : files->kids) {
        const std::string root = rule.str("root");
        if (root.empty() || root.find_first_of("/\\.%") != std::string::npos) continue;
        uint32_t platforms = kAllPlatforms;  // every system
        if (const Kv* only = rule.get("platforms"); only && !only->kids.empty()) {
            uint32_t mask = 0;
            for (const Kv& k : only->kids) {
                if (same(k.text, "all")) mask = kAllPlatforms;
                else if (same(k.text, "Windows")) mask |= 1;
                else if (same(k.text, "MacOS")) mask |= 2;
                else if (same(k.text, "Linux")) mask |= 4;
            }
            if (!(mask & kMacOS)) continue;
            platforms = mask ? mask : kAllPlatforms;
        }
        const Kv* over = nullptr;
        for (const Kv& o : overs->kids) {
            if (same(o.str("os"), "MacOS") && o.str("oscompare") != "!=" && same(o.str("root"), root.c_str())) over = &o;
        }
        // A rule for a Mac folder itself (root MacAppSupport and the like: the Mac build's own saves) goes there as is.
        if (const char* own = mac_root(root)) {
            std::string from;
            if (!below_root(tokens(rule.str("path")), from)) continue;
            std::string pattern = rule.str("pattern");
            if (pattern.empty() || pattern == "*.*") pattern = "*";
            const std::string mac = (fs::path(own) / from).lexically_normal().generic_string();
            out.push_back({"%" + root + "%" + (from.empty() ? "" : from + "/"), mac == "." ? std::string() : mac,
                           pattern, rule.str("recursive") == "1", platforms});
            MLR_LOGI(kTag, "Steam Cloud rule: %s%s -> ~/%s%s", out.back().prefix.c_str(), pattern.c_str(),
                     out.back().mac.c_str(), out.back().recursive ? " (with subfolders)" : "");
            continue;
        }
        const char* to_root = over ? mac_root(over->str("useinstead")) : nullptr;
        if (!to_root) {
            std::string from, mac;
            if (over || !below_root(tokens(rule.str("path")), from) ||
                !unity_fallback(root, from, home, bundle_id, mac)) {
                continue;
            }
            std::string pattern = rule.str("pattern");
            if (pattern.empty() || pattern == "*.*") pattern = "*";
            out.push_back({"%" + root + "%" + (from.empty() ? "" : from + "/"), mac, pattern, rule.str("recursive") == "1",
                           platforms});
            MLR_LOGI(kTag, "Steam Cloud rule: %s%s -> ~/%s%s (no rule for macOS: where the game's Unity keeps them there)",
                     out.back().prefix.c_str(), pattern.c_str(), mac.c_str(),
                     out.back().recursive ? " (with subfolders)" : "");
            continue;
        }
        std::string mac_path = slashes(rule.str("path"));
        bool unknown = false;
        if (const Kv* tr = over->get("pathtransforms")) {
            for (const Kv& t : tr->kids) {
                const std::string find = slashes(t.str("find")), replace = slashes(t.str("replace"));
                std::string below;
                if (!find.empty()) {
                    mac_path = replace_all(mac_path, find, replace);
                } else if (below_root(mac_path, below) && below.empty()) {
                    mac_path = replace;
                } else if (!replace.empty()) {
                    unknown = true;
                }
            }
        }
        std::string from, to, add;
        if (unknown || !below_root(tokens(rule.str("path")), from) || !below_root(tokens(mac_path), to) ||
            !below_root(tokens(over->str("addpath")), add)) {
            continue;
        }
        std::string pattern = rule.str("pattern");
        if (pattern.empty() || pattern == "*.*") pattern = "*";
        const std::string mac = (fs::path(to_root) / add / to).lexically_normal().generic_string();
        out.push_back({"%" + root + "%" + (from.empty() ? "" : from + "/"), mac == "." ? std::string() : mac, pattern,
                       rule.str("recursive") == "1", platforms});
        MLR_LOGI(kTag, "Steam Cloud rule: %s%s -> ~/%s%s", out.back().prefix.c_str(), pattern.c_str(),
                 out.back().mac.c_str(), out.back().recursive ? " (with subfolders)" : "");
    }
    return out;
}

bool matches(const Mapping& m, const std::string& tail) {
    if (!m.recursive && tail.find('/') != std::string::npos) return false;
    const std::string name = tail.substr(tail.rfind('/') + 1);
    return fnmatch(m.pattern.c_str(), name.c_str(), FNM_CASEFOLD | FNM_NOESCAPE) == 0;
}

fs::path resolve(const fs::path& home, const std::string& rel);

bool exists_folded(const fs::path& home, const std::string& rel) {
    std::error_code ec;
    return fs::is_directory(resolve(home, rel), ec);
}

// The path of `rel` in `home`, each part spelled as a file or folder already there spells it, case aside.
fs::path resolve(const fs::path& home, const std::string& rel) {
    fs::path at = home;
    for (const auto& part : fs::path(rel)) {
        const std::string want = part.string();
        if (want.empty()) continue;
        std::error_code ec;
        if (fs::exists(at / want, ec)) {
            at /= want;
            continue;
        }
        std::string found = want;
        for (auto it = fs::directory_iterator(at, ec); !ec && it != fs::directory_iterator(); it.increment(ec)) {
            if (same(it->path().filename().string(), want.c_str())) {
                found = it->path().filename().string();
                break;
            }
        }
        at /= found;
    }
    return at;
}

// --- protocol buffers, as far as the Cloud service's messages need them ----------------------------------------------

void pb_varint(std::string& b, uint64_t v) {
    do {
        b += static_cast<char>((v & 0x7f) | (v > 0x7f ? 0x80 : 0));
        v >>= 7;
    } while (v);
}
void pb_num(std::string& b, int field, uint64_t v) {
    pb_varint(b, static_cast<uint64_t>(field) << 3);
    pb_varint(b, v);
}
void pb_str(std::string& b, int field, const std::string& s) {
    pb_varint(b, (static_cast<uint64_t>(field) << 3) | 2);
    pb_varint(b, s.size());
    b += s;
}
struct Fields {
    std::map<int, std::vector<uint64_t>> nums;
    std::map<int, std::vector<std::string>> strs;
    uint64_t num(int f, uint64_t def = 0) const {
        const auto it = nums.find(f);
        return it == nums.end() || it->second.empty() ? def : it->second.front();
    }
    std::string str(int f) const {
        const auto it = strs.find(f);
        return it == strs.end() || it->second.empty() ? std::string() : it->second.front();
    }
    std::vector<std::string> all(int f) const {
        const auto it = strs.find(f);
        return it == strs.end() ? std::vector<std::string>() : it->second;
    }
    bool has(int f) const { return nums.count(f) || strs.count(f); }
};
bool pb_decode(const std::string& in, Fields& out) {
    size_t i = 0;
    auto varint = [&](uint64_t& v) {
        v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (i >= in.size()) return false;
            const auto c = static_cast<uint8_t>(in[i++]);
            v |= static_cast<uint64_t>(c & 0x7f) << shift;
            if (!(c & 0x80)) return true;
        }
        return false;
    };
    while (i < in.size()) {
        uint64_t key = 0, v = 0;
        if (!varint(key)) return false;
        const int field = static_cast<int>(key >> 3);
        switch (key & 7) {
        case 0:
            if (!varint(v)) return false;
            out.nums[field].push_back(v);
            break;
        case 1:
        case 5: {
            const size_t n = (key & 7) == 1 ? 8 : 4;
            if (in.size() - i < n) return false;
            std::memcpy(&v, in.data() + i, n);
            i += n;
            out.nums[field].push_back(v);
            break;
        }
        case 2:
            if (!varint(v) || in.size() - i < v) return false;
            out.strs[field].push_back(in.substr(i, static_cast<size_t>(v)));
            i += static_cast<size_t>(v);
            break;
        default:
            return false;
        }
    }
    return true;
}

uint32_t platform_mask(const std::vector<std::string>& names) {
    uint32_t mask = 0;
    for (const std::string& n : names) {
        if (same(n, "windows")) mask |= 1;
        else if (same(n, "macos")) mask |= 2;
        else if (same(n, "linux")) mask |= 4;
        else mask = kAllPlatforms;
    }
    return mask ? mask : kAllPlatforms;
}

// --- the signed-in Steam client, on a pipe of its own ----------------------------------------------------------------
// ISteamClient017: 0 CreateSteamPipe, 1 BReleaseSteamPipe, 2 ConnectToGlobalUser, 4 ReleaseUser, 5 GetISteamUser,
// 12 GetISteamGenericInterface. ISteamUser021: 1 BLoggedOn, 2 GetSteamID. ISteamRemoteStorage016: 21
// IsCloudEnabledForAccount, 22 IsCloudEnabledForApp. ISteamUnifiedMessages001: 0 SendMethod, 1 GetMethodResponseInfo,
// 2 GetMethodResponseData, 3 ReleaseMethod. ISteamHTTP003: 0 CreateHTTPRequest, 2 SetHTTPRequestNetworkActivityTimeout,
// 5 SendHTTPRequest, 11 GetHTTPResponseBodySize, 12 GetHTTPResponseBodyData, 14 ReleaseHTTPRequest.

class Client {
public:
    ~Client() {
        if (!client_) return;
        if (user_) fn<void, int32_t, int32_t>(client_, 4)(client_, pipe_, user_);
        if (pipe_) fn<bool, int32_t>(client_, 1)(client_, pipe_);
    }

    bool connect() {
        if (!steam_bridge_client(c_)) {
            MLR_LOGW(kTag, "Steam Cloud: Valve's client is not loaded: saves not downloaded");
            return false;
        }
        int rc = 0;
        client_ = c_.create_interface("SteamClient017", &rc);
        steam_bridge_restore_signals("Steam Cloud");
        if (!client_) {
            MLR_LOGW(kTag, "Steam Cloud: no SteamClient017 from Valve's client: saves not downloaded");
            return false;
        }
        pipe_ = fn<int32_t>(client_, 0)(client_);
        user_ = pipe_ ? fn<int32_t, int32_t>(client_, 2)(client_, pipe_) : 0;
        void* su = user_ ? fn<void*, int32_t, int32_t, const char*>(client_, 5)(client_, user_, pipe_, "SteamUser021")
                         : nullptr;
        if (!su) {
            MLR_LOGW(kTag, "Steam Cloud: the client has no signed-in user (pipe %d, user %d): saves not downloaded",
                     pipe_, user_);
            return false;
        }
        const auto until = Clock::now() + std::chrono::seconds(20);
        while (!fn<bool>(su, 1)(su)) {
            if (!wait(until)) {
                MLR_LOGW(kTag, "Steam Cloud: Steam is offline (20 s): saves not downloaded");
                return false;
            }
        }
        steam_id_ = fn<uint64_t>(su, 2)(su);
        void* rs = generic("STEAMREMOTESTORAGE_INTERFACE_VERSION016");
        um_ = generic("STEAMUNIFIEDMESSAGES_INTERFACE_VERSION001");
        http_ = generic("STEAMHTTP_INTERFACE_VERSION003");
        if (!rs || !um_ || !http_ || (steam_id_ >> 52) != 0x011) {
            MLR_LOGW(kTag, "Steam Cloud: the client lacks what a download needs (storage %p, messages %p, HTTP %p, "
                     "account kind %llx): saves not downloaded", rs, um_, http_,
                     static_cast<unsigned long long>(steam_id_ >> 52));
            return false;
        }
        if (!fn<bool>(rs, 21)(rs) || !fn<bool>(rs, 22)(rs)) {
            MLR_LOGI(kTag, "Steam Cloud is off for this account or game: saves not downloaded");
            return false;
        }
        rs_ = rs;
        return true;
    }
    // What the game's cloud has free; false when unknown.
    bool available(uint64_t& free) {
        uint64_t total = 0;
        return rs_ && fn<bool, uint64_t*, uint64_t*>(rs_, 20)(rs_, &total, &free) && total > 0 && free <= total;
    }
    uint32_t account() const { return static_cast<uint32_t>(steam_id_); }
    uint64_t steam_id() const { return steam_id_; }

    // A Cloud service method: its EResult (1: OK, the answer in `out`; 0: no answer in time).
    int call(const char* method, const std::string& body, Fields& out, Clock::time_point until) {
        const uint64_t h = fn<uint64_t, const char*, const void*, uint32_t, uint64_t>(um_, 0)(
            um_, method, body.data(), static_cast<uint32_t>(body.size()), ++context_);
        if (!h) return 0;
        uint32_t size = 0;
        int32_t result = 0;
        while (!fn<bool, uint64_t, uint32_t*, int32_t*>(um_, 1)(um_, h, &size, &result)) {
            if (!wait(until)) {
                fn<bool, uint64_t>(um_, 3)(um_, h);
                return 0;
            }
        }
        std::string data(size, '\0');
        fn<bool, uint64_t, void*, uint32_t, bool>(um_, 2)(um_, h, data.data(), size, true);
        if (result == 1 && !pb_decode(data, out)) return 0;
        return result;
    }

    // An HTTP request through Steam: true with the status and body when answered in time.
    // kGet = 1, kPut = 4 (ISteamHTTP003 EHTTPMethod).
    bool http(int method, const std::string& url, const std::vector<std::pair<std::string, std::string>>& headers,
              const std::string* body, int& status, std::string& out, Clock::time_point until) {
        const uint32_t h = fn<uint32_t, int, const char*>(http_, 0)(http_, method, url.c_str());
        if (!h) return false;
        fn<bool, uint32_t, uint32_t>(http_, 2)(http_, h, kStallSeconds);
        std::string type = "application/octet-stream";
        for (const auto& kv : headers) {
            if (strcasecmp(kv.first.c_str(), "Content-Type") == 0) type = kv.second;
            else fn<bool, uint32_t, const char*, const char*>(http_, 3)(http_, h, kv.first.c_str(), kv.second.c_str());
        }
        if (body && !fn<bool, uint32_t, const char*, const void*, uint32_t>(http_, 16)(
                        http_, h, type.c_str(), body->data(), static_cast<uint32_t>(body->size()))) {
            fn<bool, uint32_t>(http_, 14)(http_, h);
            return false;
        }
        uint64_t call = 0;
        bool answered = fn<bool, uint32_t, uint64_t*>(http_, 5)(http_, h, &call);
        // HTTPRequestCompleted_t (2101), packed to 4: request 0, context 4, success 12, status 16, body size 20.
        uint8_t done[24] = {};
        bool failed = false;
        while (answered && !c_.get_call_result(pipe_, call, done, sizeof(done), 2101, &failed)) answered = wait(until);
        if (answered && !failed && done[12]) {
            std::memcpy(&status, done + 16, 4);
            uint32_t size = 0;
            fn<bool, uint32_t, uint32_t*>(http_, 11)(http_, h, &size);
            out.assign(size, '\0');
            if (size && !fn<bool, uint32_t, void*, uint32_t>(http_, 12)(http_, h, out.data(), size)) answered = false;
        } else {
            answered = false;
        }
        fn<bool, uint32_t>(http_, 14)(http_, h);
        return answered;
    }

    // A GET through Steam's HTTP client.
    bool get(const std::string& url, int& status, std::string& out, Clock::time_point until) {
        return http(1, url, {}, nullptr, status, out, until);
    }

private:
    template <typename R, typename... A>
    static R (*fn(void* obj, int slot))(void*, A...) {
        return reinterpret_cast<R (*)(void*, A...)>((*static_cast<void***>(obj))[slot]);
    }
    void* generic(const char* version) {
        return fn<void*, int32_t, int32_t, const char*>(client_, 12)(client_, user_, pipe_, version);
    }
    // This pipe's callbacks taken (none is for this code), then a short sleep; false once `until` passed.
    bool wait(Clock::time_point until) {
        alignas(8) uint8_t msg[32];  // CallbackMsg_t
        while (c_.get_callback(pipe_, msg)) c_.free_last_callback(pipe_);
        if (Clock::now() >= until) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        return true;
    }
    SteamClientCalls c_{};
    void* client_ = nullptr;
    void *rs_ = nullptr, *um_ = nullptr, *http_ = nullptr;
    int32_t pipe_ = 0, user_ = 0;
    uint64_t steam_id_ = 0, context_ = 0;
};

struct Remote {
    std::string name, tail, sha, url;
    uint64_t size, time;
    const Mapping* map;
    uint32_t platforms;
};

std::atomic<CloudChoiceSink> g_choice_sink{nullptr};

// 0: the cloud's copies, 1: the phone's, -1: no answer. The question goes to the launcher as one line of tab-separated
// numbers: files, first download (0/1), cloud newest time, cloud bytes, phone newest time, phone bytes.
int ask_cloud_choice(const CloudChoiceInfo& i) {
    const CloudChoiceSink sink = g_choice_sink.load();
    if (!sink) return -1;
    char line[160];
    std::snprintf(line, sizeof(line), "%zu\t%d\t%llu\t%llu\t%llu\t%llu", i.files, i.first ? 1 : 0,
                  static_cast<unsigned long long>(i.cloud_time), static_cast<unsigned long long>(i.cloud_bytes),
                  static_cast<unsigned long long>(i.phone_time), static_cast<unsigned long long>(i.phone_bytes));
    return sink(line);
}

// The launcher's rules file: written by its own Steam session while the game's start signs the Steam host in. Up to
// 30 s more for it; a ".err" file next to it says why there are none.
bool read_rules(const std::string& data_dir, Kv& ufs) {
    const fs::path file = fs::path(data_dir) / "steam_cloud_rules.vdf", err = fs::path(data_dir) / "steam_cloud_rules.err";
    const auto until = Clock::now() + std::chrono::seconds(30);
    std::error_code ec;
    while (!fs::exists(file, ec) && !fs::exists(err, ec)) {
        if (Clock::now() >= until) {
            MLR_LOGW(kTag, "Steam Cloud: the launcher wrote no save rules for the game in 30 s: saves not downloaded");
            return false;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    std::string text;
    if (!fs::exists(file, ec)) {
        read_whole(err, text);
        MLR_LOGW(kTag, "Steam Cloud: the launcher could not read the game's save rules (%s): saves not downloaded",
                 text.c_str());
        return false;
    }
    Kv root;
    if (!read_whole(file, text) || !VdfText(text).parse(root)) {
        MLR_LOGW(kTag, "Steam Cloud: the save rules from the launcher could not be read: saves not downloaded");
        return false;
    }
    const Kv* u = root.get("ufs");
    if (!u) {
        MLR_LOGI(kTag, "Steam Cloud: the game has no Steam Cloud rules: saves not downloaded");
        return false;
    }
    ufs = *u;
    return true;
}

// What each file was when the phone and the cloud last had the same copy (downloaded, or found the same): its SHA-1 by
// the cloud's name, folded to lower case, for one account. File "steam_cloud.state" in the data folder: "machlator-cloud
// 1", "owner <steam id>", then "<sha1> <name>" lines.
struct State {
    uint64_t owner = 0;
    std::map<std::string, std::string> base;
};

std::string fold(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

State load_state(const fs::path& file, uint64_t owner) {
    State st;
    st.owner = owner;
    std::ifstream f(file);
    std::string line;
    if (!std::getline(f, line) || line != "machlator-cloud 1" || !std::getline(f, line) ||
        line != "owner " + std::to_string(owner)) {
        return st;  // none yet, or another account's: no base
    }
    while (std::getline(f, line)) {
        if (line.size() > 41 && line[40] == ' ') st.base[line.substr(41)] = line.substr(0, 40);
    }
    return st;
}

void save_state(const fs::path& file, const State& st) {
    std::string s = "machlator-cloud 1\nowner " + std::to_string(st.owner) + "\n";
    for (const auto& [name, sha] : st.base) s += sha + " " + name + "\n";
    const fs::path part = file.string() + ".part";
    std::error_code ec;
    if (write_whole(part, s)) fs::rename(part, file, ec);
    if (ec) MLR_LOGW(kTag, "Steam Cloud: %s could not be written", file.c_str());
}

// The local copy kept before the cloud's replaces it, as <backup>/<its path in the home>.
bool back_up(const fs::path& file, const fs::path& home, const fs::path& backup) {
    const fs::path to = backup / file.lexically_relative(home);
    std::error_code ec;
    fs::create_directories(to.parent_path(), ec);
    if (!ec) fs::copy_file(file, to, fs::copy_options::overwrite_existing, ec);
    return !ec;
}

std::string stamp() {
    const time_t t = ::time(nullptr);
    struct tm tm {};
    ::localtime_r(&t, &tm);
    char buf[32];
    std::strftime(buf, sizeof(buf), "%Y%m%d-%H%M%S", &tm);
    return buf;
}

void download(const std::string& data_dir) {
    const auto t0 = Clock::now();
    const char* app_env = std::getenv("SteamAppId");
    const char* home_env = std::getenv("HOME");
    const uint32_t appid = app_env ? static_cast<uint32_t>(std::strtoul(app_env, nullptr, 10)) : 0;
    if (!appid || !home_env || !*home_env) {
        MLR_LOGW(kTag, "Steam Cloud: no app id or home: saves not downloaded");
        return;
    }
    const fs::path home = home_env;
    Kv ufs;
    if (!read_rules(data_dir, ufs)) return;
    Client steam;
    if (!steam.connect()) return;
    const std::vector<Mapping> maps = mac_mappings(ufs, steam.account(), home, app_bundle_id());
    if (maps.empty()) {
        MLR_LOGI(kTag, "Steam Cloud: the game's rules place no file in the Mac home: saves not downloaded");
        return;
    }

    // The cloud's files of the game, page by page.
    std::vector<Remote> files;
    size_t unmapped = 0, other_system = 0;
    uint64_t total = 0, seen = 0;
    for (;;) {
        std::string body;
        pb_num(body, 1, appid);
        pb_num(body, 2, 1);    // extended details
        pb_num(body, 3, 500);  // count
        pb_num(body, 4, seen);
        Fields out;
        const int r = steam.call("Cloud.EnumerateUserFiles#1", body, out, Clock::now() + std::chrono::seconds(60));
        if (r != 1) {
            MLR_LOGW(kTag, "Steam Cloud: the game's files could not be listed (EResult %d): saves not downloaded", r);
            return;
        }
        total = out.num(2);
        const std::vector<std::string> page = out.all(1);
        for (const std::string& raw : page) {
            Fields f;
            if (!pb_decode(raw, f)) {
                MLR_LOGW(kTag, "Steam Cloud: a listing of the game's files could not be read: saves not downloaded");
                return;
            }
            // CCloud_UserFile: 3 filename, 4 timestamp, 5 size, 6 url, 9 platforms, 10 sha1.
            Remote c{f.str(3), "", f.str(10), f.str(6), f.num(5), f.num(4), nullptr, platform_mask(f.all(9))};
            std::transform(c.sha.begin(), c.sha.end(), c.sha.begin(), [](char ch) {
                return static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
            });
            if (!(platform_mask(f.all(9)) & kMacOS)) {
                ++other_system;
                continue;
            }
            for (const Mapping& m : maps) {
                if (c.name.size() <= m.prefix.size() || strncasecmp(c.name.c_str(), m.prefix.c_str(), m.prefix.size()) != 0) {
                    continue;
                }
                const std::string tail = c.name.substr(m.prefix.size());
                if (!matches(m, tail)) continue;
                c.map = &m;
                c.tail = tail;
                break;
            }
            const bool safe = c.map && safe_rel(c.tail) && c.tail.back() != '/' && c.sha.size() == 40 &&
                              c.size <= kMaxFile &&
                              std::none_of(c.tail.begin(), c.tail.end(),
                                           [](char ch) { return static_cast<unsigned char>(ch) < 0x20; });
            if (!safe) {
                if (unmapped++ < 5) MLR_LOGI(kTag, "Steam Cloud: %s: no rule places it in the Mac home, left out", c.name.c_str());
                continue;
            }
            files.push_back(std::move(c));
        }
        seen += page.size();
        if (page.empty() || seen >= total) break;
    }
    MLR_LOGI(kTag, "Steam Cloud: %llu file(s) in the game's cloud, %zu for the Mac home, %zu without a rule for it, "
             "%zu for other systems only", static_cast<unsigned long long>(total), files.size(), unmapped, other_system);

    const fs::path backup = fs::path(data_dir) / "steam-cloud-backup" / stamp();
    const fs::path state_file = fs::path(data_dir) / "steam_cloud.state";
    State state = load_state(state_file, steam.steam_id());
    size_t got = 0, same_here = 0, kept_here = 0, failed = 0, backed_up = 0;
    uint64_t bytes = 0;

    // 1. What each file needs. Which side changed since both last had the same copy (the base): the cloud only -> the
    // cloud's is taken; the phone only -> its copy stays; both, or no base yet while the phone has its own copy (the
    // first download over the game's own saves) -> contested: the player chooses for all of them at once.
    enum class Need { kTake, kKeep, kContested };
    struct Plan {
        const Remote* c;
        fs::path to;
        std::string key;
        bool here;
        Need need;
        uint64_t phone_time, phone_size;
    };
    std::vector<Plan> plans;
    size_t contested = 0;
    bool any_base = false;
    CloudChoiceInfo info{};
    for (const Remote& c : files) {
        Plan p{&c, resolve(home, (c.map->mac.empty() ? "" : c.map->mac + "/") + c.tail), fold(c.name), false, Need::kTake,
               0, 0};
        std::error_code ec;
        p.here = fs::is_regular_file(p.to, ec);
        if (p.here) {
            std::string local;
            if (!read_whole(p.to, local)) {
                ++failed;
                MLR_LOGW(kTag, "Steam Cloud: %s could not be read: left as it is", p.to.c_str());
                continue;
            }
            const std::string local_sha = sha1_hex(local);
            if (local_sha == c.sha) {
                ++same_here;
                state.base[p.key] = c.sha;
                continue;
            }
            const auto b = state.base.find(p.key);
            any_base = any_base || b != state.base.end();
            const bool phone_changed = b == state.base.end() || b->second != local_sha;
            const bool cloud_changed = b == state.base.end() || b->second != c.sha;
            struct stat st {};
            if (::stat(p.to.c_str(), &st) == 0) p.phone_time = static_cast<uint64_t>(st.st_mtime);
            p.phone_size = local.size();
            if (phone_changed && cloud_changed) {
                p.need = Need::kContested;
                ++contested;
                info.cloud_time = std::max(info.cloud_time, c.time);
                info.cloud_bytes += c.size;
                info.phone_time = std::max(info.phone_time, p.phone_time);
                info.phone_bytes += p.phone_size;
            } else if (phone_changed) {
                p.need = Need::kKeep;
            }
        }
        plans.push_back(std::move(p));
    }

    // 2. The player's choice for the contested files, asked once on the game's start screen. Without an answer (no
    // screen to ask, the game closed) the phone's copies stay: nothing is replaced unasked.
    bool take_cloud = false, kept_by_player = false;
    if (contested) {
        info.files = contested;
        info.first = !any_base;
        const int answer = ask_cloud_choice(info);
        take_cloud = answer == 0;
        kept_by_player = answer == 1;
        MLR_LOGI(kTag, "Steam Cloud: %zu file(s) differ here and in the cloud%s (cloud newest %llu, %llu bytes; phone "
                 "newest %llu, %llu bytes): %s", contested, info.first ? " at the first download" : "",
                 static_cast<unsigned long long>(info.cloud_time), static_cast<unsigned long long>(info.cloud_bytes),
                 static_cast<unsigned long long>(info.phone_time), static_cast<unsigned long long>(info.phone_bytes),
                 answer == 0   ? "the player took the cloud's"
                 : answer == 1 ? "the player kept the phone's"
                               : "no answer, the phone's kept");
    }

    // 3. The downloads.
    for (const Plan& p : plans) {
        const Remote& c = *p.c;
        const fs::path& to = p.to;
        const std::string& key = p.key;
        const bool here = p.here;
        std::error_code ec;
        if (p.need == Need::kKeep || (p.need == Need::kContested && !take_cloud)) {
            ++kept_here;
            // The player saw the cloud's copy and kept this one: it is not asked again until the cloud's changes.
            if (p.need == Need::kContested && kept_by_player) state.base[key] = c.sha;
            MLR_LOGI(kTag, "Steam Cloud: %s: the phone's copy kept (%s)", c.tail.c_str(),
                     p.need == Need::kKeep ? "changed on the phone only" : "the player's choice");
            continue;
        }
        std::string body;
        int status = 0;
        const auto until = Clock::now() + std::chrono::seconds(120 + static_cast<int64_t>(c.size >> 13));
        if (c.size > 0 && (!steam.get(c.url, status, body, until) || status != 200)) {
            ++failed;
            MLR_LOGW(kTag, "Steam Cloud: %s could not be downloaded (HTTP %d)", c.name.c_str(), status);
            continue;
        }
        if (body.size() != c.size || sha1_hex(body) != c.sha) {
            ++failed;
            MLR_LOGW(kTag, "Steam Cloud: %s arrived damaged (%zu of %llu bytes): not taken", c.name.c_str(),
                     body.size(), static_cast<unsigned long long>(c.size));
            continue;
        }
        if (here) {
            if (!back_up(to, home, backup)) {
                ++failed;
                MLR_LOGW(kTag, "Steam Cloud: %s could not be backed up: the phone's copy kept", to.c_str());
                continue;
            }
            ++backed_up;
        }
        fs::create_directories(to.parent_path(), ec);
        const fs::path part = to.string() + ".mlrcloud-part";
        if (!write_whole(part, body)) {
            fs::remove(part, ec);
            ++failed;
            MLR_LOGW(kTag, "Steam Cloud: %s could not be written", to.c_str());
            continue;
        }
        const struct timespec times[2] = {{static_cast<time_t>(c.time), 0}, {static_cast<time_t>(c.time), 0}};
        ::utimensat(AT_FDCWD, part.c_str(), times, 0);
        fs::rename(part, to, ec);
        if (ec) {
            fs::remove(part, ec);
            ++failed;
            MLR_LOGW(kTag, "Steam Cloud: %s could not be put in place", to.c_str());
            continue;
        }
        ++got;
        bytes += c.size;
        state.base[key] = c.sha;
        MLR_LOGI(kTag, "Steam Cloud: %s downloaded (%llu bytes)%s", c.tail.c_str(),
                 static_cast<unsigned long long>(c.size), here ? ", the phone's older copy backed up" : "");
    }
    save_state(state_file, state);
    const double s = std::chrono::duration<double>(Clock::now() - t0).count();
    MLR_LOGI(kTag, "Steam Cloud: done in %.1f s: %zu downloaded (%llu bytes), %zu already the same, %zu changed on the "
             "phone and kept, %zu failed%s%s", s, got, static_cast<unsigned long long>(bytes), same_here, kept_here,
             failed, backed_up ? "; the phone's replaced copies backed up in " : "", backed_up ? backup.c_str() : "");
}

// --- upload: the phone's changes go to the game's Steam Cloud (Auto-Cloud files, where the Mac rules place them) -------

struct Local {
    const Mapping* map;
    fs::path path;
    std::string tail, name, sha;
};

void walk_files(const fs::path& base, bool recursive, std::vector<fs::path>& out) {
    std::error_code ec;
    if (!fs::is_directory(base, ec)) return;
    if (recursive) {
        fs::recursive_directory_iterator it(base, fs::directory_options::skip_permission_denied, ec), end;
        for (; !ec && it != end; it.increment(ec)) {
            std::error_code fe;
            if (it->is_regular_file(fe)) out.push_back(it->path());
        }
    } else {
        fs::directory_iterator it(base, fs::directory_options::skip_permission_denied, ec), end;
        for (; !ec && it != end; it.increment(ec)) {
            std::error_code fe;
            if (it->is_regular_file(fe)) out.push_back(it->path());
        }
    }
}

bool list_local(const fs::path& home, const std::vector<Mapping>& maps, std::vector<Local>& out) {
    std::map<std::string, bool> seen;
    for (const Mapping& m : maps) {
        const fs::path base = m.mac.empty() ? home : home / m.mac;
        std::vector<fs::path> files;
        walk_files(base, m.recursive, files);
        for (const fs::path& file : files) {
            const std::string rel = file.lexically_relative(base).generic_string();
            if (!safe_rel(rel) || !matches(m, rel)) continue;
            std::string data;
            if (!read_whole(file, data)) continue;
            Local l{&m, file, rel, m.prefix + rel, sha1_hex(data)};
            const std::string key = fold(l.name);
            if (seen.emplace(key, true).second) out.push_back(std::move(l));
        }
    }
    return true;
}

// The game's files in its Steam Cloud, mapped by the Mac rules. False when Steam does not answer.
bool list_remote(Client& steam, uint32_t appid, const std::vector<Mapping>& maps, std::vector<Remote>& files) {
    uint64_t total = 0, seen = 0;
    for (;;) {
        std::string body;
        pb_num(body, 1, appid);
        pb_num(body, 2, 1);
        pb_num(body, 3, 500);
        pb_num(body, 4, seen);
        Fields out;
        const int r = steam.call("Cloud.EnumerateUserFiles#1", body, out, Clock::now() + std::chrono::seconds(60));
        if (r != 1) {
            MLR_LOGW(kTag, "Steam Cloud upload: the game's files could not be listed (EResult %d)", r);
            return false;
        }
        total = out.num(2);
        const std::vector<std::string> page = out.all(1);
        for (const std::string& raw : page) {
            Fields f;
            if (!pb_decode(raw, f)) {
                MLR_LOGW(kTag, "Steam Cloud upload: a listing of the game's files could not be read");
                return false;
            }
            Remote c{f.str(3), "", f.str(10), f.str(6), f.num(5), f.num(4), nullptr, platform_mask(f.all(9))};
            std::transform(c.sha.begin(), c.sha.end(), c.sha.begin(), [](char ch) {
                return static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
            });
            if (!(c.platforms & kMacOS)) continue;
            for (const Mapping& m : maps) {
                if (c.name.size() <= m.prefix.size() || strncasecmp(c.name.c_str(), m.prefix.c_str(), m.prefix.size()) != 0)
                    continue;
                const std::string tail = c.name.substr(m.prefix.size());
                if (!matches(m, tail) || !safe_rel(tail) || tail.back() == '/' || c.sha.size() != 40) continue;
                c.map = &m;
                c.tail = tail;
                break;
            }
            if (c.map) files.push_back(std::move(c));
        }
        seen += page.size();
        if (page.empty() || seen >= total) break;
    }
    return true;
}

int complete_batch(Client& steam, uint32_t appid, const std::string& data_dir, uint64_t batch, bool ok) {
    std::string body;
    pb_num(body, 1, appid);
    pb_num(body, 2, batch);
    pb_num(body, 3, ok ? 1 : 2);
    Fields done;
    const int r = steam.call("Cloud.CompleteAppUploadBatchBlocking#1", body, done,
                             Clock::now() + std::chrono::seconds(60));
    if (r == 1 || r == 9) {
        std::error_code ec;
        fs::remove(fs::path(data_dir) / "steam_cloud.batch", ec);
    }
    return r;
}

// A batch left open by a killed process blocks the game's uploads on every device: close it as failed (files already
// committed in it stay).
void close_left_batch(Client& steam, uint32_t appid, const std::string& data_dir) {
    const fs::path rec = fs::path(data_dir) / "steam_cloud.batch";
    std::string raw;
    if (!read_whole(rec, raw)) return;
    const uint64_t batch = std::strtoull(raw.c_str(), nullptr, 10);
    if (!batch) {
        std::error_code ec;
        fs::remove(rec, ec);
        return;
    }
    const int r = complete_batch(steam, appid, data_dir, batch, false);
    if (r == 1) MLR_LOGI(kTag, "Steam Cloud upload: an upload cut short here was closed");
    else if (r != 9) MLR_LOGW(kTag, "Steam Cloud upload: an upload cut short here could not be closed (EResult %d)", r);
}

void upload(const std::string& data_dir) {
    const auto t0 = Clock::now();
    const char* app_env = std::getenv("SteamAppId");
    const char* home_env = std::getenv("HOME");
    const uint32_t appid = app_env ? static_cast<uint32_t>(std::strtoul(app_env, nullptr, 10)) : 0;
    if (!appid || !home_env || !*home_env) {
        MLR_LOGW(kTag, "Steam Cloud upload: no app id or home: saves not uploaded");
        return;
    }
    const fs::path home = home_env;
    Kv ufs;
    if (!read_rules(data_dir, ufs)) return;
    Client steam;
    if (!steam.connect()) return;
    const std::vector<Mapping> maps = mac_mappings(ufs, steam.account(), home, app_bundle_id());
    if (maps.empty()) {
        MLR_LOGI(kTag, "Steam Cloud upload: the game's rules place no file in the Mac home: saves not uploaded");
        return;
    }
    close_left_batch(steam, appid, data_dir);
    std::vector<Remote> cloud;
    if (!list_remote(steam, appid, maps, cloud)) return;
    std::map<std::string, const Remote*> by_key;
    for (const Remote& c : cloud) by_key.emplace(fold(c.name), &c);

    std::vector<Local> local;
    list_local(home, maps, local);
    const fs::path state_file = fs::path(data_dir) / "steam_cloud.state";
    State state = load_state(state_file, steam.steam_id());
    struct Up {
        Local l;
        std::string key;
        uint32_t platforms;
    };
    std::vector<Up> ups;
    size_t same_here = 0, conflicts = 0, failed = 0;
    uint64_t available = 0;
    const bool quota_known = steam.available(available);
    for (Local& l : local) {
        const std::string key = fold(l.name);
        auto it = by_key.find(key);
        if (it != by_key.end() && it->second->sha == l.sha) {
            ++same_here;
            state.base[key] = l.sha;
            continue;
        }
        auto b = state.base.find(key);
        const bool has_base = b != state.base.end();
        if (it != by_key.end()) {
            const Remote& c = *it->second;
            if (has_base) {
                if (c.sha != b->second && l.sha != b->second) {
                    ++conflicts;
                    MLR_LOGW(kTag, "Steam Cloud upload: %s changed both here and in the cloud: left for the next start",
                             c.name.c_str());
                    continue;
                }
                if (c.sha != b->second && l.sha == b->second) {
                    MLR_LOGI(kTag, "Steam Cloud upload: %s changed in the cloud only: left for the next start",
                             c.name.c_str());
                    continue;
                }
            } else {
                ++conflicts;
                MLR_LOGW(kTag, "Steam Cloud upload: %s differs here and in the cloud with no shared copy yet: left for "
                         "the next start", c.name.c_str());
                continue;
            }
            const uint32_t platforms = c.platforms;
            ups.push_back({std::move(l), key, platforms});
        } else {
            if (has_base && l.sha == b->second) {
                // Deleted in the cloud, unchanged here: keep the cloud's deletion (the next start downloads it).
                MLR_LOGI(kTag, "Steam Cloud upload: %s is gone in the cloud and unchanged here: not uploaded",
                         l.name.c_str());
                continue;
            }
            const uint32_t platforms = l.map->platforms;
            ups.push_back({std::move(l), key, platforms});
        }
    }
    if (ups.empty()) {
        save_state(state_file, state);
        MLR_LOGI(kTag, "Steam Cloud upload: nothing to upload (%zu already the same, %zu conflicts)", same_here,
                 conflicts);
        return;
    }

    char host[256] = "machlator";
    ::gethostname(host, sizeof(host) - 1);
    std::map<std::string, std::vector<size_t>> groups;
    for (size_t i = 0; i < ups.size(); ++i) {
        const std::string& key = ups[i].key;
        groups[key.substr(0, key.rfind('/') + 1)].push_back(i);
    }
    size_t sent_files = 0, uploaded = 0;
    uint64_t sent_bytes = 0;
    const std::string open = (fs::path(data_dir) / "steam_cloud.batch").string();
    for (const auto& [group, idxs] : groups) {
        uint64_t bytes = 0, replaced = 0;
        for (size_t i : idxs) {
            std::string data;
            if (!read_whole(ups[i].l.path, data)) {
                MLR_LOGW(kTag, "Steam Cloud upload: %s could not be read: not uploaded", ups[i].l.path.c_str());
                ++failed;
                continue;
            }
            bytes += data.size();
            auto it = by_key.find(ups[i].key);
            if (it != by_key.end()) replaced += it->second->size;
        }
        if (quota_known && bytes > available + replaced) {
            MLR_LOGW(kTag, "Steam Cloud upload: the files of %s (%llu bytes) do not fit the game's Steam Cloud "
                     "(%llu bytes free): not uploaded", group.c_str(), static_cast<unsigned long long>(bytes),
                     static_cast<unsigned long long>(available));
            failed += idxs.size();
            continue;
        }
        std::string begin;
        pb_num(begin, 1, appid);
        pb_str(begin, 2, host);
        for (size_t i : idxs) pb_str(begin, 3, ups[i].l.name);
        Fields b;
        const int r = steam.call("Cloud.BeginAppUploadBatch#1", begin, b, Clock::now() + std::chrono::seconds(60));
        if (r != 1) {
            MLR_LOGW(kTag, "Steam Cloud upload: the upload of %s could not begin (EResult %d)", group.c_str(), r);
            failed += idxs.size();
            continue;
        }
        const uint64_t batch = b.num(1);
        const std::string id = std::to_string(batch) + "\n";
        if (!write_whole(open, id)) {
            MLR_LOGW(kTag, "Steam Cloud upload: %s could not be written: nothing uploaded", open.c_str());
            complete_batch(steam, appid, data_dir, batch, false);
            failed += idxs.size();
            continue;
        }
        bool all = true;
        for (size_t i : idxs) {
            Up& u = ups[i];
            std::string data;
            if (!read_whole(u.l.path, data)) {
                ++failed;
                all = false;
                continue;
            }
            const std::string sha = sha1_hex(data);
            if (sha != u.l.sha) {
                MLR_LOGW(kTag, "Steam Cloud upload: %s changed while uploading: not uploaded", u.l.name.c_str());
                ++failed;
                all = false;
                continue;
            }
            std::array<uint8_t, 20> raw{};
            for (size_t k = 0; k < 20; ++k) raw[k] = static_cast<uint8_t>(std::strtoul(sha.substr(k * 2, 2).c_str(), nullptr, 16));
            const std::string sha_raw(raw.begin(), raw.end());
            struct stat sb {};
            const uint64_t when = static_cast<uint64_t>(::stat(u.l.path.c_str(), &sb) == 0 ? sb.st_mtime : ::time(nullptr));
            std::string req;
            pb_num(req, 1, appid);
            pb_num(req, 2, data.size());
            pb_num(req, 3, data.size());
            pb_str(req, 4, sha_raw);
            pb_num(req, 5, when);
            pb_str(req, 6, u.l.name);
            pb_num(req, 7, u.platforms);
            pb_num(req, 10, 0);
            pb_num(req, 13, batch);
            Fields f;
            const int rr = steam.call("Cloud.ClientBeginFileUpload#1", req, f, Clock::now() + std::chrono::seconds(60));
            if (rr != 1) {
                MLR_LOGW(kTag, "Steam Cloud upload: %s could not be uploaded (EResult %d)", u.l.name.c_str(), rr);
                all = false;
                ++failed;
                continue;
            }
            bool sent = !f.num(1);  // never encrypted
            if (!sent) {
                MLR_LOGW(kTag, "Steam Cloud upload: %s: Steam asked for an encrypted upload, which this code does not "
                         "make", u.l.name.c_str());
            }
            if (sent) {
                for (const std::string& raw_block : f.all(2)) {
                    Fields blk;
                    if (!pb_decode(raw_block, blk)) {
                        sent = false;
                        break;
                    }
                    std::vector<std::pair<std::string, std::string>> headers;
                    for (const std::string& hr : blk.all(5)) {
                        Fields hf;
                        if (pb_decode(hr, hf)) headers.emplace_back(hf.str(1), hf.str(2));
                    }
                    const uint64_t off = blk.num(6), len = blk.num(7, data.size());
                    if (!blk.has(8) && (off > data.size() || len > data.size() - off)) {
                        sent = false;
                        break;
                    }
                    const std::string payload = blk.has(8) ? blk.str(8) : data.substr(static_cast<size_t>(off),
                                                                                           static_cast<size_t>(len));
                    const std::string url = (blk.num(3, 1) ? "https://" : "http://") + blk.str(1) + blk.str(2);
                    int status = 0;
                    std::string reply;
                    const auto until = Clock::now() +
                                       std::chrono::seconds(600 + static_cast<int64_t>(payload.size() >> 13));
                    sent = steam.http(static_cast<int>(blk.num(4, 4)), url, headers, &payload, status, reply, until) &&
                           status >= 200 && status < 300;
                    if (!sent) {
                        MLR_LOGW(kTag, "Steam Cloud upload: %s could not be uploaded (HTTP %d)", u.l.name.c_str(), status);
                        break;
                    }
                }
            }
            std::string commit;
            pb_num(commit, 1, sent ? 1 : 0);
            pb_num(commit, 2, appid);
            pb_str(commit, 3, sha_raw);
            pb_str(commit, 4, u.l.name);
            Fields c;
            const int cr = steam.call("Cloud.ClientCommitFileUpload#1", commit, c, Clock::now() + std::chrono::seconds(60));
            if (sent && cr == 1 && c.num(1)) {
                state.base[u.key] = sha;
                ++uploaded;
                ++sent_files;
                sent_bytes += data.size();
                MLR_LOGI(kTag, "Steam Cloud upload: %s uploaded (%llu bytes)", u.l.name.c_str(),
                         static_cast<unsigned long long>(data.size()));
            } else {
                MLR_LOGW(kTag, "Steam Cloud upload: %s was not committed (EResult %d)", u.l.name.c_str(), cr);
                all = false;
                ++failed;
            }
        }
        const int c = complete_batch(steam, appid, data_dir, batch, all);
        if (c != 1 && c != 9) {
            MLR_LOGW(kTag, "Steam Cloud upload: the batch of %s could not be closed (EResult %d)", group.c_str(), c);
        }
    }
    save_state(state_file, state);
    const double secs = std::chrono::duration<double>(Clock::now() - t0).count();
    MLR_LOGI(kTag, "Steam Cloud upload: done in %.1f s: %zu uploaded (%llu bytes), %zu already the same, %zu conflicts, "
             "%zu failed", secs, uploaded, static_cast<unsigned long long>(sent_bytes), same_here, conflicts, failed);
}

}  // namespace

void set_cloud_choice_sink(CloudChoiceSink sink) { g_choice_sink.store(sink); }

void steam_cloud_before_start(const std::string& data_dir) {
    const char* mode = std::getenv("MACHLATOR_CLOUD_SAVES");
    if (!mode || !*mode) return;
    if (std::strcmp(mode, "off") == 0) {
        MLR_LOGI(kTag, "Steam Cloud: the sync of the game's saves is switched off (MACHLATOR_CLOUD_SAVES=off)");
        return;
    }
    if (std::strcmp(mode, "download") != 0 && std::strcmp(mode, "sync") != 0) {
        MLR_LOGW(kTag, "MACHLATOR_CLOUD_SAVES=%s is not known here (download, sync, off): not used", mode);
        return;
    }
    if (!steam_bridge_enabled()) {
        MLR_LOGI(kTag, "Steam Cloud: the game starts without Steam: saves not synced");
        return;
    }
    download(data_dir);
    upload(data_dir);
}

void steam_cloud_after_game(const std::string& data_dir) {
    static std::atomic<bool> ran{false};
    if (ran.exchange(true)) return;
    if (data_dir.empty()) return;
    const char* mode = std::getenv("MACHLATOR_CLOUD_SAVES");
    if (!mode || !*mode || std::strcmp(mode, "off") == 0) return;
    if (std::strcmp(mode, "download") != 0 && std::strcmp(mode, "sync") != 0) return;
    if (!steam_bridge_enabled()) return;
    upload(data_dir);
}

}  // namespace machlator::frameworks

#endif  // __ANDROID__
