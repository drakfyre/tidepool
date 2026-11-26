// Headless OpenXR head tracker for a windowed (2D panel) app.
// Opens an XR_MND_headless session (no rendering, no swapchains) and keeps the latest
// VIEW pose relative to LOCAL and STAGE space for the Java side to read.
#include <dlfcn.h>
#include <jni.h>
#include <EGL/egl.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_TIMESPEC
#define XR_USE_GRAPHICS_API_OPENGL_ES
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

static JavaVM *g_vm;
static jobject g_ctx;
static XrInstance g_inst = XR_NULL_HANDLE;
static XrSession g_sess = XR_NULL_HANDLE;
static XrSpace g_view = XR_NULL_HANDLE, g_local = XR_NULL_HANDLE, g_stage = XR_NULL_HANDLE, g_lfloor = XR_NULL_HANDLE, g_stat = XR_NULL_HANDLE;
static int g_hasLocalFloor = 0, g_hasStat = 0;
static pthread_t g_thread;
static volatile int g_run = 0, g_running = 0, g_hasTimespec = 0;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static float g_pose[28];     // local: qx qy qz qw px py pz, stage: same
static int g_flags = 0;      // bit0 local orient valid, bit1 local pos valid, bit2/3 stage
static long g_count = 0;
static char g_status[4096] = "not started";
static char g_exts[4096] = "";
static XrSessionState g_state = XR_SESSION_STATE_UNKNOWN;
static PFN_xrConvertTimespecTimeToTimeKHR pConvert;
static int g_hasHeadless = 0;
static int g_restarts = 0;
static volatile int g_rebuild = 0;   // times the session was rebuilt (shown in status)
static void teardown(int all);

// --- a tiny invisible GLES context to satisfy xrCreateSession (loaded with dlopen so the
// .so doesn't depend on Termux's EGL at link time)
static EGLDisplay g_dpy;
static EGLConfig g_cfg;
static EGLContext g_glctx;
static char g_eglerr[128] = "";

