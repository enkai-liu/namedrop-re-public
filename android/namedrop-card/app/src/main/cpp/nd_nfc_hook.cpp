// Native half of the LSPosed NFC coexist module (xposed/NfcCoexistModule.java). It is the module
// port of the NFC coexist hook (first a Frida script), variant rm-listen.
//
// It replaces libnfc_nci_jni.so's NFA_DisableListening(). While the Java hook is inside OUR
// rewritten doEnableDiscovery (reader mode + host routing + our ECP annotation), the call is
// swallowed and reports NFA_STATUS_OK. The NFCC then polls tech A with our frame AND keeps
// listening, so the Pixel is a card mid-burst (PM3: 0/39 -> 37/37). Every other caller gets the
// real function.
//
// Loaded into com.google.android.nfc by LSPosed: assets/native_init names this library, and
// the Java entry System.loadLibrary()s it, after which LSPosed calls native_init() and then
// our callback for every library dlopen()ed afterwards.
//
// Built only for arm64-v8a. Imports nothing but liblog and libc.

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <sys/system_properties.h>

#include <atomic>

#define TAG "NDHOOK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

// ---- LSPosed native API (github.com/LSPosed/LSPosed/wiki/Native-Hook) -------------------------
typedef int (*HookFunType)(void *func, void *replace, void **backup);   // 0 on success
typedef int (*UnhookFunType)(void *func);                               // 0 on success
typedef void (*NativeOnModuleLoaded)(const char *name, void *handle);
typedef struct {
    uint32_t version;
    HookFunType hook_func;
    UnhookFunType unhook_func;
} NativeAPIEntries;

static const char *kTargetLib = "libnfc_nci_jni.so";
static const char *kSymbol = "_Z20NFA_DisableListeningv";   // tNFA_STATUS NFA_DisableListening()
static const char *kEnableSymbol = "_Z19NFA_EnableListeningv"; // tNFA_STATUS NFA_EnableListening()
static const char *kEnableProp = "debug.namedrop.hook";      // "1" = our engine is running

static HookFunType g_hook = nullptr;
static uint8_t (*g_orig)() = nullptr;
static std::atomic<bool> g_installed{false};
static std::atomic<bool> g_in_ours{false};
static std::atomic<long> g_suppressed{0};
// Is the NFCC's listening (the card) off? Set by every real NFA_DisableListening, cleared by every
// NFA_EnableListening (both pass through us). Native turns listening back on only when reader mode
// goes OFF, so once an unhooked reader-mode call has turned it off, our rewrites (reader mode stays
// on) never bring it back and there is nothing left to suppress. Seen 2026-12-02, first LSPosed
// take: the app's first re-arm ran before the module was armed, then 18 rewrites, 0 suppressions,
// listening off throughout. The Java half resets it with a listen-only call when this is set.
static std::atomic<bool> g_listen_off{false};
static uint8_t (*g_orig_enable)() = nullptr;
static std::atomic<bool> g_enable_installed{false};

static uint8_t replacement_enable_listening() {
    g_listen_off.store(false);
    return g_orig_enable ? g_orig_enable() : 0;
}

static uint8_t replacement_disable_listening() {
    if (g_in_ours.load()) {
        g_suppressed.fetch_add(1);
        return 0;   // NFA_STATUS_OK, and listening stays on
    }
    g_listen_off.store(true);
    return g_orig ? g_orig() : 0;
}

static void install(void *handle, const char *from) {
    if (g_installed.load() || g_hook == nullptr) return;
    void *esym = dlsym(handle, kEnableSymbol);
    if (esym != nullptr && g_hook(esym, (void *) replacement_enable_listening, (void **) &g_orig_enable) == 0
            && g_orig_enable != nullptr) {
        g_enable_installed.store(true);
        LOGI("native: hooked %s via %s", kEnableSymbol, from);
    } else {
        LOGW("native: %s not hooked (%s) -- listening state is tracked one way only", kEnableSymbol, from);
    }
    void *sym = dlsym(handle, kSymbol);
    if (sym == nullptr) {
        LOGW("native: %s not found in %s (%s)", kSymbol, kTargetLib, from);
        return;
    }
    int rc = g_hook(sym, (void *) replacement_disable_listening, (void **) &g_orig);
    if (rc == 0 && g_orig != nullptr) {
        g_installed.store(true);
        LOGI("native: hooked %s via %s", kSymbol, from);
    } else {
        LOGW("native: hook_func(%s) failed rc=%d", kSymbol, rc);
    }
}

static bool ends_with(const char *s, const char *suffix) {
    size_t n = strlen(s), m = strlen(suffix);
    return n >= m && strcmp(s + n - m, suffix) == 0;
}

static void on_library_loaded(const char *name, void *handle) {
    if (name != nullptr && ends_with(name, kTargetLib)) install(handle, "dlopen callback");
}

extern "C" [[gnu::visibility("default")]] [[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    g_hook = entries->hook_func;
    // Normally the NFC service loads libnfc_nci_jni.so after us. If it is already in, hook now.
    void *h = dlopen(kTargetLib, RTLD_NOW | RTLD_NOLOAD);
    if (h != nullptr) install(h, "already loaded");
    LOGI("native: native_init api v%u, target %s", entries->version, h ? "already loaded" : "pending");
    return on_library_loaded;
}

// ---- JNI for xposed/NfcCoexistModule ------------------------------------------------------------
extern "C" JNIEXPORT jboolean JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeInstalled(JNIEnv *, jclass) {
    return g_installed.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeSetInOurs(JNIEnv *, jclass, jboolean on) {
    g_in_ours.store(on == JNI_TRUE);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeSuppressed(JNIEnv *, jclass) {
    return (jlong) g_suppressed.load();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeListenOff(JNIEnv *, jclass) {
    return g_listen_off.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeListenTracked(JNIEnv *, jclass) {
    return g_enable_installed.load() ? JNI_TRUE : JNI_FALSE;
}

// Read in native code: no hidden-API reflection on android.os.SystemProperties inside the NFC service.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_namedrop_card_xposed_NfcCoexistModule_nativeEnabled(JNIEnv *, jclass) {
    char v[PROP_VALUE_MAX] = {0};
    __system_property_get(kEnableProp, v);
    return strcmp(v, "1") == 0 ? JNI_TRUE : JNI_FALSE;
}
