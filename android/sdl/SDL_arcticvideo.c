// Arctic's video driver for SDL3 on Android: one full-screen window for Minecraft 26.3 and
// newer, which open their window through SDL3 (LWJGL's lwjgl-sdl) instead of GLFW. Our own code,
// compiled into upstream SDL as its "private" video driver (android/scripts/build-sdl3.sh); the
// rest of SDL (events, keyboard and mouse state, text input, clipboard) is upstream as it is.
// It does for SDL what android/native/glfw/arctic_glfw.c does for GLFW, the same way:
//
// Rendering: Mesa's EGL on its surfaceless platform with a pbuffer as the default framebuffer
// (Zink on the phone's Vulkan driver, or softpipe in tests). SDL_GL_SwapWindow copies the frame
// into the activity's ANativeWindow with one glReadPixels; the compositor flips and scales it.
//
// Input: the app pushes touch/key events from its UI thread with the arctic_sdl_push_* calls
// (same shapes as arctic_glfw_push_*, GLFW key codes included, so the app has one input path).
// SDL_PumpEvents hands them to SDL on the game thread.
#include "SDL_internal.h"

#ifdef SDL_VIDEO_DRIVER_PRIVATE

#include "../events/SDL_keyboard_c.h"
#include "../events/SDL_mouse_c.h"
#include "../events/SDL_windowevents_c.h"
#include "SDL_egl_c.h"
#include "SDL_sysvideo.h"

#include <SDL3/SDL_opengl.h>

#include <android/log.h>
#include <android/native_window.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>

#define API __attribute__((visibility("default")))

// To logcat and to stderr, which is the game log in the app.
__attribute__((format(printf, 1, 2))) static void log_line(const char *fmt, ...)
{
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    __android_log_write(ANDROID_LOG_INFO, "ArcticSDL", buf);
    fprintf(stderr, "[ArcticSDL] %s\n", buf);
}
#define LOG(...) log_line(__VA_ARGS__)

#ifndef EGL_PLATFORM_SURFACELESS_MESA
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#endif
#define ARCTIC_CURSOR_NORMAL   0x00034001 // GLFW_CURSOR_NORMAL: what the app's touch overlay asks
#define ARCTIC_CURSOR_DISABLED 0x00034003 // GLFW_CURSOR_DISABLED

struct SDL_WindowData
{
    EGLSurface egl_surface;
};

