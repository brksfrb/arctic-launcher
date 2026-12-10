// LWJGL 2 on Android: the native side of our LinuxDisplay (window, context and input through
// our GLFW) and the few hand-written natives of LWJGL 2's own classes (GLContext, BufferUtils,
// AL). The per-function OpenGL and OpenAL natives are generated (gen/GenStubs.java).
// Everything here runs on the game's render thread, as LWJGL 2 requires of Display and input.
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

// ---- Our GLFW (android/native/glfw), the part used here, looked up when LWJGL starts ----------
typedef struct { int width, height, red, green, blue, refresh; } VidMode;
static int (*glfwInit)(void);
static void *(*glfwGetPrimaryMonitor)(void);
static const VidMode *(*glfwGetVideoMode)(void *monitor);
static void (*glfwDefaultWindowHints)(void);
static void *(*glfwCreateWindow)(int width, int height, const char *title, void *monitor, void *share);
static void (*glfwDestroyWindow)(void *window);
static void (*glfwMakeContextCurrent)(void *window);
static void *(*glfwGetCurrentContext)(void);
static void (*glfwSwapBuffers)(void *window);
static void (*glfwSwapInterval)(int interval);
static void (*glfwPollEvents)(void);
static void (*glfwGetFramebufferSize)(void *window, int *width, int *height);
static int (*glfwGetWindowAttrib)(void *window, int attrib);
static int (*glfwWindowShouldClose)(void *window);
static void (*glfwSetWindowShouldClose)(void *window, int value);
static void (*glfwSetWindowTitle)(void *window, const char *title);
static void (*glfwSetInputMode)(void *window, int mode, int value);
static void (*glfwSetCursorPos)(void *window, double x, double y);
static void (*glfwGetCursorPos)(void *window, double *x, double *y);
static void *(*glfwGetProcAddress)(const char *name);
static void *(*glfwSetKeyCallback)(void *window, void (*cb)(void *, int, int, int, int));
static void *(*glfwSetCharCallback)(void *window, void (*cb)(void *, unsigned int));
static void *(*glfwSetMouseButtonCallback)(void *window, void (*cb)(void *, int, int, int));
static void *(*glfwSetCursorPosCallback)(void *window, void (*cb)(void *, double, double));
static void *(*glfwSetScrollCallback)(void *window, void (*cb)(void *, double, double));

// Our GLFW is already in the process (the runtime loads it by path before the game starts):
// opening the same file again gives that instance. It sits one folder above this library.
static int load_glfw(void) {
    if (glfwInit) return 1;
    Dl_info info;
    if (!dladdr((void *)&load_glfw, &info) || !info.dli_fname) return 0;
    char path[1024];
    snprintf(path, sizeof path, "%s", info.dli_fname);
    for (int i = 0; i < 2; i++) {
        char *slash = strrchr(path, '/');
        if (!slash) return 0;
        *slash = 0;
    }
    size_t n = strlen(path);
    snprintf(path + n, sizeof path - n, "/libglfw.so");
    void *lib = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        fprintf(stderr, "[Arctic LWJGL 2] %s\n", dlerror());
        return 0;
    }
    int ok = 1;
#define SYM(name) ok &= (*(void **)&name = dlsym(lib, #name)) != NULL
    SYM(glfwInit);
    SYM(glfwGetPrimaryMonitor);
    SYM(glfwGetVideoMode);
    SYM(glfwDefaultWindowHints);
    SYM(glfwCreateWindow);
    SYM(glfwDestroyWindow);
    SYM(glfwMakeContextCurrent);
    SYM(glfwGetCurrentContext);
    SYM(glfwSwapBuffers);
    SYM(glfwSwapInterval);
    SYM(glfwPollEvents);
    SYM(glfwGetFramebufferSize);
    SYM(glfwGetWindowAttrib);
    SYM(glfwWindowShouldClose);
    SYM(glfwSetWindowShouldClose);
    SYM(glfwSetWindowTitle);
    SYM(glfwSetInputMode);
    SYM(glfwSetCursorPos);
    SYM(glfwGetCursorPos);
    SYM(glfwGetProcAddress);
    SYM(glfwSetKeyCallback);
    SYM(glfwSetCharCallback);
    SYM(glfwSetMouseButtonCallback);
    SYM(glfwSetCursorPosCallback);
    SYM(glfwSetScrollCallback);
