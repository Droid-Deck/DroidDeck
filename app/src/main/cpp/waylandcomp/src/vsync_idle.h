#pragma once

#ifdef __ANDROID__
void droiddeck_vsync_idle_tick(void);
int droiddeck_vsync_wake(void);
#else
static inline void droiddeck_vsync_idle_tick(void) {}
static inline int droiddeck_vsync_wake(void) { return 0; }
#endif
