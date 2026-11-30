package com.vtp.touchpad;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * 真正把事件塞进 InputDispatcher 的地方：root 助手与 Shizuku 用户服务共用这一份。
 *
 * 调用方必须是 root 或 shell 身份（两者都持有 INJECT_EVENTS），普通 app 身份调用会被系统丢掉。
 * InputManager 是隐藏 API，只能反射；不同版本入口类名不一样（14 之后多了一层 InputManagerGlobal），
 * 所以按顺序试，哪个能拿到实例用哪个。
 */
final class InjectorCore {

    private static Object manager;
    private static Method inject;
    private static long downTime;

    private InjectorCore() {}

    private static synchronized void init() {
        if (manager != null) return;
        String[][] cands = {
                {"android.hardware.input.InputManager", "getInstance"},
                {"android.hardware.input.InputManagerGlobal", "getInstance"},
        };
        for (String[] cand : cands) {
            try {
                Class<?> c = Class.forName(cand[0]);
                Object m = c.getMethod(cand[1]).invoke(null);
                if (m == null) continue;
                manager = m;
                inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
                System.out.println("INFO using " + cand[0]);
                System.out.flush();
                return;
            } catch (Throwable ignored) {
                // 这个版本没这个类/方法，试下一个
            }
        }
        report("no InputManager");
    }

    static synchronized void touch(int action, float x, float y) {
        init();
        if (inject == null) return;
        try {
            long now = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN) downTime = now;
            MotionEvent e = MotionEvent.obtain(downTime, now, action, x, y, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC：投进队列就返回，不等派发完成。
            // 顺序由调用方（InjectorClient 的单线程队列）保证，不需要在这等。
            Object ok = inject.invoke(manager, e, 0);
            e.recycle();
            if (!Boolean.TRUE.equals(ok)) report("inject returned " + ok);
        } catch (Throwable t) {
            report("touch failed: " + rootCause(t));
        }
    }

    /** 系统按键（最近任务这类全局动作）。按键不频繁，起一次进程够用，不值得再养一条常驻通道。 */
    static void key(int code) {
        try {
            new ProcessBuilder("input", "keyevent", String.valueOf(code)).start();
        } catch (Exception e) {
            report("key failed: " + e);
        }
    }

    /** 诊断输出走 stdout：root 助手的 stdout 被 app 收进日志。 */
    private static void report(String msg) {
        System.out.println("ERR " + msg);
        System.out.flush();
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t;
    }
}
