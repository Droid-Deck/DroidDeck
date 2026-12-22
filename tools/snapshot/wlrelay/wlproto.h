// Wayland message tables for ddwlrelay, generated from the protocol files by gen.py.
#pragma once

// Signature characters as in libwayland: i u f s o n a h, '?' before a nullable argument; a new_id
// without an interface (wl_registry.bind) is "sun".
struct wlp_msg {
  const char *name;
  const char *sig;
  const char *const *types;  // the interface of each o and n argument
  char policy;               // requests: c T d s a t (gen.py)
  int destructor;
};

struct wlp_iface {
  const char *name;
  int version;
  int nreq;
  const struct wlp_msg *req;
  int nev;
  const struct wlp_msg *ev;
};

extern const struct wlp_iface wlp_ifaces[];
extern const int wlp_niface;
const struct wlp_iface *wlp_find(const char *name);
