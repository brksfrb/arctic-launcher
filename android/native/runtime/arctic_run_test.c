// Test harness: runs a launch file without the app, e.g. under qemu-aarch64 with an
// Android system image's bionic (android/scripts/qemu-run.sh).
//   [ARCTIC_TEST_LOG=<file>] arctic_run_test <launch-file> [preload.so ...]
#include "arctic_runtime.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <launch-file> [preload.so ...]\n", argv[0]);
        return 2;
    }
    for (int i = 2; i < argc; i++) {
        const char *p = argv[i];
        size_t n = strlen(p);
        int is_glfw = n >= 10 && !strcmp(p + n - 10, "libglfw.so");
        if ((is_glfw ? arctic_runtime_load_window(p, argv[1]) : arctic_runtime_preload(p)) != 0) return 3;
    }
    // ARCTIC_TEST_LOG: write the game's output there, like the app does (with the .exit and
    // .glretry files next to it); unset: the output stays on this terminal.
    const char *log = getenv("ARCTIC_TEST_LOG");
    int code = arctic_runtime_start(argv[1], log, NULL, 1);
    printf("arctic_run_test: exit %d\n", code);
    return code < 0 ? 1 : code;
}
