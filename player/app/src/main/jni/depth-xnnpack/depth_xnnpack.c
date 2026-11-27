// LiteRT's XNNPACK delegate on a chosen number of threads (and optionally
// forced FP16 arithmetic), for the depth model's CPU routes. The default
// XNNPACK path runs one thread whatever the interpreter is asked for, and
// LiteRT has no Java class for the delegate or FORCE_FP16 flag, but the
// runtime library its AAR ships exports the C functions. They are looked up
// there once Java has loaded it. Anything missing or mismatched means no
// delegate, with the exact reason kept for the log and fallback.
#define _GNU_SOURCE

#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#if defined(__aarch64__)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#ifndef HWCAP_FPHP
#define HWCAP_FPHP (1UL << 9)
#endif
#ifndef HWCAP_ASIMDHP
#define HWCAP_ASIMDHP (1UL << 10)
#endif
#endif

#include <android/log.h>

#define TAG "DepthXnnpack"

// TFLITE_XNNPACK_DELEGATE_FLAG_FORCE_FP16 from LiteRT's xnnpack_delegate.h.
// Confirmed in LiteRT 1.4.2 libtensorflowlite_jni.so across all four ABIs
// (arm64-v8a, armeabi-v7a, x86_64, x86):
//   - TfLiteXNNPackDelegateOptionsDefault zeroes the struct (64 B on 64-bit,
//     36 B on 32-bit), writes default flags (0x3 = QS8|QU8) at offset +8, and
//     weight_cache_file_descriptor = -1 at +0x28 (64-bit) / +0x18 (32-bit).
//   - TfLiteXNNPackDelegateGetOptions returns &options and
//     TfLiteXNNPackDelegateGetFlags reads uint32_t at offset +8 of options.
//   - Subgraph::Create tests bit 2 (0x4) of options.flags and passes
//     XNN_FLAG_FORCE_FP16_INFERENCE (0x4) to xnn_create_runtime_v4 ->
//     xnn_subgraph_optimize, which checks XNNPACK's hardware_config for FP16
//     arithmetic and fails with xnn_status_unsupported_hardware if absent.
#define XNNPACK_FLAG_FORCE_FP16 0x00000004u

// The options struct is not in the headers the AAR ships. Every field we touch
// is read back off the created delegate (numThreads via GetOptions, flags via
// GetFlags, worker pool via GetThreadPool), so any future layout shift turns
// into a clean fallback rather than silently running the wrong configuration.
typedef struct {
    int32_t numThreads;
    uint32_t runtimeFlags;
    uint32_t flags;
    unsigned char rest[500];
} __attribute__((aligned(16))) XnnpackOptions;

_Static_assert(offsetof(XnnpackOptions, numThreads) == 0, "numThreads must be at offset 0");
_Static_assert(offsetof(XnnpackOptions, runtimeFlags) == 4, "runtimeFlags must be at offset 4");
_Static_assert(offsetof(XnnpackOptions, flags) == 8, "flags must be at offset 8");

typedef XnnpackOptions (*OptionsDefaultFn)(void);
typedef void* (*CreateFn)(const XnnpackOptions* options);
typedef void (*DeleteFn)(void* delegate);
typedef const int32_t* (*GetOptionsFn)(void* delegate);
typedef uint32_t (*GetFlagsFn)(void* delegate);
typedef void* (*GetThreadPoolFn)(void* delegate);

static OptionsDefaultFn optionsDefault;
static CreateFn create;
static DeleteFn destroy;
static GetOptionsFn getOptions;
static GetFlagsFn getFlags;
static GetThreadPoolFn getThreadPool;
static char lookUpError[256];
static pthread_once_t lookUpOnce = PTHREAD_ONCE_INIT;

static __thread char lastError[256];
static __thread cpu_set_t savedAffinity;
static __thread int hasSavedAffinity;

static void setError(const char* fmt, ...) {
    va_list args;
    va_start(args, fmt);
    vsnprintf(lastError, sizeof(lastError), fmt, args);
    va_end(args);
    __android_log_print(ANDROID_LOG_WARN, TAG, "%s", lastError);
}

static void* find(void* lib, const char* name, int required) {
    void* fn = dlsym(lib, name);
    if (fn == NULL) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "LiteRT has no %s", name);
        if (required && lookUpError[0] == '\0') {
            snprintf(lookUpError, sizeof(lookUpError), "LiteRT symbol missing: %s", name);
        }
    }
    return fn;
}