static struct
{
    void (*ReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
    void (*GetIntegerv)(GLenum, GLint *);
    void (*PixelStorei)(GLenum, GLint);
    void (*BindFramebuffer)(GLenum, GLuint);
    void (*BindBuffer)(GLenum, GLuint);
    void (*ReadBuffer)(GLenum);
    const GLubyte *(*GetString)(GLenum);
} gl;

// Surface and input from the UI thread, guarded by `lock`.
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *native_window;
static int surface_w, surface_h;  // the SurfaceView's size in pixels
static float render_scale = 1.0f; // render below native resolution; the compositor upscales
static int surface_changed;
static long frame_counter;
static SDL_AtomicInt relative_mode;
static SDL_Window *the_window; // the window that is the screen; game thread only

enum { EV_KEY, EV_CHAR, EV_BUTTON, EV_CURSOR, EV_SCROLL, EV_FOCUS, EV_CLOSE };
typedef struct { int type, a, b, c, d; double x, y; } ArcticEvent;
#define QUEUE_SIZE 1024
static ArcticEvent queue[QUEUE_SIZE];
static int q_head, q_tail;

static void push_event(ArcticEvent e)
{
    pthread_mutex_lock(&lock);
    int next = (q_tail + 1) % QUEUE_SIZE;
    if (next != q_head) { // drop when full rather than block the UI thread
        queue[q_tail] = e;
        q_tail = next;
    }
    pthread_mutex_unlock(&lock);
}

// ---- Calls from the app (through libarctic_runtime.so) and the test harness ------------------
API void arctic_sdl_set_surface(ANativeWindow *window, int width, int height)
{
    pthread_mutex_lock(&lock);
    if (native_window && native_window != window) {
        ANativeWindow_release(native_window);
    }
    if (window && window != native_window) {
        ANativeWindow_acquire(window);
    }
    native_window = window;
    if (window) {
        surface_w = width;
        surface_h = height;
        surface_changed = 1;
    }
    pthread_mutex_unlock(&lock);
}

API void arctic_sdl_set_render_scale(float scale)
{
    pthread_mutex_lock(&lock);
    render_scale = scale < 0.25f ? 0.25f : scale > 1.0f ? 1.0f : scale;
    surface_changed = 1;
    pthread_mutex_unlock(&lock);
}

// `key` is a GLFW key code and `action` GLFW's (0 release, 1 press, 2 repeat), as the app sends
// them to our GLFW. SDL keeps the modifier state itself, from the modifier keys' own events.
API void arctic_sdl_push_key(int key, int scancode, int action, int mods)
{
    push_event((ArcticEvent){ EV_KEY, key, scancode, action, mods, 0, 0 });
}
API void arctic_sdl_push_char(unsigned int codepoint, int mods)
{
    push_event((ArcticEvent){ EV_CHAR, (int)codepoint, mods, 0, 0, 0, 0 });
}
// GLFW button numbers: 0 left, 1 right, 2 middle, 3 and 4 the side buttons.
API void arctic_sdl_push_mouse_button(int button, int action, int mods)
{
    push_event((ArcticEvent){ EV_BUTTON, button, action, mods, 0, 0, 0 });
}
// Absolute position in surface pixels (GUI) ...
API void arctic_sdl_push_cursor(double x, double y)
{
    push_event((ArcticEvent){ EV_CURSOR, 0, 0, 0, 0, x, y });
}
// ... or a relative move (camera look while the mouse is in relative mode).
API void arctic_sdl_push_cursor_delta(double dx, double dy)
{
    push_event((ArcticEvent){ EV_CURSOR, 1, 0, 0, 0, dx, dy });
}
API void arctic_sdl_push_scroll(double dx, double dy)
{
    push_event((ArcticEvent){ EV_SCROLL, 0, 0, 0, 0, dx, dy });
}
API void arctic_sdl_push_focus(int focused)
{
    push_event((ArcticEvent){ EV_FOCUS, focused, 0, 0, 0, 0, 0 });
}
API void arctic_sdl_push_close(void)
{
    push_event((ArcticEvent){ EV_CLOSE, 0, 0, 0, 0, 0, 0 });
}
// In GLFW's terms, for the touch overlay: normal in menus, disabled (relative mouse) in game.
API int arctic_sdl_cursor_mode(void)
{
    return SDL_GetAtomicInt(&relative_mode) ? ARCTIC_CURSOR_DISABLED : ARCTIC_CURSOR_NORMAL;
}
API long arctic_sdl_frames(void)
{
    return frame_counter;
}

// ---- GLFW key codes to SDL scancodes ----------------------------------------------------------
static SDL_Scancode scancode_of(int key)
{
    if (key >= 'A' && key <= 'Z') {
        return (SDL_Scancode)(SDL_SCANCODE_A + (key - 'A'));
    }
    if (key >= '1' && key <= '9') {
        return (SDL_Scancode)(SDL_SCANCODE_1 + (key - '1'));
    }
    if (key >= 290 && key <= 301) { // F1 to F12
        return (SDL_Scancode)(SDL_SCANCODE_F1 + (key - 290));
    }
    if (key >= 302 && key <= 313) { // F13 to F24
        return (SDL_Scancode)(SDL_SCANCODE_F13 + (key - 302));
    }
    if (key >= 321 && key <= 329) { // keypad 1 to 9
        return (SDL_Scancode)(SDL_SCANCODE_KP_1 + (key - 321));
    }
    switch (key) {
    case '0': return SDL_SCANCODE_0;
    case ' ': return SDL_SCANCODE_SPACE;
    case '\'': return SDL_SCANCODE_APOSTROPHE;
    case ',': return SDL_SCANCODE_COMMA;
    case '-': return SDL_SCANCODE_MINUS;
    case '.': return SDL_SCANCODE_PERIOD;
    case '/': return SDL_SCANCODE_SLASH;
    case ';': return SDL_SCANCODE_SEMICOLON;
    case '=': return SDL_SCANCODE_EQUALS;
    case '[': return SDL_SCANCODE_LEFTBRACKET;
    case '\\': return SDL_SCANCODE_BACKSLASH;
    case ']': return SDL_SCANCODE_RIGHTBRACKET;
    case '`': return SDL_SCANCODE_GRAVE;
    case 161: return SDL_SCANCODE_NONUSHASH;
    case 162: return SDL_SCANCODE_NONUSBACKSLASH;
    case 256: return SDL_SCANCODE_ESCAPE;
    case 257: return SDL_SCANCODE_RETURN;
    case 258: return SDL_SCANCODE_TAB;
    case 259: return SDL_SCANCODE_BACKSPACE;
    case 260: return SDL_SCANCODE_INSERT;
    case 261: return SDL_SCANCODE_DELETE;
    case 262: return SDL_SCANCODE_RIGHT;
    case 263: return SDL_SCANCODE_LEFT;
    case 264: return SDL_SCANCODE_DOWN;
    case 265: return SDL_SCANCODE_UP;
    case 266: return SDL_SCANCODE_PAGEUP;
    case 267: return SDL_SCANCODE_PAGEDOWN;
    case 268: return SDL_SCANCODE_HOME;
    case 269: return SDL_SCANCODE_END;
    case 280: return SDL_SCANCODE_CAPSLOCK;
    case 281: return SDL_SCANCODE_SCROLLLOCK;
    case 282: return SDL_SCANCODE_NUMLOCKCLEAR;
    case 283: return SDL_SCANCODE_PRINTSCREEN;
    case 284: return SDL_SCANCODE_PAUSE;
    case 320: return SDL_SCANCODE_KP_0;
    case 330: return SDL_SCANCODE_KP_PERIOD;
    case 331: return SDL_SCANCODE_KP_DIVIDE;
    case 332: return SDL_SCANCODE_KP_MULTIPLY;
    case 333: return SDL_SCANCODE_KP_MINUS;
    case 334: return SDL_SCANCODE_KP_PLUS;
    case 335: return SDL_SCANCODE_KP_ENTER;
    case 336: return SDL_SCANCODE_KP_EQUALS;
    case 340: return SDL_SCANCODE_LSHIFT;
    case 341: return SDL_SCANCODE_LCTRL;
    case 342: return SDL_SCANCODE_LALT;
    case 343: return SDL_SCANCODE_LGUI;
    case 344: return SDL_SCANCODE_RSHIFT;
    case 345: return SDL_SCANCODE_RCTRL;
    case 346: return SDL_SCANCODE_RALT;
    case 347: return SDL_SCANCODE_RGUI;
    case 348: return SDL_SCANCODE_APPLICATION;
    default: return SDL_SCANCODE_UNKNOWN;
    }
}

// ---- Sizes ------------------------------------------------------------------------------------
// The framebuffer size for the current surface and render scale.
static void target_size(int *w, int *h)
{
    pthread_mutex_lock(&lock);
    int sw = surface_w > 0 ? surface_w : 1280, sh = surface_h > 0 ? surface_h : 720;
    float s = render_scale;
    pthread_mutex_unlock(&lock);
    *w = (int)SDL_lroundf(sw * s);
    *h = (int)SDL_lroundf(sh * s);
    if (*w < 1) {
        *w = 1;
    }
    if (*h < 1) {
        *h = 1;
    }
}

static float cursor_scale(void)
{
    pthread_mutex_lock(&lock);
    float s = render_scale;
    pthread_mutex_unlock(&lock);
    return s;
}

// ---- OpenGL through Mesa's EGL ----------------------------------------------------------------
// `path` is the game's idea of the OpenGL library (Minecraft passes LWJGL's, which is our GLFW
// library standing in for libGL) and isn't used: OpenGL here is always Mesa's EGL.
static bool ARCTIC_GL_LoadLibrary(SDL_VideoDevice *_this, const char *path)
{
    const char *mesa = SDL_getenv("ARCTIC_MESA_EGL");
    path = mesa ? mesa : "libEGL_mesa.so.1"; // the soname: what finds the preloaded library
    // SDL wants a client library next to EGL (libGL.so.1 on Linux); the EGL library stands in
    // for it. GL functions are looked up through eglGetProcAddress only (see below).
    SDL_SetHint(SDL_HINT_OPENGL_LIBRARY, path);
    if (!SDL_EGL_LoadLibrary(_this, path, (NativeDisplayType)0, EGL_PLATFORM_SURFACELESS_MESA)) {
        const char *driver = SDL_getenv("GALLIUM_DRIVER");
        LOG("EGL not started: %s (Mesa driver %s: its messages are above; with zink this means the "
            "device's Vulkan driver can't run it)", SDL_GetError(), driver ? driver : "?");
        return false;
    }
    _this->egl_data->is_offscreen = true; // pbuffer configs
    LOG("EGL %d.%d %s", _this->egl_data->egl_version_major, _this->egl_data->egl_version_minor,
        _this->egl_data->eglQueryString(_this->egl_data->egl_display, EGL_VENDOR));
    return true;
}

// Mesa's eglGetProcAddress knows every GL function. Not SDL's own lookup, which tries dlsym on
// the client library first: on Android that walks into the system's GLES libraries (through
// libandroid.so) and returns their functions for the names both have.
static SDL_FunctionPointer ARCTIC_GL_GetProcAddress(SDL_VideoDevice *_this, const char *proc)
{
    if (!_this->egl_data || !_this->egl_data->eglGetProcAddress) {
        return NULL;
    }
    return (SDL_FunctionPointer)_this->egl_data->eglGetProcAddress(proc);
}

static void load_gl(SDL_VideoDevice *_this)
{
#define GLSYM(n) (*(void **)&gl.n = (void *)ARCTIC_GL_GetProcAddress(_this, "gl" #n))
    GLSYM(ReadPixels); GLSYM(GetIntegerv); GLSYM(PixelStorei); GLSYM(BindFramebuffer);
    GLSYM(BindBuffer); GLSYM(ReadBuffer); GLSYM(GetString);
#undef GLSYM
    LOG("GL renderer: %s, version: %s", gl.GetString ? (const char *)gl.GetString(GL_RENDERER) : "?",
        gl.GetString ? (const char *)gl.GetString(GL_VERSION) : "?");
}

// The game asked for an OpenGL version the driver doesn't offer: say in the log what it does
// offer, and tell the launcher, which starts the game once more with the version forced (see
// arctic_runtime.c and the same code in arctic_glfw.c).
static void report_best_gl(SDL_VideoDevice *_this)
{
    static const int versions[][3] = { { 4, 6, 1 }, { 4, 5, 1 }, { 4, 3, 1 }, { 4, 1, 1 }, { 4, 0, 1 }, { 3, 3, 1 },
                                       { 3, 2, 1 }, { 3, 1, 0 }, { 3, 0, 0 }, { 2, 1, 0 }, { 2, 0, 0 }, { 1, 0, 0 } };
    SDL_EGL_VideoData *egl = _this->egl_data;
    for (size_t i = 0; i < SDL_arraysize(versions); i++) {
        const int *v = versions[i];
        EGLint attrs[] = { EGL_CONTEXT_MAJOR_VERSION_KHR, v[0], EGL_CONTEXT_MINOR_VERSION_KHR, v[1],
                           v[2] ? EGL_CONTEXT_OPENGL_PROFILE_MASK_KHR : EGL_NONE,
                           EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT_KHR, EGL_NONE };
        EGLContext c = egl->eglCreateContext(egl->egl_display, egl->egl_config, EGL_NO_CONTEXT, attrs);
        if (c == EGL_NO_CONTEXT) {
            continue;
        }
        egl->eglDestroyContext(egl->egl_display, c);
        const char *forced = SDL_getenv("MESA_GL_VERSION_OVERRIDE");
        LOG("this device's driver offers OpenGL %d.%d%s at most; the game asked for %d.%d%s", v[0], v[1],
            v[2] ? " core" : "", _this->gl_config.major_version, _this->gl_config.minor_version,
            forced ? "" : " (the launcher starts it once more with the OpenGL version forced)");
        const char *retry = SDL_getenv("ARCTIC_GL_RETRY_FILE");
        if (!forced && retry && *retry) {
            FILE *f = fopen(retry, "we");
            if (f) {
                fprintf(f, "%d.%d\n", v[0], v[1]);
                fclose(f);
            }
        }
        return;
    }
    LOG("this device's driver offers no desktop OpenGL at all");
}

static SDL_GLContext ARCTIC_GL_CreateContext(SDL_VideoDevice *_this, SDL_Window *window)
{
    SDL_GLContext context = SDL_EGL_CreateContext(_this, window->internal->egl_surface);
    if (!context) {
        char why[512];
        SDL_strlcpy(why, SDL_GetError(), sizeof why);
        LOG("no GL %d.%d context: %s", _this->gl_config.major_version, _this->gl_config.minor_version, why);
        if (_this->gl_config.profile_mask != SDL_GL_CONTEXT_PROFILE_ES) {
            report_best_gl(_this);
        }
        SDL_SetError("%s", why);
        return NULL;
    }
    if (!gl.ReadPixels) {
        load_gl(_this);
    }
    LOG("GL %d.%d context, profile 0x%x", _this->gl_config.major_version, _this->gl_config.minor_version,
        (unsigned)_this->gl_config.profile_mask);
    return context;
}

static bool ARCTIC_GL_MakeCurrent(SDL_VideoDevice *_this, SDL_Window *window, SDL_GLContext context)
{
    if (window && context) {
        return SDL_EGL_MakeCurrent(_this, window->internal->egl_surface, context);
    }
    return SDL_EGL_MakeCurrent(_this, EGL_NO_SURFACE, NULL);
}

// There is no display to wait for: the compositor paces what it shows.
static bool ARCTIC_GL_SetSwapInterval(SDL_VideoDevice *_this, int interval)
{
    _this->egl_data->egl_swapinterval = interval;
    return true;
}

// A test hook: ARCTIC_GLFW_DUMP=<dir>:<frame>[,<frame>...] writes those frames as PPM files
// (the same variable as our GLFW, so the harness has one switch).
static void maybe_dump(SDL_Window *w, long frame)
{
    const char *spec = SDL_getenv("ARCTIC_GLFW_DUMP");
    if (!spec) {
        return;
    }
    const char *colon = SDL_strrchr(spec, ':');
    if (!colon) {
        return;
    }
    int match = 0;
    for (const char *p = colon + 1; *p;) {
        char *end;
        long f = SDL_strtol(p, &end, 10);
        if (end == p) {
            break;
        }
        if (f == frame) {
            match = 1;
        }
        p = *end == ',' ? end + 1 : end;
    }
    if (!match) {
        return;
    }
    size_t n = (size_t)w->w * w->h * 4;
    unsigned char *px = SDL_malloc(n);
    if (!px) {
        return;
    }
    gl.PixelStorei(GL_PACK_ALIGNMENT, 1);
    gl.PixelStorei(GL_PACK_ROW_LENGTH, 0);
    gl.ReadPixels(0, 0, w->w, w->h, GL_RGBA, GL_UNSIGNED_BYTE, px);
    char path[512];
    SDL_snprintf(path, sizeof path, "%.*s/frame-%ld.ppm", (int)(colon - spec), spec, frame);
    FILE *f = fopen(path, "wb");
    if (f) {
        fprintf(f, "P6\n%d %d\n255\n", w->w, w->h);
        for (int y = w->h - 1; y >= 0; y--) {
            for (int x = 0; x < w->w; x++) {
                fwrite(px + ((size_t)y * w->w + x) * 4, 1, 3, f);
            }
        }
        fclose(f);
        LOG("dumped %s", path);
    }
    SDL_free(px);
}

static bool ARCTIC_GL_SwapWindow(SDL_VideoDevice *_this, SDL_Window *w)
{
    if (!gl.ReadPixels || w != the_window) {
        return true; // a hidden helper window: nothing to show
    }
    long frame = ++frame_counter;
    GLint read_fb = 0, pack_buf = 0, read_buf = 0, align = 4, row = 0, skip_r = 0, skip_p = 0;
    gl.GetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read_fb);
    gl.GetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &pack_buf);
    gl.GetIntegerv(GL_READ_BUFFER, &read_buf);
    gl.GetIntegerv(GL_PACK_ALIGNMENT, &align);
    gl.GetIntegerv(GL_PACK_ROW_LENGTH, &row);
    gl.GetIntegerv(GL_PACK_SKIP_ROWS, &skip_r);
    gl.GetIntegerv(GL_PACK_SKIP_PIXELS, &skip_p);
    gl.BindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    gl.BindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    gl.ReadBuffer(GL_BACK);
    gl.PixelStorei(GL_PACK_SKIP_ROWS, 0);
    gl.PixelStorei(GL_PACK_SKIP_PIXELS, 0);

    maybe_dump(w, frame);

    pthread_mutex_lock(&lock);
    ANativeWindow *nw = native_window;
    if (nw) {
        ANativeWindow_acquire(nw);
    }
    pthread_mutex_unlock(&lock);
    if (nw) {
        // GL rows are bottom-up; the compositor flips them for free.
        ANativeWindow_setBuffersGeometry(nw, w->w, w->h, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM);
        ANativeWindow_setBuffersTransform(nw, ANATIVEWINDOW_TRANSFORM_MIRROR_VERTICAL);
        ANativeWindow_Buffer buf;
        if (ANativeWindow_lock(nw, &buf, NULL) == 0) {
            if (buf.width == w->w && buf.height == w->h) {
                gl.PixelStorei(GL_PACK_ALIGNMENT, 4);
                gl.PixelStorei(GL_PACK_ROW_LENGTH, buf.stride);
                gl.ReadPixels(0, 0, w->w, w->h, GL_RGBA, GL_UNSIGNED_BYTE, buf.bits);
            }
            ANativeWindow_unlockAndPost(nw);
        }
        ANativeWindow_release(nw);
    }

    gl.PixelStorei(GL_PACK_ALIGNMENT, align);
    gl.PixelStorei(GL_PACK_ROW_LENGTH, row);
    gl.PixelStorei(GL_PACK_SKIP_ROWS, skip_r);
    gl.PixelStorei(GL_PACK_SKIP_PIXELS, skip_p);
    gl.ReadBuffer((GLenum)read_buf);
    gl.BindBuffer(GL_PIXEL_PACK_BUFFER, (GLuint)pack_buf);
    gl.BindFramebuffer(GL_READ_FRAMEBUFFER, (GLuint)read_fb);
    return true;
}

