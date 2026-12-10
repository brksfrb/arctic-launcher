// Starts Minecraft's JVM inside the :game process (Android forbids exec'ing a `java` binary
// from app storage), and connects the GameActivity's surface and input to our GLFW.
// The same code runs in the qemu test harness (arctic_run_test.c).
//
// The launch is described by a text file that arctic-core writes (crates/arctic-android):
//   line 1:  java home (directory with lib/server/libjvm.so and lib/modules)
//   then:    JVM options, one per line ("--env NAME=VALUE" lines set environment variables,
//            "--cwd DIR" changes the working directory: mods' relative config/ and log4j's
//            logs/ resolve against it, as with a desktop `java` launched in the game dir)
//   "--main" then the main class
//   then:    game arguments, one per line
// Lines are taken verbatim (arguments may contain spaces); there is no quoting.
#define _GNU_SOURCE
#include "arctic_runtime.h"

#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <stdarg.h>
#include <fcntl.h>
#include <jni.h>
#include <malloc.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// Online credentials are well above this length. Offline accounts pass "0".
#define MIN_LOG_TOKEN_LEN 16
static const char *log_token;

// To logcat and to stderr, which is the game log in the app. Arguments are evaluated once
// (dlerror() must not be called twice).
__attribute__((format(printf, 1, 2))) static void log_line(const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    int len = vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    if (len < 0) return;
    if (log_token && ((size_t)len >= sizeof buf || strstr(buf, log_token))) {
        strcpy(buf, "[diagnostic omitted: possible access token]");
    }
    __android_log_write(ANDROID_LOG_INFO, "ArcticRuntime", buf);
    fprintf(stderr, "[ArcticRuntime] %s\n", buf);
}
#define LOG(...) log_line(__VA_ARGS__)
#define JNI_VERSION_10 0x000a0000

typedef jint (*CreateJavaVM_t)(JavaVM **, void **, void *);

typedef struct {
    char *java_home;
    char **opts;
    int n_opts;
    char *main_class;
    char **args;
    int n_args;
} Launch;

static volatile int exit_code = -1;
static int last_rc = -1;

static char *dup_line(const char *s, size_t n) {
    while (n && (s[n - 1] == '\n' || s[n - 1] == '\r')) n--;
    char *r = malloc(n + 1);
    memcpy(r, s, n);
    r[n] = 0;
    return r;
}

static int read_launch(const char *path, Launch *l) {
    FILE *f = fopen(path, "r");
    if (!f) { LOG("can't open %s", path); return -1; }
    memset(l, 0, sizeof *l);
    char *line = NULL;
    size_t cap = 0;
    ssize_t n;
    int stage = 0;  // 0 home, 1 options, 2 main class, 3 game args
    while ((n = getline(&line, &cap, f)) >= 0) {
        char *s = dup_line(line, (size_t)n);
        if (stage == 0) { l->java_home = s; stage = 1; continue; }
        if (stage == 1 && !strcmp(s, "--main")) { free(s); stage = 2; continue; }
        if (stage == 1 && !strncmp(s, "--cwd ", 6)) {
            if (chdir(s + 6) != 0) LOG("chdir %s failed: %s", s + 6, strerror(errno));
            free(s);
            continue;
        }
        if (stage == 1 && !strncmp(s, "--env ", 6)) {  // --env NAME=VALUE, for Mesa
            char *eq = strchr(s + 6, '=');
            if (eq) { *eq = 0; setenv(s + 6, eq + 1, 1); }
            free(s);
            continue;
        }
        if (stage == 1) {
            l->opts = realloc(l->opts, sizeof(char *) * (l->n_opts + 1));
            l->opts[l->n_opts++] = s;
        } else if (stage == 2) {
            l->main_class = s;
            stage = 3;
        } else {
            l->args = realloc(l->args, sizeof(char *) * (l->n_args + 1));
            l->args[l->n_args++] = s;
        }
    }
    int read_failed = ferror(f);
    free(line);
    fclose(f);
    if (read_failed) { LOG("could not finish reading launch file"); return -1; }
    if (!l->java_home || !l->main_class) { LOG("%s: no java home or main class", path); return -1; }
    return 0;
}

