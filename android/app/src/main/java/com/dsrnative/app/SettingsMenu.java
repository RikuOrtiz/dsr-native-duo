package com.dsrnative.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * The in-game settings menu, opened by holding - and + for a second (controller or on-screen buttons). Tabs:
 * Driver (the GPU driver used from the next start), Settings, Touch (touch controls and their layout) and Language
 * (the game's language, and the menu's at once). Choices are saved to settings.txt at once; those
 * that can change while the game runs are applied at once (native code), the others at the next start (a message
 * says so). The game is held while the menu shows. Works with touch and with a controller (D-pad / stick to move,
 * A to choose, B to close, L / R to switch tabs).
 */
public final class SettingsMenu {
    /** Applies a setting now if it can be; false = at the next start. */
    static native boolean nativeApply(String key, String value);
    /** The menu opened (true) or closed: the game is held while it shows. */
    static native void nativeMenuOpen(boolean open);
    /** Frames shown on screen so far (the FPS counter). */
    static native long nativeFrames();
    static native int nativeFrameGraph(int series, float[] out);  // 0: game frames, 1: on screen (ms, oldest first)

    /** 1: the GPU samples BC textures itself, 0: it does not (converted on the CPU), -1: not known yet. */
    static native int nativeGpuHasBc();
    static native String nativeBuildId();
    static native float nativeFrameAspect();  // the game frame's width / height while it runs (0 before)  // the commit this build was made from (7 characters)

    // Cheats (native runtime/cheats.h); text as UTF-8 bytes.
    /** "build\tID\tfile" then per cheat "on\tmaster\tname\terror"; empty before the game has started. */
    static native byte[] nativeCheats();
    static native boolean nativeCheatSet(int index, boolean on);
    /** "+added\tunusable", or why nothing was added. */
    static native byte[] nativeCheatAdd(byte[] text);
    /** The first problem with the cheats in `text`, or empty. */
    static native byte[] nativeCheatCheck(byte[] text);
    static native boolean nativeCheatDelete(int index);
    static native byte[] nativeCheatText(int index);
    /** "" until the cheats start, "-" if nothing to report, else the cheats turned off after a crash. */
    static native byte[] nativeCheatWarning();
    /** Controllers.java: a controller's profile (name, ids, axes, remapping); "" when it is gone. */
    static native void nativeControllerProfile(int deviceId, String profile);

    static final int REQ_DRIVER = 4101, REQ_FOLDER = 4102, REQ_CHEATS = 4103, REQ_MODS = 4106;

    private static String sSettingsPath = "", sDriversDir = "", sRunningDriver = "system", sGameDir = "",
            sDefaultGameDir = "";
    private static SettingsMenu sOpen;

    /** Called by native code at game start. */
    public static void configure(Activity activity, String settingsPath, String driversDir, String runningDriver,
            String gameDir, String defaultGameDir) {
        sSettingsPath = settingsPath;
        sDriversDir = driversDir;
        sRunningDriver = runningDriver == null || runningDriver.isEmpty() ? "system" : runningDriver;
        sGameDir = gameDir;
        sDefaultGameDir = defaultGameDir;
        Map<String, String> v = readSettings();
        // Performance mode used to set the geometry cache to 64 MB, now 96 MB: a 64 it set (the value from before it
        // is kept) becomes 96 from the next start.
        if ("1".equals(v.get("performance_mode")) && "64".equals(v.get("geo_cache_mb"))
                && v.get("geo_cache_mb_before_perf") != null && !v.get("geo_cache_mb_before_perf").isEmpty())
            writeSetting("geo_cache_mb", "96");
        Strings.setLanguage(v.containsKey("language") ? v.get("language") : "en-US");
        TouchControls.sRecenter = !"0".equals(v.get("touch_camera_recenter"));
        TouchControls.sSwipe = !"stick".equals(v.get("touch_camera_mode"));  // swipe by default
        TouchControls.sGpuDraw = "gpu".equals(v.get("touch_draw"));
        TouchControls.sHaptic = "1".equals(v.get("touch_haptic"));
        TouchControls.setHapticMs(v.get("touch_haptic_ms"));
        TouchControls.setHapticMode("both");  // the vibration method setting is gone: motor and Android's feedback
        TouchControls.sDynStick = !"0".equals(v.get("touch_stick_dynamic"));  // on unless turned off
        TouchControls.setLayout(v.get("touch_layout"));
        TouchControls.prepareSkinsDir(settingsPath);
        TouchControls.setSkin(activity, v.get("touch_skin"), settingsPath);
        TouchControls.logSettings();
        FpsCounter.apply(activity, FpsCounter.mode(v.get("fps_counter")));
        if (!"0".equals(v.get("keep_alive"))) {  // on unless turned off
            KeepAliveService.apply(activity, true);
            KeepAliveService.askNotificationPermission(activity);
        }
        showFirstLaunchTip(activity);
        checkCheatWarning(activity, 0);
        Controllers.init(activity, settingsPath);
    }

