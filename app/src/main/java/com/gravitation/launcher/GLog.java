package com.gravitation.launcher;

import android.util.Log;

import de.robv.android.xposed.XposedBridge;

final class GLog {
    private static final String TAG = "GravitationHook";

    private GLog() {
    }

    static void i(String tag, String msg) {
        try { Log.i(tag, msg); } catch (Throwable ignored) {}
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) {}
    }

    static void d(String tag, String msg) {
        try { Log.d(tag, msg); } catch (Throwable ignored) {}
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) {}
    }

    static void e(String tag, String msg) {
        try { Log.e(tag, msg); } catch (Throwable ignored) {}
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) {}
    }

    static void e(String tag, String msg, Throwable t) {
        try { Log.e(tag, msg, t); } catch (Throwable ignored) {}
        try { XposedBridge.log(TAG + ": " + msg + "\n" + Log.getStackTraceString(t)); } catch (Throwable ignored2) {
            try { XposedBridge.log(TAG + ": " + msg + " :: " + t); } catch (Throwable ignored3) {}
        }
    }
}