static void lookUp(void) {
    // Java loaded it already, so this finds that copy and never loads another.
    // The handle is kept: the runtime stays loaded for the process anyway.
    void* lib = dlopen("libtensorflowlite_jni.so", RTLD_NOW | RTLD_NOLOAD);
    if (lib == NULL) {
        const char* why = dlerror();
        snprintf(lookUpError, sizeof(lookUpError), "LiteRT is not loaded: %s",
                 why != NULL ? why : "no reason given");
        __android_log_print(ANDROID_LOG_WARN, TAG, "%s", lookUpError);
        return;
    }
    OptionsDefaultFn foundDefault =
            (OptionsDefaultFn) find(lib, "TfLiteXNNPackDelegateOptionsDefault", 1);
    CreateFn foundCreate = (CreateFn) find(lib, "TfLiteXNNPackDelegateCreate", 1);
    DeleteFn foundDelete = (DeleteFn) find(lib, "TfLiteXNNPackDelegateDelete", 1);
    GetOptionsFn foundOptions = (GetOptionsFn) find(lib, "TfLiteXNNPackDelegateGetOptions", 1);
    GetThreadPoolFn foundPool =
            (GetThreadPoolFn) find(lib, "TfLiteXNNPackDelegateGetThreadPool", 1);
    // Required for FORCE_FP16 verification, optional for plain CPU routes.
    GetFlagsFn foundFlags = (GetFlagsFn) find(lib, "TfLiteXNNPackDelegateGetFlags", 0);
    if (foundDefault == NULL || foundCreate == NULL || foundDelete == NULL
            || foundOptions == NULL || foundPool == NULL) {
        return;
    }
    optionsDefault = foundDefault;
    destroy = foundDelete;
    getOptions = foundOptions;
    getFlags = foundFlags;
    getThreadPool = foundPool;
    create = foundCreate;
}

// Fast runtime check for ARMv8.2 FP16 arithmetic hardware support before
// spinning up an FP16 XNNPACK delegate. Non-arm64 ABIs defer to XNNPACK's own
// xnn_subgraph_optimize hardware_config check when FORCE_FP16 is set.
static int cpuHasFp16Arithmetic(void) {
#if defined(__aarch64__)
    unsigned long hwcap = getauxval(AT_HWCAP);
    unsigned long need = HWCAP_FPHP | HWCAP_ASIMDHP;
    if ((hwcap & need) != need) {
        setError("CPU lacks ARMv8.2 FP16 arithmetic (AT_HWCAP=0x%lx, missing%s%s)",
                 hwcap,
                 (hwcap & HWCAP_FPHP) ? "" : " FPHP",
                 (hwcap & HWCAP_ASIMDHP) ? "" : " ASIMDHP");
        return 0;
    }
#endif
    return 1;
}

static void* createDelegateInternal(int threads, int forceFp16) {
    lastError[0] = '\0';
    pthread_once(&lookUpOnce, lookUp);
    if (create == NULL) {
        setError("%s", lookUpError[0] != '\0' ? lookUpError : "LiteRT XNNPACK symbols unavailable");
        return NULL;
    }
    if (forceFp16) {
        if (getFlags == NULL) {
            setError("LiteRT does not export TfLiteXNNPackDelegateGetFlags; cannot verify FORCE_FP16");
            return NULL;
        }
        if (!cpuHasFp16Arithmetic()) {
            return NULL;
        }
    }

    XnnpackOptions options = optionsDefault();
    options.numThreads = threads;
    uint32_t expectedFlags = options.flags;
    if (forceFp16) {
        if (options.runtimeFlags != 0u) {
            setError("Unexpected XNNPACK default options layout (runtimeFlags=0x%x)",
                     options.runtimeFlags);
            return NULL;
        }
        expectedFlags = options.flags | XNNPACK_FLAG_FORCE_FP16;
        options.flags = expectedFlags;
    }

    void* delegate = create(&options);
    if (delegate == NULL) {
        setError("XNNPACK delegate creation returned null (threads=%d, forceFp16=%d)",
                 threads, forceFp16);
        return NULL;
    }

    // The delegate keeps its own copy of the options and makes its thread
    // pool from it, so check both: one thread runs without a pool.
    const int32_t* held = getOptions(delegate);
    int heldThreads = held != NULL ? *held : -1;
    int pooled = getThreadPool(delegate) != NULL;
    if (heldThreads != threads || pooled != (threads > 1)) {
        setError("XNNPACK delegate asked for %d threads came back with %d and %s pool",
                 threads, heldThreads, pooled ? "a" : "no");
        destroy(delegate);
        return NULL;
    }

    if (forceFp16) {
        uint32_t heldFlags = getFlags(delegate);
        if (heldFlags != expectedFlags || (heldFlags & XNNPACK_FLAG_FORCE_FP16) == 0u) {
            setError("XNNPACK delegate FORCE_FP16 flag mismatch (wanted 0x%x, got 0x%x)",
                     expectedFlags, heldFlags);
            destroy(delegate);
            return NULL;
        }
    }

    return delegate;
}