// Extra environment for one device, without a new build: "android-env.txt" next to the launch
// file, one NAME=VALUE per line (Mesa and Zink switches such as ZINK_DEBUG, when a phone's
// Vulkan driver needs finding out about). Wins over the launch file's own --env lines.
static void read_extra_env(const char *launch_file) {
    char path[4096];
    const char *slash = strrchr(launch_file, '/');
    if (!slash) return;
    snprintf(path, sizeof path, "%.*s/android-env.txt", (int)(slash - launch_file), launch_file);
    FILE *f = fopen(path, "r");
    if (!f) return;
    char *line = NULL;
    size_t cap = 0;
    ssize_t n;
    while ((n = getline(&line, &cap, f)) >= 0) {
        while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
        char *eq = strchr(line, '=');
        if (!eq || line[0] == '#') continue;
        *eq = 0;
        setenv(line, eq + 1, 1);
        LOG("android-env.txt: %s=%s", line, eq + 1);
    }
    free(line);
    fclose(f);
}

static arctic_exit_cb exit_cb;  // ends the process (the app's :game process); NULL in the test harness
static char exit_file[4096];    // "<log>.exit": how the game ended, for the launcher

static void write_exit_file(int code) {
    if (!*exit_file) return;
    int fd = open(exit_file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return;
    char text[16];
    int n = snprintf(text, sizeof text, "%d\n", code);
    if (write(fd, text, (size_t)n) != n) LOG("can't write %s", exit_file);
    close(fd);
}

// The VM calls this from System.exit() and fatal errors, and expects it not to return. If it
// did, HotSpot would go on to libc exit(), whose static destructors destroy mutexes (Mesa's,
// the app's own) while the UI and GPU threads are still running; the next lock on one aborts
// the process ("FORTIFY: pthread_mutex_lock called on a destroyed mutex"), so a normal game
// exit would look like a crash. The app's callback ends the process with _exit() instead.
static void finish_output(void);

static void JNICALL on_exit_hook(jint code) {
    exit_code = code;
    LOG("JVM exit(%d)", code);
    write_exit_file(code);
    finish_output();
    if (exit_cb) exit_cb(code);
}

static int run_launch(Launch *l) {
    char path[4096];
    snprintf(path, sizeof path, "%s/lib/server/libjvm.so", l->java_home);
    void *jvm = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!jvm) { LOG("dlopen %s: %s", path, dlerror()); return 1; }
    CreateJavaVM_t create = (CreateJavaVM_t)dlsym(jvm, "JNI_CreateJavaVM");
    if (!create) { LOG("no JNI_CreateJavaVM in %s", path); return 1; }

    JavaVMOption *opts = calloc((size_t)l->n_opts + 1, sizeof *opts);
    for (int i = 0; i < l->n_opts; i++) opts[i].optionString = l->opts[i];
    opts[l->n_opts].optionString = "exit";
    opts[l->n_opts].extraInfo = (void *)on_exit_hook;
    JavaVMInitArgs init = {JNI_VERSION_10, l->n_opts + 1, opts, JNI_FALSE};

    JavaVM *vm;
    JNIEnv *env;
    LOG("creating JVM from %s (%d options), main %s", l->java_home, l->n_opts, l->main_class);
    jint rc = create(&vm, (void **)&env, &init);
    free(opts);
    if (rc != JNI_OK) { LOG("JNI_CreateJavaVM failed: %d", rc); return 1; }

    for (char *c = l->main_class; *c; c++) if (*c == '.') *c = '/';
    jclass main_cls = (*env)->FindClass(env, l->main_class);
    if (!main_cls) { (*env)->ExceptionDescribe(env); (*vm)->DestroyJavaVM(vm); return 1; }
    jmethodID main = (*env)->GetStaticMethodID(env, main_cls, "main", "([Ljava/lang/String;)V");
    if (!main) { (*env)->ExceptionDescribe(env); (*vm)->DestroyJavaVM(vm); return 1; }
    jclass str = (*env)->FindClass(env, "java/lang/String");
    jobjectArray args = (*env)->NewObjectArray(env, l->n_args, str, NULL);
    for (int i = 0; i < l->n_args; i++) {
        jstring s = (*env)->NewStringUTF(env, l->args[i]);
        (*env)->SetObjectArrayElement(env, args, i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    (*env)->CallStaticVoidMethod(env, main_cls, main, args);
    int failed = 0;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); failed = 1; }
    // Like the java launcher: wait for the game's non-daemon threads.
    (*vm)->DestroyJavaVM(vm);
    return failed ? 1 : 0;
}

