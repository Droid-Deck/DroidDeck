#define _GNU_SOURCE
#include <dlfcn.h>
#include <stddef.h>

enum { TOUCH_BEGIN = 37, TOUCH_END = 39, TOUCH_CANCEL = 40 };

typedef unsigned long (*type_of)(void);
typedef struct {
  unsigned long type;
  union { long long whole; double real; } data[2];
} value;
typedef int (*emission_hook)(void *hint, unsigned count, const value *values, void *data);

static struct {
  int (*event_type)(const void *);
  int (*coords)(const void *, double *, double *);
  int (*emulated)(void *);
  void *(*sequence)(const void *);
  void *(*event_window)(const void *);
  int (*width)(void *);
  int (*height)(void *);
  void *(*event_widget)(void *);
  int (*sensitive)(void *);
  void *(*ancestor)(void *, unsigned long);
  type_of widget_type, button_type, combo_type;
  void (*clicked)(void *);
  int (*get_active)(void *);
  void (*set_active)(void *, int);
  void *(*get_model)(void *);
  int (*rows)(void *, void *);
  int (*is_a)(void *, unsigned long);
  void *(*class_ref)(unsigned long);
  unsigned (*signal_lookup)(const char *, unsigned long);
  unsigned long (*add_hook)(unsigned, unsigned, emission_hook, void *, void *);
  void *(*peek)(const value *);
  void *(*ref)(void *);
  void (*unref)(void *);
  unsigned (*idle_add)(int, int (*)(void *), void *, void (*)(void *));
} gtk;

static const struct { void *slot; const char *name; } symbols[] = {
  {&gtk.event_type, "gdk_event_get_event_type"}, {&gtk.coords, "gdk_event_get_coords"},
  {&gtk.emulated, "gdk_event_get_pointer_emulated"}, {&gtk.sequence, "gdk_event_get_event_sequence"},
  {&gtk.event_window, "gdk_event_get_window"},
  {&gtk.width, "gdk_window_get_width"}, {&gtk.height, "gdk_window_get_height"},
  {&gtk.event_widget, "gtk_get_event_widget"}, {&gtk.sensitive, "gtk_widget_is_sensitive"},
  {&gtk.ancestor, "gtk_widget_get_ancestor"}, {&gtk.widget_type, "gtk_widget_get_type"},
  {&gtk.button_type, "gtk_button_get_type"}, {&gtk.combo_type, "gtk_combo_box_get_type"},
  {&gtk.clicked, "gtk_button_clicked"}, {&gtk.get_active, "gtk_combo_box_get_active"},
  {&gtk.set_active, "gtk_combo_box_set_active"}, {&gtk.get_model, "gtk_combo_box_get_model"},
  {&gtk.rows, "gtk_tree_model_iter_n_children"}, {&gtk.is_a, "g_type_check_instance_is_a"},
  {&gtk.class_ref, "g_type_class_ref"}, {&gtk.signal_lookup, "g_signal_lookup"},
  {&gtk.add_hook, "g_signal_add_emission_hook"}, {&gtk.peek, "g_value_peek_pointer"},
  {&gtk.ref, "g_object_ref"}, {&gtk.unref, "g_object_unref"}, {&gtk.idle_add, "g_idle_add_full"},
};

static int tap(void *button) {
  if (!gtk.sensitive(button)) return 0;
  void *choices = gtk.ancestor(button, gtk.combo_type());
  if (!choices) {
    gtk.clicked(button);
    return 0;
  }
  void *model = gtk.get_model(choices);
  int rows = model ? gtk.rows(model, NULL) : 0;
  if (rows > 0) gtk.set_active(choices, (gtk.get_active(choices) + 1) % rows);
  return 0;
}

static int on_event(void *hint, unsigned count, const value *values, void *data) {
  static void *pressed, *finger;
  (void)hint;
  (void)data;
  if (count < 2) return 1;
  void *widget = gtk.peek(values);
  void *event = gtk.peek(values + 1);
  int type = event ? gtk.event_type(event) : 0;
  if ((type != TOUCH_BEGIN && type != TOUCH_END && type != TOUCH_CANCEL) || widget != gtk.event_widget(event)) return 1;
  if (type == TOUCH_BEGIN) {
    if (gtk.is_a(widget, gtk.button_type()) && !gtk.emulated(event)) {
      pressed = widget;
      finger = gtk.sequence(event);
    }
    return 1;
  }
  if (!pressed || gtk.sequence(event) != finger) return 1;
  double x, y;
  void *window = gtk.event_window(event);
  if (type == TOUCH_END && pressed == widget && window && gtk.coords(event, &x, &y) &&
      x >= 0 && y >= 0 && x < gtk.width(window) && y < gtk.height(window))
    gtk.idle_add(0, tap, gtk.ref(widget), gtk.unref);
  pressed = NULL;
  return 1;
}

__attribute__((visibility("default"))) void gtk_module_init(int *argc, char ***argv) {
  (void)argc;
  (void)argv;
  void *library = dlopen("libgtk-3.so.0", RTLD_NOW | RTLD_NOLOAD);
  if (!library) return;
  for (size_t i = 0; i < sizeof(symbols) / sizeof(symbols[0]); i++)
    if (!(*(void **)symbols[i].slot = dlsym(library, symbols[i].name))) return;
  gtk.class_ref(gtk.widget_type());
  unsigned signal = gtk.signal_lookup("event", gtk.widget_type());
  if (signal) gtk.add_hook(signal, 0, on_event, NULL, NULL);
}
