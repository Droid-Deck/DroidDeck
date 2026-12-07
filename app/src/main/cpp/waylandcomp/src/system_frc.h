#ifndef SYSTEM_FRC_H
#define SYSTEM_FRC_H
#include <stdint.h>

// Qualcomm's GPP frame interpolation (libgui's QtiSurfaceExtensionGPP), which some makers' game assistants switch
// on per app, interpolates only frames queued to the app's own Surface: a frame on a separate SurfaceControl layer
// bypasses it. Returns 1 while it interpolates; reads the property at most twice a second.
int system_frc_active(int64_t now_ns);
#endif
