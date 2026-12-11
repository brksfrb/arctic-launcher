#pragma once

typedef void (*arctic_exit_cb)(int code);

// Starts the game described by `launch_file` on its own thread. Output goes to `log_file`, and
// the game's exit code is written to `<log_file>.exit` when it ends by itself (a file that
// isn't there after the process is gone means it was killed or crashed in native code).
// With `join`, waits and returns the exit code; otherwise returns 0 at once and calls `done`.
int arctic_runtime_start(const char *launch_file, const char *log_file, arctic_exit_cb done, int join);
int arctic_runtime_preload(const char *path);

// Writes what the device's Vulkan driver offers to the log (arctic_vk_probe.c).
typedef void (*arctic_log_fn)(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
void arctic_vk_probe(arctic_log_fn log);
// Binds the surface and input calls below to the game's window library: SDL3 when the launch
// file names it (Minecraft 26.3 and newer), else our GLFW at `glfw_path`.
int arctic_runtime_load_window(const char *glfw_path, const char *launch_file);

void arctic_runtime_set_surface(void *native_window, int width, int height);
void arctic_runtime_set_scale(float scale);
void arctic_runtime_key(int key, int scancode, int action, int mods);
void arctic_runtime_char(unsigned int codepoint, int mods);
void arctic_runtime_button(int button, int action, int mods);
void arctic_runtime_cursor(double x, double y);
void arctic_runtime_cursor_delta(double dx, double dy);
void arctic_runtime_scroll(double dx, double dy);
void arctic_runtime_focus(int focused);
void arctic_runtime_close(void);
int arctic_runtime_cursor_mode(void);