static int make_gl(void) {
    void *h = dlopen("libEGL.so", RTLD_NOW);
    if (!h) { snprintf(g_eglerr, sizeof g_eglerr, "dlopen libEGL failed"); return 0; }
#define L(name) __typeof__(&name) p_##name = (__typeof__(&name)) dlsym(h, #name)
    L(eglGetDisplay); L(eglInitialize); L(eglChooseConfig); L(eglCreateContext);
    L(eglCreatePbufferSurface); L(eglMakeCurrent); L(eglGetError);
#undef L
    g_dpy = p_eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!p_eglInitialize(g_dpy, NULL, NULL)) { snprintf(g_eglerr, sizeof g_eglerr, "eglInitialize 0x%x", p_eglGetError()); return 0; }
    EGLint ca[] = {EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                   EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
    EGLint nc = 0;
    if (!p_eglChooseConfig(g_dpy, ca, &g_cfg, 1, &nc) || nc < 1) { snprintf(g_eglerr, sizeof g_eglerr, "eglChooseConfig 0x%x", p_eglGetError()); return 0; }
    EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    g_glctx = p_eglCreateContext(g_dpy, g_cfg, EGL_NO_CONTEXT, xa);
    if (g_glctx == EGL_NO_CONTEXT) { snprintf(g_eglerr, sizeof g_eglerr, "eglCreateContext 0x%x", p_eglGetError()); return 0; }
    EGLint sa[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    EGLSurface sur = p_eglCreatePbufferSurface(g_dpy, g_cfg, sa);
    if (!p_eglMakeCurrent(g_dpy, sur, sur, g_glctx)) { snprintf(g_eglerr, sizeof g_eglerr, "eglMakeCurrent 0x%x", p_eglGetError()); return 0; }
    return 1;
}

static XrSystemId g_sys;
static XrResult create_session(void);

static void status(const char *fmt, ...) {
    __builtin_va_list ap;
    __builtin_va_start(ap, fmt);
    pthread_mutex_lock(&g_lock);
    vsnprintf(g_status, sizeof g_status, fmt, ap);
    pthread_mutex_unlock(&g_lock);
    __builtin_va_end(ap);
}

static int locate(XrSpace base, XrTime t, float *out) {
    XrSpaceLocation loc = {XR_TYPE_SPACE_LOCATION};
    if (base == XR_NULL_HANDLE || xrLocateSpace(g_view, base, t, &loc) != XR_SUCCESS) return 0;
    XrPosef p = loc.pose;
    float v[7] = {p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w,
                  p.position.x, p.position.y, p.position.z};
    memcpy(out, v, sizeof v);
    int f = 0;
    if (loc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT) f |= 1;
    if (loc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) f |= 2;
    return f;
}

static void *loop(void *arg) {
    (void) arg;
    char ev_log[256] = "";
    if (g_sess == XR_NULL_HANDLE) {
        XrResult r = create_session();
        if (r != XR_SUCCESS) { g_run = 0; return NULL; }
    }
    while (g_run) {
        XrEventDataBuffer ev = {XR_TYPE_EVENT_DATA_BUFFER};
        while (xrPollEvent(g_inst, &ev) == XR_SUCCESS) {
            if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                XrEventDataSessionStateChanged *sc = (XrEventDataSessionStateChanged *) &ev;
                g_state = sc->state;
                snprintf(ev_log + strlen(ev_log), sizeof ev_log - strlen(ev_log), " st%d", (int) g_state);
                if (g_state == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi = {XR_TYPE_SESSION_BEGIN_INFO};
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    XrResult r = xrBeginSession(g_sess, &bi);
                    if (r != XR_SUCCESS) {
                        bi.primaryViewConfigurationType = 0;
                        r = xrBeginSession(g_sess, &bi);
                    }
                    g_running = (r == XR_SUCCESS);
                    snprintf(ev_log + strlen(ev_log), sizeof ev_log - strlen(ev_log), " begin=%d", (int) r);
                } else if (g_state == XR_SESSION_STATE_STOPPING) {
                    xrEndSession(g_sess);
                    g_running = 0;
                } else if (g_state == XR_SESSION_STATE_EXITING || g_state == XR_SESSION_STATE_LOSS_PENDING) {
                    g_running = 0;
                    g_rebuild = (g_state == XR_SESSION_STATE_LOSS_PENDING) ? 2 : 1;
                }
            }
            ev.type = XR_TYPE_EVENT_DATA_BUFFER;
        }
        if (g_rebuild) {   // runtime ended the session: make a new one (instance too on loss)
            int all = g_rebuild == 2;
            g_rebuild = 0;
            teardown(all);
            g_restarts++;
            usleep(500000);
            if (all) { status("session lost; recreate the instance on next start"); g_run = 0; break; }
            if (create_session() != XR_SUCCESS) { usleep(1000000); continue; }
            ev_log[0] = 0;
            continue;
        }
        if (!g_running) {
            status("waiting: state=%d restarts=%d events:%s", (int) g_state, g_restarts, ev_log);
            usleep(20000);
            continue;
        }
        XrTime t = 0;
        if (g_hasTimespec && g_hasHeadless) {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            pConvert(g_inst, &ts, &t);
        } else {
            XrFrameState fs = {XR_TYPE_FRAME_STATE};
            XrFrameWaitInfo wi = {XR_TYPE_FRAME_WAIT_INFO};
            if (xrWaitFrame(g_sess, &wi, &fs) != XR_SUCCESS) { usleep(10000); continue; }
            XrFrameBeginInfo bi = {XR_TYPE_FRAME_BEGIN_INFO};
            xrBeginFrame(g_sess, &bi);
            XrFrameEndInfo ei = {XR_TYPE_FRAME_END_INFO};
            ei.displayTime = fs.predictedDisplayTime;
            ei.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            xrEndFrame(g_sess, &ei);
            t = fs.predictedDisplayTime;
        }
        float tmp[28] = {0};
        int f = locate(g_local, t, tmp) | (locate(g_stage, t, tmp + 7) << 2) | (locate(g_lfloor, t, tmp + 14) << 4)
              | (locate(g_stat, t, tmp + 21) << 6);
        pthread_mutex_lock(&g_lock);
        memcpy(g_pose, tmp, sizeof tmp);
        g_flags = f;
        g_count++;
        snprintf(g_status, sizeof g_status, "tracking: state=%d flags=%d n=%ld timespec=%d restarts=%d events:%s",
                 (int) g_state, f, g_count, g_hasTimespec, g_restarts, ev_log);
        pthread_mutex_unlock(&g_lock);
        if (g_hasTimespec && g_hasHeadless) usleep(4000);
    }
    return NULL;
}

#define CHECK(call, what) do { XrResult _r = (call); if (_r != XR_SUCCESS) { \
    status("%s failed: %d", what, (int) _r); return _r; } } while (0)

