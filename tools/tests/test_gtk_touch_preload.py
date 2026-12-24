from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SOURCE = Path(__file__).resolve().parents[1] / "linuxfs/preload/gtktouch.c"

FAKE_GTK = r"""
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include "fake.h"
struct value { unsigned long type; union { void *pointer; double real; } data[2]; };
static int (*hook)(void *, unsigned, const struct value *, void *);
static int (*idle)(void *);
static struct widget *held;
static void (*release)(void *);
static int references;
unsigned long gtk_widget_get_type(void) { return 3; }
unsigned long gtk_button_get_type(void) { return 1; }
unsigned long gtk_combo_box_get_type(void) { return 2; }
void *g_type_class_ref(unsigned long type) { static int class; return type == 3 ? &class : NULL; }
unsigned g_signal_lookup(const char *name, unsigned long type) { return type == 3 && !strcmp(name, "event") ? 7 : 0; }
unsigned long g_signal_add_emission_hook(unsigned signal, unsigned detail, void *add, void *data, void *notify) {
  (void)data; (void)notify;
  if (signal == 7 && !detail) *(void **)&hook = add;
  return 1;
}
void *g_value_peek_pointer(const struct value *value) { return value->data[0].pointer; }
void *g_object_ref(void *object) { references++; return object; }
void g_object_unref(void *object) { (void)object; references--; }
unsigned g_idle_add_full(int priority, int (*call)(void *), void *data, void (*notify)(void *)) {
  (void)priority; idle = call; held = data; release = notify; return 1;
}
int g_type_check_instance_is_a(struct widget *widget, unsigned long type) { return widget->button && type == 1; }
int gdk_event_get_event_type(const struct event *event) { return event->type; }
int gdk_event_get_coords(const struct event *event, double *x, double *y) { *x = event->x; *y = 5; return 1; }
int gdk_event_get_pointer_emulated(struct event *event) { return event->emulated; }
void *gdk_event_get_event_sequence(const struct event *event) { return (void *)event->finger; }
void *gdk_event_get_window(const struct event *event) { return event->widget; }
int gdk_window_get_width(void *window) { (void)window; return 80; }
int gdk_window_get_height(void *window) { (void)window; return 30; }
void *gtk_get_event_widget(struct event *event) { return event->widget; }
int gtk_widget_is_sensitive(struct widget *widget) { return widget->sensitive; }
void *gtk_widget_get_ancestor(struct widget *widget, unsigned long type) { return type == 2 ? widget->choices : NULL; }
void gtk_button_clicked(void *widget) { (void)widget; printf("clicked "); }
int gtk_combo_box_get_active(struct choices *choices) { return choices->active; }
void gtk_combo_box_set_active(struct choices *choices, int active) { choices->active = active; printf("choice %d ", active); }
void *gtk_combo_box_get_model(void *choices) { return choices; }
int gtk_tree_model_iter_n_children(struct choices *choices, void *parent) { (void)parent; return choices->rows; }
void send(struct widget *target, struct event *event) {
  struct value values[2] = {{3, {{target}, {NULL}}}, {4, {{event}, {NULL}}}};
  if (!hook) printf("none ");
  else if (!hook(NULL, 2, values, NULL)) printf("removed ");
}
void settle(void) {
  if (idle && idle(held)) printf("repeats ");
  if (idle) release(held);
  idle = NULL;
  if (references) printf("leaked ");
  puts("");
}
"""

HEADER = """
struct choices { int active, rows; };
struct widget { int button, sensitive; struct choices *choices; };
struct event { int type; double x; int emulated; struct widget *widget; long finger; };
"""