#undef SYM
    if (!ok) {
        fprintf(stderr, "[Arctic LWJGL 2] %s lacks a GLFW function\n", path);
        *(void **)&glfwInit = NULL;
    }
    return ok;
}

#define GLFW_FOCUSED 0x00020001
#define GLFW_CURSOR 0x00033001
#define GLFW_CURSOR_NORMAL 0x00034001
#define GLFW_CURSOR_DISABLED 0x00034003
#define GLFW_RELEASE 0
#define GLFW_REPEAT 2

#define QUEUE 256
#define KEYS 256
#define BUTTONS 8

typedef struct { int key, state, character, repeat; int64_t nanos; } KeyEvent;
typedef struct { int button, state, x, y, wheel; int64_t nanos; } MouseEvent;

static void *window;
static KeyEvent key_queue[QUEUE];
static int key_head, key_count;
static MouseEvent mouse_queue[QUEUE];
static int mouse_head, mouse_count;
static unsigned char key_down[KEYS];
static unsigned char button_down[BUTTONS];
static int grabbed;
static double last_x, last_y;      // the cursor at the last move (GLFW coordinates, y down)
static double pending_dx, pending_dy; // movement no event or poll has taken yet (fractions)
static int poll_dx, poll_dy, poll_wheel;

static int64_t now_nanos(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

static jlong pack(int width, int height) { return ((jlong)width << 32) | (uint32_t)height; }

static int window_height(void) {
    int w = 0, h = 0;
    if (window) glfwGetFramebufferSize(window, &w, &h);
    return h;
}

// GLFW key codes to LWJGL 2's (keyboard scan codes).
static int lwjgl_key(int key) {
    static const unsigned char letters[26] = {30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
                                              49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44};
    if (key >= 'A' && key <= 'Z') return letters[key - 'A'];
    if (key >= '1' && key <= '9') return 2 + key - '1';
    if (key >= 290 && key <= 299) return 59 + key - 290; // F1-F10
    if (key >= 302 && key <= 307) return 100 + key - 302; // F13-F18
    switch (key) {
    case '0': return 11;
    case 32: return 57;   // space
    case 39: return 40;   // apostrophe
    case 44: return 51;   // comma
    case 45: return 12;   // minus
    case 46: return 52;   // period
    case 47: return 53;   // slash
    case 59: return 39;   // semicolon
    case 61: return 13;   // equals
    case 91: return 26;   // left bracket
    case 92: return 43;   // backslash
    case 93: return 27;   // right bracket
    case 96: return 41;   // grave
    case 256: return 1;   // escape
    case 257: return 28;  // return
    case 258: return 15;  // tab
    case 259: return 14;  // backspace
    case 260: return 210; // insert
    case 261: return 211; // delete
    case 262: return 205; // right
    case 263: return 203; // left
    case 264: return 208; // down
    case 265: return 200; // up
    case 266: return 201; // page up
    case 267: return 209; // page down
    case 268: return 199; // home
    case 269: return 207; // end
    case 280: return 58;  // caps lock
    case 281: return 70;  // scroll lock
    case 282: return 69;  // num lock
    case 283: return 183; // print screen
    case 284: return 197; // pause
    case 300: return 87;  // F11
    case 301: return 88;  // F12
    case 320: return 82;  // numpad 0
    case 321: return 79;
    case 322: return 80;
    case 323: return 81;
    case 324: return 75;
    case 325: return 76;
    case 326: return 77;
    case 327: return 71;
    case 328: return 72;
    case 329: return 73;
    case 330: return 83;  // numpad decimal
    case 331: return 181; // numpad divide
    case 332: return 55;  // numpad multiply
    case 333: return 74;  // numpad subtract
    case 334: return 78;  // numpad add
    case 335: return 156; // numpad enter
    case 336: return 141; // numpad equals
    case 340: return 42;  // left shift
    case 341: return 29;  // left control
    case 342: return 56;  // left alt
    case 343: return 219; // left meta
    case 344: return 54;  // right shift
    case 345: return 157; // right control
    case 346: return 184; // right alt
    case 347: return 220; // right meta
    case 348: return 221; // menu
    default: return 0;
    }
}

static KeyEvent *push_key(void) {
    if (key_count == QUEUE) { key_head = (key_head + 1) % QUEUE; key_count--; }
    KeyEvent *e = &key_queue[(key_head + key_count++) % QUEUE];
    memset(e, 0, sizeof *e);
    e->nanos = now_nanos();
    return e;
}

static MouseEvent *push_mouse(void) {
    if (mouse_count == QUEUE) { mouse_head = (mouse_head + 1) % QUEUE; mouse_count--; }
    MouseEvent *e = &mouse_queue[(mouse_head + mouse_count++) % QUEUE];
    memset(e, 0, sizeof *e);
    e->button = -1;
    e->nanos = now_nanos();
    return e;
}

static void on_key(void *w, int key, int scancode, int action, int mods) {
    (void)w; (void)scancode; (void)mods;
    int code = lwjgl_key(key);
    if (!code) return;
    key_down[code] = action != GLFW_RELEASE;
    KeyEvent *e = push_key();
    e->key = code;
    e->state = action != GLFW_RELEASE;
    e->repeat = action == GLFW_REPEAT;
}

// LWJGL 2 reports a typed character with its key press. GLFW sends the character after the
// key: it joins the press when that one is still waiting; text without a key (the soft
// keyboard) becomes an event with key 0, which Minecraft takes as typed text.
static void on_char(void *w, unsigned int codepoint) {
    (void)w;
    if (codepoint > 0xffff) return; // LWJGL 2 characters are 16 bits
    if (key_count > 0) {
        KeyEvent *last = &key_queue[(key_head + key_count - 1) % QUEUE];
        if (last->key && last->state && !last->character) {
            last->character = (int)codepoint;
            return;
        }
    }
    KeyEvent *e = push_key();
    e->state = 1;
    e->character = (int)codepoint;
}

// Where an event happened: the position (y up, as LWJGL counts), or zero movement when the
// mouse is grabbed (movement has its own events).
static void event_position(MouseEvent *e) {
    if (grabbed) return;
    e->x = (int)last_x;
    e->y = window_height() - 1 - (int)last_y;
}

static void on_button(void *w, int button, int action, int mods) {
    (void)w; (void)mods;
    if (button < 0 || button >= BUTTONS) return;
    button_down[button] = action != GLFW_RELEASE;
    MouseEvent *e = push_mouse();
    e->button = button;
    e->state = action != GLFW_RELEASE;
    event_position(e);
}

static void on_cursor(void *w, double x, double y) {
    (void)w;
    if (grabbed) {
        pending_dx += x - last_x;
        pending_dy += last_y - y; // y up
        int dx = (int)pending_dx, dy = (int)pending_dy;
        if (dx || dy) {
            pending_dx -= dx;
            pending_dy -= dy;
            poll_dx += dx;
            poll_dy += dy;
            MouseEvent *e = push_mouse();
            e->x = dx;
            e->y = dy;
        }
        last_x = x;
        last_y = y;
        return;
    }
    last_x = x;
    last_y = y;
    event_position(push_mouse());
}

static void on_scroll(void *w, double dx, double dy) {
    (void)w; (void)dx;
    int wheel = (int)(dy * 120);
    if (!wheel) return;
    poll_wheel += wheel;
    MouseEvent *e = push_mouse();
    e->wheel = wheel;
    event_position(e);
}

// ARCTIC_LWJGL2_TRACE=1 (a test switch): every OpenGL and OpenAL call LWJGL 2 makes is named
// on stderr, which tells where a native crash happened.
int arctic_trace;
void arctic_trace_call(const char *name) { fprintf(stderr, "[lwjgl2] %s\n", name); }

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm; (void)reserved;
    const char *trace = getenv("ARCTIC_LWJGL2_TRACE");
    arctic_trace = trace && *trace == '1';
    return JNI_VERSION_1_6;
}

