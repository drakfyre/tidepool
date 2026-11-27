package com.jazzy.tidepool;

import android.util.Log;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;

/**
 * Lets THIS process see selected hidden framework APIs (Horizon's SpaceManagerClient), the way
 * LSPosed's AndroidHiddenApiBypass does it, but written small enough to read.
 *
 * Android hides internal methods from apps at LOOKUP time (getDeclaredMethod etc. pretend they
 * don't exist). Its own off-switch, VMRuntime.setHiddenApiExemptions(prefixes), is hidden too.
 * So: with sun.misc.Unsafe we walk VMRuntime's native ArtMethod array directly and turn each
 * entry into a real Method by planting it in a MethodHandle and asking revealDirect() for the
 * member. That never goes through the checked lookup. Then we call the exemption once with a
 * narrow prefix. Nothing outside this process changes, nothing persists.
 *
 * The Mirror* classes copy the field names/types of the real runtime classes; ART lays fields
 * out by type and name, so Unsafe offsets measured on a mirror match the real class.
 */
final class HiddenApi {
    static final String TAG = LauncherActivity.TAG;

    // ---- mirrors of runtime classes (layout only, never instantiated)
    @SuppressWarnings("unused") static class MirrorMethodHandle {
        private final java.lang.invoke.MethodType type = null;
        private java.lang.invoke.MethodType nominalType;
        private MethodHandle cachedSpreadInvoker;
        protected final int handleKind = 0;
        protected final long artFieldOrMethod = 0;
    }
    @SuppressWarnings("unused") static final class MirrorMethodHandleImpl extends MirrorMethodHandle {
        private final MethodHandleInfo info = null;
    }
    @SuppressWarnings("unused") static final class MirrorHandleInfo {
        private final java.lang.reflect.Member member = null;
        private final MethodHandle handle = null;
    }
    @SuppressWarnings("unused") static final class MirrorClass {
        private transient ClassLoader classLoader;
        private transient Class<?> componentType;
        private transient Object dexCache;
        private transient Object extData;
        private transient Object[] ifTable;
        private transient String name;
        private transient Class<?> superClass;
        private transient Object vtable;
        private transient long iFields;
        private transient long methods;
        private transient long sFields;
        private transient int accessFlags;
        private transient int classFlags;
        private transient int classSize;
        private transient int clinitThreadId;
        private transient int dexClassDefIndex;
        private transient volatile int dexTypeIndex;
        private transient int numReferenceInstanceFields;
        private transient int numReferenceStaticFields;
        private transient int objectSize;
        private transient int objectSizeAllocFastPath;
        private transient int primitiveType;
        private transient int referenceInstanceOffsets;
        private transient int status;
        private transient short copiedMethodsOffset;
        private transient short virtualMethodsOffset;
    }
    /** Two neighbouring methods, to measure the ArtMethod stride and the array header. */
    @SuppressWarnings("unused") static final class NeverCall {
        static void a() { }
        static void b() { }
    }

    static boolean done;

    /** Exempt the given descriptor prefixes (e.g. "Lhorizonos/") from hidden-API checks. */
    static synchronized boolean exempt(String... prefixes) {
        if (done) return true;
        try {
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            java.lang.reflect.Field tf = uc.getDeclaredField("theUnsafe");
            tf.setAccessible(true);
            Object u = tf.get(null);
            Method objectFieldOffset = uc.getMethod("objectFieldOffset", java.lang.reflect.Field.class);
            Method getLong = uc.getMethod("getLong", Object.class, long.class);
            Method putLong = uc.getMethod("putLong", Object.class, long.class, long.class);
            Method getInt = uc.getMethod("getInt", long.class);
            Method getObject = uc.getMethod("getObject", Object.class, long.class);
            Method putObject = uc.getMethod("putObject", Object.class, long.class, Object.class);

            long artOff = (Long) objectFieldOffset.invoke(u, MirrorMethodHandle.class.getDeclaredField("artFieldOrMethod"));
            long infoOff = (Long) objectFieldOffset.invoke(u, MirrorMethodHandleImpl.class.getDeclaredField("info"));
            long methodsOff = (Long) objectFieldOffset.invoke(u, MirrorClass.class.getDeclaredField("methods"));
            long memberOff = (Long) objectFieldOffset.invoke(u, MirrorHandleInfo.class.getDeclaredField("member"));

            MethodHandles.Lookup lk = MethodHandles.lookup();
            MethodHandle ma = lk.unreflect(NeverCall.class.getDeclaredMethod("a"));
            MethodHandle mb = lk.unreflect(NeverCall.class.getDeclaredMethod("b"));
            long aAddr = (Long) getLong.invoke(u, ma, artOff), bAddr = (Long) getLong.invoke(u, mb, artOff);
            long aMethods = (Long) getLong.invoke(u, NeverCall.class, methodsOff);
            long size = bAddr - aAddr;                       // one ArtMethod
            long bias = aAddr - aMethods - size;             // LengthPrefixedArray header (a is entry 1: entry 0 = <init>)
            if (size <= 0 || size > 256 || bias < 0 || bias > 64) {
                Log.w(TAG, "HIDDENAPI odd layout size=" + size + " bias=" + bias);
                // NeverCall's <init> may sort after a/b; fall back to a = entry 0
                bias = aAddr - aMethods;
                if (size <= 0 || size > 256 || bias < 0 || bias > 64) return false;
            }

            Class<?> vmr = Class.forName("dalvik.system.VMRuntime");
            long methods = (Long) getLong.invoke(u, vmr, methodsOff);
            int n = (Integer) getInt.invoke(u, methods);
            Method getRuntime = null, setExemptions = null;
            for (int i = 0; i < n; i++) {
                long m = methods + i * size + bias;
                putLong.invoke(u, ma, artOff, m);
                putObject.invoke(u, ma, infoOff, null);
                try { lk.revealDirect(ma); } catch (Throwable ignored) { }
                Object info = getObject.invoke(u, ma, infoOff);
                if (info == null) continue;
                Executable ex = (Executable) getObject.invoke(u, info, memberOff);
                if (!(ex instanceof Method)) continue;
                String nm = ex.getName();
                if (nm.equals("getRuntime")) getRuntime = (Method) ex;
                else if (nm.equals("setHiddenApiExemptions")) setExemptions = (Method) ex;
            }
            // put the borrowed handle back the way it was
            putLong.invoke(u, ma, artOff, aAddr);
            putObject.invoke(u, ma, infoOff, null);
            if (getRuntime == null || setExemptions == null) {
                Log.w(TAG, "HIDDENAPI VMRuntime methods not found (n=" + n + " size=" + size + " bias=" + bias + ")");
                return false;
            }
            Object rt = getRuntime.invoke(null);
            setExemptions.invoke(rt, (Object) prefixes);
            done = true;
            Log.i(TAG, "HIDDENAPI exempted " + java.util.Arrays.toString(prefixes) + " (ArtMethod " + size + " B, bias " + bias + ")");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "HIDDENAPI bypass failed", t);
            return false;
        }
    }
}
