#ifndef SYSTEM_FRC_H
#define SYSTEM_FRC_H
#include <stdint.h>

// Qualcomm's GPP frame interpolation (libgui's QtiSurfaceExtensionGPP), which some makers' game assistants switch
// on per app, interpolates only frames queued to the app's own Surface: a frame on a separate SurfaceControl layer
// bypasses it. Returns 1 while it interpolates; reads the property at most twice a second.
int system_frc_active(int64_t now_ns);
// The assistant only starts interpolation once frames reach the Surface, so a zero-copy game never shows it the
// toggle. A game assistant's panel (Honor's Game Space, for one) takes the window's focus while open: the app sets the
// probe for that time, and on a device with GPP the game's frames then go through the Surface. Switching only then
// avoids the black frame or hitch a layer switch can cost during play.
int system_frc_probe(void);
void system_frc_set_probe(int on);
int system_frc_supported(void);
#endif