#define DISPLAY(name) Java_org_lwjgl_opengl_LinuxDisplay_##name

JNIEXPORT jlong JNICALL DISPLAY(nInit)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (!load_glfw() || !glfwInit()) return 0;
    const VidMode *mode = glfwGetVideoMode(glfwGetPrimaryMonitor());
    return mode ? pack(mode->width, mode->height) : 0;
}

JNIEXPORT jboolean JNICALL DISPLAY(nCreateWindow)(JNIEnv *env, jclass cls, jint width, jint height, jstring title) {
    (void)cls;
    if (window) return JNI_TRUE;
    // No version or profile asked for: the driver's compatibility context, which has the
    // fixed-function OpenGL these Minecraft versions draw with.
    glfwDefaultWindowHints();
    const char *text = title ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    window = glfwCreateWindow(width, height, text ? text : "Minecraft", NULL, NULL);
    if (text) (*env)->ReleaseStringUTFChars(env, title, text);
    if (!window) return JNI_FALSE;
    key_head = key_count = mouse_head = mouse_count = 0;
    memset(key_down, 0, sizeof key_down);
    memset(button_down, 0, sizeof button_down);
    grabbed = 0;
    poll_dx = poll_dy = poll_wheel = 0;
    pending_dx = pending_dy = 0;
    glfwGetCursorPos(window, &last_x, &last_y);
    glfwSetKeyCallback(window, on_key);
    glfwSetCharCallback(window, on_char);
    glfwSetMouseButtonCallback(window, on_button);
    glfwSetCursorPosCallback(window, on_cursor);
    glfwSetScrollCallback(window, on_scroll);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL DISPLAY(nDestroyWindow)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (!window) return;
    glfwDestroyWindow(window);
    window = NULL;
}