// ---- Window -----------------------------------------------------------------------------------
// One window is the screen: the first one that isn't hidden. Minecraft also creates hidden
// helper windows (to own its OpenGL context and to probe the driver); they get a pbuffer of
// the size they ask for, are never presented and get no input.
static bool ARCTIC_CreateWindow(SDL_VideoDevice *_this, SDL_Window *window, SDL_PropertiesID create_props)
{
    // (window->flags has SDL_WINDOW_HIDDEN for every window at this point: SDL shows it later.)
    bool screen = !SDL_GetBooleanProperty(create_props, SDL_PROP_WINDOW_CREATE_HIDDEN_BOOLEAN, false) &&
                  !(SDL_GetNumberProperty(create_props, SDL_PROP_WINDOW_CREATE_FLAGS_NUMBER, 0) & SDL_WINDOW_HIDDEN);
    if (screen && the_window) {
        return SDL_SetError("only one visible window on Android");
    }
    SDL_WindowData *data = SDL_calloc(1, sizeof *data);
    if (!data) {
        return false;
    }
    if (screen) {
        // Always the whole surface, whatever size the game asked for.
        int w, h;
        target_size(&w, &h);
        window->x = window->y = 0;
        window->w = w;
        window->h = h;
        window->floating.x = window->floating.y = 0;
        window->floating.w = window->windowed.w = w;
        window->floating.h = window->windowed.h = h;
    }
    data->egl_surface = EGL_NO_SURFACE;
    if (window->flags & SDL_WINDOW_OPENGL) {
        if (!_this->egl_data) {
            SDL_free(data);
            return SDL_SetError("EGL is not loaded");
        }
        data->egl_surface = SDL_EGL_CreateOffscreenSurface(_this, SDL_max(window->w, 1), SDL_max(window->h, 1));
        if (data->egl_surface == EGL_NO_SURFACE) {
            SDL_free(data);
            return SDL_EGL_SetError("no pbuffer for the window", "eglCreatePbufferSurface");
        }
    }
    window->internal = data;
    if (screen) {
        pthread_mutex_lock(&lock);
        surface_changed = 0;
        pthread_mutex_unlock(&lock);
        the_window = window;
        SDL_SetMouseFocus(window);
        SDL_SetKeyboardFocus(window);
        LOG("window %dx%d", window->w, window->h);
    }
    return true;
}

