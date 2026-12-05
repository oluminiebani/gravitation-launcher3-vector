package com.gravitation.launcher;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class GravitationHook implements IXposedHookLoadPackage {

    private static final String TAG = "GravitationHook";
    private static final Set<String> LAUNCHER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3.quickstep"
    ));

    private static final String[] LAUNCHER_CLASS_CANDIDATES = new String[]{
            "com.android.launcher3.Launcher",
            "com.android.launcher3.uioverrides.QuickstepLauncher",
            "com.android.launcher3.Launcher3QuickStep",
            "com.android.searchlauncher.SearchLauncher",
            "com.android.launcher3.uioverrides.QuickstepLauncher",
            "com.android.launcher3.BubbleTextView"
    };

    private static final String[] WORKSPACE_CLASSES = new String[]{
            "com.android.launcher3.Workspace",
            "com.android.launcher3.PagedView",
            "com.android.launcher3.CellLayout"
    };
    private static final String[] HOTSEAT_CLASSES = new String[]{
            "com.android.launcher3.Hotseat"
    };
    private static final String[] QSB_CONTAINER_CLASSES = new String[]{
            "com.android.launcher3.qsb.QsbContainerView",
            "com.android.launcher3.qsb.QsbWidgetHostView",
            "com.android.launcher3.widget.LauncherAppWidgetHostView"
    };
    private static final String[] TOP_PANEL_NAME_HINTS = new String[]{
            "qsb", "smartspace", "at_a_glance", "ataglance", "glance", "search_container", "workspace_widget", "important", "overview", "top_panel"
    };

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) return;
        if (!isTargetPackage(lpparam.packageName)) return;

        GLog.i(TAG, "handleLoadPackage: hooking package=" + lpparam.packageName + " process=" + lpparam.processName);

        hookActivityLifecycle(lpparam);
        hookLauncherSpecific(lpparam);
        hookInstrumentation(lpparam);
        hookActivityThread(lpparam);
    }

    private boolean isTargetPackage(String pkg) {
        if (LAUNCHER_PACKAGES.contains(pkg)) return true;
        return pkg.contains("launcher3") || pkg.endsWith(".launcher") || pkg.contains("nexuslauncher");
    }

    private void hookLauncherSpecific(final XC_LoadPackage.LoadPackageParam lpparam) {
        for (String clsName : LAUNCHER_CLASS_CANDIDATES) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader);
                if (cls == null) {
                    GLog.d(TAG, "class not found: " + clsName);
                    continue;
                }
                hookLifecycleMethods(cls);
                GLog.i(TAG, "hooked launcher class " + clsName);
            } catch (Throwable t) {
                GLog.e(TAG, "skip hook class " + clsName, t);
            }
        }
        hookWorkspacePageChanges(lpparam);
    }

    private void hookWorkspacePageChanges(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> workspace = XposedHelpers.findClassIfExists("com.android.launcher3.Workspace", lpparam.classLoader);
            if (workspace == null) return;
            XC_MethodHook pageHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof View)) return;
                        Context ctx = ((View) param.thisObject).getContext();
                        if (!(ctx instanceof Activity)) return;
                        Activity a = asLauncherActivity(ctx);
                        if (a == null) return;
                        LauncherState s = stateFor(a);
                        if (s != null) s.onPageSettled(a);
                    } catch (Throwable t) {
                        GLog.e(TAG, "workspace page hook error", t);
                    }
                }
            };
            // AOSP/Launcher3 variants
            for (String m : new String[]{"onPageEndTransition", "snapToPage", "onPageEndMoving"}) {
                try {
                    XposedBridge.hookAllMethods(workspace, m, pageHook);
                } catch (Throwable ignored) {
                }
            }
            GLog.i(TAG, "hooked Workspace page change methods");
        } catch (Throwable t) {
            GLog.e(TAG, "hookWorkspacePageChanges failed", t);
        }
    }

    private void hookActivityLifecycle(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> activityClass = XposedHelpers.findClass("android.app.Activity", lpparam.classLoader);

            XposedBridge.hookAllMethods(activityClass, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        GLog.i(TAG, "Activity.onCreate: " + activity.getClass().getName());
                        getOrCreateState(activity).onCreate(activity);
                    } catch (Throwable t) {
                        GLog.e(TAG, "onCreate hook error", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        GLog.i(TAG, "Activity.onResume: " + activity.getClass().getName());
                        getOrCreateState(activity).onResume(activity);
                    } catch (Throwable t) {
                        GLog.e(TAG, "onResume hook error", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        LauncherState state = stateFor(activity);
                        if (state != null) state.onPause();
                    } catch (Throwable t) {
                        GLog.e(TAG, "onPause hook error", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onDestroy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        LauncherState state = stateFor(activity);
                        if (state != null) state.onDestroy();
                    } catch (Throwable t) {
                        GLog.e(TAG, "onDestroy hook error", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onWindowFocusChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        boolean hasFocus = (boolean) param.args[0];
                        if (hasFocus) {
                            LauncherState state = stateFor(activity);
                            if (state != null) state.onFocusGain();
                        }
                    } catch (Throwable t) {
                        GLog.e(TAG, "onWindowFocusChanged hook error", t);
                    }
                }
            });

            GLog.i(TAG, "hooked android.app.Activity lifecycle methods");
        } catch (Throwable t) {
            GLog.e(TAG, "hookActivityLifecycle failed", t);
        }
    }

    private void hookInstrumentation(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> instrClass = XposedHelpers.findClass("android.app.Instrumentation", lpparam.classLoader);
            XposedBridge.hookAllMethods(instrClass, "callActivityOnResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    bindFromArgs(param.args);
                }
            });
            XposedBridge.hookAllMethods(instrClass, "callActivityOnCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    bindFromArgs(param.args);
                }
            });
            XposedBridge.hookAllMethods(instrClass, "callActivityOnPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    pauseFromArgs(param.args);
                }
            });
            GLog.i(TAG, "hooked Instrumentation callbacks");
        } catch (Throwable t) {
            GLog.e(TAG, "hookInstrumentation failed", t);
        }
    }

    private void hookActivityThread(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> at = XposedHelpers.findClassIfExists("android.app.ActivityThread", lpparam.classLoader);
            if (at == null) return;
            XposedBridge.hookAllMethods(at, "handleResumeActivity", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object activity = null;
                        // common signatures vary across Android versions
                        for (Object arg : param.args) {
                            if (arg instanceof Activity) {
                                activity = arg;
                                break;
                            }
                        }
                        if (activity == null) {
                            try {
                                Object token = param.args != null && param.args.length > 0 ? param.args[0] : null;
                                Object activities = XposedHelpers.getObjectField(param.thisObject, "mActivities");
                                if (activities instanceof java.util.Map && token != null) {
                                    Object record = ((java.util.Map<?, ?>) activities).get(token);
                                    if (record != null) {
                                        activity = XposedHelpers.getObjectField(record, "activity");
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (activity instanceof Activity) {
                            Activity a = asLauncherActivity(activity);
                            if (a != null) {
                                GLog.d(TAG, "ActivityThread.handleResumeActivity: " + a.getClass().getName());
                                getOrCreateState(a).onResume(a);
                            }
                        }
                    } catch (Throwable t) {
                        GLog.e(TAG, "handleResumeActivity hook error", t);
                    }
                }
            });
            GLog.i(TAG, "hooked ActivityThread.handleResumeActivity");
        } catch (Throwable t) {
            GLog.e(TAG, "hookActivityThread failed", t);
        }
    }

    private void bindFromArgs(Object[] args) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg instanceof Activity) {
                Activity a = asLauncherActivity(arg);
                if (a != null) {
                    try {
                        getOrCreateState(a).onResume(a);
                    } catch (Throwable t) {
                        GLog.e(TAG, "bindFromArgs failed", t);
                    }
                }
                return;
            }
        }
    }

    private void pauseFromArgs(Object[] args) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg instanceof Activity) {
                Activity a = asLauncherActivity(arg);
                if (a != null) {
                    LauncherState s = stateFor(a);
                    if (s != null) s.onPause();
                }
                return;
            }
        }
    }

    private void hookLifecycleMethods(Class<?> cls) {
        try {
            XposedHelpers.findAndHookMethod(cls, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) return;
                        Activity a = (Activity) param.thisObject;
                        GLog.i(TAG, "direct onCreate: " + a.getClass().getName());
                        getOrCreateState(a).onCreate(a);
                    } catch (Throwable t) {
                        GLog.e(TAG, "direct onCreate error", t);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) return;
                        Activity a = (Activity) param.thisObject;
                        GLog.i(TAG, "direct onResume: " + a.getClass().getName());
                        getOrCreateState(a).onResume(a);
                    } catch (Throwable t) {
                        GLog.e(TAG, "direct onResume error", t);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private Activity asLauncherActivity(Object obj) {
        if (!(obj instanceof Activity)) return null;
        Activity a = (Activity) obj;
        try {
            String name = a.getClass().getName();
            String pkg = a.getPackageName();
            if (isTargetPackage(pkg)) return a;
            if (name.startsWith("com.android.launcher3.")) return a;
            if (name.contains("Launcher")) return a;
        } catch (Throwable t) {
            GLog.e(TAG, "asLauncherActivity error", t);
        }
        return null;
    }

    private static final java.util.WeakHashMap<Activity, LauncherState> STATES = new java.util.WeakHashMap<>();

    private static synchronized LauncherState getOrCreateState(Activity activity) {
        LauncherState s = STATES.get(activity);
        if (s == null) {
            s = new LauncherState();
            STATES.put(activity, s);
            GLog.i(TAG, "created LauncherState for " + activity.getClass().getName());
        }
        return s;
    }

    private static synchronized LauncherState stateFor(Activity activity) {
        return STATES.get(activity);
    }

    private static final class LauncherState {
        private WeakReference<Activity> activityRef;
        private ShakeDetector shakeDetector;
        private GravityEngine gravityEngine;
        private SensorManager sensorManager;
        private boolean initialized;
        private final Runnable toggleRunnable = new Runnable() {
            @Override
            public void run() {
                toggle();
            }
        };

        synchronized void onCreate(Activity activity) {
            if (activity == null) return;
            if (initialized && activityRef != null && activityRef.get() == activity) return;
            activityRef = new WeakReference<>(activity);
            sensorManager = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
            gravityEngine = new GravityEngine();
            Display display = null;
            try {
                display = activity.getWindowManager().getDefaultDisplay();
            } catch (Throwable ignored) {
            }
            gravityEngine.attach(sensorManager, display);
            shakeDetector = new ShakeDetector(new ShakeDetector.Listener() {
                @Override
                public void onShake() {
                    Activity a = activityRef != null ? activityRef.get() : null;
                    if (a == null) {
                        GLog.e(TAG, "onShake: activity ref is null");
                        return;
                    }
                    GLog.i(TAG, "onShake callback -> toggling on UI thread");
                    try {
                        a.runOnUiThread(toggleRunnable);
                    } catch (Throwable t) {
                        GLog.e(TAG, "runOnUiThread failed, toggling directly", t);
                        toggle();
                    }
                }
            });
            initialized = true;
            GLog.i(TAG, "state initialized for " + activity.getClass().getName() + " sensorManager=" + (sensorManager != null));
        }

        synchronized void onResume(Activity activity) {
            if (!initialized) onCreate(activity);
            if (activityRef == null || activityRef.get() != activity) {
                activityRef = new WeakReference<>(activity);
            }
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.register(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onResume();
        }

        synchronized void onFocusGain() {
            // Lightweight: only ensure shake sensor is registered. No view scanning here.
            Activity activity = activityRef != null ? activityRef.get() : null;
            if (activity == null) return;
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.register(sensorManager);
            }
            if (gravityEngine != null && gravityEngine.isActive()) {
                maybeRefreshTargetsForActiveGravity(activity);
            }
        }

        synchronized void onPageSettled(Activity activity) {
            if (gravityEngine == null || !gravityEngine.isActive()) return;
            maybeRefreshTargetsForActiveGravity(activity);
        }

        synchronized void onPause() {
            GLog.i(TAG, "onPause: unregistering sensors and restoring");
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.unregister(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onPause();
        }

        synchronized void onDestroy() {
            GLog.i(TAG, "onDestroy: cleanup");
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.unregister(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onDestroy();
            initialized = false;
        }

        synchronized void toggle() {
            Activity activity = activityRef != null ? activityRef.get() : null;
            if (activity == null || gravityEngine == null) {
                GLog.e(TAG, "toggle: activity/engine missing");
                return;
            }
            try {
                if (gravityEngine.isActive()) {
                    GLog.i(TAG, "toggle -> deactivate/restore");
                    gravityEngine.deactivateAndRestore();
                } else {
                    List<View> targets = collectTargets(activity);
                    GLog.i(TAG, "toggle -> activate, targets=" + targets.size());
                    if (targets.isEmpty()) {
                        // Retry once after layout in case views are not ready.
                        retryCollectAndActivate(activity, 1);
                        return;
                    }
                    gravityEngine.setTargets(targets);
                    gravityEngine.activate();
                }
            } catch (Throwable t) {
                GLog.e(TAG, "toggle error", t);
            }
        }

        private void retryCollectAndActivate(final Activity activity, final int attempt) {
            try {
                final View root = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
                if (root == null) {
                    GLog.e(TAG, "retryCollect: root is null");
                    return;
                }
                GLog.i(TAG, "retryCollectAndActivate attempt=" + attempt);
                root.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (LauncherState.this) {
                            try {
                                if (gravityEngine == null || gravityEngine.isActive()) return;
                                List<View> targets = collectTargets(activity);
                                GLog.i(TAG, "retryCollect result targets=" + targets.size() + " attempt=" + attempt);
                                if (targets.isEmpty() && attempt < 4) {
                                    retryCollectAndActivate(activity, attempt + 1);
                                    return;
                                }
                                if (!targets.isEmpty()) {
                                    gravityEngine.setTargets(targets);
                                    gravityEngine.activate();
                                } else {
                                    GLog.e(TAG, "no targets found after retries; dumping view hints");
                                    dumpViewHints(root);
                                }
                            } catch (Throwable t) {
                                GLog.e(TAG, "retryCollect run failed", t);
                            }
                        }
                    }
                }, 350L * attempt);
            } catch (Throwable t) {
                GLog.e(TAG, "retryCollectAndActivate failed", t);
            }
        }

        private List<View> collectTargets(Activity activity) {
            List<View> targets = new ArrayList<>();
            try {
                View root = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
                if (root == null) return targets;

                List<View> workspaces = findViewsByClassNames(root, WORKSPACE_CLASSES);
                List<View> hotseats = findViewsByClassNames(root, HOTSEAT_CLASSES);
                List<View> qsbs = findViewsByClassNames(root, QSB_CONTAINER_CLASSES);
                List<View> cellLayouts = findViewsByClassNames(root, new String[]{"com.android.launcher3.CellLayout"});

                if (!workspaces.isEmpty()) {
                    for (View ws : workspaces) {
                        collectMovableItems(ws, targets, false);
                    }
                }
                // Explicitly scan all CellLayout pages (covers offscreen workspace pages).
                for (View cl : cellLayouts) {
                    collectMovableItems(cl, targets, false);
                }
                if (workspaces.isEmpty() && cellLayouts.isEmpty()) {
                    collectMovableItems(root, targets, false);
                }

                for (View hs : hotseats) {
                    collectMovableItems(hs, targets, false);
                }

                for (View qsb : qsbs) {
                    if (qsb != null && !containsView(targets, qsb) && !isDescendantOfAny(qsb, targets)) {
                        targets.add(qsb);
                    }
                }

                collectTopPanelFallback(root, targets);

                dedupe(targets);
                GLog.i(TAG, "collectTargets: total=" + targets.size()
                        + " workspaces=" + workspaces.size()
                        + " cellLayouts=" + cellLayouts.size()
                        + " hotseats=" + hotseats.size()
                        + " qsb=" + qsbs.size());
            } catch (Throwable t) {
                GLog.e(TAG, "collectTargets error", t);
            }
            return targets;
        }

        private void collectMovableItems(View root, List<View> out, boolean visibleOnly) {
            if (root == null) return;
            try {
                if (isMovableItem(root)) {
                    if ((!visibleOnly || isOnCurrentScreen(root)) && !isDescendantOfAny(root, out)) {
                        out.add(root);
                    }
                    return;
                }
                if (root instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) root;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        View child = vg.getChildAt(i);
                        if (child == null) continue;
                        collectMovableItems(child, out, visibleOnly);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private boolean isOnCurrentScreen(View v) {
            try {
                if (v == null) return false;
                if (!v.isAttachedToWindow()) return true; // be permissive during early layout
                if (v.getWidth() <= 0 || v.getHeight() <= 0) return false;
                android.graphics.Rect r = new android.graphics.Rect();
                boolean visible = v.getGlobalVisibleRect(r);
                if (!visible) return false;
                View root = v.getRootView();
                if (root != null && root.getWidth() > 0 && root.getHeight() > 0) {
                    android.graphics.Rect rootR = new android.graphics.Rect();
                    root.getGlobalVisibleRect(rootR);
                    if (!android.graphics.Rect.intersects(r, rootR)) return false;
                    // ignore tiny offscreen leftovers
                    if (r.width() < 2 || r.height() < 2) return false;
                }
                return true;
            } catch (Throwable t) {
                return true;
            }
        }

        private boolean isMovableItem(View v) {
            if (v == null) return false;
            try {
                if (isInstanceOfAny(v, new String[]{
                        "android.appwidget.AppWidgetHostView",
                        "com.android.launcher3.widget.LauncherAppWidgetHostView",
                        "com.android.launcher3.qsb.QsbWidgetHostView",
                        "com.android.launcher3.BubbleTextView",
                        "com.android.launcher3.folder.FolderIcon",
                        "com.android.launcher3.uioverrides.PredictedAppIcon"
                })) return true;

                String name = v.getClass().getName();
                if (name.endsWith(".BubbleTextView")) return true;
                if (name.endsWith(".DoubleShadowBubbleTextView")) return true;
                if (name.endsWith(".FolderIcon")) return true;
                if (name.contains("LauncherAppWidgetHostView")) return true;
                if (name.contains("AppWidgetHostView")) return true;
                if (name.endsWith(".QsbContainerView")) return true;
                if (name.contains("PredictedAppIcon")) return true;
            } catch (Throwable ignored) {
            }
            return false;
        }

        private void collectTopPanelFallback(View root, List<View> out) {
            try {
                List<View> candidates = new ArrayList<>();
                for (String hint : TOP_PANEL_NAME_HINTS) {
                    findViewsByNameContains(root, hint, candidates);
                }
                for (View v : candidates) {
                    if (v == null) continue;
                    if (!(v instanceof ViewGroup) && !(isMovableItem(v))) continue;
                    String cls = v.getClass().getName();
                    if (cls.contains("Workspace") || cls.contains("LauncherRootView") || cls.contains("DragLayer")) continue;
                    if (isDescendantOfAny(v, out) || containsView(out, v)) continue;
                    if (v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                    // Avoid collecting deep inner tiny views; prefer containers/widgets.
                    if (v instanceof ViewGroup || cls.toLowerCase().contains("widget") || cls.toLowerCase().contains("qsb") || cls.toLowerCase().contains("smartspace")) {
                        out.add(v);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private long lastActiveRefreshMs;

        private void maybeRefreshTargetsForActiveGravity(Activity activity) {
            try {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastActiveRefreshMs < 1200L) return;
                lastActiveRefreshMs = now;
                List<View> targets = collectTargets(activity);
                gravityEngine.addTargetsIfMissing(targets);
            } catch (Throwable t) {
                GLog.e(TAG, "maybeRefreshTargetsForActiveGravity failed", t);
            }
        }



        private void dumpViewHints(View root) {
            try {
                final int[] count = new int[]{0};
                dumpViewHintsRecursive(root, 0, count);
            } catch (Throwable t) {
                GLog.e(TAG, "dumpViewHints failed", t);
            }
        }

        private void dumpViewHintsRecursive(View v, int depth, int[] count) {
            if (v == null || count[0] > 120 || depth > 12) return;
            String name = v.getClass().getName();
            String id = "";
            try {
                if (v.getId() != View.NO_ID && v.getResources() != null) {
                    id = v.getResources().getResourceEntryName(v.getId());
                }
            } catch (Throwable ignored) {
            }
            String lower = (name + " " + id).toLowerCase();
            if (lower.contains("workspace") || lower.contains("hotseat") || lower.contains("qsb") || lower.contains("smartspace")
                    || lower.contains("bubble") || lower.contains("widget") || lower.contains("celllayout") || lower.contains("launcher")) {
                GLog.d(TAG, "viewHint d=" + depth + " " + name + " id=" + id + " wh=" + v.getWidth() + "x" + v.getHeight());
                count[0]++;
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    dumpViewHintsRecursive(vg.getChildAt(i), depth + 1, count);
                    if (count[0] > 120) return;
                }
            }
        }

        private List<View> findViewsByClassNames(View root, String[] classNames) {
            List<View> result = new ArrayList<>();
            findViewsByClassNamesRecursive(root, classNames, result);
            return result;
        }

        private void findViewsByClassNamesRecursive(View root, String[] classNames, List<View> out) {
            if (root == null) return;
            try {
                if (isInstanceOfAny(root, classNames)) {
                    out.add(root);
                }
                if (root instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) root;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        findViewsByClassNamesRecursive(vg.getChildAt(i), classNames, out);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private void findViewsByNameContains(View root, String needle, List<View> out) {
            if (root == null) return;
            try {
                String name = root.getClass().getName().toLowerCase();
                String idName = "";
                try {
                    if (root.getId() != View.NO_ID && root.getResources() != null) {
                        idName = root.getResources().getResourceEntryName(root.getId()).toLowerCase();
                    }
                } catch (Throwable ignored) {
                }
                if (name.contains(needle) || idName.contains(needle)) {
                    out.add(root);
                }
                if (root instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) root;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        findViewsByNameContains(vg.getChildAt(i), needle, out);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private boolean isInstanceOfAny(View v, String[] classNames) {
            String actual = null;
            for (String cn : classNames) {
                try {
                    Class<?> cls = XposedHelpers.findClassIfExists(cn, v.getContext().getClassLoader());
                    if (cls != null && cls.isInstance(v)) return true;
                } catch (Throwable ignored) {
                }
                try {
                    if (actual == null) actual = v.getClass().getName();
                    if (actual.equals(cn)) return true;
                } catch (Throwable ignored) {
                }
            }
            // Heuristic: any AppWidgetHostView is a widget container
            try {
                if (actual == null) actual = v.getClass().getName();
                if (actual.contains("AppWidgetHostView")) {
                    for (String cn : classNames) {
                        if (cn.contains("AppWidgetHostView") || cn.contains("Widget")) return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        private boolean isDescendantOfAny(View v, List<View> possibleAncestors) {
            try {
                ViewParent p = v.getParent();
                while (p instanceof View) {
                    if (containsView(possibleAncestors, (View) p)) return true;
                    p = p.getParent();
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        private boolean containsView(List<View> list, View v) {
            for (View item : list) {
                if (item == v) return true;
            }
            return false;
        }

        private void dedupe(List<View> list) {
            ArrayList<View> unique = new ArrayList<>();
            for (View v : list) {
                if (v == null) continue;
                if (!containsView(unique, v) && !isDescendantOfAny(v, unique)) {
                    for (int i = unique.size() - 1; i >= 0; i--) {
                        if (isDescendantOf(unique.get(i), v)) {
                            unique.remove(i);
                        }
                    }
                    unique.add(v);
                }
            }
            list.clear();
            list.addAll(unique);
        }

        private boolean isDescendantOf(View child, View possibleAncestor) {
            try {
                ViewParent p = child.getParent();
                while (p instanceof View) {
                    if (p == possibleAncestor) return true;
                    p = p.getParent();
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
    }
}
