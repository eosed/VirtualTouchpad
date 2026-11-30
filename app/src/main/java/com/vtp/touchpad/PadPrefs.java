package com.vtp.touchpad;

import android.content.Context;
import android.content.SharedPreferences;

/** 唯一的设置存储：光标速度、触控区尺寸/透明度/位置、是否仅在展开态显示、总开关。 */
public final class PadPrefs {

    private static final String FILE = "pad";

    private PadPrefs() {}

    /** 进程内复用同一个实例：拖动手势与遮挡轮询都会读设置，省掉每次的名字查找。 */
    private static SharedPreferences instance;

    private static SharedPreferences sp(Context c) {
        if (instance == null) {
            instance = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
        }
        return instance;
    }

    /** "不显示摇杆的应用"名单解析结果缓存，避免每轮遮挡判定都拆一次字符串。 */
    private static java.util.Set<String> hiddenCache;


    /** 光标相对手指的倍率，1.0 ~ 4.0。 */
    public static float speed(Context c) {
        return 1.0f + sp(c).getInt("speed", 34) / 100f * 3.0f;
    }

    public static int speedProgress(Context c) { return sp(c).getInt("speed", 34); }

    public static void setSpeedProgress(Context c, int v) {
        sp(c).edit().putInt("speed", v).apply();
    }

    /** 摇杆（触控圈）直径，dp。 */
    public static int sizeDp(Context c) { return sp(c).getInt("size", 140); }

    public static void setSizeDp(Context c, int v) { sp(c).edit().putInt("size", v).apply(); }

    /** 屏幕光标直径，dp（8 ~ 40）。默认 18 ≈ 原来「触控板 140dp 的 15%」。 */
    public static int cursorDp(Context c) { return sp(c).getInt("cursor_dp", 18); }

    public static void setCursorDp(Context c, int v) { sp(c).edit().putInt("cursor_dp", v).apply(); }

    /** 触控区不透明度，20 ~ 90（百分比）。默认 70：再高会挡住底下的内容。 */
    public static int alphaPercent(Context c) { return sp(c).getInt("alpha", 70); }

    public static void setAlphaPercent(Context c, int v) {
        sp(c).edit().putInt("alpha", v).apply();
    }

    /** 收起成贴边小点后，屏幕里还露出多少（百分比，10 ~ 100）。 */
    public static int edgeRevealPercent(Context c) { return sp(c).getInt("edge_reveal", 25); }

    public static void setEdgeRevealPercent(Context c, int v) {
        sp(c).edit().putInt("edge_reveal", v).apply();
    }

    /** 闲置多久自动收边，单位秒（3 ~ 60）。 */
    public static int collapseSeconds(Context c) { return sp(c).getInt("collapse_sec", 10); }

    public static void setCollapseSeconds(Context c, int v) {
        sp(c).edit().putInt("collapse_sec", v).apply();
    }

    /** 是否启用闲置自动收边。关掉之后摇杆一直停在原位，只能手动挪。 */
    public static boolean autoCollapse(Context c) { return sp(c).getBoolean("auto_collapse", true); }

    public static void setAutoCollapse(Context c, boolean v) {
        sp(c).edit().putBoolean("auto_collapse", v).apply();
    }

    /** 仅在展开（宽屏）状态显示。 */
    public static boolean unfoldedOnly(Context c) { return sp(c).getBoolean("unfolded_only", true); }

    public static void setUnfoldedOnly(Context c, boolean v) {
        sp(c).edit().putBoolean("unfolded_only", v).apply();
    }

    /** 触控区右/下边距，px。 */
    public static int padX(Context c) { return sp(c).getInt("pad_x", Integer.MIN_VALUE); }

    public static int padY(Context c) { return sp(c).getInt("pad_y", Integer.MIN_VALUE); }

    public static void setPadPos(Context c, int x, int y) {
        sp(c).edit().putInt("pad_x", x).putInt("pad_y", y).apply();
    }

    /** 外观风格：0 磨砂玻璃（默认），1 拟物内凹，2 摇杆帽。 */
    public static int style(Context c) { return sp(c).getInt("style", 0); }