JNIEXPORT jboolean JNICALL DISPLAY(nHasWindow)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return window != NULL;
}

JNIEXPORT void JNICALL DISPLAY(nMakeCurrent)(JNIEnv *env, jclass cls, jboolean current) {
    (void)env; (void)cls;
    if (window) glfwMakeContextCurrent(current ? window : NULL);
}

JNIEXPORT jboolean JNICALL DISPLAY(nIsCurrent)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return window && glfwGetCurrentContext() == window;
}

JNIEXPORT void JNICALL DISPLAY(nSwapBuffers)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (window) glfwSwapBuffers(window);
}

JNIEXPORT void JNICALL DISPLAY(nSwapInterval)(JNIEnv *env, jclass cls, jint interval) {
    (void)env; (void)cls;
    if (window) glfwSwapInterval(interval);
}

JNIEXPORT void JNICALL DISPLAY(nPollEvents)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (window) glfwPollEvents();
}

JNIEXPORT jlong JNICALL DISPLAY(nSize)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    int w = 0, h = 0;
    if (window) glfwGetFramebufferSize(window, &w, &h);
    return pack(w, h);
}

JNIEXPORT jboolean JNICALL DISPLAY(nFocused)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return window && glfwGetWindowAttrib(window, GLFW_FOCUSED);
}

JNIEXPORT jboolean JNICALL DISPLAY(nCloseRequested)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (!window || !glfwWindowShouldClose(window)) return JNI_FALSE;
    glfwSetWindowShouldClose(window, 0);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL DISPLAY(nSetTitle)(JNIEnv *env, jclass cls, jstring title) {
    (void)cls;
    if (!window || !title) return;
    const char *text = (*env)->GetStringUTFChars(env, title, NULL);
    if (!text) return;
    glfwSetWindowTitle(window, text);
    (*env)->ReleaseStringUTFChars(env, title, text);
}