// Point stdout/stderr (System.out, the VM's own messages) at the game log.
// The game's output goes to the log through a filter. Some Vulkan drivers print to the
// process's own stdout: Huawei's Maleoon driver writes a "<GPU> [WARNING]..." line for many
// draws, 150 MB of them in four minutes of Minecraft 1.8.9. The first of a driver's lines
// are kept (they say what it is unhappy about), the rest are counted.
#define DRIVER_LINES_KEPT 200
static int log_fd = -1;
static pthread_t filter_thread;
static int filter_running;

static int driver_line(const char *s, size_t n) { return n >= 6 && !memcmp(s, "<GPU> ", 6); }

static void write_all(int fd, const char *s, size_t n) {
    while (n) {
        ssize_t w = write(fd, s, n);
        if (w <= 0) return;
        s += w;
        n -= (size_t)w;
    }
}

static void write_log_line(const char *line, size_t len, size_t token_len) {
    if (token_len) {
        const char *match;
        while ((match = memmem(line, len, log_token, token_len))) {
            size_t prefix = (size_t)(match - line);
            write_all(log_fd, line, prefix);
            write_all(log_fd, "<redacted>", sizeof "<redacted>" - 1);
            line = match + token_len;
            len -= prefix + token_len;
        }
    }
    write_all(log_fd, line, len);
}

static void *filter_output(void *arg) {
    int in = (int)(intptr_t)arg;
    static char buf[1 << 16];
    size_t have = 0;
    size_t token_len = log_token ? strlen(log_token) : 0;
    int skip_line = 0;
    long dropped = 0;
    int kept = 0;
    for (;;) {
        ssize_t n = read(in, buf + have, sizeof buf - have);
        if (n <= 0) break;
        have += (size_t)n;
        size_t start = 0;
        for (;;) {
            char *nl = memchr(buf + start, '\n', have - start);
            size_t len = nl ? (size_t)(nl - (buf + start)) + 1 : (start == 0 && have == sizeof buf ? have : 0);
            if (!len) break;
            // Keep redaction bounded even when a token could straddle two bufferfuls.
            if (skip_line) {
                if (nl) skip_line = 0;
            } else if (token_len && !nl) {
                static const char omitted[] = "[ArcticRuntime] oversized log line omitted\n";
                write_all(log_fd, omitted, sizeof omitted - 1);
                skip_line = 1;
            } else if (!driver_line(buf + start, len)) {
                write_log_line(buf + start, len, token_len);
            } else if (kept < DRIVER_LINES_KEPT) {
                kept++;
                write_log_line(buf + start, len, token_len);
            } else dropped++;
            start += len;
        }
        memmove(buf, buf + start, have - start);
        have -= start;
    }
    if (have && !skip_line) write_log_line(buf, have, token_len);
    if (dropped) {
        char note[128];
        int n = snprintf(note, sizeof note, "[ArcticRuntime] %ld more lines of the graphics driver left out\n", dropped);
        write_all(log_fd, note, (size_t)n);
    }
    close(in);
    return NULL;
}

static void discard_output(void) {
    int fd = open("/dev/null", O_WRONLY | O_CLOEXEC);
    if (fd < 0) {
        close(1);
        close(2);
        return;
    }
    dup2(fd, 1);
    dup2(fd, 2);
    if (fd > 2) close(fd);
}

static void redirect_output(const char *log_file) {
    if (!log_file || !*log_file) {
        if (log_token) discard_output();
        return;
    }
    int fd = open(log_file, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) {
        LOG("can't open log %s", log_file);
        if (log_token) discard_output();
        return;
    }
    int p[2];
    if (pipe2(p, O_CLOEXEC) == 0) {
        log_fd = fd;
        if (pthread_create(&filter_thread, NULL, filter_output, (void *)(intptr_t)p[0]) == 0) {
            filter_running = 1;
            dup2(p[1], 1);
            dup2(p[1], 2);
            close(p[1]);
            setvbuf(stdout, NULL, _IOLBF, 0);
            return;
        }
        close(p[0]);
        close(p[1]);
    }
    if (log_token) {
        close(fd);
        discard_output();
        return;
    }
    dup2(fd, 1);
    dup2(fd, 2);
    log_fd = fd;
    setvbuf(stdout, NULL, _IOLBF, 0);
}

// Before the process ends: what is still on its way through the filter reaches the log.
static void finish_output(void) {
    if (!filter_running) return;
    filter_running = 0;
    fflush(stdout);
    fflush(stderr);
    // The last writers of the pipe: closing them ends the filter once it has read everything.
    if (log_token) {
        discard_output();
    } else {
        dup2(log_fd, 1);
        dup2(log_fd, 2);
    }
    pthread_join(filter_thread, NULL);
}

