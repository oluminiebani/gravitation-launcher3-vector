package com.gravitation.launcher;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.hardware.SensorManager;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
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

    private static final String TAG = "Gravitation: ";
    private static final Set<String> LAUNCHER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3.quickstep"
    ));

    private static final String[] LAUNCHER_CLASS_CANDIDATES = new String[]{
            "com.android.launcher3.Launcher",
            "com.android.launcher3.uioverrides.QuickstepLauncher",
            "com.android.launcher3.Launcher3QuickStep",
            "com.android.searchlauncher.SearchLauncher"
    };

    private static final String[] WORKSPACE_CLASSES = new String[]{
            "com.android.launcher3.Workspace",
            "com.android.launcher3.PagedView"
    };
    private static final String[] HOTSEAT_CLASSES = new String[]{
            "com.android.launcher3.Hotseat"
    };
    private static final String[] QSB_CONTAINER_CLASSES = new String[]{
            "com.android.launcher3.qsb.QsbContainerView",
            "com.android.launcher3.qsb.QsbContainerView$QsbFragment"
    };
    private static final String[] ITEM_CLASS_NAMES = new String[]{
            "com.android.launcher3.BubbleTextView",
            "com.android.launcher3.folder.FolderIcon",
            "com.android.launcher3.widget.LauncherAppWidgetHostView",
            "com.android.launcher3.qsb.QsbWidgetHostView"
    };

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) return;
        // Hook only launcher-like packages. crDroid uses com.android.launcher3.
        if (!isTargetPackage(lpparam.packageName)) return;

        XposedBridge.log(TAG + "loaded in package " + lpparam.packageName);

        hookActivityLifecycle(lpparam);
        hookLauncherSpecific(lpparam);
    }

    private boolean isTargetPackage(String pkg) {
        if (LAUNCHER_PACKAGES.contains(pkg)) return true;
        // accept crDroid/custom forks that still contain launcher3
        return pkg.contains("launcher3") || pkg.endsWith(".launcher");
    }

    private void hookLauncherSpecific(final XC_LoadPackage.LoadPackageParam lpparam) {
        for (String clsName : LAUNCHER_CLASS_CANDIDATES) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader);
                if (cls == null) continue;
                hookLifecycleMethods(cls, lpparam);
                XposedBridge.log(TAG + "hooked launcher class " + clsName);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "skip " + clsName + ": " + t);
            }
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
                        getOrCreateState(activity).onCreate(activity);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onCreate hook error: " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(activityClass, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = asLauncherActivity(param.thisObject);
                        if (activity == null) return;
                        getOrCreateState(activity).onResume(activity);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onResume hook error: " + t);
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
                        XposedBridge.log(TAG + "onPause hook error: " + t);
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
                        XposedBridge.log(TAG + "onDestroy hook error: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookActivityLifecycle failed: " + t);
        }
    }

    private void hookLifecycleMethods(Class<?> cls, final XC_LoadPackage.LoadPackageParam lpparam) {
        // Best-effort extra hooks for direct launcher classes (safe if already hooked via Activity)
        try {
            XposedHelpers.findAndHookMethod(cls, "onCreate", android.os.Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity a = (Activity) param.thisObject;
                        getOrCreateState(a).onCreate(a);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private Activity asLauncherActivity(Object obj) {
        if (!(obj instanceof Activity)) return null;
        Activity a = (Activity) obj;
        String name = a.getClass().getName();
        String pkg = a.getPackageName();
        if (isTargetPackage(pkg)) return a;
        if (name.startsWith("com.android.launcher3.")) return a;
        if (name.contains("Launcher")) return a;
        return null;
    }

    private static final java.util.WeakHashMap<Activity, LauncherState> STATES = new java.util.WeakHashMap<>();

    private static synchronized LauncherState getOrCreateState(Activity activity) {
        LauncherState s = STATES.get(activity);
        if (s == null) {
            s = new LauncherState();
            STATES.put(activity, s);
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
                    if (a == null) return;
                    try {
                        a.runOnUiThread(toggleRunnable);
                    } catch (Throwable t) {
                        // fallback
                        toggle();
                    }
                }
            });
            initialized = true;
            XposedBridge.log(TAG + "state initialized for " + activity.getClass().getName());
        }

        synchronized void onResume(Activity activity) {
            if (!initialized) onCreate(activity);
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.register(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onResume();
        }

        synchronized void onPause() {
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.unregister(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onPause();
        }

        synchronized void onDestroy() {
            if (shakeDetector != null && sensorManager != null) {
                shakeDetector.unregister(sensorManager);
            }
            if (gravityEngine != null) gravityEngine.onDestroy();
            initialized = false;
        }

        synchronized void toggle() {
            Activity activity = activityRef != null ? activityRef.get() : null;
            if (activity == null || gravityEngine == null) return;
            try {
                if (gravityEngine.isActive()) {
                    gravityEngine.deactivateAndRestore();
                } else {
                    List<View> targets = collectTargets(activity);
                    gravityEngine.setTargets(targets);
                    gravityEngine.activate();
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "toggle error: " + t);
            }
        }

        private List<View> collectTargets(Activity activity) {
            List<View> targets = new ArrayList<>();
            try {
                View root = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
                if (root == null) return targets;

                // Prefer explicit containers first.
                List<View> workspaces = findViewsByClassNames(root, WORKSPACE_CLASSES);
                List<View> hotseats = findViewsByClassNames(root, HOTSEAT_CLASSES);
                List<View> qsbs = findViewsByClassNames(root, QSB_CONTAINER_CLASSES);

                if (!workspaces.isEmpty()) {
                    for (View ws : workspaces) {
                        collectMovableItems(ws, targets);
                    }
                } else {
                    // fallback: scan whole root
                    collectMovableItems(root, targets);
                }

                // Ensure hotseat items are included (they are usually inside workspace tree too, but be safe)
                for (View hs : hotseats) {
                    collectMovableItems(hs, targets);
                }

                // Include QSB/top container itself if present (panel "Samoe vazhnoe" / At a Glance / search bar)
                for (View qsb : qsbs) {
                    if (qsb != null && !containsView(targets, qsb) && !isDescendantOfAny(qsb, targets)) {
                        targets.add(qsb);
                    }
                }

                // Add a top-level "important panel" fallback: first-page top container / smartspace-like views
                collectTopPanelFallback(root, targets);

                dedupe(targets);
                XposedBridge.log(TAG + "collected targets=" + targets.size()
                        + " workspaces=" + workspaces.size()
                        + " hotseats=" + hotseats.size()
                        + " qsb=" + qsbs.size());
            } catch (Throwable t) {
                XposedBridge.log(TAG + "collectTargets error: " + t);
            }
            return targets;
        }

        private void collectMovableItems(View root, List<View> out) {
            if (root == null) return;
            try {
                if (isMovableItem(root)) {
                    // Don't collect items inside an AppWidgetHostView/QSB container twice
                    if (!isDescendantOfAny(root, out)) {
                        out.add(root);
                    }
                    return; // do not traverse inside movable leaf/container item
                }
                if (root instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) root;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        View child = vg.getChildAt(i);
                        if (child == null) continue;
                        collectMovableItems(child, out);
                    }
                }
            } catch (Throwable t) {
                // ignore per-node failure
            }
        }

        private boolean isMovableItem(View v) {
            if (v == null) return false;
            try {
                // App widgets (includes LauncherAppWidgetHostView and QSB widget host)
                if (isInstanceOfAny(v, new String[]{
                        "android.appwidget.AppWidgetHostView",
                        "com.android.launcher3.widget.LauncherAppWidgetHostView",
                        "com.android.launcher3.qsb.QsbWidgetHostView"
                })) return true;

                // Icons / folder icons
                if (isInstanceOfAny(v, ITEM_CLASS_NAMES)) return true;

                String name = v.getClass().getName();
                if (name.endsWith(".BubbleTextView")) return true;
                if (name.endsWith(".FolderIcon")) return true;
                if (name.contains("LauncherAppWidgetHostView")) return true;
                if (name.endsWith(".QsbContainerView")) return true;
                // Some launchers use DoubleShadowBubbleTextView / etc. covered by endsWith BubbleTextView
            } catch (Throwable ignored) {
            }
            return false;
        }

        private void collectTopPanelFallback(View root, List<View> out) {
            try {
                // Look for common ids/names used by AOSP/Launcher3/crDroid for the top "important" panel.
                List<View> candidates = new ArrayList<>();
                findViewsByNameContains(root, "qsb", candidates);
                findViewsByNameContains(root, "smartspace", candidates);
                findViewsByNameContains(root, "workspace_top", candidates);
                findViewsByNameContains(root, "at_a_glance", candidates);
                for (View v : candidates) {
                    if (v == null) continue;
                    if (!(v instanceof ViewGroup)) continue;
                    String cls = v.getClass().getName();
                    // Avoid giant containers like Workspace itself
                    if (cls.contains("Workspace") || cls.contains("LauncherRootView")) continue;
                    if (isDescendantOfAny(v, out) || containsView(out, v)) continue;
                    // Only accept reasonably sized top panel candidates
                    if (v.getHeight() > 0 && v.getWidth() > 0) {
                        // keep it as a panel candidate; include if class hints match
                        if (cls.toLowerCase().contains("qsb") || cls.toLowerCase().contains("smartspace")
                                || cls.toLowerCase().contains("search") || cls.toLowerCase().contains("glance")) {
                            out.add(v);
                        }
                    }
                }
            } catch (Throwable ignored) {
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
            for (String cn : classNames) {
                try {
                    Class<?> cls = XposedHelpers.findClassIfExists(cn, v.getContext().getClassLoader());
                    if (cls != null && cls.isInstance(v)) return true;
                } catch (Throwable ignored) {
                }
                // fallback by name to avoid classloader mismatch
                try {
                    if (v.getClass().getName().equals(cn)) return true;
                } catch (Throwable ignored) {
                }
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
                    // also remove any existing descendants of v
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