static XrResult create_session(void) {
    XrSessionCreateInfo sc = {XR_TYPE_SESSION_CREATE_INFO};
    sc.systemId = g_sys;
    XrGraphicsBindingOpenGLESAndroidKHR gb = {XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    if (!g_hasHeadless) {
        PFN_xrGetOpenGLESGraphicsRequirementsKHR req = NULL;
        xrGetInstanceProcAddr(g_inst, "xrGetOpenGLESGraphicsRequirementsKHR", (PFN_xrVoidFunction *) &req);
        XrGraphicsRequirementsOpenGLESKHR gr = {XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        if (req) req(g_inst, g_sys, &gr);
        if (!make_gl()) { status("GL context failed: %s", g_eglerr); return XR_ERROR_RUNTIME_FAILURE; }
        gb.display = g_dpy; gb.config = g_cfg; gb.context = g_glctx;
        sc.next = &gb;
    }
    CHECK(xrCreateSession(g_inst, &sc, &g_sess), g_hasHeadless ? "xrCreateSession(headless)" : "xrCreateSession(gles)");
    XrReferenceSpaceCreateInfo rs = {XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    rs.poseInReferenceSpace.orientation.w = 1;
    rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
    CHECK(xrCreateReferenceSpace(g_sess, &rs, &g_view), "view space");
    rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    CHECK(xrCreateReferenceSpace(g_sess, &rs, &g_local), "local space");
    rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_STAGE;
    if (xrCreateReferenceSpace(g_sess, &rs, &g_stage) != XR_SUCCESS) g_stage = XR_NULL_HANDLE;
    if (g_hasStat) {
        rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_STATIONARY_EXT;
        if (xrCreateReferenceSpace(g_sess, &rs, &g_stat) != XR_SUCCESS) g_stat = XR_NULL_HANDLE;
    }
    if (g_hasLocalFloor) {
        rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT;
        if (xrCreateReferenceSpace(g_sess, &rs, &g_lfloor) != XR_SUCCESS) g_lfloor = XR_NULL_HANDLE;
    }
    status("session created (%s), waiting for READY", g_hasHeadless ? "headless" : "gles");
    return XR_SUCCESS;
}

static void destroy_space(XrSpace *s) { if (*s != XR_NULL_HANDLE) { xrDestroySpace(*s); *s = XR_NULL_HANDLE; } }

/** Drop the session (and with all=1 the instance too) so the next start builds fresh ones.
 *  Needed when the activity is recreated: the instance is bound to the old activity and the
 *  runtime leaves its session parked in IDLE forever (seen when a BT mouse/keyboard connects). */
static void teardown(int all) {
    pthread_mutex_lock(&g_lock);
    g_flags = 0;
    pthread_mutex_unlock(&g_lock);
    g_running = 0;
    destroy_space(&g_view); destroy_space(&g_local); destroy_space(&g_stage);
    destroy_space(&g_lfloor); destroy_space(&g_stat);
    if (g_sess != XR_NULL_HANDLE) { xrDestroySession(g_sess); g_sess = XR_NULL_HANDLE; }
    g_state = XR_SESSION_STATE_UNKNOWN;
    if (all && g_inst != XR_NULL_HANDLE) { xrDestroyInstance(g_inst); g_inst = XR_NULL_HANDLE; pConvert = NULL; }
}

JNIEXPORT jint JNICALL
Java_com_example_stereowindow_HeadTracker_nativeStart(JNIEnv *env, jclass cls, jobject activity) {
    (void) cls;
    (*env)->GetJavaVM(env, &g_vm);
    if (g_ctx && !(*env)->IsSameObject(env, g_ctx, activity)) {
        // new activity instance (recreated): rebuild instance + session for it
        if (g_run) { g_run = 0; pthread_join(g_thread, NULL); }
        teardown(1);
        (*env)->DeleteGlobalRef(env, g_ctx);
        g_ctx = NULL;
        g_restarts++;
    }
    if (g_run) return 0;
    if (!g_ctx) g_ctx = (*env)->NewGlobalRef(env, activity);

    if (g_inst == XR_NULL_HANDLE) {
        PFN_xrInitializeLoaderKHR init = NULL;
        xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction *) &init);
        if (!init) { status("no xrInitializeLoaderKHR"); return -1; }
        XrLoaderInitInfoAndroidKHR li = {XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        li.applicationVM = g_vm;
        li.applicationContext = g_ctx;
        CHECK(init((XrLoaderInitInfoBaseHeaderKHR *) &li), "xrInitializeLoaderKHR");

        uint32_t n = 0;
        CHECK(xrEnumerateInstanceExtensionProperties(NULL, 0, &n, NULL), "enumExt");
        XrExtensionProperties props[256];
        if (n > 256) n = 256;
        for (uint32_t i = 0; i < n; i++) props[i] = (XrExtensionProperties) {XR_TYPE_EXTENSION_PROPERTIES};
        xrEnumerateInstanceExtensionProperties(NULL, n, &n, props);
        int hasHeadless = 0;
        g_exts[0] = 0;
        for (uint32_t i = 0; i < n; i++) {
            strncat(g_exts, props[i].extensionName, sizeof g_exts - strlen(g_exts) - 2);
            strncat(g_exts, " ", sizeof g_exts - strlen(g_exts) - 1);
            if (!strcmp(props[i].extensionName, XR_MND_HEADLESS_EXTENSION_NAME)) hasHeadless = 1;
            if (!strcmp(props[i].extensionName, XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME)) g_hasTimespec = 1;
            if (!strcmp(props[i].extensionName, XR_EXT_LOCAL_FLOOR_EXTENSION_NAME)) g_hasLocalFloor = 1;
            if (!strcmp(props[i].extensionName, XR_EXT_STATIONARY_REFERENCE_SPACE_EXTENSION_NAME)) g_hasStat = 1;
        }
        const char *exts[6];
        uint32_t ne = 0;
        exts[ne++] = XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME;
        if (hasHeadless) exts[ne++] = XR_MND_HEADLESS_EXTENSION_NAME;
        if (g_hasTimespec) exts[ne++] = XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME;
        if (!hasHeadless) exts[ne++] = XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME;
        if (g_hasLocalFloor) exts[ne++] = XR_EXT_LOCAL_FLOOR_EXTENSION_NAME;
        if (g_hasStat) exts[ne++] = XR_EXT_STATIONARY_REFERENCE_SPACE_EXTENSION_NAME;
        g_hasHeadless = hasHeadless;
        if (!hasHeadless) status("no XR_MND_headless (%u exts); using a hidden GLES session", n);

        XrInstanceCreateInfoAndroidKHR ai = {XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        ai.applicationVM = g_vm;
        ai.applicationActivity = g_ctx;
        XrInstanceCreateInfo ci = {XR_TYPE_INSTANCE_CREATE_INFO};
        ci.next = &ai;
        strcpy(ci.applicationInfo.applicationName, "Tidepool");
        ci.applicationInfo.applicationVersion = 1;
        ci.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 34);
        ci.enabledExtensionCount = ne;
        ci.enabledExtensionNames = exts;
        CHECK(xrCreateInstance(&ci, &g_inst), "xrCreateInstance");
        if (g_hasTimespec)
            xrGetInstanceProcAddr(g_inst, "xrConvertTimespecTimeToTimeKHR", (PFN_xrVoidFunction *) &pConvert);
        if (!pConvert) g_hasTimespec = 0;
    }

    XrSystemGetInfo sg = {XR_TYPE_SYSTEM_GET_INFO};
    sg.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    CHECK(xrGetSystem(g_inst, &sg, &g_sys), "xrGetSystem");
    status("starting session thread");
    g_run = 1;
    pthread_create(&g_thread, NULL, loop, NULL);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_example_stereowindow_HeadTracker_nativeStop(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    if (!g_run) return;
    g_run = 0;
    pthread_join(g_thread, NULL);
    // keep the session/instance alive across pause/resume; the runtime stops it if needed
}

JNIEXPORT jint JNICALL
Java_com_example_stereowindow_HeadTracker_nativeGetPose(JNIEnv *env, jclass cls, jfloatArray out) {
    (void) cls;
    pthread_mutex_lock(&g_lock);
    float tmp[28];
    memcpy(tmp, g_pose, sizeof tmp);
    int f = g_flags;
    pthread_mutex_unlock(&g_lock);
    (*env)->SetFloatArrayRegion(env, out, 0, 28, tmp);
    return f;
}

/** Head pose (stationary space, else stage) at a CLOCK_MONOTONIC time in ns, asked of the
 *  runtime directly (it keeps recent pose history), for matching camera capture times. */
JNIEXPORT jint JNICALL
Java_com_example_stereowindow_HeadTracker_nativePoseAt(JNIEnv *env, jclass cls, jlong ns, jfloatArray out) {
    (void) cls;
    if (!g_running || !pConvert || g_sess == XR_NULL_HANDLE) return 0;
    struct timespec ts;
    ts.tv_sec = (time_t) (ns / 1000000000LL);
    ts.tv_nsec = (long) (ns % 1000000000LL);
    XrTime t;
    if (pConvert(g_inst, &ts, &t) != XR_SUCCESS) return 0;
    float v[7];
    int f = locate(g_stat != XR_NULL_HANDLE ? g_stat : g_stage, t, v);
    if ((f & 3) == 3) (*env)->SetFloatArrayRegion(env, out, 0, 7, v);
    return f;
}

JNIEXPORT jstring JNICALL
Java_com_example_stereowindow_HeadTracker_nativeExtensions(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, g_exts);
}

JNIEXPORT jstring JNICALL
Java_com_example_stereowindow_HeadTracker_nativeStatus(JNIEnv *env, jclass cls) {
    (void) cls;
    char buf[4096];
    pthread_mutex_lock(&g_lock);
    memcpy(buf, g_status, sizeof buf);
    pthread_mutex_unlock(&g_lock);
    return (*env)->NewStringUTF(env, buf);
}
