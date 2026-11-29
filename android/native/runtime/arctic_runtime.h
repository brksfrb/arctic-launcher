#pragma once

typedef void (*arctic_exit_cb)(int code);

// Starts the game described by `launch_file` on its own thread. Output goes to `log_file`.
// With `join`, waits and returns the exit code; otherwise returns 0 at once and calls `done`.
int arctic_runtime_start(const char *launch_file, const char *log_file, arctic_exit_cb done, int join);
int arctic_runtime_preload(const char *path);
int arctic_runtime_load_glfw(const char *path);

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
