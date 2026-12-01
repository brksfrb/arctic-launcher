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
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

// To logcat and to stderr, which is the game log in the app. Arguments are evaluated once
// (dlerror() must not be called twice).
__attribute__((format(printf, 1, 2))) static void log_line(const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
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
    free(line);
    fclose(f);
    if (!l->java_home || !l->main_class) { LOG("%s: no java home or main class", path); return -1; }
    return 0;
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
static void JNICALL on_exit_hook(jint code) {
    exit_code = code;
    LOG("JVM exit(%d)", code);
    write_exit_file(code);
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
static void redirect_output(const char *log_file) {
    if (!log_file || !*log_file) return;
    int fd = open(log_file, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) { LOG("can't open log %s", log_file); return; }
    dup2(fd, 1);
    dup2(fd, 2);
    close(fd);
    setvbuf(stdout, NULL, _IOLBF, 0);
}

typedef struct { Launch l; arctic_exit_cb done; } Job;

static void *game_thread(void *arg) {
    Job *job = arg;
    int rc = run_launch(&job->l);
    last_rc = rc;
    int code = exit_code >= 0 ? exit_code : rc;
    LOG("game finished: %d", code);
    write_exit_file(code);
    if (job->done) job->done(code);
    return NULL;
}

int arctic_runtime_start(const char *launch_file, const char *log_file, arctic_exit_cb done, int join) {
    Job *job = calloc(1, sizeof *job);
    if (read_launch(launch_file, &job->l) != 0) { free(job); return -1; }
    job->done = done;
    exit_cb = done;
    redirect_output(log_file);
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

// ---- GLFW bridge: the activity talks to the GLFW library the game will load -----------------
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

int arctic_runtime_load_glfw(const char *path) {
    // Same path as -Dorg.lwjgl.glfw.libname: LWJGL's later dlopen gets this very instance.
    glfw.lib = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!glfw.lib) { LOG("dlopen %s: %s", path, dlerror()); return -1; }
#define S(f, n) (*(void **)&glfw.f = dlsym(glfw.lib, n))
    S(set_surface, "arctic_glfw_set_surface"); S(set_scale, "arctic_glfw_set_render_scale");
    S(key, "arctic_glfw_push_key"); S(chr, "arctic_glfw_push_char");
    S(button, "arctic_glfw_push_mouse_button"); S(cursor, "arctic_glfw_push_cursor");
    S(cursor_delta, "arctic_glfw_push_cursor_delta"); S(scroll, "arctic_glfw_push_scroll");
    S(focus, "arctic_glfw_push_focus"); S(close, "arctic_glfw_push_close");
    S(cursor_mode, "arctic_glfw_cursor_mode");
#undef S
    return glfw.set_surface ? 0 : -1;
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
    if (dlopen(path, RTLD_NOW | RTLD_GLOBAL)) return 0;
    LOG("preload %s: %s", path, dlerror());
    return -1;
}