JNIEXPORT void JNICALL DISPLAY(nGrab)(JNIEnv *env, jclass cls, jboolean grab) {
    (void)env; (void)cls;
    if (!window) return;
    grabbed = grab;
    // The app's touch controls follow this mode: a world's controls or a menu's pointer.
    glfwSetInputMode(window, GLFW_CURSOR, grab ? GLFW_CURSOR_DISABLED : GLFW_CURSOR_NORMAL);
    glfwGetCursorPos(window, &last_x, &last_y);
    pending_dx = pending_dy = 0;
    poll_dx = poll_dy = 0;
}

JNIEXPORT void JNICALL DISPLAY(nSetCursor)(JNIEnv *env, jclass cls, jint x, jint y) {
    (void)env; (void)cls;
    if (!window) return;
    last_x = x;
    last_y = window_height() - 1 - y;
    glfwSetCursorPos(window, last_x, last_y);
}

JNIEXPORT jint JNICALL DISPLAY(nKeyEvents)(JNIEnv *env, jclass cls, jintArray fields, jlongArray nanos, jint max) {
    (void)cls;
    jint n = 0;
    while (n < max && key_count > 0) {
        KeyEvent *e = &key_queue[key_head];
        jint f[4] = {e->key, e->state, e->character, e->repeat};
        jlong t = e->nanos;
        (*env)->SetIntArrayRegion(env, fields, n * 4, 4, f);
        (*env)->SetLongArrayRegion(env, nanos, n, 1, &t);
        key_head = (key_head + 1) % QUEUE;
        key_count--;
        n++;
    }
    return n;
}

JNIEXPORT void JNICALL DISPLAY(nKeyStates)(JNIEnv *env, jclass cls, jbyteArray down) {
    (void)cls;
    (*env)->SetByteArrayRegion(env, down, 0, KEYS, (const jbyte *)key_down);
}

JNIEXPORT jint JNICALL DISPLAY(nMouseEvents)(JNIEnv *env, jclass cls, jintArray fields, jlongArray nanos, jint max) {
    (void)cls;
    jint n = 0;
    while (n < max && mouse_count > 0) {
        MouseEvent *e = &mouse_queue[mouse_head];
        jint f[5] = {e->button, e->state, e->x, e->y, e->wheel};
        jlong t = e->nanos;
        (*env)->SetIntArrayRegion(env, fields, n * 5, 5, f);
        (*env)->SetLongArrayRegion(env, nanos, n, 1, &t);
        mouse_head = (mouse_head + 1) % QUEUE;
        mouse_count--;
        n++;
    }
    return n;
}

JNIEXPORT void JNICALL DISPLAY(nMouseState)(JNIEnv *env, jclass cls, jintArray state) {
    (void)cls;
    jint s[3 + BUTTONS];
    if (grabbed) {
        s[0] = poll_dx;
        s[1] = poll_dy;
    } else {
        s[0] = (int)last_x;
        s[1] = window_height() - 1 - (int)last_y;
    }
    s[2] = poll_wheel;
    poll_dx = poll_dy = poll_wheel = 0;
    for (int i = 0; i < BUTTONS; i++) s[3 + i] = button_down[i];
    (*env)->SetIntArrayRegion(env, state, 0, 3 + BUTTONS, s);
}

// ---- LWJGL 2's own classes --------------------------------------------------------------------

// OpenGL functions come from Mesa through our GLFW (eglGetProcAddress).
JNIEXPORT jlong JNICALL Java_org_lwjgl_opengl_GLContext_ngetFunctionAddress(JNIEnv *env, jclass cls, jlong name) {
    (void)env; (void)cls;
    if (!load_glfw()) return 0;
    return (jlong)(intptr_t)glfwGetProcAddress((const char *)(intptr_t)name);
}
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_GLContext_nLoadOpenGLLibrary(JNIEnv *env, jclass cls) { (void)env; (void)cls; }
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_GLContext_nUnloadOpenGLLibrary(JNIEnv *env, jclass cls) { (void)env; (void)cls; }
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_GLContext_resetNativeStubs(JNIEnv *env, jclass cls, jclass which) {
    (void)env; (void)cls; (void)which;
}

