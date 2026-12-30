/* PatatasMC JVM launcher (jniLibs libjvmlauncher.so, extracted to
 * nativeLibraryDir, executable under W^X).
 * 0.1.5: dlopen lib/server/libjvm.so and JNI_CreateJavaVM directly,
 * then call the server jar's Main-Class. The old libjli/JLI_Launch
 * route re-exec'd downloaded bin/java (phone test 2026-12-24:
 * "Permission denied trying to exec .../jre25/bin/java"), which
 * Android W^X blocks. This route execs nothing downloaded.
 * Usage: libjvmlauncher.so <libc++_shared.so> <libjvm.so> <main.Class> <jvm opts...> -- <app args...>
 * 0.1.7: the AngelAuraMC JRE tarball does NOT ship libc++_shared.so,
 * yet libjvm/libjava/bin/java all DT_NEEDED it (verified readelf
 * 2026-12-24) — that was the phone "dl failure / dlopen failed
 * lib/server/libjvm.so" exit 6. The app bundles the NDK libc++_shared
 * in jniLibs and we dlopen it by absolute path first, so the linker
 * resolves libjvm's dependency regardless of LD_LIBRARY_PATH.
 * Logs use write(2): unbuffered, never lost on exit. */
typedef unsigned long size_t;
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern char *dlerror(void);
extern long write(int, const void *, size_t);
#define RTLD_NOW 2
#define RTLD_GLOBAL 0x100
static size_t slen(const char *s){size_t n=0;while(s&&s[n])n++;return n;}
static void log2(const char *a,const char *b){
  write(2,"[launcher] ",11); write(2,a,slen(a));
  if(b){write(2,b,slen(b));} write(2,"\n",1);
}
typedef struct { const char *optionString; void *extraInfo; } JavaVMOption;
typedef struct { int version; int nOptions; JavaVMOption *options; unsigned char ignoreUnrecognized; } JavaVMInitArgs;
typedef int (*CreateVM)(void **, void **, void *);
/* JNI table offsets verified against jni.h (4 reserved slots first). */
#define FN(env,idx) (((void**)(*(void**)(env)))[idx])
typedef void *(*FindClass_t)(void *, const char *);
typedef void *(*GetStaticMethodID_t)(void *, void *, const char *, const char *);
typedef void *(*NewStringUTF_t)(void *, const char *);
typedef void *(*NewObjectArray_t)(void *, int, void *, void *);
typedef void (*SetObjectArrayElement_t)(void *, void *, int, void *);
typedef void (*CallStaticVoidMethodA_t)(void *, void *, void *, void *);
typedef void *(*ExceptionOccurred_t)(void *);
typedef void (*ExceptionDescribe_t)(void *);
/* JNIInvokeInterface: 3 reserved slots, then DestroyJavaVM (index 3).
 * DestroyJavaVM blocks until every non-daemon thread finishes — exactly
 * like the java launcher. Without it (<=0.1.8) main() returning exited
 * the whole process and killed the server threads it had just started. */
typedef int (*DestroyVM_t)(void *);
#if defined(__aarch64__)
__asm__(".globl _start\n_start:\n ldr x0, [sp]\n add x1, sp, 8\n bl main\n mov x8, 93\n svc 0\n");
#elif defined(__arm__)
/* ARM32: argc at [sp], argv at sp+4; main's return value stays in r0
 * as the exit status, __NR_exit = 1 in r7. Built with -marm (see
 * build-launcher.sh) so this ARM-state stub matches main. */
__asm__(".globl _start\n_start:\n ldr r0, [sp]\n add r1, sp, #4\n bl main\n mov r7, #1\n svc 0\n");
#else
#error "unsupported architecture: need __aarch64__ or __arm__"
#endif
int main(int argc, char **argv) {
    if (argc < 5) { log2("usage: libjvmlauncher.so <libc++_shared.so> <libjvm.so> <main.Class> <opts...> -- <args...>",0); return 127; }
    if (argv[1][0] != '-' || argv[1][1] != 0) {
        void *cxx = dlopen(argv[1], RTLD_NOW | RTLD_GLOBAL);
        if (!cxx) { log2("dlopen libc++_shared failed: ", dlerror()); return 127; }
        log2("loaded libc++_shared: ", argv[1]);
    }
    void *h = dlopen(argv[2], RTLD_NOW | RTLD_GLOBAL);
    if (!h) { log2("dlopen libjvm failed: ", dlerror()); return 127; }
    CreateVM create = (CreateVM)dlsym(h, "JNI_CreateJavaVM");
    if (!create) { log2("JNI_CreateJavaVM not found: ", dlerror()); return 127; }
    int sep = argc;
    for (int i = 4; i < argc; i++) {
        if (argv[i][0]=='-' && argv[i][1]=='-' && argv[i][2]==0) { sep = i; break; }
    }
    static JavaVMOption opts[64];
    int n = 0;
    for (int i = 4; i < sep && n < 64; i++) { opts[n].optionString = argv[i]; opts[n].extraInfo = 0; n++; }
    JavaVMInitArgs args; args.version = 0x000a0000; /* JNI 10 */
    args.nOptions = n; args.options = opts; args.ignoreUnrecognized = 0;
    void *vm = 0, *env = 0;
    log2("creating JVM via libjvm (no bin/java exec), main=", argv[3]);
    int rc = create(&vm, &env, &args);
    if (rc != 0 || !env) { log2("JNI_CreateJavaVM failed", 0); return 127; }
    /* main class name: dots to slashes, in place */
    for (char *p = argv[3]; *p; p++) if (*p == '.') *p = '/';
    void *cls = ((FindClass_t)FN(env,6))(env, argv[3]);
    if (!cls) { ((ExceptionDescribe_t)FN(env,16))(env); log2("main class not found: ", argv[3]); return 127; }
    void *mid = ((GetStaticMethodID_t)FN(env,113))(env, cls, "main", "([Ljava/lang/String;)V");
    if (!mid) { ((ExceptionDescribe_t)FN(env,16))(env); log2("main method not found",0); return 127; }
    void *strCls = ((FindClass_t)FN(env,6))(env, "java/lang/String");
    int appArgc = (sep < argc) ? (argc - sep - 1) : 0;
    void *arr = ((NewObjectArray_t)FN(env,172))(env, appArgc, strCls, 0);
    for (int i = 0; i < appArgc; i++) {
        void *s = ((NewStringUTF_t)FN(env,167))(env, argv[sep+1+i]);
        ((SetObjectArrayElement_t)FN(env,174))(env, arr, i, s);
    }
    void *jvalue[1]; jvalue[0] = arr;
    log2("calling server main…",0);
    ((CallStaticVoidMethodA_t)FN(env,143))(env, cls, mid, jvalue);
    if (((ExceptionOccurred_t)FN(env,15))(env)) {
        ((ExceptionDescribe_t)FN(env,16))(env);
        log2("server main threw an exception",0);
        return 1;
    }
    log2("server main returned; waiting for server threads (DestroyJavaVM)…",0);
    int drc = ((DestroyVM_t)(((void**)(*(void**)vm))[3]))(vm);
    log2("JVM finished",0);
    return drc == 0 ? 0 : 1;
}
