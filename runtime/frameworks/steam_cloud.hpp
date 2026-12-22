#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace machlator::frameworks {

// Steam Cloud saves on Android, two-way (MACHLATOR_CLOUD_SAVES=download or sync, set by the launcher for every start
// with Steam; "off" among the debug variables turns it off): before the game starts, its Auto-Cloud files are synced
// with the cloud in the folders its Steam Cloud rules give them on macOS in the game's home. The rules come from the
// launcher (<data_dir>/steam_cloud_rules.vdf, appinfo "ufs" read through its own Steam session), the files from
// Valve's client the game uses (Cloud.EnumerateUserFiles, the upload batch calls and ISteamHTTP). A file that differs
// is downloaded when only the cloud changed (the phone's copy is kept first in <data_dir>/steam-cloud-backup/<time>/);
// a file changed on the phone only is uploaded. Nothing is deleted. After the game ends (or calls exit), its changed
// and new saves are uploaded before the process ends. Does nothing outside Steam mode, and nothing on other systems
// (the Linux build syncs both ways in its host).
void steam_cloud_before_start(const std::string& data_dir);
// The game ended (main returned or exit()): upload its changed and new saves, once. Safe to call more than once.
void steam_cloud_after_game(const std::string& data_dir);

// Files that changed both here and in the cloud since they last were the same (or differ at the first download): the
// player chooses on the game's start screen. The sink (the launcher, through JNI) gets one line of tab-separated
// numbers (files, first download 0/1, the cloud's newest time and bytes, the phone's newest time and bytes) and
// returns 0 for the cloud's copies, 1 for the phone's, -1 without an answer (then the phone's stay).
struct CloudChoiceInfo {
    size_t files = 0;
    bool first = false;
    uint64_t cloud_time = 0, cloud_bytes = 0, phone_time = 0, phone_bytes = 0;
};
using CloudChoiceSink = int (*)(const char* line);
void set_cloud_choice_sink(CloudChoiceSink sink);

}  // namespace machlator::frameworks
