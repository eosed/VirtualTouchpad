package com.vtp.touchpad;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;

import java.util.List;

/**
 * 复刻华为 Mate X8「虚拟触控板」：
 * 展开的大屏内，拇指在右下角虚拟触控区滑动 → 移动屏幕光标；轻点 → 在光标处点击；长按 → 长按。
 * 纯软件实现，不依赖机型，靠无障碍服务绘制 overlay 并 dispatchGesture 注入点击。
 * 系统层面有遮挡时（锁屏、输入法、通知栏/控制中心、通话）自动把触控板与光标藏起来。
 */
public class PadAccessibilityService extends AccessibilityService {

    static volatile PadAccessibilityService instance;

    private static final long CURSOR_IDLE_HIDE_MS = 4000;
    /** 事件触发后等系统窗口状态稳定再判定。 */
    private static final long OBSTRUCTION_DELAY_MS = 120;
    /** 遮挡轮询间隔。 */
    private static final long POLL_MS = 700;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private WindowManager.LayoutParams cursorLp;
    /** 这一帧的光标位置是否已经排进渲染帧：一帧只发一次 WindowManager 事务。 */
    private WindowManager.LayoutParams padLp;
    private FrameLayout cursorRoot;
    private CursorView cursorDot;
    private PadView pad;
    private boolean attached;
    /** 上次已知屏幕尺寸，用来忽略纯刷新率变化触发的 onDisplayChanged。 */
    private int lastW, lastH;
    /** 刚被「碰一下唤醒」的那次触摸，抬手时不要注入点击。 */
    private boolean suppressNextTap;
    /** 被系统界面（锁屏/输入法/通知栏）遮挡，处于临时隐藏状态。 */
    private boolean systemObstructed;
    /** 系统「另存为」对话框期间临时收起触控板（它压着「保存」按钮）。 */
    private boolean padSuspended;
    /** 系统是否弹出了通知栏 / 控制中心。 */
    private boolean shadeOpen;
    /** 屏幕已熄灭（含锁屏），此时不显示。 */
    private boolean screenOff;
    /** 当前前台应用包名，用于「不显示摇杆的应用」名单比对。 */
    private String foregroundPkg = "";

    private float cursorX, cursorY;
    private int cursorSizePx;
    /** onMove 太频繁，日志每 25 次记一条。 */
    private int moveCount;

    private final Runnable hideCursor = () -> {
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
    };

    private final Runnable recheckObstruction = this::updateObstruction;

    /**
     * 全屏视频、游戏进入/退出沉浸模式时系统往往不发无障碍事件，只能靠轻量轮询补判。
     * 每次只读一次窗口列表，代价可以忽略。
     */
    private final Runnable pollObstruction = new Runnable() {
        @Override public void run() {
            updateObstruction();
            schedulePoll();
        }
    };

    /**
     * 轮询只为补上「进入/退出沉浸全屏」——其余判据都有无障碍事件或广播驱动。
     * 因此关掉「全屏自动隐藏」或熄屏期间完全不排期，避免每 700ms 白醒主线程一次；
     * 亮屏广播与设置变更会重新排期。
     */
    private void schedulePoll() {
        handler.removeCallbacks(pollObstruction);
        if (!attached || screenOff || !PadPrefs.hideInFullscreen(this)) return;
        handler.postDelayed(pollObstruction, POLL_MS);
    }

