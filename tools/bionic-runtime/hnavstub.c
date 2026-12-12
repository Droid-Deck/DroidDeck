// An empty library named libhnavenhancements.so, preloaded so Honor's media plugin finds it already loaded. Honor's real
// one links against the system tinyxml2, but in a game process its tinyxml2 calls bind to the copy Valve's Android
// libsteamclient exports, and its XML cleanup then aborts the game right after SteamAPI_Init.
int droiddeck_hnavenhancements_stub;