JNIEXPORT void JNICALL Java_org_lwjgl_BufferUtils_zeroBuffer0(JNIEnv *env, jclass cls, jobject buffer, jlong offset, jlong size) {
    (void)cls;
    char *base = (*env)->GetDirectBufferAddress(env, buffer);
    if (base) memset(base + offset, 0, (size_t)size);
}
JNIEXPORT jlong JNICALL Java_org_lwjgl_BufferUtils_getBufferAddress(JNIEnv *env, jclass cls, jobject buffer) {
    (void)cls;
    return (jlong)(intptr_t)(*env)->GetDirectBufferAddress(env, buffer);
}

// ---- OpenGL functions LWJGL 2 doesn't pass its arguments straight on to ------------------------
// (GenStubs.BY_HAND). LWJGL packs a list of strings into one block: either each string ends
// with a NUL, or an array has their lengths. OpenGL wants an array of pointers.
static const char **split_strings(jlong block, jint count, const jint *lengths) {
    if (count <= 0) return NULL;
    const char **list = malloc((size_t)count * sizeof *list);
    const char *p = (const char *)(intptr_t)block;
    for (jint i = 0; list && i < count; i++) {
        list[i] = p;
        p += lengths ? (size_t)lengths[i] : strlen(p) + 1;
    }
    return list;
}

typedef void (*SourceFn)(jint, jint, const char **, const jint *);
#define SHADER_SOURCE(class, name)                                                                        \
    JNIEXPORT void JNICALL Java_org_lwjgl_opengl_##class##_n##name(JNIEnv *env, jclass cls, jint shader, \
                                                                    jint count, jlong string, jint length, \
                                                                    jlong function) {                      \
        (void)env; (void)cls;                                                                             \
        const char *text = (const char *)(intptr_t)string;                                                \
        ((SourceFn)(intptr_t)function)(shader, count, &text, &length);                                    \
    }                                                                                                     \
    JNIEXPORT void JNICALL Java_org_lwjgl_opengl_##class##_n##name##3(JNIEnv *env, jclass cls, jint shader, \
                                                                       jint count, jlong strings,          \
                                                                       jlong lengths, jlong function) {    \
        (void)env; (void)cls;                                                                             \
        const jint *sizes = (const jint *)(intptr_t)lengths;                                              \
        const char **list = split_strings(strings, count, sizes);                                         \
        if (!list) return;                                                                                \
        ((SourceFn)(intptr_t)function)(shader, count, list, sizes);                                       \
        free(list);                                                                                       \
    }
SHADER_SOURCE(GL20, glShaderSource)
SHADER_SOURCE(ARBShaderObjects, glShaderSourceARB)

JNIEXPORT jint JNICALL Java_org_lwjgl_opengl_GL41_nglCreateShaderProgramv(JNIEnv *env, jclass cls, jint type, jint count,
                                                                          jlong string, jlong function) {
    (void)env; (void)cls;
    const char *text = (const char *)(intptr_t)string;
    return ((jint (*)(jint, jint, const char **))(intptr_t)function)(type, count, &text);
}
JNIEXPORT jint JNICALL Java_org_lwjgl_opengl_GL41_nglCreateShaderProgramv2(JNIEnv *env, jclass cls, jint type, jint count,
                                                                           jlong strings, jlong function) {
    (void)env; (void)cls;
    const char **list = split_strings(strings, count, NULL);
    if (!list) return 0;
    jint program = ((jint (*)(jint, jint, const char **))(intptr_t)function)(type, count, list);
    free(list);
    return program;
}
JNIEXPORT jint JNICALL Java_org_lwjgl_opengl_GL41_nglCreateShaderProgramv3(JNIEnv *env, jclass cls, jint type, jint count,
                                                                           jobjectArray strings, jlong function) {
    (void)cls;
    if (count <= 0) return 0;
    const char **list = malloc((size_t)count * sizeof *list);
    if (!list) return 0;
    for (jint i = 0; i < count; i++) {
        jobject buffer = (*env)->GetObjectArrayElement(env, strings, i);
        list[i] = (*env)->GetDirectBufferAddress(env, buffer);
        (*env)->DeleteLocalRef(env, buffer);
    }
    jint program = ((jint (*)(jint, jint, const char **))(intptr_t)function)(type, count, list);
    free(list);
    return program;
}
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_GL31_nglGetUniformIndices(JNIEnv *env, jclass cls, jint program, jint count,
                                                                       jlong names, jlong indices, jlong function) {
    (void)env; (void)cls;
    const char **list = split_strings(names, count, NULL);
    if (!list) return;
    ((void (*)(jint, jint, const char **, jint *))(intptr_t)function)(program, count, list, (jint *)(intptr_t)indices);
    free(list);
}
#define FEEDBACK_VARYINGS(class, name)                                                                     \
    JNIEXPORT void JNICALL Java_org_lwjgl_opengl_##class##_n##name(JNIEnv *env, jclass cls, jint program, \
                                                                    jint count, jlong varyings, jint mode, \
                                                                    jlong function) {                      \
        (void)env; (void)cls;                                                                              \
        const char **list = split_strings(varyings, count, NULL);                                         \
        if (!list) return;                                                                                 \
        ((void (*)(jint, jint, const char **, jint))(intptr_t)function)(program, count, list, mode);       \
        free(list);                                                                                        \
    }