typedef struct { Launch l; arctic_exit_cb done; } Job;

static void *game_thread(void *arg) {
    Job *job = arg;
    int rc = run_launch(&job->l);
    last_rc = rc;
    int code = exit_code >= 0 ? exit_code : rc;
    LOG("game finished: %d", code);
    write_exit_file(code);
    finish_output();
    if (job->done) job->done(code);
    return NULL;
}

int arctic_runtime_start(const char *launch_file, const char *log_file, arctic_exit_cb done, int join) {
    Job *job = calloc(1, sizeof *job);
    if (read_launch(launch_file, &job->l) != 0) { free(job); return -1; }
    // Window loading has already finished with this file. A GL retry prepares a new file.
    const char *name = strrchr(launch_file, '/');
    if (!strcmp(name ? name + 1 : launch_file, "android-launch.txt") && unlink(launch_file) != 0) {
        LOG("could not remove consumed launch file: %s", strerror(errno));
    }
    job->done = done;
    exit_cb = done;
    // No tagged heap pointers (Android 11+ puts a tag in the top byte of malloc'd addresses).
    // LWJGL 3.4.3 on this JDK reads native memory through java.lang.foreign, which takes an
    // address as a signed offset and refuses a tagged one as out of bounds (Minecraft 26.3
    // died on SDL_GetDisplayName's string). The app's manifest turns tagging off for the whole
    // process (allowNativeHeapPointerTagging); this covers the test harness and is harmless
    // where the level can't be changed.
    mallopt(M_BIONIC_SET_HEAP_TAGGING_LEVEL, M_HEAP_TAGGING_LEVEL_NONE);
    static const char token_option[] = "--accessToken=";
    static const char session_option[] = "--session=";
    log_token = NULL;
    for (int i = 0; i < job->l.n_args; i++) {
        const char *arg = job->l.args[i];
        const char *token = NULL;
        // Core substitutes the same credential for auth_access_token and auth_session.
        if ((!strcmp(arg, "--accessToken") || !strcmp(arg, "--session")) && i + 1 < job->l.n_args) {
            token = job->l.args[i + 1];
        } else if (!strncmp(arg, token_option, sizeof token_option - 1)) {
            token = arg + sizeof token_option - 1;
        } else if (!strncmp(arg, session_option, sizeof session_option - 1)) {
            token = arg + sizeof session_option - 1;
        }
        if (token && strlen(token) >= MIN_LOG_TOKEN_LEN) {
            log_token = token;
            break;
        }
    }
    redirect_output(log_file);
    read_extra_env(launch_file);
    if (log_file && *log_file) {
        snprintf(exit_file, sizeof exit_file, "%s.exit", log_file);
        unlink(exit_file);
        // Our GLFW leaves this file when the driver offers a lower OpenGL version than the
        // game asks for; the launcher then starts the game once more with the version forced.
        static char retry_file[4096];
        snprintf(retry_file, sizeof retry_file, "%s.glretry", log_file);
        unlink(retry_file);
        setenv("ARCTIC_GL_RETRY_FILE", retry_file, 1);
    }
    const char *driver = getenv("ARCTIC_GL_DRIVER");
    LOG("graphics: Mesa %s", driver ? driver : "(default driver)");
    if (driver && !strcmp(driver, "zink")) arctic_vk_probe(log_line);
    // HotSpot doesn't run Java code on a process's primordial thread; give the game's main
    // thread its own large stack like the java launcher does.
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 16 << 20);
    pthread_t t;
    int rc = pthread_create(&t, &attr, game_thread, job);
    pthread_attr_destroy(&attr);
    if (rc != 0) { LOG("pthread_create: %d", rc); return -1; }
    if (join) {
        pthread_join(t, NULL);
        return exit_code >= 0 ? exit_code : last_rc;
    }
    pthread_detach(t);
    return 0;
}

// ---- Window bridge: the activity talks to the window library the game will load ---------------
// Our GLFW (Minecraft up to 26.2) or, for 26.3 and newer, SDL3 with our video driver. Both take
// the surface and the input through the same calls, named arctic_glfw_* and arctic_sdl_*.
static struct {
    void *lib;
    void (*set_surface)(void *, int, int);
    void (*set_scale)(float);
    void (*key)(int, int, int, int);
    void (*chr)(unsigned int, int);
    void (*button)(int, int, int);
    void (*cursor)(double, double);
    void (*cursor_delta)(double, double);
    void (*scroll)(double, double);
    void (*focus)(int);
    void (*close)(void);
    int (*cursor_mode)(void);
} glfw;

