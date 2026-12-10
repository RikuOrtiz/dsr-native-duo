package com.dsrnative.app;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceHolder;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * The game's HUD on a second screen (the lower screen of a dual-screen handheld such as the AYN Thor): a Presentation
 * on the other display holds one SurfaceView, and its Surface goes to native code (android_main.cpp, StartSecondScreen),
 * where the renderer draws the zones chosen with settings.txt `hud2_zones` (life and stamina bars, equipped items) into
 * it instead of into the game's frame. Without a second display, or with `hud2 = 0`, nothing happens.
 *
 * The native side owns the ANativeWindow: it lets it go only after the renderer stopped using it (see nativeClear).
 */
final class SecondScreen {
    private static final String TAG = "DSRNative";

    private static Activity sActivity;
    private static Presentation sPresentation;
    private static Display sDisplayShown;
    private static DisplayManager.DisplayListener sListener;
    private static final Handler sUi = new Handler(Looper.getMainLooper());

    private SecondScreen() {}

    /** Hands the surface of the second screen to the renderer (a null one: the screen is gone). UI thread. */
    private static native void nativeSet(android.view.Surface surface);

    /** Takes the surface away from the renderer and waits until it let go. Returns after at most a couple of seconds. */
    private static native void nativeClear();

    /** The item cross held by touch: bits 1 up, 2 down, 4 left, 8 right (the D-pad). */
    private static native void nativeButtons(int mask);

    /** The four item slots on the canvas {x0,y0,x1,y1} (up, down, left, right), then the canvas width and height. */
    private static native float[] nativeSlots();

    // Touch: each finger holds the slot it is on (several fingers: several slots).
    private static final int MAX_POINTERS = 10;
    private static final int[] sHeldBy = new int[MAX_POINTERS];  // pointer id -> slot bit (0 = none)

    private static int slotAt(float[] s, float tx, float ty, int vw, int vh) {
        // The canvas is shown as large as fits, in the middle (as the renderer does).
        final float cw = s[16], ch = s[17];
        final float k = Math.min(vw / cw, vh / ch);
        final float ox = (vw - cw * k) / 2f, oy = (vh - ch * k) / 2f;
        final float x = (tx - ox) / k, y = (ty - oy) / k;
        for (int i = 0; i < 4; i++)
            if (x >= s[i * 4] && x <= s[i * 4 + 2] && y >= s[i * 4 + 1] && y <= s[i * 4 + 3]) return 1 << i;
        return 0;
    }