static void ARCTIC_DestroyWindow(SDL_VideoDevice *_this, SDL_Window *window)
{
    SDL_WindowData *data = window->internal;
    if (data) {
        SDL_EGL_DestroySurface(_this, data->egl_surface);
        SDL_free(data);
    }
    window->internal = NULL;
    if (the_window == window) {
        the_window = NULL;
    }
}

// The window is the screen: size, position and fullscreen requests change nothing.
static void ARCTIC_SetWindowSize(SDL_VideoDevice *_this, SDL_Window *window)
{
}
static bool ARCTIC_SetWindowPosition(SDL_VideoDevice *_this, SDL_Window *window)
{
    return true;
}
static SDL_FullscreenResult ARCTIC_SetWindowFullscreen(SDL_VideoDevice *_this, SDL_Window *window,
                                                       SDL_VideoDisplay *display, SDL_FullscreenOp fullscreen)
{
    return SDL_FULLSCREEN_SUCCEEDED;
}
static bool ARCTIC_SetDisplayMode(SDL_VideoDevice *_this, SDL_VideoDisplay *display, SDL_DisplayMode *mode)
{
    return true;
}

// The surface changed size (rotation, split screen) or the render scale changed: resize the
// pbuffer on the game thread and tell the game, like a window resize on desktop.
static void apply_resize(SDL_VideoDevice *_this, SDL_Window *window)
{
    pthread_mutex_lock(&lock);
    int changed = surface_changed;
    surface_changed = 0;
    pthread_mutex_unlock(&lock);
    if (!changed) {
        return;
    }
    int nw, nh;
    target_size(&nw, &nh);
    if (nw == window->w && nh == window->h) {
        return;
    }
    SDL_WindowData *data = window->internal;
    if (data->egl_surface != EGL_NO_SURFACE) {
        EGLSurface old = data->egl_surface;
        EGLSurface fresh = SDL_EGL_CreateOffscreenSurface(_this, nw, nh);
        if (fresh == EGL_NO_SURFACE) {
            LOG("no %dx%d pbuffer: the window stays %dx%d", nw, nh, window->w, window->h);
            return;
        }
        data->egl_surface = fresh;
        SDL_GLContext context = SDL_GL_GetCurrentContext();
        if (context && SDL_GL_GetCurrentWindow() == window) {
            SDL_EGL_MakeCurrent(_this, fresh, context);
        }
        SDL_EGL_DestroySurface(_this, old);
    }
    LOG("resized to %dx%d", nw, nh);
    SDL_SendWindowEvent(window, SDL_EVENT_WINDOW_RESIZED, nw, nh);
}