static void *window_sym(const char *prefix, const char *name) {
    char full[96];
    snprintf(full, sizeof full, "%s%s", prefix, name);
    return dlsym(glfw.lib, full);
}

static int bind_window(const char *path, const char *prefix) {
    // Same path as -Dorg.lwjgl.glfw.libname / -Dorg.lwjgl.sdl.libname: LWJGL's later dlopen
    // gets this very instance.
    glfw.lib = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!glfw.lib) { LOG("dlopen %s: %s", path, dlerror()); return -1; }
#define S(f, n) (*(void **)&glfw.f = window_sym(prefix, n))
    S(set_surface, "set_surface"); S(set_scale, "set_render_scale");
    S(key, "push_key"); S(chr, "push_char");
    S(button, "push_mouse_button"); S(cursor, "push_cursor");
    S(cursor_delta, "push_cursor_delta"); S(scroll, "push_scroll");
    S(focus, "push_focus"); S(close, "push_close");
    S(cursor_mode, "cursor_mode");
#undef S
    return glfw.set_surface ? 0 : -1;
}

// The launch file names SDL3 (-Dorg.lwjgl.sdl.libname=<path>) when the game uses it.
int arctic_runtime_load_window(const char *glfw_path, const char *launch_file) {
    static const char option[] = "-Dorg.lwjgl.sdl.libname=";
    char sdl[4096] = "";
    FILE *f = launch_file ? fopen(launch_file, "r") : NULL;
    if (f) {
        char *line = NULL;
        size_t cap = 0;
        ssize_t n;
        while ((n = getline(&line, &cap, f)) >= 0) {
            if (!strcmp(line, "--main\n")) break;
            if (strncmp(line, option, sizeof option - 1)) continue;
            while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
            snprintf(sdl, sizeof sdl, "%s", line + sizeof option - 1);
        }
        free(line);
        fclose(f);
    }
    if (*sdl) return bind_window(sdl, "arctic_sdl_");
    return bind_window(glfw_path, "arctic_glfw_");
}

void arctic_runtime_set_surface(void *native_window, int w, int h) { if (glfw.set_surface) glfw.set_surface(native_window, w, h); }
void arctic_runtime_set_scale(float s) { if (glfw.set_scale) glfw.set_scale(s); }
void arctic_runtime_key(int key, int scancode, int action, int mods) { if (glfw.key) glfw.key(key, scancode, action, mods); }
void arctic_runtime_char(unsigned int c, int mods) { if (glfw.chr) glfw.chr(c, mods); }
void arctic_runtime_button(int b, int action, int mods) { if (glfw.button) glfw.button(b, action, mods); }
void arctic_runtime_cursor(double x, double y) { if (glfw.cursor) glfw.cursor(x, y); }
void arctic_runtime_cursor_delta(double dx, double dy) { if (glfw.cursor_delta) glfw.cursor_delta(dx, dy); }
void arctic_runtime_scroll(double dx, double dy) { if (glfw.scroll) glfw.scroll(dx, dy); }
void arctic_runtime_focus(int f) { if (glfw.focus) glfw.focus(f); }
void arctic_runtime_close(void) { if (glfw.close) glfw.close(); }
int arctic_runtime_cursor_mode(void) { return glfw.cursor_mode ? glfw.cursor_mode() : 0x00034001; }

// Loads one library by full path before anything needs it, so that later DT_NEEDED lookups by
// soname (Mesa's libgallium, libjvm for libjava) find it although app storage isn't on the
// linker's search path.
int arctic_runtime_preload(const char *path) {
    if (!dlopen(path, RTLD_NOW | RTLD_GLOBAL)) {
        LOG("preload %s: %s", path, dlerror());
        return -1;
    }
    // Our GLFW and SDL3 open Mesa's EGL themselves, and must do it by this path: the library's
    // soname is libEGL_mesa.so.1, so asking the linker for "libEGL_mesa.so" doesn't find the
    // loaded one (the first start on a real tablet died on that).
    const char *base = strrchr(path, '/');
    if (!strcmp(base ? base + 1 : path, "libEGL_mesa.so")) setenv("ARCTIC_MESA_EGL", path, 1);
    return 0;
}