    private static boolean onTouch(View v, MotionEvent e) {
        final int action = e.getActionMasked();
        try {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                    || action == MotionEvent.ACTION_MOVE) {
                float[] s = nativeSlots();
                if (s == null || s.length < 18) return true;
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i);
                    if (id >= MAX_POINTERS) continue;
                    // A finger that was already holding a slot only changes it when it moves into another slot.
                    sHeldBy[id] = slotAt(s, e.getX(i), e.getY(i), v.getWidth(), v.getHeight());
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                java.util.Arrays.fill(sHeldBy, 0);
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                int id = e.getPointerId(e.getActionIndex());
                if (id < MAX_POINTERS) sHeldBy[id] = 0;
            }
            int mask = 0;
            for (int b : sHeldBy) mask |= b;
            nativeButtons(mask);
        } catch (UnsatisfiedLinkError err) {
            // native code not ready
        }
        return true;
    }

    private static void releaseTouch() {
        java.util.Arrays.fill(sHeldBy, 0);
        try {
            nativeButtons(0);
        } catch (UnsatisfiedLinkError err) {
            // native code not ready
        }
    }

    /** The setting (default on: it only matters when a second display exists). */
    private static boolean wanted() {
        try (BufferedReader r = new BufferedReader(new FileReader(new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "DSRNative/settings.txt")))) {
            String value = null;
            for (String line; (line = r.readLine()) != null;) {
                String t = line.trim();
                if (t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq > 0 && t.substring(0, eq).trim().equals("hud2")) value = t.substring(eq + 1).trim();
            }
            return value == null || !value.startsWith("0");
        } catch (Exception e) {
            return true;  // no settings yet
        }
    }

    /** The display for the HUD: a presentation display, else any other one than the game's own. */
    private static Display findDisplay(Activity a) {
        DisplayManager dm = (DisplayManager) a.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return null;
        int own = a.getWindowManager().getDefaultDisplay().getDisplayId();
        Display[] list = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        for (Display d : list)
            if (d.getDisplayId() != own && d.getState() != Display.STATE_OFF) return d;
        for (Display d : dm.getDisplays())
            if (d.getDisplayId() != own && d.getDisplayId() != Display.DEFAULT_DISPLAY && d.getState() != Display.STATE_OFF)
                return d;
        return null;
    }

    /** Called by native code when the game runs (and again for a new activity): shows the screen if wanted. */
    static void attach(Activity activity) {
        sUi.post(() -> {
            if (sActivity != activity) {
                hide();
                sActivity = activity;
            }
            if (sListener == null) {
                DisplayManager dm = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    sListener = new DisplayManager.DisplayListener() {
                        @Override public void onDisplayAdded(int id) { refresh(); }
                        @Override public void onDisplayRemoved(int id) { refresh(); }
                        @Override public void onDisplayChanged(int id) { }
                    };
                    dm.registerDisplayListener(sListener, sUi);
                }
            }
            refresh();
        });
    }

    /** Settings changed, display added or removed, activity resumed: shows or hides the second screen to match. */
    static void refresh() {
        sUi.post(SecondScreen::refreshNow);
    }

    private static void refreshNow() {
        final Activity a = sActivity;
        if (a == null || a.isFinishing() || a.isDestroyed()) {
            hide();
            return;
        }
        Display d = wanted() ? findDisplay(a) : null;
        if (d == null) {
            hide();
            return;
        }
        if (sPresentation != null && sDisplayShown != null && sDisplayShown.getDisplayId() == d.getDisplayId()
                && sPresentation.isShowing())
            return;
        hide();
        try {
            final Presentation p = new Presentation(a, d) {
                @Override
                protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    Window w = getWindow();
                    if (w != null) {
                        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
                    }
                    SurfaceView sv = new SurfaceView(getContext());
                    sv.setOnTouchListener(SecondScreen::onTouch);
                    sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                        @Override public void surfaceCreated(SurfaceHolder h) {
                            Log.i(TAG, "second screen: surface created");
                            try { nativeSet(h.getSurface()); } catch (UnsatisfiedLinkError e) { Log.w(TAG, "second screen: native code not ready", e); }
                        }
                        @Override public void surfaceChanged(SurfaceHolder h, int f, int w2, int h2) {
                            Log.i(TAG, "second screen: surface " + w2 + "x" + h2);
                        }
                        @Override public void surfaceDestroyed(SurfaceHolder h) {
                            Log.i(TAG, "second screen: surface destroyed");
                            releaseTouch();
                            try { nativeClear(); } catch (UnsatisfiedLinkError e) { Log.w(TAG, "second screen: native code not ready", e); }
                        }
                    });
                    setContentView(sv);
                    hideBars();  // the navigation buttons of this display, where the system lets a window hide them
                }

                private void hideBars() {
                    Window w = getWindow();
                    if (w != null) GameActivity.hideBars(w, true);
                }

                @Override
                public void onWindowFocusChanged(boolean hasFocus) {
                    super.onWindowFocusChanged(hasFocus);
                    if (hasFocus) hideBars();
                }
            };
            p.show();
            sPresentation = p;
            sDisplayShown = d;
            Log.i(TAG, "second screen: shown on display " + d.getDisplayId() + " (" + d.getName() + ")");
        } catch (Exception e) {  // e.g. the display went away meanwhile
            Log.w(TAG, "second screen: could not show it", e);
            sPresentation = null;
            sDisplayShown = null;
        }
    }

    /** Takes the second screen down (the surface goes with it: surfaceDestroyed lets the renderer let go first). */
    static void hide() {
        Presentation p = sPresentation;
        releaseTouch();
        sPresentation = null;
        sDisplayShown = null;
        if (p != null) {
            try {
                p.dismiss();
            } catch (Exception e) {
                Log.w(TAG, "second screen: dismiss failed", e);
            }
        }
    }

    /** The activity is going: its second screen with it. */
    static void activityDestroyed(Activity a) {
        if (sActivity == a) {
            hide();
            sActivity = null;
        }
    }
}