// ---- Events -----------------------------------------------------------------------------------
static void dispatch(SDL_Window *window, const ArcticEvent *e)
{
    switch (e->type) {
    case EV_KEY: {
        SDL_Scancode code = scancode_of(e->a);
        if (code != SDL_SCANCODE_UNKNOWN) {
            SDL_SendKeyboardKey(0, SDL_DEFAULT_KEYBOARD_ID, e->a, code, e->c != 0);
        }
        break;
    }
    case EV_CHAR: {
        // Dropped by SDL unless the game asked for text (SDL_StartTextInput), as on desktop.
        char text[8];
        char *end = SDL_UCS4ToUTF8((Uint32)e->a, text);
        *end = 0;
        SDL_SendKeyboardText(text);
        break;
    }
    case EV_BUTTON: {
        static const Uint8 buttons[] = { SDL_BUTTON_LEFT, SDL_BUTTON_RIGHT, SDL_BUTTON_MIDDLE, SDL_BUTTON_X1, SDL_BUTTON_X2 };
        if (e->a >= 0 && e->a < (int)SDL_arraysize(buttons)) {
            SDL_SendMouseButton(0, window, SDL_DEFAULT_MOUSE_ID, buttons[e->a], e->b != 0);
        }
        break;
    }
    case EV_CURSOR: {
        float s = cursor_scale();
        SDL_SendMouseMotion(0, window, SDL_DEFAULT_MOUSE_ID, e->a != 0, (float)e->x * s, (float)e->y * s);
        break;
    }
    case EV_SCROLL:
        SDL_SendMouseWheel(0, window, SDL_DEFAULT_MOUSE_ID, (float)e->x, (float)e->y, SDL_MOUSEWHEEL_NORMAL);
        break;
    case EV_FOCUS:
        SDL_SetKeyboardFocus(e->a ? window : NULL);
        SDL_SetMouseFocus(e->a ? window : NULL);
        break;
    case EV_CLOSE:
        SDL_SendWindowEvent(window, SDL_EVENT_WINDOW_CLOSE_REQUESTED, 0, 0);
        break;
    }
}