    /**
     * The game crashed last time soon after cheats started: they were turned off (runtime/cheats.cpp). Tells the
     * player once, when the cheats have started (polled for up to a minute).
     */
    private static void checkCheatWarning(final Activity activity, final int attempt) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (activity.isFinishing()) return;
            String w;
            try {
                w = str(nativeCheatWarning());
            } catch (Throwable e) {
                return;
            }
            if (w.isEmpty()) {
                if (attempt < 30) checkCheatWarning(activity, attempt + 1);
                return;
            }
            if (w.equals("-")) return;
            if (sOpen != null || TouchControls.sEditing) {  // after the menu or editor closes
                final String names = w;
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        () -> showCheatWarning(activity, names), 3000);
                return;
            }
            showCheatWarning(activity, w);
        }, attempt == 0 ? 2500 : 2000);
    }

    private static void showCheatWarning(final Activity activity, final String names) {
        if (activity.isFinishing()) return;
        try {
            AlertDialog d = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(Strings.t("cheat_crash_t"))
                    .setMessage(Strings.t("cheat_crash", names))
                    .setPositiveButton(Strings.t("ok"), null)
                    .create();
            d.setOnDismissListener(x -> {
                if (sOpen == null && !TouchControls.sEditing) nativeMenuOpen(false);
            });
            nativeMenuOpen(true);  // the game waits while it shows
            GameActivity.showImmersive(d);
        } catch (Exception e) {
            android.util.Log.w("DSRNative", "cheats: could not show the crash warning", e);
        }
    }

    /** The first time the game starts: how to open this menu. */
    private static void showFirstLaunchTip(final Activity activity) {
        final SharedPreferences prefs = activity.getSharedPreferences("dsrnative", Context.MODE_PRIVATE);
        if (prefs.getBoolean("menu_tip_shown", false)) return;
        activity.runOnUiThread(() -> new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (activity.isFinishing() || sOpen != null || TouchControls.sEditing) return;
            try {
                AlertDialog d = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(Strings.t("tip_t"))
                        .setMessage(Strings.t("tip") + " " + Strings.t("tip_swipe"))
                        .setPositiveButton(Strings.t("ok"), null)
                        .create();
                d.setOnDismissListener(x -> {
                    if (sOpen == null && !TouchControls.sEditing) nativeMenuOpen(false);
                });
                nativeMenuOpen(true);  // the game waits while the tip shows
                GameActivity.showImmersive(d);
                prefs.edit().putBoolean("menu_tip_shown", true).apply();
            } catch (Exception e) {
                android.util.Log.w("DSRNative", "settings menu: could not show the first-launch tip", e);
            }
        }, 1500));
    }

    /** The activity is going away (the game keeps running): an open menu goes with it and the game is released. */
    static void activityDestroyed(Activity activity) {
        Controllers.activityDestroyed();
        final SettingsMenu m = sOpen;
        if (m == null || m.mA != activity) return;
        sOpen = null;
        try {
            if (m.mDialog != null) m.mDialog.dismiss();
        } catch (Exception ignored) {
            // the window is already gone
        }
        nativeMenuOpen(false);
    }

    /** Called by native code when - and + have been held for a second. */
    public static void show(final Activity activity) {
        activity.runOnUiThread(() -> {
            if (sOpen != null || TouchControls.sEditing) return;
            try {
                new SettingsMenu(activity).open(TAB_SETTINGS);
            } catch (Exception e) {
                android.util.Log.w("DSRNative", "settings menu: could not open", e);
                sOpen = null;
                nativeMenuOpen(false);
            }
        });
    }

    /** From GameActivity.onActivityResult: true if the result was for the menu. */
    static boolean onActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_DRIVER && requestCode != REQ_FOLDER && requestCode != REQ_CHEATS
                && requestCode != REQ_MODS) return false;
        Uri uri = resultCode == Activity.RESULT_OK && data != null ? data.getData() : null;
        if (sOpen == null || uri == null) return true;
        if (requestCode == REQ_DRIVER)
            sOpen.importDriver(uri);
        else if (requestCode == REQ_CHEATS)
            sOpen.importCheats(uri);
        else if (requestCode == REQ_MODS)
            sOpen.importMod(uri);
        else
            sOpen.chooseGameFolder(uri);
        return true;
    }

    // ---- settings.txt -------------------------------------------------------------------------------------------

    /** key -> value of settings.txt (the last line for a key wins, as in native code). */
    static Map<String, String> readSettings() {
        Map<String, String> m = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new FileReader(sSettingsPath))) {
            String line;
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq <= 0) continue;
                m.put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
            }
        } catch (IOException e) {
            android.util.Log.w("DSRNative", "settings menu: cannot read " + sSettingsPath, e);
        }
        return m;
    }

    /** Sets key = value in settings.txt: every line of the key is replaced, or a line appended. */
    static boolean writeSetting(String key, String value) {
        List<String> lines = new ArrayList<>();
        File f = new File(sSettingsPath);
        if (f.exists()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) lines.add(line);
            } catch (IOException e) {
                return false;
            }
        }
        boolean done = false;
        for (int i = 0; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0 || !t.substring(0, eq).trim().equals(key)) continue;
            lines.set(i, key + " = " + value);
            done = true;
        }
        if (!done) {
            lines.add("");
            lines.add(key + " = " + value);
        }
        try (FileWriter w = new FileWriter(f, false)) {
            for (String l : lines) {
                w.write(l);
                w.write('\n');
            }
            return true;
        } catch (IOException e) {
            android.util.Log.w("DSRNative", "settings menu: cannot write " + sSettingsPath, e);
            return false;
        }
    }

    // ---- folders ------------------------------------------------------------------------------------------------

    /** A folder picked with ACTION_OPEN_DOCUMENT_TREE as a file path (the app has "All files access"). */
    static String treeToPath(Uri uri) {
        try {
            String id = DocumentsContract.getTreeDocumentId(uri);
            if (id == null) return null;
            if (id.startsWith("raw:")) return id.substring(4);
            if ("com.android.providers.downloads.documents".equals(uri.getAuthority()) && "downloads".equals(id))
                return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getPath();
            int c = id.indexOf(':');
            if (c < 0) return null;
            String volume = id.substring(0, c), rel = id.substring(c + 1);
            String root = "primary".equalsIgnoreCase(volume) ? Environment.getExternalStorageDirectory().getPath()
                                                             : "/storage/" + volume;
            while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
            return rel.isEmpty() ? root : root + "/" + rel;
        } catch (Exception e) {
            return null;
        }
    }

    /** The files a game folder must hold: the program and the data archives the game opens at start-up. */
    static final String[] GAME_FILES = {"exefs/main", "dvdbnd0.bhd5", "dvdbnd0.bdt", "dvdbnd1.bhd5", "dvdbnd1.bdt"};

    /** The required game files missing from a folder, comma separated ("" when complete). */
    static String missingGameFiles(String dir) {
        StringBuilder b = new StringBuilder();
        for (String f : GAME_FILES)
            if (!new File(dir, f).isFile()) b.append(b.length() == 0 ? "" : ", ").append(f);
        return b.toString();
    }

    private static int presentGameFiles(File dir) {
        int n = 0;
        for (String f : GAME_FILES)
            if (new File(dir, f).isFile()) n++;
        return n;
    }

    /** The folder itself, its game/ subfolder or (for an exefs folder) its parent. */
    private static File[] gameRootCandidates(String path) {
        File p = new File(path);
        File parent = p.getName().equals("exefs") ? p.getParentFile() : null;
        return new File[] {p, new File(p, "game"), parent};
    }

    /** The game's root in or around a chosen folder (holding exefs/main and the data archives), or null. */
    static String findGameRoot(String path) {
        if (path == null) return null;
        for (File c : gameRootCandidates(path))
            if (c != null && presentGameFiles(c) == GAME_FILES.length) return c.getPath();
        return null;
    }

    /** A folder in or around the chosen one with part of the game (not all of it), or null. */
    static String findPartialGameRoot(String path) {
        if (path == null) return null;
        for (File c : gameRootCandidates(path))
            if (c != null && presentGameFiles(c) > 0) return c.getPath();
        return null;
    }

    // ---- the menu -----------------------------------------------------------------------------------------------

    private static final int GOLD = 0xFFC9A55C, PANEL = 0xF2121212, CARD = 0xFF242424, TEXT = 0xFFEDEDED,
            DIM = 0xFF9A9A9A;

    private final Activity mA;
    private final float mDp;
    private Dialog mDialog;
    private LinearLayout mBody;
    private ScrollView mScroll;
    private static final String[] TAB_KEYS = {"tab_settings", "tab_driver", "tab_graphics", "tab_touch", "tab_cheats",
            "tab_mods", "tab_language"};
    private static final int TAB_SETTINGS = 0, TAB_DRIVER = 1, TAB_GRAPHICS = 2, TAB_TOUCH = 3, TAB_CHEATS = 4,
            TAB_MODS = 5, TAB_LANGUAGE = 6;
    private final TextView[] mTabs = new TextView[TAB_KEYS.length];
    private TextView mHint, mClose, mQuit, mScaleLabel;
    private int mTab = 0;
    private boolean mEditingLayout;
    private Map<String, String> mValues = new HashMap<>();

    private SettingsMenu(Activity a) {
        mA = a;
        mDp = a.getResources().getDisplayMetrics().density;
    }

    private int dp(float v) {
        return Math.round(v * mDp);
    }

    private void open(int tab) {
        sOpen = this;
        nativeMenuOpen(true);
        TouchControls.releaseForMenu();
        mValues = readSettings();

        LinearLayout root = new LinearLayout(mA);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(14), dp(18), dp(12));
        root.setBackground(rounded(PANEL, 14, 0xFF4A3D22));

        LinearLayout header = new LinearLayout(mA);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("DSR Native", 20, GOLD, true);
        header.addView(title);
        // Tabs: scroll sideways when the names do not fit (long words in some languages, small screens).
        HorizontalScrollView tabScroll = new HorizontalScrollView(mA);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setFillViewport(true);
        LinearLayout tabs = new LinearLayout(mA);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        for (int i = 0; i < mTabs.length; i++) {
            final int t = i;
            mTabs[i] = chip("", true);
            mTabs[i].setOnClickListener(v -> showTab(t));
            narrow(mTabs[i]);
            ((LinearLayout.LayoutParams) mTabs[i].getLayoutParams()).leftMargin = dp(6);
            tabs.addView(mTabs[i]);
        }
        tabScroll.addView(tabs, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        tlp.leftMargin = dp(10);
        header.addView(tabScroll, tlp);
        mClose = chip("", true);
        mClose.setOnClickListener(v -> mDialog.dismiss());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(12);
        header.addView(mClose, clp);
        // Quit: ends the game (TV boxes and controllers have no easy way to close the app). Asks first.
        mQuit = chip("", true);
        mQuit.setOnClickListener(v -> confirmExit());
        narrow(mClose);
        narrow(mQuit);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.leftMargin = dp(8);
        header.addView(mQuit, qlp);
        root.addView(header);

        mHint = text("", 12, DIM, false);
        mHint.setPadding(0, dp(4), 0, dp(8));
        root.addView(mHint);
        relabel();

        mScroll = new ScrollView(mA);
        mScroll.setFillViewport(true);
        mBody = new LinearLayout(mA);
        mBody.setOrientation(LinearLayout.VERTICAL);
        mScroll.addView(mBody, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(mScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        mDialog = new Dialog(mA);
        mDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        mDialog.setContentView(root);
        Window w = mDialog.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        mDialog.setCanceledOnTouchOutside(true);
        mDialog.setOnDismissListener(d -> {
            sOpen = null;
            if (!mEditingLayout) nativeMenuOpen(false);  // the layout editor keeps the game held
        });
        mDialog.setOnKeyListener((d, keyCode, e) -> {
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            switch (keyCode) {
                case KeyEvent.KEYCODE_BUTTON_B:
                case KeyEvent.KEYCODE_BACK:
                    if (down && e.getRepeatCount() == 0) mDialog.dismiss();
                    return true;
                case KeyEvent.KEYCODE_BUTTON_A: {
                    if (down && e.getRepeatCount() == 0) {
                        View f = mDialog.getCurrentFocus();
                        if (f != null) f.performClick();
                    }
                    return true;
                }
                case KeyEvent.KEYCODE_BUTTON_L1:
                    if (down && e.getRepeatCount() == 0) showTab((mTab + mTabs.length - 1) % mTabs.length);
                    return true;
                case KeyEvent.KEYCODE_BUTTON_R1:
                    if (down && e.getRepeatCount() == 0) showTab((mTab + 1) % mTabs.length);
                    return true;
                case KeyEvent.KEYCODE_BUTTON_START:
                case KeyEvent.KEYCODE_BUTTON_SELECT:
                    return true;  // the - and + that opened the menu: nothing
                default:
                    return false;
            }
        });
        showTab(tab);
        GameActivity.showImmersive(mDialog);
        if (w != null) {
            DisplayMetrics m = mA.getResources().getDisplayMetrics();
            w.setLayout(Math.round(m.widthPixels * 0.86f), Math.round(m.heightPixels * 0.92f));
        }
        mTabs[tab].requestFocus();
    }

    /** Texts of the tabs, Close and the hint, in the menu's language. */
    private void relabel() {
        for (int i = 0; i < mTabs.length; i++) mTabs[i].setText(Strings.t(TAB_KEYS[i]));
        mClose.setText(Strings.t("close"));
        mQuit.setText(Strings.t("quit"));
        mHint.setText(Strings.t("hint"));
    }

    private void showTab(int tab) {
        mTab = tab;
        for (int i = 0; i < mTabs.length; i++) mTabs[i].setSelected(i == tab);
        mBody.removeAllViews();
        mScaleLabel = null;
        mValues = readSettings();
        switch (tab) {
            case TAB_SETTINGS: buildSettingsTab(); break;
            case TAB_DRIVER: buildDriverTab(); break;
            case TAB_GRAPHICS: buildGraphicsTab(); break;
            case TAB_TOUCH: buildTouchTab(); break;
            case TAB_CHEATS: buildCheatsTab(); break;
            case TAB_MODS: buildModsTab(); break;
            default: buildLanguageTab(); break;
        }
        mScroll.scrollTo(0, 0);
    }

    // ---- Graphics tab -------------------------------------------------------------------------------------------

    private void buildGraphicsTab() {
        section(Strings.t("sec_display"));
        choice("fps", Strings.t("fps_t"), Strings.t("fps_auto_n") + " "
                        + Strings.t("fps_unl_n", Math.max(60, Math.min(144, GameActivity.displayMaxHz()))),
                new String[] {"30", "45", "60", "auto", "unlocked"},
                new String[] {"30 fps", "45 fps", "60 fps", Strings.t("fps_auto"), Strings.t("fps_unl")}, "60");
        choice("present_mode", Strings.t("present_t"), Strings.t("changes_next"),
                new String[] {"fifo", "mailbox"},
                new String[] {Strings.t("present_vsync") + " " + Strings.t("default_mark"), Strings.t("present_mailbox")},
                "fifo");
        choice("aspect_ratio", Strings.t("aspect_t"), Strings.t("aspect_n"),
                new String[] {"16:9", "auto", "4:3", "21:9"},
                new String[] {"16:9 " + Strings.t("default_mark"), Strings.t("aspect_fill"), "4:3", "21:9"}, "16:9");
        // The game's own light adaptation works now (it never did before: 1.37 made up for it), so 1.0 is the default.
        choice("exposure", Strings.t("bright_t"), null, new String[] {"1.0", "1.37"},
                new String[] {Strings.t("bright_def"), Strings.t("bright_more")}, "1.0");
        choice("fps_counter", Strings.t("fpscounter_t"), Strings.t("fpsgraph_n"), new String[] {"0", "1", "2"},
                new String[] {Strings.t("off"), Strings.t("fps_simple"), Strings.t("fps_detailed")}, "0");

        section(Strings.t("sec_hud"));
        note(Strings.t("hud_n"));
        TextView hudEdit = chip(Strings.t("edit_hud"), false);
        hudEdit.setGravity(Gravity.CENTER);
        hudEdit.setOnClickListener(v -> editHud());
        LinearLayout.LayoutParams lpHud1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lpHud1.topMargin = dp(8);
        mBody.addView(hudEdit, lpHud1);
        TextView hudReset = chip(Strings.t("reset_hud"), false);
        hudReset.setGravity(Gravity.CENTER);
        hudReset.setOnClickListener(v -> {
            boolean ok = true;
            for (String zone : HUD_ZONES) {
                ok &= writeSetting("hud_pos_" + zone, "");
                try {
                    nativeApply("hud_pos_" + zone, "");
                } catch (UnsatisfiedLinkError e) {
                    android.util.Log.w("DSRNative", "settings menu: native code not ready", e);
                }
            }
            if (!ok) {
                cantSave();
                return;
            }
            toast(Strings.t("hud_reset_done"));
        });
        LinearLayout.LayoutParams lpHud2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lpHud2.topMargin = dp(8);
        mBody.addView(hudReset, lpHud2);

        toggle("hud2", Strings.t("hud2_t"), Strings.t("hud2_n"), "1", "0", "1");
        choice("hud2_zones", Strings.t("hud2_z_t"), null, new String[] {"tl,bl,br", "tl,bl", "tl", "bl"},
                new String[] {Strings.t("hud2_z_all"), Strings.t("hud2_z_both"), Strings.t("hud2_z_bars"),
                        Strings.t("hud2_z_items")}, "tl,bl,br");
        choice("hud2_bg", Strings.t("hud2_bg_t"), null, new String[] {"14141a", "000000", "1a0f0c", "0f1620"},
                new String[] {Strings.t("hud2_bg_dark"), Strings.t("hud2_bg_black"), Strings.t("hud2_bg_ember"),
                        Strings.t("hud2_bg_slate")}, "14141a");

        section(Strings.t("sec_quality"));
        // Settings with several levels first, then the on / off ones together.
        renderScale();  // performance mode sets 75%; it can be moved freely afterwards
        choice("fxaa", Strings.t("fxaa_t"), Strings.t("fxaa_n") + " " + Strings.t("changes_next"), new String[] {"0", "1", "2"},
                new String[] {Strings.t("off"), Strings.t("fxaa_fast"), Strings.t("fxaa_quality")}, "0");
        choice("shadow_quality", Strings.t("shq_t"), Strings.t("shq_n") + " " + Strings.t("changes_next"),
                new String[] {"0", "1", "2", "3"},
                new String[] {Strings.t("shq_off"), Strings.t("shq_low"), Strings.t("shq_med"), Strings.t("shq_high")}, "3");
        choice("anisotropy", Strings.t("aniso_t"), Strings.t("aniso_n") + " " + Strings.t("changes_next"),
                new String[] {"-1", "0", "2", "4", "8", "16"},
                new String[] {Strings.t("aniso_game"), Strings.t("off"), "2x", "4x", "8x", "16x"}, "-1");
        toggle("performance_mode", Strings.t("perf_t"), Strings.t("perf_n") + " " + Strings.t("changes_next"), "1", "0",
                "0");
        toggle("fsr", Strings.t("fsr_t"), Strings.t("fsr_n") + " " + Strings.t("changes_next"), "1", "0", "0");
        toggle("sharp_hud", Strings.t("sharp_t"), Strings.t("sharp_n") + " " + Strings.t("changes_next"), "1", "0", "0");
        toggle("lighter_post_fx", Strings.t("post_t"), Strings.t("post_n") + " " + Strings.t("changes_next"), "1", "0",
                "0");

        section(Strings.t("sec_gpu"));
        toggle("texture_mip_skip", Strings.t("mip_t"), Strings.t("mip_n") + " " + Strings.t("changes_next"), "1", "0",
                "0");
        choice("geo_cache_mb", Strings.t("geo_t"), Strings.t("geo_n") + " " + Strings.t("changes_next"),
                new String[] {"192", "128", "96", "64"}, new String[] {"192 MB", "128 MB", "96 MB", "64 MB"}, "192");
        // Used by every GPU without BC textures (not only Mali): with the general GPU options.
        choice("tex_cache_mb", Strings.t("texc_t"), Strings.t("texc_n") + " " + Strings.t("changes_next"),
                new String[] {"512", "1024", "256", "0"},
                new String[] {"512 MB", "1024 MB", "256 MB", Strings.t("off")}, "512");
        choice("mailbox_pacing", Strings.t("pacing_t"), Strings.t("pacing_n") + " " + Strings.t("changes_next"),
                new String[] {"1", "0"}, new String[] {Strings.t("pacing_synced"), Strings.t("pacing_classic")}, "1");
        choice("split_submit", Strings.t("split_t"), Strings.t("split_n") + " " + Strings.t("changes_next"),
                new String[] {"2", "1", "0"}, new String[] {Strings.t("fps_auto"), Strings.t("on"), Strings.t("off")}, "2");
        choice("cpu_scaling", Strings.t("cpuscale_t"), Strings.t("cpuscale_n") + " " + Strings.t("changes_next"),
                new String[] {"0", "1", "2"},
                new String[] {Strings.t("fps_auto"), Strings.t("cpuscale_full"), Strings.t("cpuscale_light")}, "0");
        choice("fast_core_limit", Strings.t("corelimit_t"), Strings.t("corelimit_n") + " " + Strings.t("changes_next"),
                new String[] {"0", "4", "3", "2"}, new String[] {Strings.t("off"), "4", "3", "2"}, "0");
        // Mali fixes: settings for GPUs such as Mali (no BC textures, tile-based), folded away by default.
        final int maliFirst = mBody.getChildCount() + 1;  // after the group's header row
        TextView maliHeader = subsection(Strings.t("sec_mali"));
        note(Strings.t("gpu_n"));
        choice("mali_bc", Strings.t("malibc_t"), Strings.t("malibc_n") + " " + Strings.t("changes_next"),
                new String[] {"0", "1", "2"},
                new String[] {Strings.t("malibc_0"), Strings.t("malibc_1"), Strings.t("malibc_2")}, "0");
        toggle("bc3_etc2", Strings.t("bc3_t"), Strings.t("bc3_n") + " " + Strings.t("changes_next"), "1", "0", "0");
        toggle("bc1_astc", Strings.t("bc1a_t"), Strings.t("bc1a_n") + " " + Strings.t("changes_next"), "1", "0", "1");
        toggle("bc_astc", Strings.t("astc_t"), Strings.t("astc_n") + " " + Strings.t("changes_next"), "1", "0", "0");
        choice("astc_block", Strings.t("astcb_t"), Strings.t("astcb_n") + " " + Strings.t("changes_next"),
                new String[] {"4", "6", "8"}, new String[] {Strings.t("astcb_4"), Strings.t("astcb_6"), Strings.t("astcb_8")}, "4");
        toggle("mali_barriers", Strings.t("malib_t"), Strings.t("malib_n") + " " + Strings.t("changes_next"), "1", "0",
                "0");
        // Skip hidden objects: from Mali captures (PR #47); on Adreno its checks cost more than they saved (2026-12-08).
        choice("skip_hidden", Strings.t("hidden_t"), Strings.t("hidden_n") + " " + Strings.t("changes_next"),
                new String[] {"0", "1", "2"},
                new String[] {Strings.t("off"), Strings.t("hidden_gentle"), Strings.t("hidden_aggr")}, "0");
        choice("skip_prepass", Strings.t("prepass_t"), Strings.t("prepass_n") + " " + Strings.t("prepass_alpha_n") + " "
                + Strings.t("changes_next"), new String[] {"0", "2", "1"},
                new String[] {Strings.t("off"), Strings.t("prepass_alpha"), Strings.t("prepass_all")}, "0");
        toggle("mali_tile_turbo", Strings.t("turbo_t"), Strings.t("turbo_n") + " " + Strings.t("changes_next"), "1",
                "0", "0");
        toggle("late_depth", Strings.t("ldepth_t"), Strings.t("ldepth_n") + " " + Strings.t("changes_next"), "1",
                "0", "0");
        foldable(maliHeader, Strings.t("sec_mali"), maliFirst, mBody.getChildCount());
    }

    // ---- Driver tab ---------------------------------------------------------------------------------------------

    // Drivers that come with the app (assets/drivers/<name>.zip; the native side copies them out of the APK).
    private static final String[] BUNDLED_DRIVERS = {"Turnip_Gen8_V39", "malisx2"};

    // A bundled driver is offered only when its zip is really in the APK (malisx2.zip is added at build time).
    private boolean hasBundledAsset(String name) {
        try {
            String[] f = mA.getAssets().list("drivers");
            if (f != null) for (String x : f) if (x.equals(name + ".zip")) return true;
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean isBundledDriver(String d) {
        for (String b : BUNDLED_DRIVERS) if (b.equals(d)) return true;
        return false;
    }

    private static String driverLabel(String d) {
        return d == null || d.isEmpty() || d.equals("system") ? Strings.t("system_driver") : d;
    }

    private void buildDriverTab() {
        section(Strings.t("gpu_driver"));
        note(Strings.t("driver_note", sDriversDir));
        note(Strings.t("in_use_now", driverLabel(sRunningDriver)));

        String chosen = mValues.containsKey("gpu_driver") ? mValues.get("gpu_driver") : "system";
        if (chosen == null || chosen.isEmpty()) chosen = "system";
        List<String> drivers = new ArrayList<>();
        drivers.add("system");
        for (String b : BUNDLED_DRIVERS) if (hasBundledAsset(b) || b.equals(chosen)) drivers.add(b);
        File dir = new File(sDriversDir);
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : files) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (f.isFile() && (n.endsWith(".zip") || n.endsWith(".so"))) drivers.add(f.getName());
            }
        }
        if (!drivers.contains(chosen)) drivers.add(chosen);  // chosen, but the file is gone: still shown

        final List<TextView> rows = new ArrayList<>();
        for (final String d : drivers) {
            String label = d.equals("system") ? Strings.t("system_driver") + " " + Strings.t("default_mark") : d;
            if (d.equals(sRunningDriver)) label += "   • " + Strings.t("mark_in_use");
            if (!d.equals("system") && !isBundledDriver(d) && !new File(dir, d).isFile())
                label += "   • " + Strings.t("mark_missing");
            final TextView row = chip(label, false);
            row.setSelected(d.equals(chosen));
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            row.setOnClickListener(v -> {
                if (row.isSelected()) return;
                if (!writeSetting("gpu_driver", d)) {
                    cantSave();
                    return;
                }
                for (TextView r : rows) r.setSelected(r == row);
                mValues.put("gpu_driver", d);
                if (d.equals(sRunningDriver))
                    popup(Strings.t("tab_driver"), Strings.t("driver_same", driverLabel(d)));
                else
                    popup(Strings.t("driver_changed_t"), Strings.t("driver_changed", driverLabel(d)));
            });
            rows.add(row);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            mBody.addView(row, lp);
        }

        TextView add = chip(Strings.t("add_driver"), false);
        add.setGravity(Gravity.CENTER);
        add.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try {
                mA.startActivityForResult(i, REQ_DRIVER);
            } catch (Exception e) {
                popup(Strings.t("no_picker_t"), Strings.t("no_picker", sDriversDir));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        mBody.addView(add, lp);
    }

    private void importDriver(Uri uri) {
        String name = null;
        try (Cursor c = mA.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null,
                null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name != null) name = name.substring(name.lastIndexOf('/') + 1);
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".zip") && !lower.endsWith(".so")) {
            popup(Strings.t("not_driver_t"), Strings.t("not_driver"));
            return;
        }
        File dir = new File(sDriversDir);
        dir.mkdirs();
        File out = new File(dir, name);
        try (InputStream in = mA.getContentResolver().openInputStream(uri);
                OutputStream o = new FileOutputStream(out)) {
            if (in == null) throw new IOException("cannot open the file");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        } catch (IOException e) {
            out.delete();
            popup(Strings.t("driver_failed_t"), Strings.t("driver_failed", name, e.getMessage()));
            return;
        }
        if (mTab == TAB_DRIVER) showTab(TAB_DRIVER);
        popup(Strings.t("driver_added_t"), Strings.t("driver_added", name));
    }

    // ---- Settings tab -------------------------------------------------------------------------------------------

    private void buildSettingsTab() {
        // Issues: one button that zips this session's logs and the three runs before it, then Android's share sheet.
        section(Strings.t("sec_issues"));
        note(Strings.t("share_logs_n"));
        final TextView share = chip(Strings.t("share_logs"), false);
        share.setGravity(Gravity.CENTER);
        share.setOnClickListener(v -> {
            share.setEnabled(false);
            share.setText(Strings.t("share_working"));
            String logs = new java.io.File(new java.io.File(sSettingsPath).getParentFile(), "logs").getPath();
            LogShare.share(mA, logs, (ok, message) -> {
                share.setEnabled(true);
                share.setText(Strings.t("share_logs"));
                if (!ok) popup(Strings.t("share_logs"), message);
            });
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        mBody.addView(share, slp);

        section(Strings.t("sec_game"));
        toggle("skip_intro", Strings.t("skip_t"), Strings.t("skip_n"), "1", "0", "0");
        toggle("keep_alive", Strings.t("keep_t"), Strings.t("keep_n"), "1", "0", "1");
        toggle("detailed_logs", Strings.t("logs_t"), Strings.t("logs_n") + " " + Strings.t("changes_next"), "1", "0",
                "0");

        section(Strings.t("sec_folder"));
        String custom = mValues.containsKey("game_dir") ? mValues.get("game_dir") : "";
        note(Strings.t("folder_inuse", sGameDir));
        note(Strings.t("folder_note", sDefaultGameDir)
                + (custom == null || custom.isEmpty() ? "" : "\n" + Strings.t("folder_chosen", custom)));
        TextView pick = chip(Strings.t("folder_pick"), false);
        pick.setGravity(Gravity.CENTER);
        pick.setOnClickListener(v -> {
            try {
                mA.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER);
            } catch (Exception e) {
                popup(Strings.t("no_fm_t"), Strings.t("no_fm"));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        mBody.addView(pick, lp);
        if (mA instanceof GameActivity) {
            note(Strings.t("install_n"));
            TextView inst = chip(Strings.t("install_pkg"), false);
            inst.setGravity(Gravity.CENTER);
            inst.setOnClickListener(v -> ((GameActivity) mA).installFromMenu(sGameDir));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            ilp.topMargin = dp(8);
            mBody.addView(inst, ilp);
            // Restart renderer: the Vulkan renderer is replaced by a new one (as after a GPU error), once the menu
            // closes and the game runs again.
            TextView restart = chip(Strings.t("restart_r"), false);
            restart.setGravity(Gravity.CENTER);
            restart.setOnClickListener(v -> {
                try {
                    nativeApply("restart_renderer", "1");
                } catch (UnsatisfiedLinkError e) {
                    android.util.Log.w("DSRNative", "settings menu: native code not ready", e);
                    return;
                }
                mDialog.dismiss();  // the restart happens as the game runs again: no notice needed
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(8);
            mBody.addView(restart, rlp);
        }
        note(Strings.t("saved_in", sSettingsPath));
        // The build this is (the commit it was made from), small, at the very bottom.
        String build = "unknown";
        try {
            build = nativeBuildId();
        } catch (UnsatisfiedLinkError e) {
            android.util.Log.w("DSRNative", "settings menu: native code not ready", e);
        }
        TextView b = text("build: " + build, 10, DIM, false);
        b.setPadding(0, dp(16), 0, dp(4));
        b.setGravity(Gravity.CENTER_HORIZONTAL);
        mBody.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void confirmExit() {
        try {
            AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(Strings.t("exit_t"))
                    .setMessage(Strings.t("exit_q"))
                    .setPositiveButton(Strings.t("exit_yes"), (dlg, w) -> exitApp(mA))
                    .setNegativeButton(Strings.t("cancel"), null)
                    .create();
            GameActivity.showImmersive(d);
        } catch (Exception e) {
            exitApp(mA);
        }
    }

    /** Ends the game: the keep-alive notification, the task and the process (the game's threads do not stop). */
    static void exitApp(Activity a) {
        try {
            KeepAliveService.apply(a, false);
        } catch (Exception ignored) {
        }
        try {
            a.finishAndRemoveTask();
        } catch (Exception ignored) {
        }
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }

    // ---- render scale -------------------------------------------------------------------------------------------

    private static final float SCALE_MIN = 0.4f, SCALE_STEP = 0.05f;
    private static final int SCALE_STEPS = 12;  // 0.4 .. 1.0

    /** The screen's long side / short side (what "Fill screen" uses). */
    private float screenAspect() {
        DisplayMetrics m = new DisplayMetrics();
        mA.getWindowManager().getDefaultDisplay().getRealMetrics(m);
        float a = Math.max(m.widthPixels, m.heightPixels), b = Math.min(m.widthPixels, m.heightPixels);
        return b > 0 ? a / b : 16f / 9f;
    }

    /** The game's render size for a scale, worked out as native code does (hooks.cpp). */
    private int[] renderSize(float scale) {
        String ar = mValues.containsKey("aspect_ratio") ? mValues.get("aspect_ratio") : "16:9";
        float aspect = 16f / 9f;
        if ("auto".equalsIgnoreCase(ar)) {
            aspect = screenAspect();
        } else if (ar != null) {
            int c = ar.indexOf(':');
            try {
                float w = Float.parseFloat(c > 0 ? ar.substring(0, c) : ar);
                float h = c > 0 ? Float.parseFloat(ar.substring(c + 1)) : 1f;
                if (w > 0 && h > 0 && w / h >= 1.0f && w / h <= 4.0f) aspect = w / h;
            } catch (NumberFormatException ignored) {
            }
        }
        float s = Math.max(SCALE_MIN, Math.min(1.0f, scale));
        int h = Math.max(288, Math.min(720, Math.round(720f * s / 8f) * 8));
        int w = Math.max(320, Math.min(1920, Math.round(h * aspect / 8f) * 8));
        if (Math.abs(aspect - 16f / 9f) < 0.01f && h == 720) w = 1280;
        return new int[] {w, h};
    }

    private void updateScaleLabel(float scale) {
        if (mScaleLabel == null) return;
        int[] r = renderSize(scale);
        mScaleLabel.setText(String.format(Locale.ROOT, "%d%%   ·   ", Math.round(scale * 100))
                + Strings.t("scale_res", r[0], r[1]));
    }

    /**
     * A setting kept as a fraction (0.05 .. 1.00) shown as a percentage on a slider, from min% to max% in steps of
     * step%. Saved and applied as the finger lifts (with a D-pad: at each step).
     */
    private void percentSlider(final String key, final String title, final int min, final int max, final int step,
            final int def) {
        TextView t = text(title, 15, TEXT, true);
        t.setPadding(0, dp(10), 0, 0);
        mBody.addView(t);
        int cur = Math.round(parse(mValues.get(key), def / 100f) * 100f);
        cur = Math.max(min, Math.min(max, Math.round((cur - min) / (float) step) * step + min));
        final TextView label = text(cur + "%", 14, GOLD, true);
        label.setPadding(0, dp(6), 0, 0);
        mBody.addView(label);
        final SeekBar bar = new SeekBar(mA);
        bar.setMax((max - min) / step);
        bar.setProgress((cur - min) / step);
        bar.setFocusable(true);
        bar.setPadding(dp(18), dp(12), dp(18), dp(12));
        bar.setProgressTintList(ColorStateList.valueOf(GOLD));
        bar.setThumbTintList(ColorStateList.valueOf(GOLD));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF555555));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        bar.setBackground(bg);
        final boolean[] touching = {false};
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                label.setText((min + progress * step) + "%");
                if (fromUser && !touching[0]) save(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar b) {
                touching[0] = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar b) {
                touching[0] = false;
                save(b.getProgress());
            }

            private void save(int progress) {
                String v = String.format(Locale.ROOT, "%.2f", (min + progress * step) / 100f);
                if (same(v, mValues.get(key))) return;
                if (!writeSetting(key, v)) {
                    cantSave();
                    return;
                }
                mValues.put(key, v);
                applyChoice(key, title, v);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        mBody.addView(bar, lp);
    }

    private void renderScale() {
        final String title = Strings.t("scale_t");
        TextView t = text(title, 15, TEXT, true);
        t.setPadding(0, dp(10), 0, 0);
        mBody.addView(t);
        mBody.addView(text(Strings.t("scale_n"), 12, DIM, false));
        float cur = parse(mValues.get("render_scale"), 1.0f);
        cur = Math.max(SCALE_MIN, Math.min(1.0f, cur));
        mScaleLabel = text("", 14, GOLD, true);
        mScaleLabel.setPadding(0, dp(6), 0, 0);
        mBody.addView(mScaleLabel);
        updateScaleLabel(cur);

        final SeekBar bar = new SeekBar(mA);
        bar.setMax(SCALE_STEPS);
        bar.setProgress(Math.round((cur - SCALE_MIN) / SCALE_STEP));
        bar.setFocusable(true);
        bar.setPadding(dp(18), dp(12), dp(18), dp(12));
        bar.setProgressTintList(ColorStateList.valueOf(GOLD));
        bar.setThumbTintList(ColorStateList.valueOf(GOLD));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF555555));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        bar.setBackground(bg);
        final boolean[] touching = {false};
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                float s = SCALE_MIN + progress * SCALE_STEP;
                updateScaleLabel(s);
                if (fromUser && !touching[0]) save(s, false);  // D-pad: saved at each step
            }

            @Override
            public void onStartTrackingTouch(SeekBar b) {
                touching[0] = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar b) {
                touching[0] = false;
                save(SCALE_MIN + b.getProgress() * SCALE_STEP, true);
            }

            private void save(float s, boolean tell) {
                String v = String.format(Locale.ROOT, "%.2f", s);
                if (same(v, mValues.get("render_scale")) || (!mValues.containsKey("render_scale") && same(v, "1.0")))
                    return;
                if (!writeSetting("render_scale", v)) {
                    cantSave();
                    return;
                }
                mValues.put("render_scale", v);
                toast(Strings.t("changes_next"));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        mBody.addView(bar, lp);
    }

    // ---- Controls tab (touch controls, vibration) ----------------------------------------------------------------------------------------------

    private void buildTouchTab() {
        // Controller: face buttons, the icons the game shows, remapping.
        section(Strings.t("sec_controls"));
        toggle("face_buttons", Strings.t("swap_t"), Strings.t("swap_n"),
                "position", "label", "label");
        choice("button_icons", Strings.t("icons_t"), Strings.t("icons_n") + "\n" + Strings.t("icons_credit"),
                new String[] {"default", "playstation", "x360"},
                new String[] {Strings.t("icons_default"), "PlayStation", "Xbox 360"}, "default");
        TextView remap = chip(Strings.t("remap_open"), false);
        remap.setGravity(Gravity.CENTER);
        remap.setOnClickListener(v -> RemapPage.show(mA));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);
        mBody.addView(remap, rlp);

        section(Strings.t("sec_touch"));
        toggle("touch_controls", Strings.t("touch_t"), Strings.t("tip_swipe"), "1",
                "0", "1");
        toggle("touch_gpu", Strings.t("touchgpu_t"), Strings.t("touchgpu_n") + " " + Strings.t("changes_next"), "1",
                "0", "1");
        List<String> folders = TouchControls.folderSkins(sSettingsPath);
        String[] skinValues = new String[2 + folders.size()], skinLabels = new String[2 + folders.size()];
        skinValues[0] = TouchControls.SKIN_DEFAULT;
        skinLabels[0] = Strings.t("skin_ds");
        skinValues[1] = TouchControls.SKIN_CLASSIC;
        skinLabels[1] = Strings.t("skin_classic");
        for (int i = 0; i < folders.size(); i++) skinValues[2 + i] = skinLabels[2 + i] = folders.get(i);
        choice("touch_skin", Strings.t("skin_t"), null, skinValues, skinLabels,
                TouchControls.SKIN_DEFAULT);
        percentSlider("touch_opacity", Strings.t("opacity_t"), 5, 100, 5, 70);
        toggle("touch_stick_dynamic", Strings.t("dyn_t"), null, "1", "0", "1");
        toggle("touch_haptic", Strings.t("haptic_t"), Strings.t("haptic_n"), "1", "0", "0");
        choice("touch_haptic_ms", Strings.t("haptic_s"), null, new String[] {"25", "45", "80"},
                new String[] {Strings.t("haptic_light"), Strings.t("haptic_mid"), Strings.t("haptic_strong")}, "45");
        choice("touch_camera_mode", Strings.t("cammode_t"), Strings.t("cammode_n"), new String[] {"stick", "swipe"},
                new String[] {Strings.t("cammode_stick"), Strings.t("cammode_swipe")}, "swipe");
        choice("touch_camera_speed", Strings.t("camspeed_t"), null, new String[] {"0.5", "0.75", "1.0", "1.5", "2.0"},
                new String[] {Strings.t("speed_vslow"), Strings.t("speed_slow"), Strings.t("speed_normal"), Strings.t("speed_fast"),
                        Strings.t("speed_faster")}, "1.0");
        toggle("touch_camera_invert", Strings.t("invert_t"), null, "1", "0", "0");
        toggle("touch_camera_recenter", Strings.t("drift_t"), Strings.t("drift_n"), "0", "1", "1");

        section(Strings.t("sec_rumble"));
        toggle("rumble", Strings.t("rumble_t"), Strings.t("rumble_n"), "1", "0", "1");
        choice("rumble_strength", Strings.t("rumble_s"), null, new String[] {"25", "50", "75", "100"},
                new String[] {"25%", "50%", "75%", "100%"}, "100");

        section(Strings.t("sec_layout"));
        note(Strings.t("layout_n"));
        TextView edit = chip(Strings.t("edit_layout"), false);
        edit.setGravity(Gravity.CENTER);
        edit.setOnClickListener(v -> editLayout());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        mBody.addView(edit, lp);
        TextView reset = chip(Strings.t("reset_layout"), false);
        reset.setGravity(Gravity.CENTER);
        reset.setOnClickListener(v -> {
            if (!writeSetting("touch_layout", "")) {
                cantSave();
                return;
            }
            mValues.put("touch_layout", "");
            TouchControls.setLayout("");
            toast(Strings.t("layout_reset_done"));
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = dp(8);
        mBody.addView(reset, lp2);

        section(Strings.t("sec_presets"));
        note(Strings.t("presets_n"));
        TextView savePreset = chip(Strings.t("preset_save"), false);
        savePreset.setGravity(Gravity.CENTER);
        savePreset.setOnClickListener(v -> savePresetDialog());
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = dp(8);
        mBody.addView(savePreset, lp3);
        JSONObject presets = loadPresets(mA);
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = presets.keys(); it.hasNext();) names.add(it.next());
        java.util.Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        String current = mValues.containsKey("touch_layout") ? mValues.get("touch_layout") : "";
        for (final String name : names) {
            final String layout = presets.optString(name, "");
            TextView row = chip(name, false);
            row.setGravity(Gravity.CENTER);
            row.setSelected(same(layout, current) || (layout.isEmpty() && (current == null || current.isEmpty())));
            row.setOnClickListener(v -> presetDialog(name, layout));
            LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rl.topMargin = dp(6);
            mBody.addView(row, rl);
        }
    }

    // ---- touch layout presets (app preferences, "touch_presets": a JSON object of name -> touch_layout) -------------

    static JSONObject loadPresets(Context c) {
        try {
            return new JSONObject(c.getSharedPreferences("dsrnative", Context.MODE_PRIVATE).getString("touch_presets", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static void storePresets(Context c, JSONObject presets) {
        c.getSharedPreferences("dsrnative", Context.MODE_PRIVATE).edit().putString("touch_presets", presets.toString())
                .apply();
    }

    private void savePresetDialog() {
        final EditText name = new EditText(mA);
        name.setSingleLine(true);
        name.setHint(Strings.t("preset_name"));
        name.setTextColor(TEXT);
        name.setHintTextColor(DIM);
        LinearLayout box = new LinearLayout(mA);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(Strings.t("preset_save"))
                .setView(box)
                .setPositiveButton(Strings.t("save"), (dlg, w) -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty()) n = Strings.t("sec_presets") + " " + (loadPresets(mA).length() + 1);
                    if (n.length() > 40) n = n.substring(0, 40);
                    String layout = mValues.containsKey("touch_layout") ? mValues.get("touch_layout") : "";
                    JSONObject presets = loadPresets(mA);
                    try {
                        presets.put(n, layout == null ? "" : layout);
                    } catch (Exception e) {
                        return;
                    }
                    storePresets(mA, presets);
                    toast(Strings.t("preset_saved", n));
                    if (mTab == TAB_TOUCH) showTab(TAB_TOUCH);
                })
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    private void presetDialog(final String name, final String layout) {
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(name)
                .setPositiveButton(Strings.t("preset_use"), (dlg, w) -> {
                    if (!writeSetting("touch_layout", layout)) {
                        cantSave();
                        return;
                    }
                    mValues.put("touch_layout", layout);
                    TouchControls.setLayout(layout);
                    toast(Strings.t("preset_loaded", name));
                    if (mTab == TAB_TOUCH) showTab(TAB_TOUCH);
                })
                .setNeutralButton(Strings.t("preset_delete"), (dlg, w) -> {
                    JSONObject presets = loadPresets(mA);
                    presets.remove(name);
                    storePresets(mA, presets);
                    toast(Strings.t("preset_deleted", name));
                    if (mTab == TAB_TOUCH) showTab(TAB_TOUCH);
                })
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    /** The zones of the game's HUD the player can move (settings.txt hud_pos_<zone>; see HudEditor). */
    private static final String[] HUD_ZONES = {"tl", "tr", "bl", "br", "bc"};

    /** Closes the menu (the game stays held), lets the player move the game's HUD, then opens the menu again. */
    private void editHud() {
        mEditingLayout = true;
        TouchControls.sEditing = true;  // no menu from - and + meanwhile
        final Activity a = mA;
        mDialog.dismiss();
        HudEditor.edit(a, () -> {
            try {
                new SettingsMenu(a).open(TAB_GRAPHICS);
            } catch (Exception e) {
                android.util.Log.w("DSRNative", "settings menu: could not open again", e);
                sOpen = null;
                nativeMenuOpen(false);
            }
        });
    }

    /** Closes the menu (the game stays held), lets the player move the controls, then opens the menu again. */
    private void editLayout() {
        mEditingLayout = true;
        TouchControls.sEditing = true;  // no menu from - and + meanwhile
        final Activity a = mA;
        mDialog.dismiss();
        TouchControls.editLayout(a, () -> {
            try {
                new SettingsMenu(a).open(TAB_TOUCH);
            } catch (Exception e) {
                android.util.Log.w("DSRNative", "settings menu: could not open again", e);
                sOpen = null;
                nativeMenuOpen(false);
            }
        });
    }


    // ---- Cheats tab ---------------------------------------------------------------------------------------------

    private static final java.nio.charset.Charset UTF8 = java.nio.charset.StandardCharsets.UTF_8;

    private static String str(byte[] b) {
        return b == null ? "" : new String(b, UTF8);
    }

    // ---- built-in cheats (runtime/builtin_cheats.cpp): switches and one-off actions on the player's own data ----
    private static boolean sSaveBackedUp;

    /** The first cheat used since the app started: the save folder is copied to save_backup_<date> first. */
    private void backupSaveOnce() {
        if (sSaveBackedUp) return;
        sSaveBackedUp = true;
        File base = new File(sSettingsPath).getParentFile();
        if (base == null) return;
        File save = new File(base, "save");
        if (!save.isDirectory()) return;
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new java.util.Date());
        File dest = new File(base, "save_backup_" + stamp);
        try {
            copyTree(save, dest);
            toast(Strings.t("builtin_backup", dest.getName()));
        } catch (IOException e) {
            android.util.Log.w("DSRNative", "cheats: save backup failed", e);
            popup(Strings.t("sec_builtin"), Strings.t("builtin_backup_failed", e.getMessage()));
        }
    }

    private static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("cannot create " + to);
            File[] kids = from.listFiles();
            if (kids != null)
                for (File k : kids) copyTree(k, new File(to, k.getName()));
            return;
        }
        try (InputStream in = new java.io.FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static final String[][] BUILTIN = {
        {"cheat_inf_hp", "bc_hp_t", "bc_hp_n"},
        {"cheat_inf_stamina", "bc_sp_t", null},
        {"cheat_items_kept", "bc_items_t", "bc_items_n"},
        {"cheat_inf_spells", "bc_spells_t", null},
        {"cheat_durability", "bc_dur_t", null},
        {"cheat_humanity99", "bc_hum_t", null},
        {"cheat_keep_souls", "bc_souls_t", "bc_souls_n"},
    };

    private boolean builtinSupported() {
        try {
            return nativeApply("builtin_cheats", "");
        } catch (Throwable e) {
            return false;
        }
    }

    private void builtinAction(String key, String value) {
        backupSaveOnce();
        try {
            nativeApply(key, value);
        } catch (Throwable e) {
            android.util.Log.w("DSRNative", "cheats: nativeApply failed", e);
            return;
        }
        toast(Strings.t("bc_done"));
    }

    private void buildBuiltinCheats() {
        section(Strings.t("sec_builtin"));
        if (!builtinSupported()) {
            note(Strings.t("builtin_unsupported"));
            return;
        }
        note(Strings.t("builtin_n"));
        for (String[] b : BUILTIN)
            toggle(b[0], Strings.t(b[1]), b[2] != null ? Strings.t(b[2]) : null, "1", "0", "0");
        final String[][] actions = {{"bc_99_t", "cheat_items99", "1"}, {"bc_addsouls_t", "cheat_add_souls", "100000"}};
        for (final String[] a : actions) {
            TextView c = chip(Strings.t(a[0]), false);
            c.setGravity(Gravity.CENTER);
            c.setOnClickListener(v -> builtinAction(a[1], a[2]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            mBody.addView(c, lp);
        }
        TextView hum = chip(Strings.t("bc_sethum_t"), false);
        hum.setGravity(Gravity.CENTER);
        hum.setOnClickListener(v -> {
            final android.widget.EditText in = new android.widget.EditText(mA);
            in.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            in.setHint("0 - 99");
            in.setText("10");
            in.setSelectAllOnFocus(true);
            AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(Strings.t("bc_sethum_t"))
                    .setView(in)
                    .setPositiveButton(Strings.t("ok"), (dlg, w) -> {
                        int n;
                        try {
                            n = Integer.parseInt(in.getText().toString().trim());
                        } catch (NumberFormatException e) {
                            return;
                        }
                        builtinAction("cheat_set_humanity", Integer.toString(Math.max(0, Math.min(99, n))));
                    })
                    .setNegativeButton(Strings.t("cancel"), null)
                    .create();
            GameActivity.showImmersive(d);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        mBody.addView(hum, lp);
    }

    private void buildCheatsTab() {
        section(Strings.t("sec_cheats"));
        String list;
        try {
            list = str(nativeCheats());
        } catch (Throwable e) {
            list = "";
        }
        if (list.isEmpty()) {
            note(Strings.t("cheats_nogame"));
            return;
        }
        buildBuiltinCheats();
        section(Strings.t("sec_cheats_files"));
        String[] lines = list.split("\n");
        String[] head = lines[0].split("\t", -1);
        final String file = head.length > 2 ? head[2] : "";
        final String folder = file.lastIndexOf('/') > 0 ? file.substring(0, file.lastIndexOf('/')) : file;
        note(Strings.t("cheats_n", head.length > 1 ? head[1] : "?", file));
        if (lines.length == 1) note(Strings.t("cheats_none"));
        for (int i = 1; i < lines.length; i++) cheatRow(i - 1, lines[i].split("\t", -1));

        section(Strings.t("sec_cheats_add"));
        TextView imp = chip(Strings.t("cheat_import"), false);
        imp.setGravity(Gravity.CENTER);
        imp.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try {
                mA.startActivityForResult(i, REQ_CHEATS);
            } catch (Exception e) {
                popup(Strings.t("no_fm_t"), Strings.t("cheat_no_picker", folder));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        mBody.addView(imp, lp);
        TextView type = chip(Strings.t("cheat_type"), false);
        type.setGravity(Gravity.CENTER);
        type.setOnClickListener(v -> typeCheatDialog("", ""));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        mBody.addView(type, tlp);
    }

    /** One cheat: name, ON / OFF (master codes are always on; unusable ones say why). Long press: codes, delete. */
    private void cheatRow(final int index, String[] f) {
        final String name = f.length > 2 ? f[2] : "?";
        final boolean master = f.length > 1 && "1".equals(f[1]);
        final String error = f.length > 3 ? f[3] : "";
        LinearLayout row = new LinearLayout(mA);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setFocusable(true);
        row.setClickable(true);
        row.setLongClickable(true);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0xFF3A3A3A, 10, 0));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        row.setBackground(bg);
        LinearLayout texts = new LinearLayout(mA);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(name, 15, TEXT, true));
        if (!error.isEmpty())
            texts.addView(text(Strings.t("cheat_bad", error), 12, 0xFFE07A5F, false));
        else if (master)
            texts.addView(text(Strings.t("cheat_master"), 12, DIM, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final TextView state = new TextView(mA);
        state.setTextSize(14);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        state.setGravity(Gravity.CENTER);
        state.setMinWidth(dp(64));
        state.setPadding(dp(12), dp(6), dp(12), dp(6));
        final boolean[] on = {f.length > 0 && "1".equals(f[0])};
        final Runnable paint = () -> {
            state.setText(!error.isEmpty() ? "—" : on[0] ? Strings.t("on") : Strings.t("off"));
            state.setTextColor(on[0] ? 0xFF151515 : TEXT);
            state.setBackground(rounded(on[0] ? GOLD : 0xFF444444, 14, 0));
        };
        paint.run();
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(12);
        row.addView(state, slp);
        row.setOnClickListener(v -> {
            if (master || !error.isEmpty()) {
                cheatDialog(index, name);
                return;
            }
            boolean ok;
            try {
                ok = nativeCheatSet(index, !on[0]);
            } catch (Throwable e) {
                ok = false;
            }
            if (!ok) {
                showTab(TAB_CHEATS);  // the list changed underneath (e.g. a file was edited)
                return;
            }
            on[0] = !on[0];
            paint.run();
        });
        row.setOnLongClickListener(v -> {
            cheatDialog(index, name);
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        mBody.addView(row, lp);
    }

    /** A cheat's codes, with Delete. */
    private void cheatDialog(final int index, final String name) {
        String codes;
        try {
            codes = str(nativeCheatText(index)).trim();
        } catch (Throwable e) {
            codes = "";
        }
        TextView t = text(codes, 13, TEXT, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView sv = new ScrollView(mA);
        sv.addView(t);
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(name)
                .setView(sv)
                .setPositiveButton(Strings.t("close"), null)
                .setNeutralButton(Strings.t("preset_delete"), (dlg, w) -> {
                    boolean ok;
                    try {
                        ok = nativeCheatDelete(index);
                    } catch (Throwable e) {
                        ok = false;
                    }
                    if (ok) toast(Strings.t("preset_deleted", name));
                    else popup(Strings.t("tab_cheats"), Strings.t("cheat_del_failed"));
                    if (mTab == TAB_CHEATS) showTab(TAB_CHEATS);
                })
                .create();
        GameActivity.showImmersive(d);
    }

    /** Name and codes typed in; checked before they are saved (the dialog comes back with the problem). */
    private void typeCheatDialog(String nameText, String codesText) {
        final EditText name = new EditText(mA);
        name.setSingleLine(true);
        name.setHint(Strings.t("cheat_name"));
        name.setText(nameText);
        name.setTextColor(TEXT);
        name.setHintTextColor(DIM);
        final EditText codes = new EditText(mA);
        codes.setHint(Strings.t("cheat_codes"));
        codes.setText(codesText);
        codes.setTypeface(Typeface.MONOSPACE);
        codes.setMinLines(4);
        codes.setGravity(Gravity.TOP | Gravity.START);
        codes.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        codes.setTextColor(TEXT);
        codes.setHintTextColor(DIM);
        LinearLayout box = new LinearLayout(mA);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(codes, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ScrollView sv = new ScrollView(mA);
        sv.addView(box);
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(Strings.t("cheat_type"))
                .setView(sv)
                .setPositiveButton(Strings.t("save"), (dlg, w) -> {
                    String n = name.getText().toString().replace('[', ' ').replace(']', ' ').trim();
                    String c = codes.getText().toString().trim();
                    if (n.isEmpty()) n = Strings.t("cheat_name");
                    String block = "[" + n + "]\n" + c + "\n";
                    String problem;
                    try {
                        problem = str(nativeCheatCheck(block.getBytes(UTF8)));
                    } catch (Throwable e) {
                        problem = e.toString();
                    }
                    if (!problem.isEmpty()) {
                        final String fn = n;
                        AlertDialog err = new AlertDialog.Builder(mA,
                                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle(Strings.t("tab_cheats"))
                                .setMessage(problem)
                                .setPositiveButton(Strings.t("ok"), (x, y) -> typeCheatDialog(fn, c))
                                .create();
                        GameActivity.showImmersive(err);
                        return;
                    }
                    addCheats(block);
                })
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    private void importCheats(Uri uri) {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (InputStream in = mA.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("cannot open the file");
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
                if (buf.size() > (2 << 20)) throw new IOException("the file is larger than 2 MB");
            }
        } catch (IOException e) {
            popup(Strings.t("tab_cheats"), e.getMessage());
            return;
        }
        addCheats(new String(buf.toByteArray(), UTF8));
    }

    private void addCheats(String text) {
        String r;
        try {
            r = str(nativeCheatAdd(text.getBytes(UTF8)));
        } catch (Throwable e) {
            r = e.toString();
        }
        if (mTab == TAB_CHEATS) showTab(TAB_CHEATS);
        if (!r.startsWith("+")) {
            popup(Strings.t("tab_cheats"), r);
            return;
        }
        String[] p = r.substring(1).split("\t");
        int added = 0, bad = 0;
        try {
            added = Integer.parseInt(p[0]);
            bad = p.length > 1 ? Integer.parseInt(p[1]) : 0;
        } catch (NumberFormatException ignored) {
        }
        if (bad > 0)
            popup(Strings.t("tab_cheats"), Strings.t("cheats_added_bad", added, bad));
        else
            toast(Strings.t("cheats_added", added));
    }

    // ---- Language tab -------------------------------------------------------------------------------------------

    // ---- Mods tab -----------------------------------------------------------------------------------------------
    // The same rules as native code (runtime/mods.cpp): a folder below mods/ holding romfs/ or exefs/ (within three
    // levels) is a mod, named by its path. settings.txt mods_order (first wins) and mods_off, '|'-separated.

    private static final class ModEntry {
        String id;
        File dir;
        boolean on;
    }

    private static File modsDir() {
        File base = new File(sSettingsPath).getParentFile();
        return new File(base != null ? base : new File("."), "mods");
    }

    private static File[] sortedDirs(File dir) {
        File[] kids = dir.listFiles(f -> f.isDirectory() && !f.getName().startsWith("."));
        if (kids == null) return new File[0];
        Arrays.sort(kids, (a, b) -> a.getName().toLowerCase(Locale.ROOT).compareTo(b.getName().toLowerCase(Locale.ROOT)));
        return kids;
    }

    private static boolean isMod(File d) {
        return new File(d, "romfs").isDirectory() || new File(d, "exefs").isDirectory();
    }

    private static void findMods(File dir, String id, int depth, List<ModEntry> out) {
        if (isMod(dir)) {
            ModEntry m = new ModEntry();
            m.id = id;
            m.dir = dir;
            out.add(m);
            return;
        }
        if (depth >= 3) return;
        for (File s : sortedDirs(dir)) findMods(s, id + "/" + s.getName(), depth + 1, out);
    }

    private static List<String> splitIds(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String x : s.split("\\|")) {
            x = x.trim();
            if (!x.isEmpty()) out.add(x);
        }
        return out;
    }

    private List<ModEntry> scanMods() {
        List<ModEntry> found = new ArrayList<>();
        for (File s : sortedDirs(modsDir())) findMods(s, s.getName(), 1, found);
        List<ModEntry> out = new ArrayList<>();
        for (String id : splitIds(mValues.get("mods_order")))
            for (Iterator<ModEntry> it = found.iterator(); it.hasNext(); ) {
                ModEntry m = it.next();
                if (m.id.equals(id)) {
                    out.add(m);
                    it.remove();
                    break;
                }
            }
        out.addAll(found);
        List<String> off = splitIds(mValues.get("mods_off"));
        for (ModEntry m : out) m.on = !off.contains(m.id);
        return out;
    }

    private static int countFiles(File dir, int cap) {
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) {
            if (n >= cap) break;
            n += k.isDirectory() ? countFiles(k, cap - n) : 1;
        }
        return n;
    }

    private static int countPatches(File exefs) {
        File[] kids = exefs.listFiles();
        int n = 0;
        if (kids != null)
            for (File k : kids) {
                String l = k.getName().toLowerCase(Locale.ROOT);
                if (k.isFile() && (l.endsWith(".ips") || l.endsWith(".pchtxt"))) n++;
            }
        return n;
    }

    private void buildModsTab() {
        section(Strings.t("sec_mods"));
        File root = modsDir();
        if (!root.isDirectory()) root.mkdirs();
        note(Strings.t("mods_n", root.getPath()));
        final List<ModEntry> mods = scanMods();
        if (mods.isEmpty()) note(Strings.t("mods_none"));
        else note(Strings.t("mods_hint"));
        for (int i = 0; i < mods.size(); i++) modRow(mods, i);

        TextView imp = chip(Strings.t("mods_import"), false);
        imp.setGravity(Gravity.CENTER);
        imp.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/zip", "application/x-zip-compressed",
                    "application/octet-stream"});
            try {
                mA.startActivityForResult(i, REQ_MODS);
            } catch (Exception e) {
                popup(Strings.t("no_picker_t"), Strings.t("no_picker", root.getPath()));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        mBody.addView(imp, lp);
    }

    /** Saves the order (all ids, first wins) and the ones turned off. */
    private boolean saveMods(List<ModEntry> mods) {
        StringBuilder order = new StringBuilder(), off = new StringBuilder();
        for (ModEntry m : mods) {
            if (order.length() > 0) order.append('|');
            order.append(m.id);
            if (!m.on) {
                if (off.length() > 0) off.append('|');
                off.append(m.id);
            }
        }
        boolean ok = writeSetting("mods_order", order.toString()) & writeSetting("mods_off", off.toString());
        mValues.put("mods_order", order.toString());
        mValues.put("mods_off", off.toString());
        if (!ok) cantSave();
        return ok;
    }

    /** One mod: name, what it holds, up / down, ON / OFF. Long press: its files, Delete. */
    private void modRow(final List<ModEntry> mods, final int index) {
        final ModEntry m = mods.get(index);
        LinearLayout row = new LinearLayout(mA);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(10), dp(10));
        row.setFocusable(true);
        row.setClickable(true);
        row.setLongClickable(true);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0xFF3A3A3A, 10, 0));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        row.setBackground(bg);
        LinearLayout texts = new LinearLayout(mA);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text((index + 1) + ".  " + m.id, 15, TEXT, true));
        List<String> what = new ArrayList<>();
        File romfs = new File(m.dir, "romfs"), exefs = new File(m.dir, "exefs");
        if (romfs.isDirectory()) what.add(Strings.t("mods_files", countFiles(romfs, 100000)));
        if (exefs.isDirectory()) what.add(Strings.t("mods_patches", countPatches(exefs)));
        texts.addView(text(android.text.TextUtils.join(" · ", what), 12, DIM, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // Up / down: priority (the first wins where two mods change the same file).
        for (final int dir : new int[] {-1, 1}) {
            TextView arrow = chip(dir < 0 ? "▲" : "▼", false);
            arrow.setGravity(Gravity.CENTER);
            final int to = index + dir;
            arrow.setEnabled(to >= 0 && to < mods.size());
            arrow.setAlpha(arrow.isEnabled() ? 1f : 0.3f);
            arrow.setOnClickListener(v -> {
                if (to < 0 || to >= mods.size()) return;
                ModEntry moved = mods.remove(index);
                mods.add(to, moved);
                saveMods(mods);
                showTab(TAB_MODS);
            });
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.leftMargin = dp(6);
            row.addView(arrow, alp);
        }
        final TextView state = new TextView(mA);
        state.setTextSize(14);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        state.setGravity(Gravity.CENTER);
        state.setMinWidth(dp(64));
        state.setPadding(dp(12), dp(6), dp(12), dp(6));
        final Runnable paint = () -> {
            state.setText(m.on ? Strings.t("on") : Strings.t("off"));
            state.setTextColor(m.on ? 0xFF151515 : TEXT);
            state.setBackground(rounded(m.on ? GOLD : 0xFF444444, 14, 0));
        };
        paint.run();
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(10);
        row.addView(state, slp);
        row.setOnClickListener(v -> {
            m.on = !m.on;
            if (!saveMods(mods)) {
                m.on = !m.on;
                return;
            }
            paint.run();
            toast(Strings.t("changes_next"));
        });
        row.setOnLongClickListener(v -> {
            modDialog(m);
            return true;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        mBody.addView(row, lp);
    }

    private static void listFiles(File dir, String rel, List<String> out, int cap) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (out.size() >= cap) return;
            String r = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
            if (k.isDirectory()) listFiles(k, r, out, cap);
            else out.add(r);
        }
    }

    /** A mod's files (romfs/..., exefs/...), with Delete. */
    private void modDialog(final ModEntry m) {
        List<String> files = new ArrayList<>();
        listFiles(m.dir, "", files, 201);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(200, files.size()); i++) sb.append(files.get(i)).append('\n');
        if (files.size() > 200) sb.append("…\n");
        TextView t = text(sb.toString().trim(), 13, TEXT, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView sv = new ScrollView(mA);
        sv.addView(t);
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(m.id)
                .setView(sv)
                .setPositiveButton(Strings.t("ok"), null)
                .setNegativeButton(Strings.t("mods_delete"), (dlg, w) -> confirmDeleteMod(m))
                .create();
        GameActivity.showImmersive(d);
    }

    private void confirmDeleteMod(final ModEntry m) {
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(Strings.t("mods_delete"))
                .setMessage(Strings.t("mods_delete_q", m.id))
                .setPositiveButton(Strings.t("mods_delete"), (dlg, w) -> {
                    deleteTree(m.dir);
                    // Folders left empty above it (load/<title id>/...) go too, up to mods/.
                    File root = modsDir(), p = m.dir.getParentFile();
                    while (p != null && !p.equals(root)) {
                        String[] left = p.list();
                        if (left == null || left.length > 0 || !p.delete()) break;
                        p = p.getParentFile();
                    }
                    toast(Strings.t("mods_deleted", m.id));
                    if (mTab == TAB_MODS) showTab(TAB_MODS);
                })
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null)
            for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---- mod import: a .zip is read first, its files sorted into romfs / exefs, then shown before it is installed.

    /** Where one file of the .zip goes (dest below the mod folder; null: skipped, `why` says why). */
    private static final class ZipItem {
        String name;      // path in the .zip
        String root;      // the .zip folder that stands for the game folder ("" = the top), null if none
        String dest;      // romfs/... or exefs/...
        int kind;         // 0 game file, 1 new file, 2 code patch, 3 file from inside the archives
        String why;       // skipped: the reason key
    }

    private static final class ZipPlan {
        String modName;
        File target;
        final List<ZipItem> items = new ArrayList<>();
        final List<String> roots = new ArrayList<>();  // folders that stand for the game folder (variants)
        boolean pc;
    }

    /** The game folder's own files (lower case, '/'), and the path hashes of the files inside its archives. */
    private static void gameFiles(File dir, String rel, int depth, java.util.Set<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String r = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
            if (k.isDirectory()) {
                if (depth < 4 && !r.equalsIgnoreCase("exefs")) gameFiles(k, r, depth + 1, out);
            } else {
                out.add(r.toLowerCase(Locale.ROOT));
            }
        }
    }

    /** dvdbnd*.bhd5: the hashes of the paths of every file inside the archives (FromSoftware's path hash). */
    private static java.util.Set<Integer> archiveHashes(File gameDir) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        for (int i = 0; i < 4; i++) {
            File f = new File(gameDir, "dvdbnd" + i + ".bhd5");
            if (!f.isFile() || f.length() > (64 << 20)) continue;
            try {
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                if (b.length < 32 || bb.getInt(0) != 0x35444842) continue;  // "BHD5"
                long buckets = bb.getLong(16), at = bb.getLong(24);
                for (long k = 0; k < buckets && at + 16 * k + 16 <= b.length; k++) {
                    int count = bb.getInt((int) (at + 16 * k));
                    long off = bb.getLong((int) (at + 16 * k + 8));
                    for (int j = 0; j < count && off + 16L * j + 4 <= b.length; j++) out.add(bb.getInt((int) (off + 16L * j)));
                }
            } catch (Exception e) {
                android.util.Log.w("DSRNative", "mods: cannot read " + f, e);
            }
        }
        return out;
    }

    private static int pathHash(String rel) {
        String p = "/" + rel.toLowerCase(Locale.ROOT);
        int h = 0;
        for (int i = 0; i < p.length(); i++) h = h * 37 + p.charAt(i);
        return h;
    }

    /** True if an exefs patch name (or @nsobid) names this game build (as runtime/mods.cpp BuildIdMatches). */
    private static boolean buildMatches(String name, String build) {
        String a = name.toLowerCase(Locale.ROOT).replaceAll("0+$", ""), b = build.toLowerCase(Locale.ROOT).replaceAll("0+$", "");
        if (!a.matches("[0-9a-f]+") || a.length() < 16 || b.length() < 16) return false;
        int n = Math.min(a.length(), b.length());
        return a.regionMatches(0, b, 0, n);
    }

    /** The running game's build id (from the cheats list), "" before the game has started. */
    private static String gameBuildId() {
        try {
            String list = str(nativeCheats());
            String[] head = list.split("\n")[0].split("\t", -1);
            return head.length > 1 ? head[1] : "";
        } catch (Throwable e) {
            return "";
        }
    }

    private static String join(String[] segs, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (sb.length() > 0) sb.append('/');
            sb.append(segs[i]);
        }
        return sb.toString();
    }

    /**
     * Sorts the .zip's files: under a romfs/ folder, or matching a game file by its trailing path (the folder before
     * it stands for the game folder), or a code patch anywhere. `forcedRoot`: the folder the player picked as the game
     * folder (null: found from the files).
     */
    private static ZipPlan planZip(List<String> names, Map<String, String> pchtxt, String forcedRoot,
            java.util.Set<String> game, java.util.Set<Integer> hashes, String build) {
        ZipPlan plan = new ZipPlan();
        List<ZipItem> pending = new ArrayList<>();
        java.util.LinkedHashSet<String> roots = new java.util.LinkedHashSet<>();
        for (String name : names) {
            ZipItem it = new ZipItem();
            it.name = name;
            plan.items.add(it);
            String[] segs = name.split("/");
            String base = segs[segs.length - 1], lbase = base.toLowerCase(Locale.ROOT);
            boolean junk = base.startsWith(".") || lbase.equals("thumbs.db") || lbase.equals("desktop.ini");
            for (String s : segs) junk |= s.equalsIgnoreCase("__MACOSX");
            if (junk) {
                it.why = "";
                continue;
            }
            if (lbase.endsWith(".ips") || lbase.endsWith(".pchtxt")) {
                it.kind = 2;
                it.dest = "exefs/" + base;
                boolean ok;
                if (build.isEmpty()) ok = true;  // the game has not started: cannot tell, kept
                else if (lbase.endsWith(".ips")) ok = buildMatches(base.substring(0, base.length() - 4), build);
                else {
                    ok = false;
                    String text = pchtxt.get(name);
                    if (text != null) {
                        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@nsobid-([0-9A-Fa-f]+)").matcher(text);
                        while (m.find()) ok |= buildMatches(m.group(1), build);
                    }
                }
                if (!ok) {
                    it.dest = null;
                    it.why = "mods_skip_build";
                }
                continue;
            }
            int romfs = -1, exefs = -1;
            for (int i = 0; i < segs.length - 1; i++) {
                if (romfs < 0 && segs[i].equalsIgnoreCase("romfs")) romfs = i;
                if (exefs < 0 && (segs[i].equalsIgnoreCase("exefs") || segs[i].equalsIgnoreCase("exefs_patches")))
                    exefs = i;
            }
            if (forcedRoot == null && romfs >= 0) {
                it.root = join(segs, 0, romfs + 1);
                it.dest = "romfs/" + join(segs, romfs + 1, segs.length);
                String rel = join(segs, romfs + 1, segs.length).toLowerCase(Locale.ROOT);
                it.kind = game.contains(rel) ? 0 : hashes.contains(pathHash(rel)) ? 3 : 1;
                roots.add(it.root);
                continue;
            }
            if (forcedRoot == null && exefs >= 0) {
                it.why = "mods_skip_exefs";  // the game's own program files: not replaceable
                continue;
            }
            if (forcedRoot != null) {
                if (forcedRoot.isEmpty() || name.startsWith(forcedRoot + "/")) {
                    String rel = forcedRoot.isEmpty() ? name : name.substring(forcedRoot.length() + 1);
                    it.root = forcedRoot;
                    it.dest = "romfs/" + rel;
                    String l = rel.toLowerCase(Locale.ROOT);
                    it.kind = game.contains(l) ? 0 : hashes.contains(pathHash(l)) ? 3 : 1;
                } else {
                    it.why = "mods_skip_other";
                }
                continue;
            }
            // A game file by its trailing path: what comes before it stands for the game folder.
            for (int k = 0; k < segs.length && it.dest == null; k++) {
                String rest = join(segs, k, segs.length).toLowerCase(Locale.ROOT);
                if (game.contains(rest) || hashes.contains(pathHash(rest))) {
                    it.root = join(segs, 0, k);
                    it.dest = "romfs/" + join(segs, k, segs.length);
                    it.kind = game.contains(rest) ? 0 : 3;
                    roots.add(it.root);
                }
            }
            if (it.dest == null) pending.add(it);
        }
        // Files next to the matched ones (same folder that stands for the game folder): added files.
        for (ZipItem it : pending) {
            String best = null;
            for (String r : roots)
                if ((r.isEmpty() || it.name.startsWith(r + "/")) && (best == null || r.length() > best.length())) best = r;
            if (best != null && !it.name.toLowerCase(Locale.ROOT).matches("(?s).*(readme|license|changelog)[^/]*")) {
                it.root = best;
                it.dest = "romfs/" + (best.isEmpty() ? it.name : it.name.substring(best.length() + 1));
                it.kind = 1;
            } else {
                it.why = "mods_skip_other";
                for (String s : it.name.toLowerCase(Locale.ROOT).split("/"))
                    if (s.equals("data") || s.endsWith(".fsb") || s.endsWith(".fev") || s.endsWith(".exe")) plan.pc = true;
            }
        }
        if (forcedRoot != null) roots.add(forcedRoot);
        // Only the most specific folder counts for each file (a variant inside another one's folder).
        for (ZipItem it : plan.items) {
            if (it.root == null) continue;
            for (String r : roots)
                if (r.length() > it.root.length() && it.name.startsWith(r + "/")) {
                    it.root = r;
                    break;
                }
        }
        plan.roots.addAll(roots);
        return plan;
    }

    /** Unpacks a picked .zip into mods/<its name>/: read, sorted, shown, then installed (background thread). */
    private void importMod(final Uri uri) {
        String name = "mod";
        try (Cursor c = mA.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null,
                null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
        } catch (Exception ignored) {
        }
        final String fileName = name;
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) name = name.substring(0, name.length() - 4);
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (name.isEmpty() || name.startsWith(".")) name = "mod";
        final String modName = name;
        toast(Strings.t("mods_importing", fileName));
        new Thread(() -> {
            final List<String> names = new ArrayList<>();
            final Map<String, String> pchtxt = new HashMap<>();
            String error = null;
            try (InputStream raw = mA.getContentResolver().openInputStream(uri)) {
                if (raw == null) throw new IOException("cannot open the file");
                java.io.BufferedInputStream in = new java.io.BufferedInputStream(raw, 1 << 16);
                in.mark(8);
                byte[] magic = new byte[6];
                int got = in.read(magic);
                in.reset();
                if (got >= 4 && magic[0] == '7' && magic[1] == 'z' && (magic[2] & 0xFF) == 0xBC) error = Strings.t("mods_7z");
                else if (got >= 4 && magic[0] == 'R' && magic[1] == 'a' && magic[2] == 'r' && magic[3] == '!')
                    error = Strings.t("mods_rar");
                else if (got < 4 || magic[0] != 'P' || magic[1] != 'K') error = Strings.t("mods_not_zip");
                else
                    try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(in)) {
                        java.util.zip.ZipEntry e;
                        while ((e = z.getNextEntry()) != null) {
                            if (e.isDirectory()) continue;
                            String n = e.getName().replace('\\', '/');
                            while (n.startsWith("/")) n = n.substring(1);
                            if (n.isEmpty() || n.contains("../")) continue;
                            names.add(n);
                            if (n.toLowerCase(Locale.ROOT).endsWith(".pchtxt")) {
                                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                                byte[] b = new byte[8192];
                                int r;
                                while ((r = z.read(b)) > 0 && buf.size() < (1 << 20)) buf.write(b, 0, r);
                                pchtxt.put(n, new String(buf.toByteArray(), UTF8));
                            }
                        }
                    }
            } catch (Exception ex) {
                error = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            }
            if (error == null && names.isEmpty()) error = Strings.t("mods_not_zip");
            final java.util.Set<String> game = new java.util.HashSet<>();
            gameFiles(new File(sGameDir), "", 0, game);
            final java.util.Set<Integer> hashes = archiveHashes(new File(sGameDir));
            final String build = gameBuildId();
            final String err = error;
            mA.runOnUiThread(() -> {
                if (err != null) {
                    popup(Strings.t("tab_mods"), Strings.t("mods_import_failed", err));
                    return;
                }
                ZipPlan plan = planZip(names, pchtxt, null, game, hashes, build);
                plan.modName = modName;
                chooseVariant(uri, plan, names, pchtxt, game, hashes, build);
            });
        }, "mod-import").start();
    }

    private static int count(ZipPlan p, String root, int kind) {
        int n = 0;
        for (ZipItem it : p.items)
            if (it.dest != null && it.kind == kind && (kind == 2 || root == null || root.equals(it.root))) n++;
        return n;
    }

    /** Several folders stand for the game folder (variants of one mod): the player picks one. */
    private void chooseVariant(final Uri uri, final ZipPlan plan, final List<String> names,
            final Map<String, String> pchtxt, final java.util.Set<String> game, final java.util.Set<Integer> hashes,
            final String build) {
        if (plan.roots.size() <= 1) {
            preview(uri, plan, plan.roots.isEmpty() ? null : plan.roots.get(0), names, pchtxt, game, hashes, build);
            return;
        }
        final String[] labels = new String[plan.roots.size()];
        for (int i = 0; i < labels.length; i++) {
            String r = plan.roots.get(i);
            int files = count(plan, r, 0) + count(plan, r, 1) + count(plan, r, 3);
            labels[i] = (r.isEmpty() ? Strings.t("mods_top_level") : r) + "  (" + Strings.t("mods_files", files) + ")";
        }
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(Strings.t("mods_pick_variant"))
                .setItems(labels, (dlg, which) -> preview(uri, plan, plan.roots.get(which), names, pchtxt, game, hashes,
                        build))
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    /** What will be installed, and what is left out; Install, or pick the game folder by hand if nothing matched. */
    private void preview(final Uri uri, final ZipPlan plan, final String root, final List<String> names,
            final Map<String, String> pchtxt, final java.util.Set<String> game, final java.util.Set<Integer> hashes,
            final String build) {
        // The chosen variant only: files of the other folders are left out.
        for (ZipItem it : plan.items)
            if (it.dest != null && it.kind != 2 && root != null && !root.equals(it.root)) {
                it.dest = null;
                it.why = "mods_skip_variant";
            }
        int gameN = count(plan, root, 0), addN = count(plan, root, 1), archN = count(plan, root, 3),
                patchN = count(plan, null, 2);
        StringBuilder sb = new StringBuilder();
        if (gameN + addN + archN + patchN == 0) {
            // Nothing recognised: the player points at the folder that matches the game folder.
            List<String> folders = new ArrayList<>();
            folders.add("");
            for (String n : names) {
                String[] segs = n.split("/");
                for (int k = 1; k < segs.length && k <= 3; k++) {
                    String f = join(segs, 0, k);
                    if (!folders.contains(f) && !f.toLowerCase(Locale.ROOT).contains("__macosx")) folders.add(f);
                }
            }
            if (folders.size() > 40) folders = folders.subList(0, 40);
            final List<String> fl = folders;
            String[] labels = new String[fl.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = fl.get(i).isEmpty() ? Strings.t("mods_top_level") : fl.get(i);
            AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(plan.pc ? Strings.t("mods_pc") : Strings.t("mods_nothing"))
                    .setItems(labels, (dlg, which) -> {
                        ZipPlan forced = planZip(names, pchtxt, fl.get(which), game, hashes, build);
                        forced.modName = plan.modName;
                        preview(uri, forced, fl.get(which), names, pchtxt, game, hashes, build);
                    })
                    .setNegativeButton(Strings.t("cancel"), null)
                    .create();
            GameActivity.showImmersive(d);
            return;
        }
        File root0 = modsDir();
        File dest = new File(root0, plan.modName);
        for (int n = 2; dest.exists(); n++) dest = new File(root0, plan.modName + " (" + n + ")");
        plan.target = dest;
        sb.append(Strings.t("mods_will_install", "mods/" + dest.getName())).append('\n');
        List<String> shown = new ArrayList<>();
        for (ZipItem it : plan.items)
            if (it.dest != null && shown.size() < 6) shown.add(it.dest);
        if (gameN > 0) sb.append("\n• ").append(Strings.t("mods_game_files", gameN));
        if (addN > 0) sb.append("\n• ").append(Strings.t("mods_added_files", addN));
        if (patchN > 0) sb.append("\n• ").append(Strings.t(build.isEmpty() ? "mods_patches" : "mods_patches_ok", patchN));
        for (String s : shown) sb.append("\n    ").append(s);
        if (gameN + addN + archN + patchN > shown.size()) sb.append("\n    …");
        if (archN > 0) sb.append("\n\n⚠ ").append(Strings.t("mods_archive_warn", archN));
        Map<String, Integer> skipped = new java.util.LinkedHashMap<>();
        List<String> skippedNames = new ArrayList<>();
        for (ZipItem it : plan.items)
            if (it.dest == null && it.why != null && !it.why.isEmpty()) {
                Integer c = skipped.get(it.why);
                skipped.put(it.why, c == null ? 1 : c + 1);
                if (skippedNames.size() < 4) skippedNames.add(it.name);
            }
        if (!skipped.isEmpty()) {
            int total = 0;
            for (int c : skipped.values()) total += c;
            sb.append("\n\n").append(Strings.t("mods_skipped", total));
            for (Map.Entry<String, Integer> e : skipped.entrySet())
                sb.append("\n• ").append(Strings.t(e.getKey())).append(": ").append(e.getValue());
            for (String s : skippedNames) sb.append("\n    ").append(s);
        }
        TextView t = text(sb.toString(), 13, TEXT, false);
        t.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView sv = new ScrollView(mA);
        sv.addView(t);
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(plan.modName)
                .setView(sv)
                .setPositiveButton(Strings.t("mods_install"), (dlg, w) -> install(uri, plan))
                .setNegativeButton(Strings.t("cancel"), null)
                .create();
        GameActivity.showImmersive(d);
    }

    /** Second pass over the .zip: the planned files only, to their places in the mod folder. */
    private void install(final Uri uri, final ZipPlan plan) {
        final Map<String, String> dest = new HashMap<>();
        for (ZipItem it : plan.items)
            if (it.dest != null) dest.put(it.name, it.dest);
        final File target = plan.target;
        toast(Strings.t("mods_importing", target.getName()));
        new Thread(() -> {
            String error = null;
            try (InputStream in = mA.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("cannot open the file");
                String canon = target.getCanonicalPath() + File.separator;
                try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(
                        new java.io.BufferedInputStream(in, 1 << 16))) {
                    java.util.zip.ZipEntry e;
                    byte[] buf = new byte[1 << 16];
                    while ((e = z.getNextEntry()) != null) {
                        if (e.isDirectory()) continue;
                        String n = e.getName().replace('\\', '/');
                        while (n.startsWith("/")) n = n.substring(1);
                        String d = dest.get(n);
                        if (d == null) continue;
                        File out = new File(target, d);
                        if (!out.getCanonicalPath().startsWith(canon)) continue;
                        File parent = out.getParentFile();
                        if (parent != null) parent.mkdirs();
                        try (OutputStream o = new FileOutputStream(out)) {
                            int r;
                            while ((r = z.read(buf)) > 0) o.write(buf, 0, r);
                        }
                    }
                }
                if (!isMod(target)) throw new IOException(Strings.t("mods_bad_zip"));
            } catch (Exception ex) {
                error = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                deleteTree(target);
            }
            final String err = error;
            mA.runOnUiThread(() -> {
                if (err != null) popup(Strings.t("tab_mods"), Strings.t("mods_import_failed", err));
                else toast(Strings.t("mods_imported", target.getName()));
                if (sOpen == this && mTab == TAB_MODS) showTab(TAB_MODS);
            });
        }, "mod-install").start();
    }


    private void buildLanguageTab() {
        section(Strings.t("tab_language"));
        note(Strings.t("lang_n"));
        String cur = mValues.containsKey("language") ? mValues.get("language") : "en-US";
        int curIndex = Strings.indexOf(cur);
        for (int i = 0; i < Strings.CODES.length; i++) {
            final String code = Strings.CODES[i];
            final TextView row = chip(Strings.NAMES[i], false);
            row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            row.setSelected(i == curIndex);
            row.setOnClickListener(v -> {
                if (row.isSelected()) return;
                if (!writeSetting("language", code)) {
                    cantSave();
                    return;
                }
                mValues.put("language", code);
                Strings.setLanguage(code);
                relabel();
                showTab(TAB_LANGUAGE);
                mBody.post(() -> {  // keep the controller's focus on the chosen language
                    for (int k = 0; k < mBody.getChildCount(); k++) {
                        View c = mBody.getChildAt(k);
                        if (c.isSelected()) {
                            c.requestFocus();
                            break;
                        }
                    }
                });
                toast(Strings.t("lang_changed"));
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            mBody.addView(row, lp);
        }
    }

    private void chooseGameFolder(Uri uri) {
        String path = treeToPath(uri);
        String root = findGameRoot(path);
        if (root == null) {
            String partial = findPartialGameRoot(path);
            if (partial != null)
                popup(Strings.t("incomplete_t"), Strings.t("incomplete", partial, missingGameFiles(partial)));
            else
                popup(Strings.t("nofiles_t"), Strings.t("nofiles", path == null ? Strings.t("that_folder") : path));
            return;
        }
        if (!writeSetting("game_dir", root)) {
            cantSave();
            return;
        }
        if (mTab == TAB_SETTINGS) showTab(TAB_SETTINGS);
        popup(Strings.t("sec_folder"), Strings.t("folder_set", root, sDefaultGameDir));
    }

    // ---- building blocks ----------------------------------------------------------------------------------------

    private static boolean same(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equalsIgnoreCase(b)) return true;
        try {
            return Math.abs(Float.parseFloat(a) - Float.parseFloat(b)) < 1e-3f;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** A row of choices for one settings.txt key. */
    private void choice(final String key, final String title, String noteText, final String[] values,
            String[] labels, String def) {
        String cur = mValues.containsKey(key) ? mValues.get(key) : def;
        TextView t = text(title, 15, TEXT, true);
        t.setPadding(0, dp(10), 0, 0);
        mBody.addView(t);
        if (noteText != null) {
            TextView n = text(noteText, 12, DIM, false);
            mBody.addView(n);
        }
        HorizontalScrollView hs = new HorizontalScrollView(mA);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(mA);
        row.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(row);
        final List<TextView> chips = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            final String value = values[i];
            final TextView c = chip(labels[i], true);
            c.setSelected(same(value, cur));
            c.setOnClickListener(v -> {
                if (c.isSelected()) return;
                if (!writeSetting(key, value)) {
                    cantSave();
                    return;
                }
                for (TextView o : chips) o.setSelected(o == c);
                mValues.put(key, value);
                applyChoice(key, title, value);
            });
            chips.add(c);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            lp.topMargin = dp(6);
            row.addView(c, lp);
        }
        mBody.addView(hs);
    }

    /** An on / off switch for one settings.txt key. */
    private void toggle(final String key, final String title, String noteText, final String onValue,
            final String offValue, String def) {
        String cur = mValues.containsKey(key) ? mValues.get(key) : def;
        LinearLayout row = new LinearLayout(mA);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setFocusable(true);
        row.setClickable(true);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0xFF3A3A3A, 10, 0));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        row.setBackground(bg);
        LinearLayout texts = new LinearLayout(mA);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 15, TEXT, true));
        if (noteText != null) texts.addView(text(noteText, 12, DIM, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final TextView state = new TextView(mA);
        state.setTextSize(14);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        state.setGravity(Gravity.CENTER);
        state.setMinWidth(dp(64));
        state.setPadding(dp(12), dp(6), dp(12), dp(6));
        state.setDuplicateParentStateEnabled(false);
        final boolean[] on = {same(cur, onValue)};
        final Runnable paint = () -> {
            state.setText(on[0] ? Strings.t("on") : Strings.t("off"));
            state.setTextColor(on[0] ? 0xFF151515 : TEXT);
            state.setBackground(rounded(on[0] ? GOLD : 0xFF444444, 14, 0));
        };
        paint.run();
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(12);
        row.addView(state, slp);
        row.setOnClickListener(v -> {
            String value = on[0] ? offValue : onValue;
            if (!writeSetting(key, value)) {
                cantSave();
                return;
            }
            on[0] = !on[0];
            paint.run();
            mValues.put(key, value);
            applyChoice(key, title, value);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        mBody.addView(row, lp);
    }

    /** Render scale performance mode sets (the player can move it afterwards; turning the mode off restores theirs). */
    private static final String PERF_SCALE = "0.75";

    /** 1: the GPU has no BC support (performance mode then turns texture_mip_skip on too). */
    private static boolean gpuLacksBc() {
        try {
            return nativeGpuHasBc() == 0;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Performance mode on: remembers the render scale and sets 75%, and on GPUs without BC support remembers
     * texture_mip_skip and turns it on; off: puts the remembered values back.
     */
    private void performanceScale(boolean on) {
        // On GPUs without BC support (the weaker ones: Mali), performance mode also turns on texture mip skip and
        // lighter post-processing; turning it off puts back what they were.
        for (String key : new String[] {"texture_mip_skip", "lighter_post_fx"}) {
            if (on && gpuLacksBc()) {
                String was = mValues.containsKey(key) ? mValues.get(key) : "0";
                writeSetting(key + "_before_perf", was);
                mValues.put(key + "_before_perf", was);
                if (writeSetting(key, "1")) mValues.put(key, "1");
            } else if (!on) {
                String before = mValues.get(key + "_before_perf");
                if (before != null && !before.isEmpty()) {  // performance mode had turned it on: restored
                    if (writeSetting(key, before)) mValues.put(key, before);
                    writeSetting(key + "_before_perf", "");
                    mValues.put(key + "_before_perf", "");
                }
            }
        }
        // Performance mode also shrinks the geometry cache to 96 MB (less RAM for 4 GB phones; 64 MB re-copied geometry
        // too often); off puts back what it was.
        if (on) {
            String was = mValues.containsKey("geo_cache_mb") ? mValues.get("geo_cache_mb") : "192";
            writeSetting("geo_cache_mb_before_perf", was);
            mValues.put("geo_cache_mb_before_perf", was);
            if (writeSetting("geo_cache_mb", "96")) mValues.put("geo_cache_mb", "96");
        } else {
            String before = mValues.get("geo_cache_mb_before_perf");
            if (before != null && !before.isEmpty()) {
                if (writeSetting("geo_cache_mb", before)) mValues.put("geo_cache_mb", before);
                writeSetting("geo_cache_mb_before_perf", "");
                mValues.put("geo_cache_mb_before_perf", "");
            }
        }
        String cur = mValues.containsKey("render_scale") ? mValues.get("render_scale") : "1.00";
        String scale;
        if (on) {
            writeSetting("render_scale_before_perf", cur);
            mValues.put("render_scale_before_perf", cur);
            scale = PERF_SCALE;
        } else {
            String before = mValues.get("render_scale_before_perf");
            scale = before == null || before.isEmpty() ? "1.00" : before;
            writeSetting("render_scale_before_perf", "");
            mValues.put("render_scale_before_perf", "");
        }
        if (!writeSetting("render_scale", scale)) {
            cantSave();
            return;
        }
        mValues.put("render_scale", scale);
        showTab(TAB_GRAPHICS);  // the slider shows the new scale
    }

    private void applyChoice(String key, String title, String value) {
        if (key.equals("performance_mode")) performanceScale("1".equals(value));
        if (key.startsWith("cheat_") && "1".equals(value)) backupSaveOnce();
        boolean now = false;
        try {
            now = nativeApply(key, value);
        } catch (Throwable e) {
            android.util.Log.w("DSRNative", "settings menu: nativeApply failed", e);
        }
        if (key.equals("fps_counter")) {
            FpsCounter.apply(mA, FpsCounter.mode(value));
            now = true;
        } else if (key.startsWith("hud2")) {
            SecondScreen.refresh();
            now = true;
        } else if (key.equals("keep_alive")) {
            boolean on = "1".equals(value);
            KeepAliveService.apply(mA, on);
            if (on) KeepAliveService.askNotificationPermission(mA);
            now = true;
        } else if (key.equals("touch_skin")) {
            TouchControls.setSkin(mA, value, sSettingsPath);
            now = true;
        } else if (key.equals("touch_stick_dynamic")) {
            TouchControls.sDynStick = "1".equals(value);
            TouchControls.dynStickChanged();
            now = true;
        } else if (key.equals("touch_haptic") || key.equals("touch_haptic_ms") || key.equals("touch_haptic_mode")) {
            if (key.equals("touch_haptic")) TouchControls.sHaptic = "1".equals(value);
            else if (key.equals("touch_haptic_ms")) TouchControls.setHapticMs(value);
            else TouchControls.setHapticMode(value);
            if (TouchControls.sHaptic) TouchControls.haptic(mA);  // felt right away
            now = true;
        } else if (key.equals("touch_camera_recenter")) {
            TouchControls.sRecenter = !"0".equals(value);
            now = true;
        } else if (key.equals("touch_camera_mode")) {
            TouchControls.sSwipe = "swipe".equals(value);
            now = true;
        } else if (key.startsWith("touch_") && !key.equals("touch_camera_invert") && !key.equals("touch_gpu")) {
            boolean on = !"0".equals(mValues.get("touch_controls"));
            TouchControls.applySettings(mA, on, parse(mValues.get("touch_opacity"), 0.7f),
                    parse(mValues.get("touch_camera_speed"), 1.0f));
            now = true;
        }
        if (key.equals("aspect_ratio")) updateScaleLabel(parse(mValues.get("render_scale"), 1.0f));
        // Settings that apply at the next start say so in their note: a short toast, not a dialog to dismiss each time.
        toast(now ? Strings.t("applied", title) : Strings.t("changes_next"));
    }

    private void cantSave() {
        popup(Strings.t("cant_save_t"), Strings.t("cant_save", sSettingsPath));
    }

    private static float parse(String s, float def) {
        try {
            return s == null ? def : Float.parseFloat(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private void section(String title) {
        TextView t = text(title.toUpperCase(Locale.getDefault()), 13, GOLD, true);
        t.setLetterSpacing(0.08f);
        t.setPadding(0, dp(mBody.getChildCount() == 0 ? 2 : 18), 0, dp(2));
        mBody.addView(t);
    }

    // A sub-heading row that folds the settings below it away (tap or A to open / close).
    private static boolean sMaliOpen = false;  // remembered while the app runs

    private TextView subsection(String title) {
        TextView t = text("", 14, GOLD, true);
        t.setPadding(dp(14), dp(12), dp(14), dp(12));
        t.setFocusable(true);
        t.setClickable(true);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0xFF3A3A3A, 10, 0));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        t.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        mBody.addView(t, lp);
        return t;
    }

    // Views [first, end) of mBody are shown or hidden by `header`.
    private void foldable(final TextView header, final String title, int first, int end) {
        final List<View> kids = new ArrayList<>();
        for (int i = first; i < end && i < mBody.getChildCount(); i++) kids.add(mBody.getChildAt(i));
        final Runnable paint = () -> {
            header.setText((sMaliOpen ? "\u25BE  " : "\u25B8  ") + title);
            for (View k : kids) k.setVisibility(sMaliOpen ? View.VISIBLE : View.GONE);
        };
        paint.run();
        header.setOnClickListener(v -> {
            sMaliOpen = !sMaliOpen;
            paint.run();
        });
    }

    private void note(String s) {
        TextView n = text(s, 12, DIM, false);
        n.setPadding(0, dp(4), 0, 0);
        mBody.addView(n);
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(mA);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int fill, float radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1.5f), stroke);
        return g;
    }

    /** Header chips: less padding and spacing, so the tabs, Close and Quit fit in one row. */
    private void narrow(TextView c) {
        c.setPadding(dp(10), dp(8), dp(10), dp(8));
    }

    /** A focusable, clickable choice: gold when chosen, outlined when it has the controller's focus. */
    private TextView chip(String label, boolean compact) {
        TextView c = new TextView(mA);
        c.setText(label);
        c.setTextSize(compact ? 14 : 15);
        c.setPadding(dp(compact ? 14 : 16), dp(compact ? 8 : 12), dp(compact ? 14 : 16), dp(compact ? 8 : 12));
        c.setFocusable(true);
        c.setClickable(true);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {android.R.attr.state_selected, android.R.attr.state_focused}, rounded(GOLD, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_selected}, rounded(GOLD, 10, 0));
        bg.addState(new int[] {android.R.attr.state_focused}, rounded(0xFF3A3A3A, 10, 0xFFFFFFFF));
        bg.addState(new int[] {android.R.attr.state_pressed}, rounded(0xFF3A3A3A, 10, 0));
        bg.addState(new int[] {}, rounded(CARD, 10, 0));
        c.setBackground(bg);
        c.setTextColor(new ColorStateList(new int[][] {{android.R.attr.state_selected}, {}},
                new int[] {0xFF151515, TEXT}));
        if (compact) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(8);
            c.setLayoutParams(lp);
        }
        return c;
    }

    // One message at a time: a new one replaces the one on screen (Android queues toasts, so changing several settings
    // in a row showed "Changes at the next start" again and again long after).
    private Toast mToast;

    private void toast(String text) {
        if (mToast != null) mToast.cancel();
        mToast = Toast.makeText(mA, text, Toast.LENGTH_SHORT);
        mToast.show();
    }

    private void popup(String title, String message) {
        AlertDialog d = new AlertDialog.Builder(mA, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(Strings.t("ok"), null)
                .create();
        GameActivity.showImmersive(d);
    }
}