FEEDBACK_VARYINGS(GL30, glTransformFeedbackVaryings)
FEEDBACK_VARYINGS(EXTTransformFeedback, glTransformFeedbackVaryingsEXT)

static void compile_include(jint shader, jint count, jlong paths, const jint *lengths, jlong function) {
    const char **list = split_strings(paths, count, lengths);
    if (!list) return;
    ((SourceFn)(intptr_t)function)(shader, count, list, lengths);
    free(list);
}
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_ARBShadingLanguageInclude_nglCompileShaderIncludeARB(
    JNIEnv *env, jclass cls, jint shader, jint count, jlong paths, jlong lengths, jlong function) {
    (void)env; (void)cls; (void)lengths; // NUL-terminated paths, no lengths
    compile_include(shader, count, paths, NULL, function);
}
JNIEXPORT void JNICALL Java_org_lwjgl_opengl_ARBShadingLanguageInclude_nglCompileShaderIncludeARB2(
    JNIEnv *env, jclass cls, jint shader, jint count, jlong paths, jlong lengths, jlong function) {
    (void)env; (void)cls;
    compile_include(shader, count, paths, (const jint *)(intptr_t)lengths, function);
}

// A pointer OpenGL or OpenAL returned, as a direct buffer. `size` below zero: a C string.
// `old`: the buffer handed out for this pointer last time, reused when it still fits.
jobject arctic_buffer(JNIEnv *env, void *address, jlong size, jobject old) {
    if (!address) return NULL;
    if (size < 0) size = (jlong)strlen(address);
    if (old && (*env)->GetDirectBufferAddress(env, old) == address &&
        (*env)->GetDirectBufferCapacity(env, old) == size) {
        return old;
    }
    return (*env)->NewDirectByteBuffer(env, address, size);
}

// ---- OpenAL: the library AL.create found in org.lwjgl.librarypath (our libopenal.so) ----------
static void *openal;

void *arctic_al_function(const char *name) { return openal ? dlsym(openal, name) : NULL; }

static void throw_lwjgl(JNIEnv *env, const char *message) {
    jclass c = (*env)->FindClass(env, "org/lwjgl/LWJGLException");
    if (c) (*env)->ThrowNew(env, c, message);
}

JNIEXPORT void JNICALL Java_org_lwjgl_openal_AL_nCreate(JNIEnv *env, jclass cls, jstring path) {
    (void)cls;
    if (openal) return;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return;
    openal = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
    char message[512];
    if (!openal) snprintf(message, sizeof message, "Could not load OpenAL from %s: %s", p, dlerror());
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!openal) throw_lwjgl(env, message);
}
JNIEXPORT void JNICALL Java_org_lwjgl_openal_AL_nCreateDefault(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!openal) throw_lwjgl(env, "No default OpenAL library on Android");
}
JNIEXPORT void JNICALL Java_org_lwjgl_openal_AL_nDestroy(JNIEnv *env, jclass cls) { (void)env; (void)cls; }
JNIEXPORT void JNICALL Java_org_lwjgl_openal_AL_resetNativeStubs(JNIEnv *env, jclass cls, jclass which) {
    (void)env; (void)cls; (void)which;
}
// The generated natives look each function up when it is first called.
#define NO_STUBS(c) \
    JNIEXPORT void JNICALL Java_org_lwjgl_openal_##c##_initNativeStubs(JNIEnv *env, jclass cls) { (void)env; (void)cls; }