    public static void setStyle(Context c, int v) { sp(c).edit().putInt("style", v).apply(); }

    /** 是否在最近任务（安卓任务列表）里隐藏本应用。 */
    public static boolean excludeRecents(Context c) { return sp(c).getBoolean("exclude_recents", true); }

    public static void setExcludeRecents(Context c, boolean v) {
        sp(c).edit().putBoolean("exclude_recents", v).apply();
    }

    /** 是否已完成首次引导（只在第一次打开时提示开无障碍）。 */
    public static boolean guided(Context c) { return sp(c).getBoolean("guided", false); }

    public static void setGuided(Context c, boolean v) { sp(c).edit().putBoolean("guided", v).apply(); }

    /** 全屏视频 / 游戏时自动隐藏。 */
    public static boolean hideInFullscreen(Context c) { return sp(c).getBoolean("hide_fullscreen", true); }

    public static void setHideInFullscreen(Context c, boolean v) {
        sp(c).edit().putBoolean("hide_fullscreen", v).apply();
    }

    /** 用户勾选「在这些应用里不显示摇杆」的包名（逗号分隔）。 */
    public static java.util.Set<String> hiddenApps(Context c) {
        if (hiddenCache != null) return hiddenCache;
        String raw = sp(c).getString("hidden_apps", "");
        java.util.Set<String> s = new java.util.LinkedHashSet<>();
        if (raw != null && !raw.isEmpty()) {
            for (String p : raw.split(",")) if (!p.trim().isEmpty()) s.add(p.trim());
        }
        hiddenCache = s;
        return s;
    }

    public static void setHiddenApps(Context c, java.util.Set<String> apps) {
        sp(c).edit().putString("hidden_apps", String.join(",", apps)).apply();
        hiddenCache = null;
    }

    /** 注入方式：无障碍手势 / Shizuku / root。三种都要显式选，免得没授权的用户被弹框。 */
    public static final int INJECT_A11Y = 0;
    public static final int INJECT_SHIZUKU = 1;
    public static final int INJECT_ROOT = 2;

    /** 老版本只有一个「用 root 直连」勾选，升级上来时映射成 root。 */
    public static int injectMode(Context c) {
        int v = sp(c).getInt("inject_mode", -1);
        if (v >= 0) return v;
        return sp(c).getBoolean("root_inject", false) ? INJECT_ROOT : INJECT_A11Y;
    }

    public static void setInjectMode(Context c, int v) {
        sp(c).edit().putInt("inject_mode", v).apply();
    }

    /** 光标进到底部导航区后按住上滑：快滑回主页，停住进最近任务。 */
    public static boolean navGestures(Context c) { return sp(c).getBoolean("nav_gestures", true); }

    public static void setNavGestures(Context c, boolean v) {
        sp(c).edit().putBoolean("nav_gestures", v).apply();
    }

    /** 按住拖动走直连注入（需要 Shizuku 或 root）。关掉就退回无障碍的按住。 */
    public static boolean pressDrag(Context c) { return sp(c).getBoolean("press_drag", true); }

    public static void setPressDrag(Context c, boolean v) {
        sp(c).edit().putBoolean("press_drag", v).apply();
    }

    /** 拖动时每秒最多注入多少帧 MOVE（30 ~ 240）。注入进程单次不到 1ms，调高只是更密。 */
    public static int injectHz(Context c) { return sp(c).getInt("inject_hz", 120); }

    public static void setInjectHz(Context c, int v) {
        sp(c).edit().putInt("inject_hz", v).apply();
    }

    /** 这台机器认不认注入的底边导航手势：不认就直接走全局动作，省掉半秒等待。 */
    public static boolean navInjectOk(Context c) { return sp(c).getBoolean("nav_inject_ok", true); }

    public static void setNavInjectOk(Context c, boolean v) {
        sp(c).edit().putBoolean("nav_inject_ok", v).apply();
    }

    /** 总开关，供控制中心磁贴读写。 */
    public static boolean enabled(Context c) { return sp(c).getBoolean("enabled", true); }

    public static void setEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("enabled", v).apply();
    }
}