static void ARCTIC_PumpEvents(SDL_VideoDevice *_this)
{
    SDL_Window *window = the_window;
    if (!window) {
        return;
    }
    apply_resize(_this, window);
    // The window is as large as the screen, whatever size the game asked for, and the game
    // has to hear it once: Minecraft keeps the size it asked for until a resize event, and
    // places the mouse by it (taps landed somewhere else than the finger). SDL drops a
    // resize to the size the window already has, hence the detour.
    static bool size_announced;
    if (!size_announced) {
        size_announced = true;
        int w = window->w, h = window->h;
        window->w = window->h = 0;
        SDL_SendWindowEvent(window, SDL_EVENT_WINDOW_RESIZED, w, h);
    }
    for (;;) {
        pthread_mutex_lock(&lock);
        if (q_head == q_tail) {
            pthread_mutex_unlock(&lock);
            break;
        }
        ArcticEvent e = queue[q_head];
        q_head = (q_head + 1) % QUEUE_SIZE;
        pthread_mutex_unlock(&lock);
        dispatch(window, &e);
    }
}

// ---- Mouse: no pointer image to draw (touch), relative mode is the app's look mode ---------
static SDL_Cursor *new_cursor(void)
{
    return SDL_calloc(1, sizeof(SDL_Cursor));
}
static SDL_Cursor *ARCTIC_CreateCursor(SDL_Surface *surface, int hot_x, int hot_y)
{
    return new_cursor();
}
static SDL_Cursor *ARCTIC_CreateSystemCursor(SDL_SystemCursor id)
{
    return new_cursor();
}
static bool ARCTIC_ShowCursor(SDL_Cursor *cursor)
{
    return true;
}
static void ARCTIC_FreeCursor(SDL_Cursor *cursor)
{
    SDL_free(cursor);
}
static bool ARCTIC_SetRelativeMouseMode(bool enabled)
{
    SDL_SetAtomicInt(&relative_mode, enabled ? 1 : 0);
    return true;
}