NO_STUBS(AL10)
NO_STUBS(AL11)
NO_STUBS(ALC10)
NO_STUBS(ALC11)
NO_STUBS(EFX10)

static jint al_by_name(JNIEnv *env, jstring name, const char *function) {
    jint (*f)(const char *) = (jint (*)(const char *))arctic_al_function(function);
    const char *n = f && name ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
    if (!n) return 0;
    jint r = f(n);
    (*env)->ReleaseStringUTFChars(env, name, n);
    return r;
}
JNIEXPORT jboolean JNICALL Java_org_lwjgl_openal_AL10_nalIsExtensionPresent(JNIEnv *env, jclass cls, jstring name) {
    (void)cls;
    // alIsExtensionPresent returns a char: only its low byte is defined.
    return (al_by_name(env, name, "alIsExtensionPresent") & 0xff) != 0;
}
JNIEXPORT jint JNICALL Java_org_lwjgl_openal_AL10_nalGetEnumValue(JNIEnv *env, jclass cls, jstring name) {
    (void)cls;
    return al_by_name(env, name, "alGetEnumValue");
}

// OpenAL calls for one name: LWJGL hands the name over (or wants it back) by value.
#define AL_GEN(class, name)                                                                         \
    JNIEXPORT jint JNICALL Java_org_lwjgl_openal_##class##_n##name##2(JNIEnv *env, jclass cls, jint n) { \
        (void)env; (void)cls;                                                                       \
        void (*f)(jint, jint *) = (void (*)(jint, jint *))arctic_al_function(#name);                \
        jint made = 0;                                                                              \
        if (f) f(n, &made);                                                                         \
        return made;                                                                                \
    }
#define AL_DELETE(class, name)                                                                      \
    JNIEXPORT void JNICALL Java_org_lwjgl_openal_##class##_n##name##2(JNIEnv *env, jclass cls, jint n, \
                                                                       jint which) {                \
        (void)env; (void)cls;                                                                       \
        void (*f)(jint, const jint *) = (void (*)(jint, const jint *))arctic_al_function(#name);    \
        if (f) f(n, &which);                                                                        \
    }
AL_GEN(AL10, alGenSources)
AL_GEN(AL10, alGenBuffers)
AL_GEN(EFX10, alGenAuxiliaryEffectSlots)
AL_GEN(EFX10, alGenEffects)
AL_GEN(EFX10, alGenFilters)
AL_DELETE(AL10, alDeleteSources)
AL_DELETE(AL10, alDeleteBuffers)
AL_DELETE(EFX10, alDeleteAuxiliaryEffectSlots)
AL_DELETE(EFX10, alDeleteEffects)
AL_DELETE(EFX10, alDeleteFilters)

JNIEXPORT void JNICALL Java_org_lwjgl_openal_AL10_nalSourceQueueBuffers2(JNIEnv *env, jclass cls, jint source, jint n,
                                                                         jint buffer) {
    (void)env; (void)cls;
    void (*f)(jint, jint, const jint *) = (void (*)(jint, jint, const jint *))arctic_al_function("alSourceQueueBuffers");
    if (f) f(source, n, &buffer);
}
JNIEXPORT jint JNICALL Java_org_lwjgl_openal_AL10_nalSourceUnqueueBuffers2(JNIEnv *env, jclass cls, jint source, jint n) {
    (void)env; (void)cls;
    void (*f)(jint, jint, jint *) = (void (*)(jint, jint, jint *))arctic_al_function("alSourceUnqueueBuffers");
    jint buffer = 0;
    if (f) f(source, n, &buffer);
    return buffer;
}
