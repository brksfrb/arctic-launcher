// Arctic's GLFW for Android: the GLFW 3.4 C API that LWJGL 3 binds, written for one
// full-screen window on Android. Our own code (no GLFW sources are used).
//
// Rendering: Mesa's EGL on its surfaceless platform with a pbuffer as the default framebuffer
// (Zink on the phone's Vulkan driver, or softpipe in tests). glfwSwapBuffers copies the frame
// into the activity's ANativeWindow. The compositor flips and scales it, so the copy is a single
// glReadPixels straight into the window buffer.
//
// Input: the app pushes touch/key events from its UI thread with the arctic_glfw_push_* calls.
// glfwPollEvents delivers them to the game's callbacks on the game thread, as GLFW does.
#define _GNU_SOURCE
#include <android/log.h>
#include <android/native_window.h>
#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define API __attribute__((visibility("default")))
// To logcat and to stderr, which is the game log in the app. Arguments are evaluated once
// (dlerror() must not be called twice).
__attribute__((format(printf, 1, 2))) static void log_line(const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    __android_log_write(ANDROID_LOG_INFO, "ArcticGLFW", buf);
    fprintf(stderr, "[ArcticGLFW] %s\n", buf);
}
#define LOG(...) log_line(__VA_ARGS__)

// ---- EGL / GL subset (types and enums from the Khronos specs) ------------------------------
typedef void *EGLDisplay, *EGLConfig, *EGLSurface, *EGLContext;
typedef int32_t EGLint;
typedef unsigned int EGLBoolean, EGLenum;
typedef intptr_t EGLAttrib;
#define EGL_NONE 0x3038
#define EGL_SURFACE_TYPE 0x3033
#define EGL_PBUFFER_BIT 0x0001
#define EGL_RENDERABLE_TYPE 0x3040
#define EGL_OPENGL_BIT 0x0008
#define EGL_OPENGL_ES3_BIT 0x0040
#define EGL_RED_SIZE 0x3024
#define EGL_GREEN_SIZE 0x3023
#define EGL_BLUE_SIZE 0x3022
#define EGL_ALPHA_SIZE 0x3021
#define EGL_DEPTH_SIZE 0x3025
#define EGL_STENCIL_SIZE 0x3026
#define EGL_SAMPLES 0x3031
#define EGL_WIDTH 0x3057
#define EGL_HEIGHT 0x3056
#define EGL_OPENGL_API 0x30A2
#define EGL_OPENGL_ES_API 0x30A0
#define EGL_CONTEXT_MAJOR_VERSION 0x3098
#define EGL_CONTEXT_MINOR_VERSION 0x30FB
#define EGL_CONTEXT_OPENGL_PROFILE_MASK 0x30FD
#define EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT 0x0001
#define EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT 0x0002
// EGL_KHR_create_context names: Mesa's surfaceless display is EGL 1.4, so not the 1.5 ones.
#define EGL_CONTEXT_FLAGS_KHR 0x30FC
#define EGL_CONTEXT_OPENGL_DEBUG_BIT_KHR 0x0001
#define EGL_CONTEXT_OPENGL_FORWARD_COMPATIBLE_BIT_KHR 0x0002
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#define EGL_VENDOR 0x3053
#define EGL_VERSION 0x3054
#define EGL_CLIENT_APIS 0x308D
#define EGL_EXTENSIONS 0x3055

typedef unsigned int GLenum, GLuint;
typedef int GLint, GLsizei;
#define GL_RGBA 0x1908
#define GL_UNSIGNED_BYTE 0x1401
#define GL_PACK_ALIGNMENT 0x0D05
#define GL_PACK_ROW_LENGTH 0x0D02
#define GL_PACK_SKIP_ROWS 0x0D03
#define GL_PACK_SKIP_PIXELS 0x0D04
#define GL_PIXEL_PACK_BUFFER 0x88EB
#define GL_PIXEL_PACK_BUFFER_BINDING 0x88ED
#define GL_READ_FRAMEBUFFER 0x8CA8
#define GL_READ_FRAMEBUFFER_BINDING 0x8CAA
#define GL_READ_BUFFER 0x0C02
#define GL_BACK 0x0405
#define GL_EXTENSIONS 0x1F03
#define GL_NUM_EXTENSIONS 0x821D
#define GL_RENDERER 0x1F01
#define GL_VERSION 0x1F02