// ---- The device -------------------------------------------------------------------------------
static bool ARCTIC_VideoInit(SDL_VideoDevice *_this)
{
    SDL_DisplayMode mode;
    SDL_zero(mode);
    mode.format = SDL_PIXELFORMAT_RGBA32;
    pthread_mutex_lock(&lock);
    mode.w = surface_w > 0 ? surface_w : 1280;
    mode.h = surface_h > 0 ? surface_h : 720;
    pthread_mutex_unlock(&lock);
    mode.refresh_rate = 60.0f;
    if (SDL_AddBasicVideoDisplay(&mode) == 0) {
        return false;
    }
    SDL_AddKeyboard(SDL_DEFAULT_KEYBOARD_ID, "Android keyboard");
    SDL_AddMouse(SDL_DEFAULT_MOUSE_ID, "Android pointer");
    SDL_Mouse *mouse = SDL_GetMouse();
    mouse->CreateCursor = ARCTIC_CreateCursor;
    mouse->CreateSystemCursor = ARCTIC_CreateSystemCursor;
    mouse->ShowCursor = ARCTIC_ShowCursor;
    mouse->FreeCursor = ARCTIC_FreeCursor;
    mouse->SetRelativeMouseMode = ARCTIC_SetRelativeMouseMode;
    SDL_SetDefaultCursor(new_cursor());
    return true;
}

