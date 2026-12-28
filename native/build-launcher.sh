#!/usr/bin/env bash
# Cross-compile the JVM launcher for arm64 Android without an NDK:
# clang targets aarch64, stub libc/libdl carry only the SONAMEs Android's
# linker resolves at runtime, PT_INTERP points at the system linker64.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p stubs ../app/src/main/jniLibs/arm64-v8a
# Stub libs export only the symbol names we use; Android's real
# libc.so/libdl.so provide the implementations at runtime.
cat > stubs/libc.c <<'C'
int printf(const char *f, ...) { return 0; } long write(int fd, const void *b, unsigned long n) { return 0; }
int puts(const char *s) { return 0; }
char *getenv(const char *n) { return 0; }
C
cat > stubs/libdl.c <<'C'
void *dlopen(const char *f, int m) { return 0; }
void *dlsym(void *h, const char *s) { return 0; }
char *dlerror(void) { return 0; }
C
for lib in libc libdl; do
  clang --target=aarch64-linux-android -shared -nostdlib \
    -Wl,-soname,$lib.so -o stubs/$lib.so stubs/$lib.c
done
clang --target=aarch64-linux-android -O2 -fno-builtin -fPIE -pie -nostdlib \
  -Wl,--dynamic-linker,/system/bin/linker64 \
  -Wl,--allow-shlib-undefined \
  -o ../app/src/main/jniLibs/arm64-v8a/libjvmlauncher.so \
  jvm_launcher.c -Lstubs -ldl -lc
file ../app/src/main/jniLibs/arm64-v8a/libjvmlauncher.so