static struct {
    void *lib;
    EGLDisplay (*GetPlatformDisplay)(EGLenum, void *, const EGLAttrib *);
    EGLBoolean (*Initialize)(EGLDisplay, EGLint *, EGLint *);
    EGLBoolean (*Terminate)(EGLDisplay);
    EGLBoolean (*BindAPI)(EGLenum);
    EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
    EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
    EGLBoolean (*DestroyContext)(EGLDisplay, EGLContext);
    EGLSurface (*CreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
    EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
    EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
    EGLBoolean (*SwapInterval)(EGLDisplay, EGLint);
    EGLint (*GetError)(void);
    const char *(*QueryString)(EGLDisplay, EGLint);
    void *(*GetProcAddress)(const char *);
} egl;

static struct {
    void (*ReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
    void (*GetIntegerv)(GLenum, GLint *);
    void (*PixelStorei)(GLenum, GLint);
    void (*BindFramebuffer)(GLenum, GLuint);
    void (*BindBuffer)(GLenum, GLuint);
    void (*ReadBuffer)(GLenum);
    const unsigned char *(*GetString)(GLenum);
    const unsigned char *(*GetStringi)(GLenum, GLuint);
} gl;

// ---- GLFW constants (GLFW 3.4 API values) --------------------------------------------------
#define GLFW_TRUE 1
#define GLFW_FALSE 0
#define GLFW_RELEASE 0
#define GLFW_PRESS 1
#define GLFW_NOT_INITIALIZED 0x00010001
#define GLFW_NO_CURRENT_CONTEXT 0x00010002
#define GLFW_INVALID_ENUM 0x00010003
#define GLFW_API_UNAVAILABLE 0x00010006
#define GLFW_VERSION_UNAVAILABLE 0x00010007
#define GLFW_PLATFORM_ERROR 0x00010008
#define GLFW_FEATURE_UNAVAILABLE 0x0001000C
#define GLFW_FOCUSED 0x00020001
#define GLFW_ICONIFIED 0x00020002
#define GLFW_RESIZABLE 0x00020003
#define GLFW_VISIBLE 0x00020004
#define GLFW_DECORATED 0x00020005
#define GLFW_MAXIMIZED 0x00020008
#define GLFW_HOVERED 0x0002000B
#define GLFW_RED_BITS 0x00021001
#define GLFW_ALPHA_BITS 0x00021004
#define GLFW_DEPTH_BITS 0x00021005
#define GLFW_STENCIL_BITS 0x00021006
#define GLFW_SAMPLES 0x0002100D
#define GLFW_REFRESH_RATE 0x0002100F
#define GLFW_DOUBLEBUFFER 0x00021010
#define GLFW_CLIENT_API 0x00022001
#define GLFW_CONTEXT_VERSION_MAJOR 0x00022002
#define GLFW_CONTEXT_VERSION_MINOR 0x00022003
#define GLFW_CONTEXT_REVISION 0x00022004
#define GLFW_OPENGL_FORWARD_COMPAT 0x00022006
#define GLFW_CONTEXT_DEBUG 0x00022007
#define GLFW_OPENGL_PROFILE 0x00022008
#define GLFW_CONTEXT_CREATION_API 0x0002200B
#define GLFW_NO_API 0
#define GLFW_OPENGL_API 0x00030001
#define GLFW_OPENGL_ES_API 0x00030002
#define GLFW_OPENGL_CORE_PROFILE 0x00032001
#define GLFW_OPENGL_COMPAT_PROFILE 0x00032002
#define GLFW_CURSOR 0x00033001
#define GLFW_STICKY_KEYS 0x00033002
#define GLFW_STICKY_MOUSE_BUTTONS 0x00033003
#define GLFW_LOCK_KEY_MODS 0x00033004
#define GLFW_RAW_MOUSE_MOTION 0x00033005
#define GLFW_UNLIMITED_MOUSE_BUTTONS 0x00033006
#define GLFW_IME 0x00033007  // LWJGL's GLFW: text input on or off (Minecraft 26.x sets it)
#define GLFW_CURSOR_NORMAL 0x00034001
#define GLFW_EGL_CONTEXT_API 0x00036002
#define GLFW_PLATFORM_NULL 0x00060005
#define GLFW_KEY_LAST 348
#define GLFW_MOUSE_BUTTON_LAST 7

// ---- State ----------------------------------------------------------------------------------
typedef void (*errorfun)(int, const char *);
typedef void (*monitorfun)(void *, int);
typedef void (*joystickfun)(int, int);
typedef void (*win2i)(void *, int, int);
typedef void (*win1i)(void *, int);
typedef void (*win0)(void *);
typedef void (*win2f)(void *, float, float);
typedef void (*win2d)(void *, double, double);
typedef void (*keyfun)(void *, int, int, int, int);
typedef void (*charfun)(void *, unsigned int);
typedef void (*charmodsfun)(void *, unsigned int, int);
typedef void (*buttonfun)(void *, int, int, int);
typedef void (*dropfun)(void *, int, const char **);
// IME composition (GLFW 3.4 + preedit, bound by LWJGL 3.4.x; Minecraft 26.x sets all of them).
typedef void (*preeditfun)(void *, int, unsigned int *, int, int *, int, int);
typedef void (*imestatusfun)(void *);
typedef void (*preeditcandfun)(void *, int, int, int, int);

typedef struct { int width, height, redBits, greenBits, blueBits, refreshRate; } VidMode;

typedef struct Window {
    int width, height;  // framebuffer size = window size (no HiDPI split on Android)
    int size_announced; // the game was told the real size (it isn't the one it asked for)
    int should_close;
    int cursor_mode, sticky_keys, sticky_buttons, lock_mods, raw_motion, unlimited_buttons, ime;
    int focused;
    void *user;
    EGLConfig config;
    EGLContext context;
    EGLSurface pbuffer;
    char keys[GLFW_KEY_LAST + 1];
    char buttons[GLFW_MOUSE_BUTTON_LAST + 1];
    double cx, cy;
    char title[256];
    win2i pos_cb, size_cb, fbsize_cb;
    win0 close_cb, refresh_cb;
    win1i focus_cb, iconify_cb, maximize_cb, enter_cb;
    win2f scale_cb;
    keyfun key_cb;
    charfun char_cb;
    charmodsfun charmods_cb;
    buttonfun button_cb;
    win2d cursor_cb, scroll_cb;
    dropfun drop_cb;
    preeditfun preedit_cb;
    imestatusfun imestatus_cb;
    preeditcandfun preeditcand_cb;
} Window;

static struct {
    int initialized;
    int error_code;
    char error_text[512];
    errorfun error_cb;
    monitorfun monitor_cb;
    joystickfun joystick_cb;
    EGLDisplay display;
    Window *window;
    void *monitor_user;
    VidMode mode;
    double time_offset;
    int swap_interval;
    char *clipboard;
    // hints
    int h_client_api, h_major, h_minor, h_profile, h_forward, h_debug;
    int h_depth, h_stencil, h_alpha, h_samples;
} g;

static __thread Window *current;

// Surface and input from the UI thread, guarded by `lock`.
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *native_window;
static int surface_w, surface_h;    // the SurfaceView's size in pixels
static float render_scale = 1.0f;   // render below native resolution; the compositor upscales
static int surface_changed;
static long frame_counter;

enum { EV_KEY, EV_CHAR, EV_BUTTON, EV_CURSOR, EV_SCROLL, EV_FOCUS, EV_CLOSE };
typedef struct { int type, a, b, c, d; double x, y; } Event;
#define QUEUE_SIZE 1024
static Event queue[QUEUE_SIZE];
static int q_head, q_tail;

static void push_event(Event e) {
    pthread_mutex_lock(&lock);
    int next = (q_tail + 1) % QUEUE_SIZE;
    if (next != q_head) {  // drop when full rather than block the UI thread
        queue[q_tail] = e;
        q_tail = next;
    }
    pthread_mutex_unlock(&lock);
}

static void error(int code, const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g.error_text, sizeof g.error_text, fmt, ap);
    va_end(ap);
    g.error_code = code;
    LOG("error 0x%x: %s", code, g.error_text);
    if (g.error_cb) g.error_cb(code, g.error_text);
}

// ---- Calls from the app (JNI glue) and the test harness ---------------------------------------
API void arctic_glfw_set_surface(ANativeWindow *window, int width, int height) {
    pthread_mutex_lock(&lock);
    if (native_window && native_window != window) ANativeWindow_release(native_window);
    if (window && window != native_window) ANativeWindow_acquire(window);
    native_window = window;
    if (window) {
        surface_w = width;
        surface_h = height;
        surface_changed = 1;
    }
    pthread_mutex_unlock(&lock);
}

API void arctic_glfw_set_render_scale(float scale) {
    pthread_mutex_lock(&lock);
    render_scale = scale < 0.25f ? 0.25f : scale > 1.0f ? 1.0f : scale;
    surface_changed = 1;
    pthread_mutex_unlock(&lock);
}

API void arctic_glfw_push_key(int key, int scancode, int action, int mods) {
    push_event((Event){EV_KEY, key, scancode, action, mods, 0, 0});
}
API void arctic_glfw_push_char(unsigned int codepoint, int mods) {
    push_event((Event){EV_CHAR, (int)codepoint, mods, 0, 0, 0, 0});
}
API void arctic_glfw_push_mouse_button(int button, int action, int mods) {
    push_event((Event){EV_BUTTON, button, action, mods, 0, 0, 0});
}
// Absolute position in surface pixels (GUI) ...
API void arctic_glfw_push_cursor(double x, double y) {
    push_event((Event){EV_CURSOR, 0, 0, 0, 0, x, y});
}
// ... or a relative move (camera look while the cursor is captured).
API void arctic_glfw_push_cursor_delta(double dx, double dy) {
    push_event((Event){EV_CURSOR, 1, 0, 0, 0, dx, dy});
}
API void arctic_glfw_push_scroll(double dx, double dy) {
    push_event((Event){EV_SCROLL, 0, 0, 0, 0, dx, dy});
}
API void arctic_glfw_push_focus(int focused) { push_event((Event){EV_FOCUS, focused, 0, 0, 0, 0, 0}); }
API void arctic_glfw_push_close(void) { push_event((Event){EV_CLOSE, 0, 0, 0, 0, 0, 0}); }
// GLFW_CURSOR_NORMAL in menus, GLFW_CURSOR_DISABLED in game: the touch overlay switches modes.
API int arctic_glfw_cursor_mode(void) { return g.window ? g.window->cursor_mode : GLFW_CURSOR_NORMAL; }
API long arctic_glfw_frames(void) { return frame_counter; }

// ---- Init -----------------------------------------------------------------------------------
static int load_egl(void) {
    if (egl.lib) return 1;
    const char *path = getenv("ARCTIC_MESA_EGL");
    // The runtime preloads Mesa and names its path (app storage isn't on the linker's search
    // path). Without the path, only the soname finds the loaded library.
    egl.lib = dlopen(path ? path : "libEGL_mesa.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!egl.lib && !path) egl.lib = dlopen("libEGL_mesa.so", RTLD_NOW | RTLD_LOCAL);
    if (!egl.lib) {
        error(GLFW_API_UNAVAILABLE, "Mesa EGL not loaded: %s", dlerror());
        return 0;
    }
#define SYM(n) (*(void **)&egl.n = dlsym(egl.lib, "egl" #n))
    SYM(GetPlatformDisplay); SYM(Initialize); SYM(Terminate); SYM(BindAPI); SYM(ChooseConfig);
    SYM(CreateContext); SYM(DestroyContext); SYM(CreatePbufferSurface); SYM(DestroySurface);
    SYM(MakeCurrent); SYM(SwapInterval); SYM(GetError); SYM(QueryString); SYM(GetProcAddress);
#undef SYM
    if (!egl.GetPlatformDisplay || !egl.GetProcAddress) {
        error(GLFW_API_UNAVAILABLE, "Mesa EGL lacks eglGetPlatformDisplay");
        return 0;
    }
    return 1;
}

static void default_hints(void) {
    g.h_client_api = GLFW_OPENGL_API;
    g.h_major = 1; g.h_minor = 0;
    g.h_profile = 0; g.h_forward = 0; g.h_debug = 0;
    g.h_depth = 24; g.h_stencil = 8; g.h_alpha = 8; g.h_samples = 0;
}

API int glfwInit(void) {
    if (g.initialized) return GLFW_TRUE;
    if (!load_egl()) return GLFW_FALSE;
    g.display = egl.GetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    EGLint major = 0, minor = 0;
    if (!g.display || !egl.Initialize(g.display, &major, &minor)) {
        const char *driver = getenv("GALLIUM_DRIVER");
        error(GLFW_API_UNAVAILABLE, "eglInitialize failed: 0x%x (Mesa driver %s: its messages are above; with "
              "zink this means the device's Vulkan driver can't run it)", egl.GetError(), driver ? driver : "?");
        return GLFW_FALSE;
    }
    LOG("EGL %d.%d %s, APIs: %s", major, minor, egl.QueryString(g.display, EGL_VENDOR),
        egl.QueryString(g.display, EGL_CLIENT_APIS));
    if (getenv("ARCTIC_GLFW_VERBOSE")) LOG("EGL extensions: %s", egl.QueryString(g.display, EGL_EXTENSIONS));
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    g.time_offset = ts.tv_sec + ts.tv_nsec / 1e9;
    g.mode = (VidMode){surface_w > 0 ? surface_w : 1280, surface_h > 0 ? surface_h : 720, 8, 8, 8, 60};
    default_hints();
    g.initialized = 1;
    return GLFW_TRUE;
}

API void glfwTerminate(void) {
    if (!g.initialized) return;
    extern void glfwDestroyWindow(void *);
    if (g.window) glfwDestroyWindow(g.window);
    egl.Terminate(g.display);
    g.initialized = 0;
}

API void glfwInitHint(int hint, int value) { (void)hint; (void)value; }
API void glfwInitAllocator(const void *allocator) { (void)allocator; }
API void glfwGetVersion(int *major, int *minor, int *rev) {
    if (major) *major = 3;
    if (minor) *minor = 4;
    if (rev) *rev = 0;
}
API const char *glfwGetVersionString(void) { return "3.4.0 Arctic Android EGL"; }
API int glfwGetError(const char **description) {
    int code = g.error_code;
    if (description) *description = code ? g.error_text : NULL;
    g.error_code = 0;
    return code;
}
API errorfun glfwSetErrorCallback(errorfun cb) { errorfun old = g.error_cb; g.error_cb = cb; return old; }
API int glfwGetPlatform(void) { return GLFW_PLATFORM_NULL; }
API int glfwPlatformSupported(int platform) { return platform == GLFW_PLATFORM_NULL; }

// ---- Monitor (one: the phone screen) --------------------------------------------------------
static int monitor_token;
static void *monitor_list[1] = {&monitor_token};
API void **glfwGetMonitors(int *count) { if (count) *count = 1; return monitor_list; }
API void *glfwGetPrimaryMonitor(void) { return &monitor_token; }
API void glfwGetMonitorPos(void *m, int *x, int *y) { (void)m; if (x) *x = 0; if (y) *y = 0; }
API void glfwGetMonitorWorkarea(void *m, int *x, int *y, int *w, int *h) {
    (void)m;
    if (x) *x = 0;
    if (y) *y = 0;
    if (w) *w = g.mode.width;
    if (h) *h = g.mode.height;
}
API void glfwGetMonitorPhysicalSize(void *m, int *w, int *h) { (void)m; if (w) *w = 150; if (h) *h = 70; }
API void glfwGetMonitorContentScale(void *m, float *x, float *y) { (void)m; if (x) *x = 1; if (y) *y = 1; }
API const char *glfwGetMonitorName(void *m) { (void)m; return "Android display"; }
API void glfwSetMonitorUserPointer(void *m, void *p) { (void)m; g.monitor_user = p; }
API void *glfwGetMonitorUserPointer(void *m) { (void)m; return g.monitor_user; }
API monitorfun glfwSetMonitorCallback(monitorfun cb) { monitorfun o = g.monitor_cb; g.monitor_cb = cb; return o; }
API const VidMode *glfwGetVideoModes(void *m, int *count) { (void)m; if (count) *count = 1; return &g.mode; }
API const VidMode *glfwGetVideoMode(void *m) { (void)m; return &g.mode; }
API void glfwSetGamma(void *m, float gamma) { (void)m; (void)gamma; }
API const void *glfwGetGammaRamp(void *m) { (void)m; error(GLFW_FEATURE_UNAVAILABLE, "no gamma ramps on Android"); return NULL; }
API void glfwSetGammaRamp(void *m, const void *ramp) { (void)m; (void)ramp; }

// ---- Window ---------------------------------------------------------------------------------
API void glfwDefaultWindowHints(void) { default_hints(); }
API void glfwWindowHint(int hint, int value) {
    switch (hint) {
    case GLFW_CLIENT_API: g.h_client_api = value; break;
    case GLFW_CONTEXT_VERSION_MAJOR: g.h_major = value; break;
    case GLFW_CONTEXT_VERSION_MINOR: g.h_minor = value; break;
    case GLFW_OPENGL_PROFILE: g.h_profile = value; break;
    case GLFW_OPENGL_FORWARD_COMPAT: g.h_forward = value; break;
    case GLFW_CONTEXT_DEBUG: g.h_debug = value; break;
    case GLFW_DEPTH_BITS: g.h_depth = value; break;
    case GLFW_STENCIL_BITS: g.h_stencil = value; break;
    case GLFW_ALPHA_BITS: g.h_alpha = value; break;
    case GLFW_SAMPLES: g.h_samples = value; break;
    default: break;  // window decoration, position, etc. mean nothing full-screen
    }
}
API void glfwWindowHintString(int hint, const char *value) { (void)hint; (void)value; }

// The framebuffer size for the current surface and render scale.
static void target_size(int *w, int *h) {
    pthread_mutex_lock(&lock);
    int sw = surface_w > 0 ? surface_w : g.mode.width, sh = surface_h > 0 ? surface_h : g.mode.height;
    float s = render_scale;
    pthread_mutex_unlock(&lock);
    *w = (int)lroundf(sw * s);
    *h = (int)lroundf(sh * s);
    if (*w < 1) *w = 1;
    if (*h < 1) *h = 1;
}

static EGLSurface make_pbuffer(Window *w) {
    EGLint attrs[] = {EGL_WIDTH, w->width, EGL_HEIGHT, w->height, EGL_NONE};
    return egl.CreatePbufferSurface(g.display, w->config, attrs);
}

static void load_gl(void) {
#define GLSYM(n) (*(void **)&gl.n = egl.GetProcAddress("gl" #n))
    GLSYM(ReadPixels); GLSYM(GetIntegerv); GLSYM(PixelStorei); GLSYM(BindFramebuffer);
    GLSYM(BindBuffer); GLSYM(ReadBuffer); GLSYM(GetString); GLSYM(GetStringi);
#undef GLSYM
}

// The game asked for an OpenGL version the driver doesn't offer: say in the log what it does
// offer, so a failed start on a player's device can be told apart from a broken install.
static void report_best_gl(EGLConfig config) {
    static const int core[][2] = {{4, 6}, {4, 5}, {4, 3}, {4, 1}, {4, 0}, {3, 3}, {3, 2}};
    static const int old[][2] = {{3, 1}, {3, 0}, {2, 1}, {2, 0}, {1, 0}};
    for (size_t i = 0; i < sizeof core / sizeof *core + sizeof old / sizeof *old; i++) {
        int is_core = i < sizeof core / sizeof *core;
        const int *v = is_core ? core[i] : old[i - sizeof core / sizeof *core];
        EGLint attrs[] = {EGL_CONTEXT_MAJOR_VERSION, v[0], EGL_CONTEXT_MINOR_VERSION, v[1],
                          is_core ? EGL_CONTEXT_OPENGL_PROFILE_MASK : EGL_NONE,
                          EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT, EGL_NONE};
        EGLContext c = egl.CreateContext(g.display, config, NULL, attrs);
        if (!c) continue;
        egl.DestroyContext(g.display, c);
        const char *forced = getenv("MESA_GL_VERSION_OVERRIDE");
        LOG("this device's driver offers OpenGL %d.%d%s at most; the game asked for %d.%d%s", v[0], v[1],
            is_core ? " core" : "", g.h_major, g.h_minor,
            forced ? "" : " (the launcher starts it once more with the OpenGL version forced)");
        // Tell the launcher (see arctic_runtime.c). With the version already forced, a second
        // try wouldn't change anything.
        const char *retry = getenv("ARCTIC_GL_RETRY_FILE");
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

API void *glfwCreateWindow(int width, int height, const char *title, void *monitor, void *share) {
    (void)width; (void)height; (void)monitor;
    if (!g.initialized) { error(GLFW_NOT_INITIALIZED, "glfwInit not called"); return NULL; }
    if (g.window) { error(GLFW_PLATFORM_ERROR, "only one window on Android"); return NULL; }
    if (g.h_client_api == GLFW_NO_API) { error(GLFW_API_UNAVAILABLE, "no-API windows are unsupported"); return NULL; }
    int es = g.h_client_api == GLFW_OPENGL_ES_API;
    if (!egl.BindAPI(es ? EGL_OPENGL_ES_API : EGL_OPENGL_API)) {
        error(GLFW_API_UNAVAILABLE, "eglBindAPI failed: 0x%x", egl.GetError());
        return NULL;
    }
    EGLint cfg_attrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, es ? EGL_OPENGL_ES3_BIT : EGL_OPENGL_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, g.h_alpha > 0 ? 8 : 0,
        EGL_DEPTH_SIZE, g.h_depth, EGL_STENCIL_SIZE, g.h_stencil,
        EGL_NONE};
    Window *w = calloc(1, sizeof *w);
    EGLint n = 0;
    if (!egl.ChooseConfig(g.display, cfg_attrs, &w->config, 1, &n) || n < 1) {
        error(GLFW_FEATURE_UNAVAILABLE, "no EGL config for a %s pbuffer", es ? "GLES" : "GL");
        free(w);
        return NULL;
    }
    EGLint ctx_attrs[16], i = 0;
    ctx_attrs[i++] = EGL_CONTEXT_MAJOR_VERSION; ctx_attrs[i++] = g.h_major;
    ctx_attrs[i++] = EGL_CONTEXT_MINOR_VERSION; ctx_attrs[i++] = g.h_minor;
    if (!es && (g.h_major > 3 || (g.h_major == 3 && g.h_minor >= 2))) {
        ctx_attrs[i++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
        ctx_attrs[i++] = g.h_profile == GLFW_OPENGL_COMPAT_PROFILE
                             ? EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT
                             : EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT;
    }
    EGLint flags = (!es && g.h_forward ? EGL_CONTEXT_OPENGL_FORWARD_COMPATIBLE_BIT_KHR : 0) |
                   (g.h_debug ? EGL_CONTEXT_OPENGL_DEBUG_BIT_KHR : 0);
    if (flags) { ctx_attrs[i++] = EGL_CONTEXT_FLAGS_KHR; ctx_attrs[i++] = flags; }
    ctx_attrs[i] = EGL_NONE;
    Window *shared = share;
    w->context = egl.CreateContext(g.display, w->config, shared ? shared->context : NULL, ctx_attrs);
    if (!w->context) {
        EGLint why = egl.GetError();
        if (!es) report_best_gl(w->config);
        error(GLFW_VERSION_UNAVAILABLE, "no GL %d.%d context: 0x%x", g.h_major, g.h_minor, why);
        free(w);
        return NULL;
    }
    target_size(&w->width, &w->height);
    w->pbuffer = make_pbuffer(w);
    if (!w->pbuffer) {
        error(GLFW_PLATFORM_ERROR, "eglCreatePbufferSurface failed: 0x%x", egl.GetError());
        egl.DestroyContext(g.display, w->context);
        free(w);
        return NULL;
    }
    pthread_mutex_lock(&lock);
    surface_changed = 0;
    pthread_mutex_unlock(&lock);
    w->cursor_mode = GLFW_CURSOR_NORMAL;
    w->focused = 1;
    snprintf(w->title, sizeof w->title, "%s", title ? title : "");
    g.window = w;
    LOG("window %dx%d, GL %d.%d profile 0x%x", w->width, w->height, g.h_major, g.h_minor, g.h_profile);
    return w;
}

API void glfwDestroyWindow(void *win) {
    Window *w = win;
    if (!w) return;
    if (current == w) { egl.MakeCurrent(g.display, NULL, NULL, NULL); current = NULL; }
    egl.DestroySurface(g.display, w->pbuffer);
    egl.DestroyContext(g.display, w->context);
    if (g.window == w) g.window = NULL;
    free(w);
}

API int glfwWindowShouldClose(void *w) { return ((Window *)w)->should_close; }
API void glfwSetWindowShouldClose(void *w, int v) { ((Window *)w)->should_close = v; }
API void glfwSetWindowTitle(void *w, const char *t) { snprintf(((Window *)w)->title, 256, "%s", t ? t : ""); }
API const char *glfwGetWindowTitle(void *w) { return ((Window *)w)->title; }
API void glfwSetWindowIcon(void *w, int n, const void *images) { (void)w; (void)n; (void)images; }
API void glfwGetWindowPos(void *w, int *x, int *y) { (void)w; if (x) *x = 0; if (y) *y = 0; }
API void glfwSetWindowPos(void *w, int x, int y) { (void)w; (void)x; (void)y; }
API void glfwGetWindowSize(void *win, int *w, int *h) { Window *x = win; if (w) *w = x->width; if (h) *h = x->height; }
API void glfwSetWindowSizeLimits(void *w, int a, int b, int c, int d) { (void)w; (void)a; (void)b; (void)c; (void)d; }
API void glfwSetWindowAspectRatio(void *w, int n, int d) { (void)w; (void)n; (void)d; }
API void glfwSetWindowSize(void *w, int width, int height) { (void)w; (void)width; (void)height; }
API void glfwGetFramebufferSize(void *win, int *w, int *h) { glfwGetWindowSize(win, w, h); }
API void glfwGetWindowFrameSize(void *w, int *l, int *t, int *r, int *b) {
    (void)w;
    if (l) *l = 0;
    if (t) *t = 0;
    if (r) *r = 0;
    if (b) *b = 0;
}
API void glfwGetWindowContentScale(void *w, float *x, float *y) { (void)w; if (x) *x = 1; if (y) *y = 1; }
API float glfwGetWindowOpacity(void *w) { (void)w; return 1.0f; }
API void glfwSetWindowOpacity(void *w, float o) { (void)w; (void)o; }
API void glfwIconifyWindow(void *w) { (void)w; }
API void glfwRestoreWindow(void *w) { (void)w; }
API void glfwMaximizeWindow(void *w) { (void)w; }
API void glfwShowWindow(void *w) { (void)w; }
API void glfwHideWindow(void *w) { (void)w; }
API void glfwFocusWindow(void *w) { (void)w; }
API void glfwRequestWindowAttention(void *w) { (void)w; }
API void *glfwGetWindowMonitor(void *w) { (void)w; return &monitor_token; }
API void glfwSetWindowMonitor(void *w, void *m, int x, int y, int width, int height, int rate) {
    (void)w; (void)m; (void)x; (void)y; (void)width; (void)height; (void)rate;
}
API int glfwGetWindowAttrib(void *win, int attrib) {
    Window *w = win;
    switch (attrib) {
    case GLFW_FOCUSED: return w->focused;
    case GLFW_VISIBLE: case GLFW_HOVERED: case GLFW_MAXIMIZED: return GLFW_TRUE;
    case GLFW_ICONIFIED: case GLFW_RESIZABLE: case GLFW_DECORATED: return GLFW_FALSE;
    case GLFW_CLIENT_API: return g.h_client_api;
    case GLFW_CONTEXT_VERSION_MAJOR: return g.h_major;
    case GLFW_CONTEXT_VERSION_MINOR: return g.h_minor;
    case GLFW_OPENGL_PROFILE: return g.h_profile;
    case GLFW_OPENGL_FORWARD_COMPAT: return g.h_forward;
    case GLFW_CONTEXT_CREATION_API: return GLFW_EGL_CONTEXT_API;
    case GLFW_DOUBLEBUFFER: return GLFW_TRUE;
    default: return 0;
    }
}
API void glfwSetWindowAttrib(void *w, int a, int v) { (void)w; (void)a; (void)v; }
API void glfwSetWindowUserPointer(void *w, void *p) { ((Window *)w)->user = p; }
API void *glfwGetWindowUserPointer(void *w) { return ((Window *)w)->user; }

#define SETCB(name, field, type)                                     \
    API type name(void *win, type cb) {                              \
        Window *w = win;                                             \
        type old = w->field;                                         \
        w->field = cb;                                               \
        return old;                                                  \
    }
SETCB(glfwSetWindowPosCallback, pos_cb, win2i)
SETCB(glfwSetWindowSizeCallback, size_cb, win2i)
SETCB(glfwSetWindowCloseCallback, close_cb, win0)
SETCB(glfwSetWindowRefreshCallback, refresh_cb, win0)
SETCB(glfwSetWindowFocusCallback, focus_cb, win1i)
SETCB(glfwSetWindowIconifyCallback, iconify_cb, win1i)
SETCB(glfwSetWindowMaximizeCallback, maximize_cb, win1i)
SETCB(glfwSetFramebufferSizeCallback, fbsize_cb, win2i)
SETCB(glfwSetWindowContentScaleCallback, scale_cb, win2f)
SETCB(glfwSetKeyCallback, key_cb, keyfun)
SETCB(glfwSetCharCallback, char_cb, charfun)
SETCB(glfwSetCharModsCallback, charmods_cb, charmodsfun)
SETCB(glfwSetMouseButtonCallback, button_cb, buttonfun)
SETCB(glfwSetCursorPosCallback, cursor_cb, win2d)
SETCB(glfwSetCursorEnterCallback, enter_cb, win1i)
SETCB(glfwSetScrollCallback, scroll_cb, win2d)
SETCB(glfwSetDropCallback, drop_cb, dropfun)
SETCB(glfwSetPreeditCallback, preedit_cb, preeditfun)
SETCB(glfwSetIMEStatusCallback, imestatus_cb, imestatusfun)
SETCB(glfwSetPreeditCandidateCallback, preeditcand_cb, preeditcandfun)
// No IME composition on Android yet (soft-keyboard text arrives as characters): the callbacks
// are accepted and never called, and there is no candidate list or caret rectangle.
API void glfwSetPreeditCursorRectangle(void *win, int x, int y, int w, int h) { (void)win; (void)x; (void)y; (void)w; (void)h; }
API void glfwGetPreeditCursorRectangle(void *win, int *x, int *y, int *w, int *h) {
    (void)win;
    if (x) *x = 0;
    if (y) *y = 0;
    if (w) *w = 0;
    if (h) *h = 0;
}
API void glfwResetPreeditText(void *win) { (void)win; }
API unsigned int *glfwGetPreeditCandidate(void *win, int index, int *text_count) {
    (void)win; (void)index;
    if (text_count) *text_count = 0;
    return NULL;
}

// ---- Events -----------------------------------------------------------------------------------
// The surface changed size (rotation, split screen) or the render scale changed: resize the
// pbuffer on the game thread and tell the game, like a window resize on desktop.
static void apply_resize(Window *w) {
    pthread_mutex_lock(&lock);
    int changed = surface_changed;
    surface_changed = 0;
    pthread_mutex_unlock(&lock);
    if (!changed) return;
    int nw, nh;
    target_size(&nw, &nh);
    g.mode.width = surface_w > 0 ? surface_w : g.mode.width;
    g.mode.height = surface_h > 0 ? surface_h : g.mode.height;
    if (nw == w->width && nh == w->height) return;
    w->width = nw;
    w->height = nh;
    EGLSurface old = w->pbuffer;
    w->pbuffer = make_pbuffer(w);
    if (current == w) egl.MakeCurrent(g.display, w->pbuffer, w->pbuffer, w->context);
    egl.DestroySurface(g.display, old);
    LOG("resized to %dx%d", nw, nh);
    if (w->size_cb) w->size_cb(w, nw, nh);
    if (w->fbsize_cb) w->fbsize_cb(w, nw, nh);
}

static float cursor_scale(void) {
    pthread_mutex_lock(&lock);
    float s = render_scale;
    pthread_mutex_unlock(&lock);
    return s;
}

static void dispatch(Window *w, Event *e) {
    // ARCTIC_GLFW_TRACE=1 (android-env.txt): every input event as the game gets it.
    static int trace = -1;
    if (trace < 0) trace = getenv("ARCTIC_GLFW_TRACE") != NULL;
    if (trace)
        LOG("event %d: %d %d %d %d %.1f %.1f (cursor %.1f,%.1f mode 0x%x, callbacks: key %d button %d cursor %d)",
            e->type, e->a, e->b, e->c, e->d, e->x, e->y, w->cx, w->cy, w->cursor_mode,
            w->key_cb != NULL, w->button_cb != NULL, w->cursor_cb != NULL);
    switch (e->type) {
    case EV_KEY:
        if (e->a >= 0 && e->a <= GLFW_KEY_LAST) w->keys[e->a] = e->c != GLFW_RELEASE;
        if (w->key_cb) w->key_cb(w, e->a, e->b, e->c, e->d);
        break;
    case EV_CHAR:
        if (w->char_cb) w->char_cb(w, (unsigned)e->a);
        if (w->charmods_cb) w->charmods_cb(w, (unsigned)e->a, e->b);
        break;
    case EV_BUTTON:
        if (e->a >= 0 && e->a <= GLFW_MOUSE_BUTTON_LAST) w->buttons[e->a] = e->b == GLFW_PRESS;
        if (w->button_cb) w->button_cb(w, e->a, e->b, e->c);
        break;
    case EV_CURSOR: {
        float s = cursor_scale();
        if (e->a) { w->cx += e->x * s; w->cy += e->y * s; }
        else { w->cx = e->x * s; w->cy = e->y * s; }
        if (w->cursor_cb) w->cursor_cb(w, w->cx, w->cy);
        break;
    }
    case EV_SCROLL:
        if (w->scroll_cb) w->scroll_cb(w, e->x, e->y);
        break;
    case EV_FOCUS:
        w->focused = e->a;
        if (w->focus_cb) w->focus_cb(w, e->a);
        break;
    case EV_CLOSE:
        w->should_close = 1;
        if (w->close_cb) w->close_cb(w);
        break;
    }
}

API void glfwPollEvents(void) {
    Window *w = g.window;
    if (!w) return;
    apply_resize(w);
    // The window is as large as the screen, whatever size the game asked for. Minecraft keeps
    // the size it asked for (854x480) until a size callback says otherwise, and places the
    // mouse by it: every tap landed somewhere else than where the finger was.
    if (!w->size_announced && w->size_cb) {
        w->size_announced = 1;
        w->size_cb(w, w->width, w->height);
        if (w->fbsize_cb) w->fbsize_cb(w, w->width, w->height);
    }
    for (;;) {
        pthread_mutex_lock(&lock);
        if (q_head == q_tail) { pthread_mutex_unlock(&lock); break; }
        Event e = queue[q_head];
        q_head = (q_head + 1) % QUEUE_SIZE;
        pthread_mutex_unlock(&lock);
        dispatch(w, &e);
    }
}
API void glfwWaitEvents(void) { usleep(5000); glfwPollEvents(); }
API void glfwWaitEventsTimeout(double t) { usleep((useconds_t)(fmin(t, 0.01) * 1e6)); glfwPollEvents(); }
API void glfwPostEmptyEvent(void) {}

// ---- Input ----------------------------------------------------------------------------------
API int glfwGetInputMode(void *win, int mode) {
    Window *w = win;
    switch (mode) {
    case GLFW_CURSOR: return w->cursor_mode;
    case GLFW_STICKY_KEYS: return w->sticky_keys;
    case GLFW_STICKY_MOUSE_BUTTONS: return w->sticky_buttons;
    case GLFW_LOCK_KEY_MODS: return w->lock_mods;
    case GLFW_RAW_MOUSE_MOTION: return w->raw_motion;
    case GLFW_UNLIMITED_MOUSE_BUTTONS: return w->unlimited_buttons;
    case GLFW_IME: return w->ime;
    default: error(GLFW_INVALID_ENUM, "input mode 0x%x", mode); return 0;
    }
}
API void glfwSetInputMode(void *win, int mode, int value) {
    Window *w = win;
    switch (mode) {
    case GLFW_CURSOR: w->cursor_mode = value; break;
    case GLFW_STICKY_KEYS: w->sticky_keys = value; break;
    case GLFW_STICKY_MOUSE_BUTTONS: w->sticky_buttons = value; break;
    case GLFW_LOCK_KEY_MODS: w->lock_mods = value; break;
    case GLFW_RAW_MOUSE_MOTION: w->raw_motion = value; break;
    case GLFW_UNLIMITED_MOUSE_BUTTONS: w->unlimited_buttons = value; break;
    case GLFW_IME: w->ime = value; break;
    default: error(GLFW_INVALID_ENUM, "input mode 0x%x", mode);
    }
}
API int glfwRawMouseMotionSupported(void) { return GLFW_TRUE; }
API const char *glfwGetKeyName(int key, int scancode) {
    (void)scancode;
    static char name[2];
    if ((key >= 'A' && key <= 'Z')) { name[0] = (char)(key - 'A' + 'a'); return name; }
    if ((key >= '0' && key <= '9') || (key >= 39 && key <= 96 && key != 32)) { name[0] = (char)key; return name; }
    return NULL;
}
API int glfwGetKeyScancode(int key) { return key; }
API int glfwGetKey(void *w, int key) { return key >= 0 && key <= GLFW_KEY_LAST && ((Window *)w)->keys[key]; }
API int glfwGetMouseButton(void *w, int b) { return b >= 0 && b <= GLFW_MOUSE_BUTTON_LAST && ((Window *)w)->buttons[b]; }
API void glfwGetCursorPos(void *win, double *x, double *y) { Window *w = win; if (x) *x = w->cx; if (y) *y = w->cy; }
API void glfwSetCursorPos(void *win, double x, double y) { Window *w = win; w->cx = x; w->cy = y; }
static int cursor_token;
API void *glfwCreateCursor(const void *image, int x, int y) { (void)image; (void)x; (void)y; return &cursor_token; }
API void *glfwCreateStandardCursor(int shape) { (void)shape; return &cursor_token; }
API void glfwDestroyCursor(void *c) { (void)c; }
API void glfwSetCursor(void *w, void *c) { (void)w; (void)c; }

// Joysticks: none yet (a gamepad mapping is later work).
API int glfwJoystickPresent(int j) { (void)j; return GLFW_FALSE; }
API const float *glfwGetJoystickAxes(int j, int *n) { (void)j; if (n) *n = 0; return NULL; }
API const unsigned char *glfwGetJoystickButtons(int j, int *n) { (void)j; if (n) *n = 0; return NULL; }
API const unsigned char *glfwGetJoystickHats(int j, int *n) { (void)j; if (n) *n = 0; return NULL; }
API const char *glfwGetJoystickName(int j) { (void)j; return NULL; }
API const char *glfwGetJoystickGUID(int j) { (void)j; return NULL; }
API void glfwSetJoystickUserPointer(int j, void *p) { (void)j; (void)p; }
API void *glfwGetJoystickUserPointer(int j) { (void)j; return NULL; }
API int glfwJoystickIsGamepad(int j) { (void)j; return GLFW_FALSE; }
API joystickfun glfwSetJoystickCallback(joystickfun cb) { joystickfun o = g.joystick_cb; g.joystick_cb = cb; return o; }
API int glfwUpdateGamepadMappings(const char *s) { (void)s; return GLFW_TRUE; }
API const char *glfwGetGamepadName(int j) { (void)j; return NULL; }
API int glfwGetGamepadState(int j, void *state) { (void)j; (void)state; return GLFW_FALSE; }

API void glfwSetClipboardString(void *w, const char *s) {
    (void)w;
    pthread_mutex_lock(&lock);
    free(g.clipboard);
    g.clipboard = s ? strdup(s) : NULL;
    pthread_mutex_unlock(&lock);
}
API const char *glfwGetClipboardString(void *w) { (void)w; return g.clipboard ? g.clipboard : ""; }

API double glfwGetTime(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9 - g.time_offset;
}
API void glfwSetTime(double t) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    g.time_offset = ts.tv_sec + ts.tv_nsec / 1e9 - t;
}
API uint64_t glfwGetTimerValue(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}
API uint64_t glfwGetTimerFrequency(void) { return 1000000000ull; }

// ---- Context --------------------------------------------------------------------------------
API void glfwMakeContextCurrent(void *win) {
    Window *w = win;
    if (w) {
        if (!egl.MakeCurrent(g.display, w->pbuffer, w->pbuffer, w->context)) {
            error(GLFW_PLATFORM_ERROR, "eglMakeCurrent failed: 0x%x", egl.GetError());
            return;
        }
        if (!gl.ReadPixels) {
            load_gl();
            LOG("GL renderer: %s, version: %s", gl.GetString ? (const char *)gl.GetString(GL_RENDERER) : "?",
                gl.GetString ? (const char *)gl.GetString(GL_VERSION) : "?");
        }
    } else {
        egl.MakeCurrent(g.display, NULL, NULL, NULL);
    }
    current = w;
}
API void *glfwGetCurrentContext(void) { return current; }
API void glfwSwapInterval(int interval) { g.swap_interval = interval; }

// A test hook: ARCTIC_GLFW_DUMP=<dir>:<frame>[,<frame>...] writes those frames as PPM files.
static void maybe_dump(Window *w, long frame) {
    const char *spec = getenv("ARCTIC_GLFW_DUMP");
    if (!spec) return;
    const char *colon = strrchr(spec, ':');
    if (!colon) return;
    int match = 0;
    for (const char *p = colon + 1; *p;) {
        char *end;
        long f = strtol(p, &end, 10);
        if (end == p) break;
        if (f == frame) match = 1;
        p = *end == ',' ? end + 1 : end;
    }
    if (!match) return;
    size_t n = (size_t)w->width * w->height * 4;
    unsigned char *px = malloc(n);
    if (!px) return;
    gl.PixelStorei(GL_PACK_ALIGNMENT, 1);
    gl.PixelStorei(GL_PACK_ROW_LENGTH, 0);
    gl.ReadPixels(0, 0, w->width, w->height, GL_RGBA, GL_UNSIGNED_BYTE, px);
    char path[512];
    snprintf(path, sizeof path, "%.*s/frame-%ld.ppm", (int)(colon - spec), spec, frame);
    FILE *f = fopen(path, "wb");
    if (f) {
        fprintf(f, "P6\n%d %d\n255\n", w->width, w->height);
        for (int y = w->height - 1; y >= 0; y--)
            for (int x = 0; x < w->width; x++) fwrite(px + ((size_t)y * w->width + x) * 4, 1, 3, f);
        fclose(f);
        LOG("dumped %s", path);
    }
    free(px);
}

API void glfwSwapBuffers(void *win) {
    Window *w = win;
    if (!w || !gl.ReadPixels) return;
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
    if (nw) ANativeWindow_acquire(nw);
    pthread_mutex_unlock(&lock);
    if (nw) {
        // GL rows are bottom-up; the compositor flips them for free.
        ANativeWindow_setBuffersGeometry(nw, w->width, w->height, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM);
        ANativeWindow_setBuffersTransform(nw, ANATIVEWINDOW_TRANSFORM_MIRROR_VERTICAL);
        ANativeWindow_Buffer buf;
        if (ANativeWindow_lock(nw, &buf, NULL) == 0) {
            if (buf.width == w->width && buf.height == w->height) {
                gl.PixelStorei(GL_PACK_ALIGNMENT, 4);
                gl.PixelStorei(GL_PACK_ROW_LENGTH, buf.stride);
                gl.ReadPixels(0, 0, w->width, w->height, GL_RGBA, GL_UNSIGNED_BYTE, buf.bits);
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
}

API int glfwExtensionSupported(const char *ext) {
    if (!current || !gl.GetStringi) return GLFW_FALSE;
    GLint n = 0;
    gl.GetIntegerv(GL_NUM_EXTENSIONS, &n);
    for (GLint i = 0; i < n; i++) {
        const char *e = (const char *)gl.GetStringi(GL_EXTENSIONS, (GLuint)i);
        if (e && !strcmp(e, ext)) return GLFW_TRUE;
    }
    return GLFW_FALSE;
}
API void *glfwGetProcAddress(const char *name) { return egl.lib ? egl.GetProcAddress(name) : NULL; }

// LWJGL's GL.create() finds GL functions through glXGetProcAddress on Linux. Point
// -Dorg.lwjgl.opengl.libname at this library and it gets Mesa's EGL loader instead.
API void *glXGetProcAddress(const char *name) {
    if (!load_egl()) return NULL;
    return egl.GetProcAddress(name);
}
API void *glXGetProcAddressARB(const char *name) { return glXGetProcAddress(name); }