static void ARCTIC_VideoQuit(SDL_VideoDevice *_this)
{
    SDL_SetAtomicInt(&relative_mode, 0);
}

static void ARCTIC_DeleteDevice(SDL_VideoDevice *device)
{
    SDL_free(device);
}

static SDL_VideoDevice *ARCTIC_CreateDevice(void)
{
    SDL_VideoDevice *device = SDL_calloc(1, sizeof *device);
    if (!device) {
        return NULL;
    }
    device->VideoInit = ARCTIC_VideoInit;
    device->VideoQuit = ARCTIC_VideoQuit;
    device->SetDisplayMode = ARCTIC_SetDisplayMode;
    device->PumpEvents = ARCTIC_PumpEvents;
    device->free = ARCTIC_DeleteDevice;

    device->GL_LoadLibrary = ARCTIC_GL_LoadLibrary;
    device->GL_UnloadLibrary = SDL_EGL_UnloadLibrary;
    device->GL_GetProcAddress = ARCTIC_GL_GetProcAddress;
    device->GL_CreateContext = ARCTIC_GL_CreateContext;
    device->GL_MakeCurrent = ARCTIC_GL_MakeCurrent;
    device->GL_DestroyContext = SDL_EGL_DestroyContext;
    device->GL_SetSwapInterval = ARCTIC_GL_SetSwapInterval;
    device->GL_GetSwapInterval = SDL_EGL_GetSwapInterval;
    device->GL_SwapWindow = ARCTIC_GL_SwapWindow;

    device->CreateSDLWindow = ARCTIC_CreateWindow;
    device->DestroyWindow = ARCTIC_DestroyWindow;
    device->SetWindowSize = ARCTIC_SetWindowSize;
    device->SetWindowPosition = ARCTIC_SetWindowPosition;
    device->SetWindowFullscreen = ARCTIC_SetWindowFullscreen;

    return device;
}

VideoBootStrap PRIVATE_bootstrap = {
    "arctic", "Arctic Launcher Android video driver",
    ARCTIC_CreateDevice,
    NULL, // no message boxes: the game falls back to its log
    false
};

#endif // SDL_VIDEO_DRIVER_PRIVATE