JNIEXPORT jlong JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeCreate(
        JNIEnv* env, jclass clazz, jint threads, jboolean forceFp16) {
    (void) env;
    (void) clazz;
    void* delegate = createDelegateInternal(threads, forceFp16 == JNI_TRUE ? 1 : 0);
    return (jlong) (intptr_t) delegate;
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeProbeCpuFp16(
        JNIEnv* env, jclass clazz) {
    (void) env;
    (void) clazz;
    // 1 thread creates no worker pool and verifies symbols, hardware FP16,
    // options layout, and FORCE_FP16 flag round-trip in < 1 ms.
    void* delegate = createDelegateInternal(1, 1);
    if (delegate == NULL) {
        return JNI_FALSE;
    }
    destroy(delegate);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeGetLastError(
        JNIEnv* env, jclass clazz) {
    (void) clazz;
    if (lastError[0] == '\0') {
        return NULL;
    }
    return (*env)->NewStringUTF(env, lastError);
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeDelete(
        JNIEnv* env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    // A handle only exists once the lookup has found everything
    if (handle != 0 && destroy != NULL) {
        destroy((void*) (intptr_t) handle);
    }
}

JNIEXPORT jint JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeCurrentCpu(
        JNIEnv* env, jclass clazz) {
    (void) env;
    (void) clazz;
    int cpu = sched_getcpu();
    return cpu >= 0 ? (jint) cpu : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeExcludeCpu(
        JNIEnv* env, jclass clazz, jint avoidCpu, jint minRemainingCpus) {
    (void) env;
    (void) clazz;
    if (avoidCpu < 0 || avoidCpu >= CPU_SETSIZE) {
        return JNI_FALSE;
    }
    cpu_set_t mask;
    CPU_ZERO(&mask);
    if (sched_getaffinity(0, sizeof(mask), &mask) != 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG,
                            "sched_getaffinity failed: %s", strerror(errno));
        return JNI_FALSE;
    }
    if (!CPU_ISSET((size_t) avoidCpu, &mask)) {
        return JNI_FALSE;
    }
    int allowed = CPU_COUNT(&mask);
    int minKeep = minRemainingCpus > 1 ? minRemainingCpus : 1;
    // Never shrink the mask below the inference thread count: pthreadpool
    // workers synchronize at a barrier every layer, so oversubscribing fewer
    // cores than threads stalls inference instead of helping.
    if (allowed <= minKeep) {
        __android_log_print(ANDROID_LOG_INFO, TAG,
                            "Depth inference affinity left untouched (%d allowed CPUs <= %d threads)",
                            allowed, minKeep);
        return JNI_FALSE;
    }
    cpu_set_t prev = mask;
    CPU_CLR((size_t) avoidCpu, &mask);
    if (sched_setaffinity(0, sizeof(mask), &mask) != 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG,
                            "sched_setaffinity(exclude cpu %d) failed: %s",
                            avoidCpu, strerror(errno));
        return JNI_FALSE;
    }
    if (!hasSavedAffinity) {
        savedAffinity = prev;
        hasSavedAffinity = 1;
    }
    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "Depth inference affinity: excluded render CPU %d (%d -> %d CPUs for %d threads)",
                        avoidCpu, allowed, allowed - 1, minKeep);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XnnpackDelegate_nativeRestoreAffinity(
        JNIEnv* env, jclass clazz) {
    (void) env;
    (void) clazz;
    if (!hasSavedAffinity) {
        return;
    }
    if (sched_setaffinity(0, sizeof(savedAffinity), &savedAffinity) != 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG,
                            "sched_setaffinity restore failed: %s", strerror(errno));
    }
    hasSavedAffinity = 0;
}