    private DisplayManager displayManager;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { }
        @Override public void onDisplayRemoved(int displayId) { }
        // 只按尺寸变化重建。可变刷新率机型（LTPO）切换帧率时也会发 onDisplayChanged，
        // 无条件 rebuild 会不断重挂窗口：光标回到屏幕中心且重新隐藏、闲置计时反复归零，收边永远等不到。
        @Override public void onDisplayChanged(int displayId) { rebuildIfResized(); }
    };

    /** 锁屏/亮灭屏时立即重判，不等无障碍事件。 */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                shadeOpen = false;
                screenOff = true;          // 熄屏即隐藏，不依赖各 ROM 的 keyguard 回调
            } else {
                screenOff = false;
            }
            scheduleObstructionCheck();
            schedulePoll();
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        lastW = measureW();
        lastH = measureH();
        Logs.w(this, "svc", "connected " + Build.MODEL + " / Android " + Build.VERSION.RELEASE
                + " / screen=" + lastW + "x" + lastH);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        try {
            displayManager.registerDisplayListener(displayListener, handler);
        } catch (Exception ignored) { }
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try { registerReceiver(screenReceiver, f); } catch (Exception ignored) { }
        refreshRootState();
        attach();
    }

    /** 尺寸/形态变化后按当前状态重新挂载（内部会重新判定是否应显示）。 */
    private void rebuild() {
        Logs.w(this, "svc", "rebuild w=" + screenW() + " h=" + screenH());
        detach();
        attach();
    }

    /**
     * 只有屏幕尺寸真的变了才重建。刷新率、色彩模式等变化也会回调 onDisplayChanged，
     * 那类回调不该动窗口。
     */
    private void rebuildIfResized() {
        int w = measureW(), h = measureH();
        if (w == lastW && h == lastH) return;
        lastW = w;
        lastH = h;
        rebuild();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence cn = event.getClassName();
        String cls = cn == null ? "" : cn.toString();
        CharSequence pkg = event.getPackageName();
        // 通知栏 / 控制中心展开或收起
        if ("com.android.systemui".equals(pkg == null ? "" : pkg.toString())
                && (cls.contains("Shade") || cls.contains("ControlCenter") || cls.contains("QuickSettings"))) {
            shadeOpen = event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            scheduleObstructionCheck();
            return;
        }
        // 其它窗口变化（比如输入法弹出/收起、回到桌面）都重判一次；
        // 通知栏收起后通常由前台应用拿到焦点，借此把 shadeOpen 清零。
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            scheduleObstructionCheck();
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            String p = pkg == null ? "" : pkg.toString();
            if (shadeOpen && !"com.android.systemui".equals(p)) shadeOpen = false;
            // 自己的设置页不算「别的应用」，否则一打开本应用摇杆就被名单规则藏掉
            if (!p.isEmpty() && !p.equals(getPackageName())) foregroundPkg = p;
            scheduleObstructionCheck();
        }
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        detach();
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        }
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        detach();
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 折叠 / 展开时屏幕尺寸变化，重建并重新钳制位置（折叠态未挂载，展开后需补挂）
        rebuildIfResized();
    }

    // ---------------------------------------------------------------- windows

    /**
     * 屏幕尺寸走缓存：getCurrentWindowMetrics 是跨进程调用，而 onMove 每个触摸事件都要问
     * 两次，遮挡判定每轮还要问几次。尺寸变化只可能来自配置变化/显示回调，那里会刷新缓存。
     */
    private int screenW() { return lastW; }

    private int screenH() { return lastH; }

    private int measureW() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics m = wm.getCurrentWindowMetrics();
            return m.getBounds().width();
        }
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.widthPixels;
    }

    private int measureH() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics m = wm.getCurrentWindowMetrics();
            return m.getBounds().height();
        }
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.heightPixels;
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /** 是否处于展开（大屏）状态：短边 >= 600dp。折叠屏合起时通常 360dp 左右。 */
    private boolean isUnfolded() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int shortSide = Math.min(screenW(), screenH());
        return shortSide / dm.density >= 600f;
    }

    private void attach() {
        // 重复调用会再挂一整套窗口：旧的既不回收，窗口也越叠越多（实测会把触控板叠回屏幕上）
        if (attached) return;
        if (!PadPrefs.enabled(this)) return;
        if (PadPrefs.unfoldedOnly(this) && !isUnfolded()) return;
        if (lastW <= 0 || lastH <= 0) {
            lastW = measureW();
            lastH = measureH();
        }
        systemObstructed = false;
        addCursorWindow();
        addPadWindow();
        attached = true;
        scheduleObstructionCheck();
        schedulePoll();
    }

    private void detach() {
        handler.removeCallbacksAndMessages(null);
        handler.removeCallbacks(pollObstruction);
        releaseInject();
        if (navInject) InjectorClient.touch(MotionEvent.ACTION_UP, navInjectX, navInjectY());
        // 拆窗口时手里可能还按着一根注入的手指：不补 UP，系统会一直认为屏幕被按住
        if (injecting) {
            InjectorClient.touch(MotionEvent.ACTION_UP, cursorX, cursorY);
            injecting = false;
        }
        navMode = false;
        navInject = false;
        setPadTouchable(true);
        if (cursorRoot != null) {
            try { wm.removeView(cursorRoot); } catch (Exception ignored) { }
            cursorRoot = null;
            cursorDot = null;
        }
        if (pad != null) {
            try { wm.removeView(pad); } catch (Exception ignored) { }
            pad = null;
        }
        attached = false;
        systemObstructed = false;
        padDragging = false;
    }

    private void addCursorWindow() {
        cursorRoot = new FrameLayout(this);
        cursorRoot.setClipChildren(false);
        cursorDot = new CursorView(this);
        Logs.w(this, "svc", "addCursor screen=" + screenW() + "x" + screenH());
        // 光标大小单独可调（设置页「外观」），不再跟触控板尺寸挂钩
        int size = Math.max((int) dp(8), (int) dp(PadPrefs.cursorDp(this)));
        cursorSizePx = size;
        cursorRoot.addView(cursorDot, new FrameLayout.LayoutParams(size, size));

        // 窗口就做成光标那么大、用窗口坐标定位：整屏容器会被系统按状态栏 inset 下推，
        // View 的 y=0 就不在屏幕顶上了，而注入手势用的是物理屏幕坐标，两者会错开一截。
        cursorLp = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        cursorLp.gravity = Gravity.TOP | Gravity.START;
        fitToFullScreen(cursorLp);
        wm.addView(cursorRoot, cursorLp);

        cursorX = screenW() / 2f;
        cursorY = screenH() / 2f;
        cursorDot.setVisibility(View.INVISIBLE);
        positionCursor();
    }

    /**
     * 注入期间让自己的浮层不接触摸。否则注入的那根"手指"只要落在触控板上，就会被自己的
     * 窗口当成第二根手指收下 —— 移光标、再注入、再被收下，正反馈把光标甩到屏幕角落。
     * 变成不接触摸后，注入事件直接穿透到下面的应用，这正是按住拖动想要的效果。
     */
    private void setPadTouchable(boolean touchable) {
        if (pad == null || padLp == null) return;
        int flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        int old = padLp.flags;
        padLp.flags = touchable ? (padLp.flags & ~flag) : (padLp.flags | flag);
        if (padLp.flags == old) return;
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
    }

    private void addPadWindow() {
        Logs.w(this, "svc", "addPad collapsed=" + collapsed);
        int sizePx = (int) dp(PadPrefs.sizeDp(this));
        pad = new PadView(this,
                collapsed ? COLLAPSED_ALPHA : PadPrefs.alphaPercent(this),
                PadPrefs.style(this));
        pad.setLockDrag(collapsed);
        pad.setListener(padListener);

        // 收起态直接按小一号建窗，免得先铺满再缩，闪一下
        int winPx = collapsed ? Math.max(1, Math.round(sizePx * COLLAPSED_SCALE)) : sizePx;
        padLp = new WindowManager.LayoutParams(
                winPx, winPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        // 没有它系统会把窗口钳回屏幕内（实测 mAttrs 写 2016，实际 frame 被拉到 1833），
                        // 收起贴边就永远收不进去，只能看到完整的圆。
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        padLp.gravity = Gravity.TOP | Gravity.START;
        fitToFullScreen(padLp);
        padLp.x = defaultPadX(winPx);
        padLp.y = defaultPadY(winPx);
        int sx = PadPrefs.padX(this), sy = PadPrefs.padY(this);
        if (sx != Integer.MIN_VALUE) padLp.x = sx;
        if (sy != Integer.MIN_VALUE) padLp.y = sy;
        if (collapsed) collapsedPos(sizePx);
        clampPad(false);
        wm.addView(pad, padLp);
    }

    /**
     * 收起：整块板滑到最近的一条竖边外面，让屏幕边界把圆裁掉大部分，
     * 屏幕上只剩贴着边的一小截圆弧（露出多少见设置页的「收起后露出比例」）。点它即恢复。
     * ponytail: 只贴左右竖边；要贴上下边再补。
     */
    private void collapsedPos(int fullPx) {
        int w = screenW(), h = screenH();
        int box = padLp.width;
        boolean left = padLp.x + box / 2 < w / 2;
        // 露出量按**屏幕上实际那个圆**的直径算（收起态自己已经缩到 0.707 倍），
        // 圆内切于方形窗口，屏幕里留下的宽度就是窗口越界量的反向值。
        int visible = Math.round(box * (PadPrefs.edgeRevealPercent(this) / 100f));
        padLp.x = left ? visible - box : w - visible;
        padLp.y = Math.max((int) dp(80), Math.min(padLp.y, h - box - (int) dp(80)));
    }

    /** 展开 / 收起紧凑态：重建小窗口并保持锚点，且只有在恢复时才写回用户位置。 */
    private void setCollapsed(boolean v) {
        if (collapsed == v) return;
        if (v && padLp != null) {
            // 收起前的位置要留着，唤醒时回到原处而不是贴着边的手感位置
            padRestoreX = padLp.x;
            padRestoreY = padLp.y;
        }
        collapsed = v;
        if (!attached) return;
        Logs.w(this, "svc", "collapsed=" + v);
        if (pad == null || padLp == null) { addPadWindow(); return; }
        // 只挪窗口，不重建 View：重建会丢掉闲置计时与倾摆状态，
        // 真机上 removeView/addView 偶发失败还会让摇杆整个消失。
        // 基准永远是展开态尺寸，不能读 padLp.width —— 收起时它已经被改成小窗了
        int sizePx = (int) dp(PadPrefs.sizeDp(this));
        if (v) {
            // 收起态整体缩小一半：窗口和 View 一起变小，视觉与手感都是小一号的圆
            int small = Math.max(1, Math.round(sizePx * COLLAPSED_SCALE));
            padLp.width = small;
            padLp.height = small;
            collapsedPos(sizePx);
        } else {
            padLp.width = sizePx;
            padLp.height = sizePx;
            padLp.x = padRestoreX != Integer.MIN_VALUE ? padRestoreX : defaultPadX(sizePx);
            padLp.y = padRestoreY != Integer.MIN_VALUE ? padRestoreY : defaultPadY(sizePx);
        }
        clampPad(false);
        pad.setLockDrag(v);
        pad.setAlphaPercent(v ? COLLAPSED_ALPHA : PadPrefs.alphaPercent(this));
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
    }

    /**
     * 覆盖层窗口默认会被状态栏 inset 下推一截，View 坐标的 0 就落在状态栏下方；
     * 而注入手势用的是物理屏幕坐标，两者差一个状态栏高度，光标和实际点击点就会错开。
     * 关掉 inset 拟合，窗口原点贴回物理屏幕左上角。
     */
    private void fitToFullScreen(WindowManager.LayoutParams lp) {
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
    }

    private int defaultPadX(int sizePx) { return screenW() - sizePx - (int) dp(16); }

    private int defaultPadY(int sizePx) { return screenH() - sizePx - (int) dp(48); }

    /** 触控区必须留在屏幕内，且避开底部手势条；persist=true 时写回设置。收起态允许停在屏幕外。 */
    private void clampPad(boolean persist) {
        if (padLp == null) return;
        int w = screenW(), h = screenH();
        if (!collapsed) padLp.x = Math.max(0, Math.min(padLp.x, w - padLp.width));
        padLp.y = Math.max(0, Math.min(padLp.y, h - padLp.height - (int) dp(8)));
        if (pad != null) {
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        }
        if (persist) PadPrefs.setPadPos(this, padLp.x, padLp.y);
    }

    /**
     * 立刻把光标挪过去。
     * 以前丢给 Choreographer 下一帧再挪：省一次事务，但白等一帧（120Hz 上 8ms）。
     * 窗口位置本来就是异步生效的，直接调反而早一帧出现在屏幕上。
     */
    private void positionCursor() {
        applyCursorPosition();
    }

    private void applyCursorPosition() {
        if (cursorLp == null) return;
        float r = cursorSizePx / 2f;
        int x = Math.round(cursorX - r), y = Math.round(cursorY - r);
        if (cursorLp.x == x && cursorLp.y == y) return;
        cursorLp.x = x;
        cursorLp.y = y;
        if (cursorRoot != null) {
            try { wm.updateViewLayout(cursorRoot, cursorLp); } catch (Exception ignored) { }
        }
    }

    /** 立刻藏光标，不等闲置超时：拖动时用。 */
    private void hideCursorNow() {
        handler.removeCallbacks(hideCursor);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
    }

    private void showCursor() {
        if (cursorDot == null || systemObstructed) return;
        if (cursorDot.getVisibility() != View.VISIBLE) {
            Logs.w(this, "svc", "cursor show at " + (int) cursorX + "," + (int) cursorY);
        }
        cursorDot.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideCursor);
        handler.postDelayed(hideCursor, CURSOR_IDLE_HIDE_MS);
        positionCursor();
    }

    // ---------------------------------------------------------------- 系统遮挡

    private void scheduleObstructionCheck() {
        handler.removeCallbacks(recheckObstruction);
        handler.postDelayed(recheckObstruction, OBSTRUCTION_DELAY_MS);
    }

    /** 锁屏、输入法、通知栏/控制中心出现时把触控板与光标一起藏起来。 */
    private void updateObstruction() {
        if (!attached) return;
        // 窗口列表只取一次。原先四条判据各自去 getWindows 一次，一轮判定就要 3~6 次跨进程调用，
        // 而这段代码每秒要跑一到两遍。
        List<AccessibilityWindowInfo> ws = safeWindows();
        boolean hide = shouldHideForSystemUi(ws);

        if (hide == systemObstructed) return;
        systemObstructed = hide;
        Logs.w(this, "svc", "obstruct=" + hide + " reasons=" + hideReasons());
        if (pad != null) pad.setVisibility(hide ? View.INVISIBLE : View.VISIBLE);
        if (hide) {
            handler.removeCallbacks(hideCursor);
            if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
        }
    }

    private boolean shouldHideForSystemUi(List<AccessibilityWindowInfo> ws) {
        if (padSuspended) return true;
        // 先扫一遍窗口：hideReasons 日志里的 shade/full/ime 取值也靠它，短路返回时不能是上一轮的旧值。
        scanWindows(ws);
        if (screenOff) return true;
        if (keyguardLocked()) return true;
        if (winShade) return true;
        if (winFullscreen()) return true;
        if (PadPrefs.hiddenApps(this).contains(foregroundPkg)) return true;
        return winIme;
    }

    /** 逐条判据的结果，只在遮挡状态变化时记一次，便于按日志定位是哪条误判。 */
    private String hideReasons() {
        return "screenOff=" + screenOff
                + " keyguard=" + keyguardLocked()
                + " shade=" + winShade
                + " full=" + winFullscreen()
                + " ime=" + winIme
                + " fg=" + foregroundPkg
                + " hidden=" + PadPrefs.hiddenApps(this).contains(foregroundPkg)
                + " suspended=" + padSuspended;
    }

    private boolean keyguardLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    /** 遍历窗口时复用同一个 Rect：原先每条判据、每个窗口都 new 一个，一秒要建十几个。 */
    private final Rect winBounds = new Rect();
    /** scanWindows 的三个结论，供 hide 判定与日志共用，不再重复扫窗口。 */
    private boolean winShade, winIme, winSystemBar;

    /**
     * 一次遍历同时得出三条结论：
     *   通知栏 / 控制中心展开 —— 展开时状态栏窗口被下拉层接管，高度从一条状态栏撑到接近整屏；
     *   输入法盖屏 —— 有 TYPE_INPUT_METHOD 窗口且高度不只是一条窄边；
     *   状态栏是否还在 —— 全屏判定的唯一通用信号（各家 ROM 与具体 App 无关）。
     * getWindows 需要 flagRetrieveInteractiveWindows + canRetrieveWindowContent，缺任一项会返回空列表。
     */
    private void scanWindows(List<AccessibilityWindowInfo> ws) {
        int h = screenH();
        boolean shade = false, ime = false, systemBar = false;
        for (AccessibilityWindowInfo w : ws) {
            if (w == null) continue;
            int type = w.getType();
            if (type != AccessibilityWindowInfo.TYPE_SYSTEM
                    && type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            w.getBoundsInScreen(winBounds);
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                if (winBounds.height() > 0) systemBar = true;
                if (winBounds.height() > h * 0.6f) shade = true;
            } else if (winBounds.height() > h * 0.05f) {
                ime = true;
            }
        }
        winShade = shade;
        winIme = ime;
        winSystemBar = systemBar;
    }

    /**
     * 全屏沉浸（全屏视频、游戏）：状态栏窗口被系统收走或压成 0 高时认为进入全屏；
     * 一个 TYPE_SYSTEM 窗口都没有也算全屏（部分 ROM 直接把状态栏移除）。
     */
    private boolean winFullscreen() {
        if (!PadPrefs.hideInFullscreen(this)) return false;
        return !winSystemBar;
    }

    private List<AccessibilityWindowInfo> safeWindows() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            return ws != null ? ws : java.util.Collections.<AccessibilityWindowInfo>emptyList();
        } catch (Exception e) {
            return java.util.Collections.<AccessibilityWindowInfo>emptyList();
        }
    }

    // ---------------------------------------------------------------- input

    private boolean padDragging;
    private int padDragStartX, padDragStartY;

    /** 闲置超时后收起成贴边小点，点一下恢复。 */
    private boolean collapsed;
    private int padRestoreX = Integer.MIN_VALUE, padRestoreY = Integer.MIN_VALUE;
    /** 收起后屏幕里还留多少（按收起态直径的比例），由设置页的「收起后露出比例」决定。 */
    /**
     * 收起态的窗口直径是展开态的多少倍。1/√2 ≈ 0.707 正好让**面积**减半，
     * 这与「缩小 50% 占用面积」对得上；直径直接减半会让面积掉到 1/4，太小不好按。
     */
    private static final float COLLAPSED_SCALE = 0.7071f;
    private static final int COLLAPSED_ALPHA = 35;

    private final PadView.Listener padListener = new PadView.Listener() {
        @Override public void onPadDragStart() {
            // 3 秒长按已确认、振动已发出，这里只需保证起点是当前窗口位置
            padDragging = false;
        }

        @Override public boolean inNavZone() {
            return PadPrefs.navGestures(PadAccessibilityService.this) && cursorY >= navZoneTop();
        }

        @Override public long pressDelayMs() {
            // 按住多久算「要拖内容」。必须大于人手自然滑动前的停顿，否则拇指刚落下去
            // 就开始拖、光标一帧都不动（1.17.0 的 120ms 就是这么翻车的），220ms 是 1.16 的手感
            return InjectorClient.ready() ? 220 : 420;
        }

        @Override public void onTouchDown() {
            // 收起成贴边半圆时，一碰就恢复并立即可用，不用先点一下唤醒再滑。
            // 唤醒这最后一次抬手不该注入点击：否则点到的是光标位置，不是手指位置。
            if (collapsed) {
                suppressNextTap = true;
                setCollapsed(false);
            }
        }

        @Override public void onIdle() {
            Logs.w(PadAccessibilityService.this, "svc", "idle timeout");
            if (!collapsed) setCollapsed(true);
        }

        @Override public void onMove(float dx, float dy) {
            // 被遮挡时不逐条记日志：一段遮挡期间 move 事件成百上千，日志队列会被刷爆。
            if (systemObstructed) return;
            if (moveCount++ % 25 == 0) {
                Logs.w(PadAccessibilityService.this, "svc", "move d=" + (int) dx + "," + (int) dy);
            }
            if (navMode) {
                // 导航带里：按下那一刻手指就已经落在导航条上（见 onPressStart），这里每帧续上去。
                // 光标同时也跟手走，所以光标进了这条带也不会被锁住（1.17.1 的坑）。
                dragRawX += dx;
                dragRawY += dy;
                moveCursorBy(dx, dy);
                if (navInject) navInjectMove();
                return;
            }
            // 注入的手指就落在光标上：光标按速度倍率走，注入的手指跟着它走，
            // 小触控面上拇指挪一点，内容就挪得开（1.16 的手感）。
            moveCursorBy(dx, dy);
            injectMove();
        }

        @Override public void onClick() {
            if (suppressNextTap) {
                suppressNextTap = false;
                Logs.w(PadAccessibilityService.this, "svc", "tap skipped (wake-up)");
                return;
            }
            Logs.w(PadAccessibilityService.this, "svc", "tap at " + (int) cursorX + "," + (int) cursorY
                    + (systemObstructed ? " (obstructed)" : ""));
            if (systemObstructed) return;
            showCursor();
            dispatchTap(cursorX, cursorY, 60);
        }

        @Override public void onPressStart() {
            if (systemObstructed) { Logs.w(PadAccessibilityService.this, "svc", "press blocked by obstruct"); return; }
            showCursor();
            // 光标在屏幕底部这一带按住 = 在导航条上做手势：往上滑回主页，滑上去停住给最近任务。
            // 这里不注入触摸：真机上注入的底边手势各 ROM 判得不一样（HyperOS 直接忽略），
            // 改用无障碍的全局动作，系统自己开，和手势判定无关。
            if (PadPrefs.navGestures(PadAccessibilityService.this) && cursorY >= navZoneTop()) {
                navMode = true;
                navStartPkg = activePkg();
                navStartY = cursorY;
                navCursorX = cursorX;
                navCursorY = cursorY;
                navStartTime = SystemClock.uptimeMillis();
                dragRawX = dragRawY = 0f;
                navInject = false;
                navInjectX = Math.max(dp(8), Math.min(cursorX, screenW() - dp(8)));
                // 按下就在导航条上落一根真手指：系统立刻开始跟手画动画，和手指按在真导航条上一样。
                // 光标同时也跟着手指走（见 onMove），所以光标进了这条带也不会被锁住。
                if (InjectorClient.ready() && PadPrefs.navInjectOk(PadAccessibilityService.this)) {
                    navInject = true;
                    lastInjectMove = 0;
                    setPadTouchable(false);
                    InjectorClient.touch(MotionEvent.ACTION_DOWN, navInjectX, screenH() - 2f);
                    haptic();
                }
                Logs.w(PadAccessibilityService.this, "svc", "nav press"
                        + (navInject ? " (inject)" : " (global)") + " at " + (int) cursorX + "," + (int) cursorY);
                return;
            }
            Logs.w(PadAccessibilityService.this, "svc", "press down at " + (int) cursorX + "," + (int) cursorY);
            // 直连注入：先送真实 DOWN，之后每帧 MOVE、松手 UP。系统看到的就是一根真手指，
            // 按住拖动、长按、拖滚动条都是原生的，不用等松手再回放整段拖拽。
            if (PadPrefs.pressDrag(PadAccessibilityService.this) && InjectorClient.ready()) {
                injecting = true;
                lastInjectMove = 0;
                setPadTouchable(false);
                haptic();
                // 拖动期间把光标藏起来：系统自己会画拖拽影子，两套指示叠在一起反而看不清
                hideCursorNow();
                InjectorClient.touch(MotionEvent.ACTION_DOWN, cursorX, cursorY);
                return;
            }
            startPress();
        }

        @Override public void onPressEnd() {
            Logs.w(PadAccessibilityService.this, "svc", "press up at " + (int) cursorX + "," + (int) cursorY);
            if (navMode) {
                finishNav();
                return;
            }
            if (injecting) {
                releaseInject();
                showCursor();
                return;
            }
            endPress();
        }

        @Override public void onFlick(int axis, int sign, float dist, long durMs) {
            if (systemObstructed) { Logs.w(PadAccessibilityService.this, "svc", "flick blocked by obstruct"); return; }
            Logs.w(PadAccessibilityService.this, "svc", "flick axis=" + axis + " sign=" + sign
                    + " dist=" + (int) dist + " dur=" + durMs + " at " + (int) cursorX + "," + (int) cursorY);
            showCursor();
            dispatchSwipe(axis, sign, dist, durMs);
            haptic();
        }

        @Override public void onPadDrag(float totalDx, float totalDy) {
            if (padLp == null) return;
            if (!padDragging) {
                padDragging = true;
                padDragStartX = padLp.x;
                padDragStartY = padLp.y;
            }
            // 用最初位置 + 累计位移定位，手指与窗口之间不会形成反馈回路，拖动不再抖
            padLp.x = padDragStartX + (int) totalDx;
            padLp.y = padDragStartY + (int) totalDy;
            clampPad(false);
        }

        @Override public void onPadDragEnd() {
            padDragging = false;
            clampPad(true);
        }
    };

    // ---------------------------------------------------------------- gestures

    private void dispatchTap(float x, float y, long durationMs) {
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, durationMs);
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        dispatchGesture(g, null, null);
    }

    /**
     * 甩动翻页：在光标处沿手指方向注入一段直线滑动。
     * 整条轨迹按屏幕边界整体平移（而不是把终点截断），否则贴边时光标那一侧的偏移会让
     * 轨迹变短、翻页被当成拖拽没松开。
     * 距离和时长跟着手指的甩动走（不是写死的固定手势），甩得远就翻得远、甩得快就翻得快；
     * 上下限兜底，保证再轻的一甩也能过各家的翻页阈值。
     */
    private void dispatchSwipe(int axis, int sign, float dist, long durMs) {
        int w = screenW(), h = screenH();
        float shortSide = Math.min(w, h);
        // 相册翻页要的是「一划就过去」：距离给足（手指位移的 1.6 倍，下限 30% 短边），
        // 时长压到手指实际用时的量级，慢悠悠的 260ms 滑动在翻页器里会被当成拖拽没松开
        float len = Math.max(shortSide * 0.3f, Math.min(dist * 1.6f, shortSide * 0.5f));
        long dur = Math.max(90L, Math.min(durMs, 200L));
        float half = len / 2f;
        float cx = cursorX, cy = cursorY;
        if (axis == 0) {
            cx = Math.max(half, Math.min(cx, w - half));
            float x1 = cx - sign * half, x2 = cx + sign * half;
            Path p = new Path();
            p.moveTo(x1, cy);
            p.lineTo(x2, cy);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, dur);
            dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), null, null);
        } else {
            cy = Math.max(half, Math.min(cy, h - half));
            float y1 = cy - sign * half, y2 = cy + sign * half;
            Path p = new Path();
            p.moveTo(cx, y1);
            p.lineTo(cx, y2);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, dur);
            dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), null, null);
        }
    }

    // ---------------------------------------------------------------- press

    /** 续写间隔与单段时长：每 40ms 续一段 200ms，留 160ms 余量，主线程卡一下也不会断。 */
    private static final long PRESS_TICK_MS = 40;
    private static final long PRESS_STROKE_MS = 200;

    private GestureDescription.StrokeDescription pressStroke;
    private boolean pressing;

    /** 松手时判定：往上滑了 = 回主页；滑上去停住（够慢）= 最近任务；没滑 = 一次点击。 */
    private void finishNav() {
        navMode = false;
        // 注入的手指按手指位移 1:1 抬起（不乘速度倍率）；没有注入通道时只能看光标走了多远
        float rise = navInject ? -dragRawY : navStartY - cursorY;
        long dur = SystemClock.uptimeMillis() - navStartTime;
        if (navInject) {
            navInject = false;
            InjectorClient.touch(MotionEvent.ACTION_UP, navInjectX, navInjectY());
            setPadTouchable(true);
            Logs.w(this, "svc", "nav inject up rise=" + (int) rise + " dur=" + dur);
            if (rise < dp(6)) {
                // 没滑动就是一次轻点：导航区里点一下仍然要算点击
                if (dur <= 300) dispatchTap(cursorX, cursorY, 60);
                return;
            }
            // 系统不认注入的导航手势时兜底：过一会儿界面还停在按下时那个应用，才补一次全局动作。
            // 注入成功时前台早就变了（回桌面 / 进概览），这里不会重复触发。
            final boolean wantRecents = dur >= NAV_RECENTS_MS;
            final String pkgAtPress = navStartPkg;
            handler.postDelayed(() -> {
                String now = activePkg();
                // 前台换人了 = 注入的导航手势生效（回桌面、进概览都算）
                if (pkgAtPress != null && !pkgAtPress.isEmpty() && !pkgAtPress.equals(now)) {
                    navInjectFails = 0;
                    return;
                }
                // 本来就在桌面/概览：注入的正是它，再补一次全局动作反而会把它关掉
                if (isLauncher(now)) return;
                // 连续两次注入的底边手势都没把界面带走 = 这台机器不认这种注入（HyperOS 就是）。
                // 记下来，之后按下就不再白等这半秒，直接走全局动作。
                if (!now.isEmpty() && ++navInjectFails >= 2 && PadPrefs.navInjectOk(this)) {
                    PadPrefs.setNavInjectOk(this, false);
                    Logs.w(this, "svc", "nav inject 不生效，之后直接走全局动作");
                }
                performGlobalAction(wantRecents
                        ? AccessibilityService.GLOBAL_ACTION_RECENTS
                        : AccessibilityService.GLOBAL_ACTION_HOME);
                Logs.w(this, "svc", "nav fallback " + (wantRecents ? "recents" : "home")
                        + " from=" + pkgAtPress + " now=" + now);
            }, 480);
            return;
        }
        if (rise < dp(6)) {
            // 导航区里的一次轻点仍然要算点击，否则屏幕最下面那一条会点不动
            if (dur <= 300) dispatchTap(cursorX, cursorY, 60);
            Logs.w(this, "svc", "nav tap rise=" + (int) rise + " dur=" + dur);
            return;
        }
        boolean recents = dur >= NAV_RECENTS_MS;
        boolean ok = performGlobalAction(recents
                ? AccessibilityService.GLOBAL_ACTION_RECENTS
                : AccessibilityService.GLOBAL_ACTION_HOME);
        if (ok) haptic();
        Logs.w(this, "svc", (recents ? "nav recents" : "nav home")
                + " rise=" + (int) rise + " dur=" + dur + " ok=" + ok);
    }

    /** 注入的导航手指该在哪个高度：屏幕底边起手，按手指上滑量 1:1 抬起。 */
    private float navInjectY() {
        // 手指往上走 = dragRawY 变负，抬起的量就是它取反；同样不乘速度倍率
        float rise = Math.max(0f, Math.min(-dragRawY, screenH() * 0.5f));
        return screenH() - 2f - rise;
    }

    /** 导航手势跟手：每帧把手指当前位置续进导航条，系统据此画跟手动画。 */
    private void navInjectMove() {
        long now = SystemClock.uptimeMillis();
        if (now - lastInjectMove < injectIntervalMs()) return;
        lastInjectMove = now;
        InjectorClient.touch(MotionEvent.ACTION_MOVE, navInjectX, navInjectY());
    }

    /** 此刻前台是谁：优先问无障碍当前窗口，拿不到再用事件里缓存的包名。 */
    private String activePkg() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                CharSequence p = root.getPackageName();
                if (p != null && p.length() > 0 && !getPackageName().contentEquals(p)) return p.toString();
            }
        } catch (Exception ignored) { }
        return foregroundPkg;
    }

    /** 前台是不是桌面：注入手势生效了就会回到桌面/概览（两者都由桌面应用画）。 */
    private boolean isLauncher(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null && pkg.equals(ri.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    /** 系统导航手势自带触感反馈；触控板触发时补一条，手感才对得上。 */
    private void haptic() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 29) {
                v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK));
            } else {
                v.vibrate(VibrationEffect.createOneShot(12, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) {
        }
    }

    /** 按住期间把光标位置续给系统：一帧 MOVE 就是真实触摸流的一次采样。 */
    private void injectMove() {
        if (!injecting) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastInjectMove < injectIntervalMs()) return;
        lastInjectMove = now;
        InjectorClient.touch(MotionEvent.ACTION_MOVE, cursorX, cursorY);
    }

    /** 补一条 UP：摇杆被移除、服务被停掉时也得把手指放开，否则系统一直以为有根手指按着。 */
    private void releaseInject() {
        if (!injecting) return;
        injecting = false;
        InjectorClient.touch(MotionEvent.ACTION_UP, cursorX, cursorY);
        setPadTouchable(true);
    }

    // ---------------------------------------------------------------- recents

    /** 相邻两帧 MOVE 的最小间隔，按设置里的注入帧率换算；常驻进程单次不到 1ms，调高只是更密。 */
    private long injectIntervalMs() {
        int hz = Math.max(30, Math.min(240, PadPrefs.injectHz(this)));
        return Math.max(4, 1000L / hz);
    }

    /** 光标跟手走一格：乘速度倍率，夹在屏幕内。 */
    private void moveCursorBy(float dx, float dy) {
        float k = PadPrefs.speed(this);
        cursorX += dx * k;
        cursorY += dy * k;
        int w = screenW(), h = screenH();
        float half = cursorSizePx / 2f;
        cursorX = Math.max(half, Math.min(cursorX, w - half));
        cursorY = Math.max(half, Math.min(cursorY, h - half));
        // 拖拽期间系统自己画影子，光标不抢戏（1.16 的做法）
        if (!injecting) showCursor();
    }

    /**
     * 屏幕底部这一带算系统导航区：高度取系统自己报的底边手势区，不再按屏幕百分比拍脑袋。
     * 按 8% 算在 2160 高的屏上就是 173px，而系统手势区只有 44px —— 手指还没到导航条就激活了。
     */
    private float navZoneTop() {
        float h = navGestureInset();
        if (h <= 0f) h = dp(28);
        return screenH() - Math.max(h, dp(16));
    }

    /** 系统底边手势区（强制手势区）的高度，真机上就是导航条那一截。 */
    private float navGestureInset() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
                return wi.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom;
            }
        } catch (Exception ignored) { }
        try {
            int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            if (id > 0) return getResources().getDimensionPixelSize(id);
        } catch (Exception ignored) { }
        return 0f;
    }

    /** 滑上去之后停留多久算「上滑停顿」：真机上大约就是 0.9 秒往上。 */
    private static final long NAV_RECENTS_MS = 900;

    /** 正在做导航手势：记下起手位置与时间，松手时按「滑了多远、用了多久」决定动作。 */
    private boolean navMode;
    private String navStartPkg;
    private float navStartY;
    private long navStartTime;
    /** 直连注入是否已经按下：抬起时必须补一条 UP，否则系统一直以为有根手指按着。 */
    private boolean injecting;
    /** 导航手势走真实注入：手指已经按在屏幕底边上了。 */
    private boolean navInject;
    /** 连续几次注入的导航手势没生效：攒够两次就认定这台机器不认，改走全局动作。 */
    private int navInjectFails;
    /** 从按下起的真实手指位移（不乘速度倍率），注入的手指按它 1:1 走。 */
    private float dragRawX, dragRawY;
    /** 注入的导航手指的横坐标（固定，不跟光标左右跑）。 */
    private float navInjectX;
    /** 按下时注入通道可用：往上划才算导航手势，往下/横向算挪光标。 */
    private boolean navArmed;
    /** 按下那一刻光标在哪：方向不对时从这里接着挪。 */
    private float navCursorX, navCursorY;
    /** 上一帧 MOVE 的注入时刻，用来限流。 */
    private long lastInjectMove;

    /**
     * 按住不放：先注入一次按下，之后用 continueStroke 一直续着，松手才抬起。
     * 应用看到的是「手指一直按着」，长按菜单在按住期间就出现；按住拖动也是真拖拽。
     */
    private final Runnable pressTick = new Runnable() {
        @Override public void run() {
            if (!pressing || pressStroke == null) return;
            Path p = new Path();
            p.moveTo(cursorX, cursorY);
            pressStroke = pressStroke.continueStroke(p, 0, PRESS_STROKE_MS, true);
            if (!dispatchGesture(new GestureDescription.Builder().addStroke(pressStroke).build(), null, null)) {
                pressing = false;
                pressStroke = null;
                return;
            }
            handler.postDelayed(this, PRESS_TICK_MS);
        }
    };

    private void startPress() {
        if (pressing) return;
        Path p = new Path();
        p.moveTo(cursorX, cursorY);
        pressStroke = new GestureDescription.StrokeDescription(p, 0, PRESS_STROKE_MS, true);
        if (!dispatchGesture(new GestureDescription.Builder().addStroke(pressStroke).build(), null, null)) {
            pressStroke = null;
            return;
        }
        pressing = true;
        handler.postDelayed(pressTick, PRESS_TICK_MS);
    }

    private void endPress() {
        if (!pressing || pressStroke == null) return;
        pressing = false;
        handler.removeCallbacks(pressTick);
        Path p = new Path();
        p.moveTo(cursorX, cursorY);
        GestureDescription.StrokeDescription up = pressStroke.continueStroke(p, 0, 1, false);
        dispatchGesture(new GestureDescription.Builder().addStroke(up).build(), null, null);
        pressStroke = null;
    }

    // ---------------------------------------------------------------- root

    /** 设置页勾了「直连注入」才去碰 su / Shizuku：没勾的用户不该看到授权框。检测要跑进程，放子线程。 */
    private void refreshRootState() {
        if (PadPrefs.injectMode(this) == PadPrefs.INJECT_A11Y) return;
        final Context ctx = this;
        // 选了 Shizuku 就别去碰 su：真机上 check() 会弹一次授权框，用户没选 root 不该看到
        final boolean wantRoot = PadPrefs.injectMode(this) == PadPrefs.INJECT_ROOT;
        new Thread(() -> {
            if (wantRoot) {
                boolean ok = RootShell.check();
                Logs.w(ctx, "svc", "root " + (ok ? "ready" : "unavailable"));
            }
            InjectorClient.ensure(ctx);
        }, "inject-start").start();
    }

    // ---------------------------------------------------------------- api

    /**
     * 设置页拖动「收起后露出比例」时实时预览：立刻把摇杆收到贴边并按当前比例重排，
     * 用户松手前就能看到实际露出多少，不用等闲置超时。
     */
    static void previewEdgeReveal(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || !s.attached || s.padLp == null) return;
        boolean wasCollapsed = s.collapsed;
        s.setCollapsed(true);
        // 已经是收起态时 setCollapsed 会提前返回，这里再重排一次让新比例立刻生效
        if (wasCollapsed && s.padLp != null) {
            s.collapsedPos((int) s.dp(PadPrefs.sizeDp(s)));
            s.clampPad(false);
        }
    }

    /** 关掉自动收边时，把已经收起的小点立刻展开回原位。 */
    static void expandPad(Context c) {
        PadAccessibilityService s = instance;
        if (s != null && s.attached) s.setCollapsed(false);
    }

    /**
     * 导出日志要弹系统「另存为」：触控板固定在屏幕右下角，正好压住对话框的「保存」按钮，
     * 用户点不到（实测）。导出期间先藏起来，回到设置页再恢复。
     */
    static void suspendPad(Context c, boolean on) {
        PadAccessibilityService s = instance;
        if (s == null || s.padSuspended == on) return;
        s.padSuspended = on;
        // 只设 INVISIBLE 不够：窗口还在，落在右下角的点击照样被它吞掉（实测「保存」按钮点不动）
        if (on) s.detach(); else s.attach();
    }

    /** 供控制中心磁贴 / 主界面调用：开关变化后立即生效。 */
    static void applyEnabled(Context c) {
        PadAccessibilityService s = instance;
        if (s == null) return;
        s.detach();
        s.attach();
    }

    private static boolean isServiceOn(Context c) {
        android.content.ContentResolver cr = c.getContentResolver();
        String flat = android.provider.Settings.Secure.getString(
                cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (flat == null) return false;
        String me = c.getPackageName() + "/" + PadAccessibilityService.class.getName();
        return flat.contains(me);
    }

    static boolean serviceEnabled(Context c) {
        return isServiceOn(c) || instance != null;
    }
}
