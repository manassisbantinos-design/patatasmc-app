#!/usr/bin/env bash
# Cross-compile the JVM launcher for arm64 + arm32 Android without an NDK:
# clang targets aarch64 / armv7a, stub libc/libdl carry only the SONAMEs
# Android's linker resolves at runtime, PT_INTERP points at the system
# linker64 (arm64-v8a) / linker (armeabi-v7a).
set -euo pipefail
cd "$(dirname "$0")"
# Stub libs export only the symbol names we use; Android's real
# libc.so/libdl.so provide the implementations at runtime.
mkdir -p stubs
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

# build_launcher <abi> <clang-target> <dynamic-linker> [extra clang flags...]
build_launcher() {
  local abi="$1" target="$2" linker="$3"
  shift 3
  mkdir -p "stubs/$abi" "../app/src/main/jniLibs/$abi"
  for lib in libc libdl; do
    clang --target="$target" "$@" -shared -nostdlib \
      -Wl,-soname,$lib.so -o "stubs/$abi/$lib.so" "stubs/$lib.c"
  done
  clang --target="$target" "$@" -O2 -fno-builtin -fPIE -pie -nostdlib \
    -Wl,--dynamic-linker,"$linker" \
    -Wl,--allow-shlib-undefined \
    -o "../app/src/main/jniLibs/$abi/libjvmlauncher.so" \
    jvm_launcher.c -L"stubs/$abi" -ldl -lc
  file "../app/src/main/jniLibs/$abi/libjvmlauncher.so"
}

build_launcher arm64-v8a aarch64-linux-android /system/bin/linker64
# -marm: the __arm__ _start stub in jvm_launcher.c is ARM-state asm, so
# main must be ARM-state too (clang's armv7a default is already ARM, this
# just pins it). -mfloat-abi=softfp matches the armeabi-v7a convention.
build_launcher armeabi-v7a armv7a-linux-androideabi /system/bin/linker \
  -marm -mfloat-abi=softfp