MAIN = r"""
#include <dlfcn.h>
#include <stdio.h>
#include "fake.h"
enum { PRESS = 4, BEGIN = 37, UPDATE = 38, END = 39, CANCEL = 40 };
void gtk_module_init(int *, char ***);
static void (*send)(struct widget *, struct event *);
static void (*settle)(void);
static struct widget window = {0, 1, NULL};
static long finger = 1;
static void deliver(int type, struct widget *widget, double x, int emulated) {
  struct event event = {type, x, emulated, widget, finger};
  send(widget, &event);
  send(&window, &event);
}
static void touch(int end, struct widget *from, struct widget *to, double x, int emulated) {
  deliver(BEGIN, from, 5, emulated);
  deliver(UPDATE, from, x, emulated);
  deliver(end, to, x, emulated);
  settle();
}
int main(int argc, char **argv) {
  gtk_module_init(&argc, &argv);
  if (argc < 2) return 0;
  void *gtk = dlopen(argv[1], RTLD_NOW);
  if (!gtk) return 1;
  *(void **)&send = dlsym(gtk, "send");
  *(void **)&settle = dlsym(gtk, "settle");
  gtk_module_init(&argc, &argv);
  struct choices two = {0, 2}, none = {-1, 0};
  struct widget button = {1, 1, NULL}, other = {1, 1, NULL}, dimmed = {1, 0, NULL}, row = {0, 1, NULL};
  struct widget filter = {1, 1, &two}, empty = {1, 1, &none};
  touch(END, &button, &button, 5, 0);
  touch(CANCEL, &button, &button, 5, 0);
  touch(END, &button, &button, 90, 0);
  touch(END, &button, &other, 5, 0);
  touch(END, &dimmed, &dimmed, 5, 0);
  touch(END, &row, &row, 5, 0);
  touch(END, &button, &button, 5, 1);
  touch(END, &filter, &filter, 5, 0);
  touch(END, &filter, &filter, 5, 0);
  touch(END, &empty, &empty, 5, 0);
  deliver(PRESS, &button, 5, 0);
  settle();
  finger = 1;
  deliver(BEGIN, &button, 5, 1);
  finger = 2;
  deliver(BEGIN, &button, 5, 0);
  finger = 1;
  deliver(END, &button, 5, 1);
  settle();
  finger = 2;
  deliver(CANCEL, &button, 5, 0);
  settle();
  deliver(BEGIN, &button, 5, 0);
  finger = 1;
  deliver(BEGIN, &row, 5, 1);
  deliver(END, &row, 5, 1);
  finger = 2;
  deliver(END, &button, 5, 0);
  settle();
  struct event behind = {BEGIN, 5, 0, &button, 3};
  send(&window, &behind);
  behind.type = END;
  send(&window, &behind);
  settle();
  return 0;
}
"""


@unittest.skipUnless(shutil.which("cc"), "cc is required")
class GtkTouchPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.dir = Path(tmp.name)
        for name, text in (("fake.h", HEADER), ("gtk.c", FAKE_GTK), ("main.c", MAIN)):
            (cls.dir / name).write_text(text)
        cc = ["cc", "-O1", "-Wall", "-Wextra", "-Werror"]
        for name, flags in (("libgtk-3.so.0", []), ("partial/libgtk-3.so.0", ["-Dgtk_button_clicked=renamed"])):
            (cls.dir / name).parent.mkdir(exist_ok=True)
            subprocess.run([*cc, "-shared", "-fPIC", "-Wl,-soname,libgtk-3.so.0", *flags, cls.dir / "gtk.c", "-o", cls.dir / name],
                           check=True)
        subprocess.run([*cc, cls.dir / "main.c", SOURCE, "-ldl", "-o", cls.dir / "main"], check=True)

    def run_main(self, *arguments):
        return subprocess.run([self.dir / "main", *arguments], capture_output=True, text=True, check=True, timeout=30).stdout

    def test_a_tap_on_a_button_presses_it_once(self):
        lines = [line.strip() for line in self.run_main(self.dir / "libgtk-3.so.0").splitlines()]
        self.assertEqual(["clicked", "", "", "", "", "", "", "choice 1", "choice 0", "", "", "", "", "clicked", ""], lines)

    def test_a_program_without_gtk_or_with_another_gtk_is_left_alone(self):
        self.assertEqual("", self.run_main())
        lines = self.run_main(self.dir / "partial/libgtk-3.so.0").splitlines()
        self.assertEqual({"none"}, {word for line in lines for word in line.split()})


if __name__ == "__main__":
    unittest.main()
