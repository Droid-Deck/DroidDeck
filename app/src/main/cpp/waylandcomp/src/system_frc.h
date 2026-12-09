#ifndef SYSTEM_FRC_H
#define SYSTEM_FRC_H
#include <stdint.h>

// Qualcomm's GPP frame interpolation (libgui's QtiSurfaceExtensionGPP), which some makers' game assistants switch
// on per app, interpolates only frames queued to the app's own Surface: a frame on a separate SurfaceControl layer
// bypasses it. Returns 1 while it interpolates; reads the property at most twice a second.
int system_frc_active(int64_t now_ns);
// The assistant only starts interpolation once frames reach the Surface, so a zero-copy game never shows it the
// toggle. On a device with GPP, returns 1 for 1.5 s of every 10 s for the minute after system_frc_set_probe(1, now),
// so frames reach the Surface while the player is likely to open the assistant. Each layer switch risks a black
// frame, so the app arms it again on a new game, the menu and the window's focus changing, not for the whole session.
int system_frc_probe(int64_t now_ns);
void system_frc_set_probe(int on, int64_t now_ns);
int system_frc_supported(void);
#endif
