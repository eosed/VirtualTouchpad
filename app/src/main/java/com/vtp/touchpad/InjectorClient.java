package com.vtp.touchpad;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.RemoteException;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

import rikka.shizuku.Shizuku;

/**
 * 直连注入客户端：把触摸事件送进「常驻注入进程」。
 *
 * 两条后端，按设置里选的那条起：
 * - root：su 起一个 app_process 助手，用 su 进程的 stdin/stdout 管道传事件；
 * - Shizuku：bind 一个 user service（InjectorService，shell 身份），binder 传事件。
 *
 * 为什么不再一条条发 input 命令：每条 input 都要 fork 一次 app_process（实测 41ms），
 * 拖动只能到 24Hz，手感发涩；常驻进程注入一次不到 1ms，能跟满手指采样率。
 *
 * 事件先丢进单线程队列，再由它按顺序发出：onMove 跑在主线程上，
 * 直接写管道 / 调 binder 会把 UI 线程拖住，一卡就是好几帧的延迟。
 * MOVE 只保留最新一个——拖动时中间那些采样本来就会被系统合并掉。
 */
final class InjectorClient {

    private static final Object LOCK = new Object();
    private static final Object QUEUE = new Object();

    private static Context ctx;
    private static Process proc;
    private static OutputStream out;
    private static IInjector binder;
    private static String backend = "";
    private static boolean starting;
    private static Shizuku.UserServiceArgs serviceArgs;

    /** 待发的按下/抬起事件（按下、抬起不能合并，必须逐个发）。 */
    private static final ArrayDeque<int[]> EVENTS = new ArrayDeque<>();
    /** 最新的一个 MOVE；hasMove 为假表示没有待发的移动。 */
    private static float moveX, moveY;
    private static boolean hasMove;
    private static Thread worker;

    private InjectorClient() {}

    static boolean ready() {
        synchronized (LOCK) { return out != null || binder != null; }
    }

    /** 当前后端：root / shizuku / 空（未就绪）。 */
    static String backend() {
        synchronized (LOCK) { return backend; }
    }

    /** 按设置里的注入方式起注入进程，幂等；失败就静默保持未就绪，调用方退回无障碍注入。 */
    static void ensure(final Context c) {
        final int mode = PadPrefs.injectMode(c);
        synchronized (LOCK) {
            if (mode == PadPrefs.INJECT_A11Y) return;
            if (out != null || binder != null || starting) return;
            starting = true;
            ctx = c.getApplicationContext();
        }
        new Thread(() -> {
            try {
                if (mode == PadPrefs.INJECT_ROOT) {
                    if (!startRoot()) Logs.w(ctx, "inject", "root 不可用，退回无障碍注入");
                } else {
                    startShizuku();
                }
            } finally {
                synchronized (LOCK) { starting = false; }
            }
        }, "injector-start").start();
    }

    /** 换注入方式：先把旧的断掉，再让调用方重新 ensure。 */
    static void reset(Context c) {
        close();
        Shizuku.UserServiceArgs args;
        IInjector b;
        synchronized (LOCK) {
            args = serviceArgs;
            serviceArgs = null;
            b = binder;
            binder = null;
            backend = "";
        }
        if (b != null && args != null) {
            try {
                Shizuku.unbindUserService(args, CONN, true);
            } catch (Throwable ignored) {
                // Shizuku 没跑或已经断开，不用管
            }
        }
    }

    /**
     * root：起常驻助手，之后事件全走它的 stdin。
     * 不走本地 socket —— app 连 root 进程的 socket 会被 SELinux 拦，管道是继承来的描述符，不受影响。
     */
    private static boolean startRoot() {
        try {
            String cmd = "CLASSPATH=" + ctx.getPackageCodePath()
                    + " app_process /system/bin com.vtp.touchpad.InjectorMain";
            Process p = new ProcessBuilder(RootShell.argv(cmd)).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String hello = r.readLine(); // 助手起来先回一行 OK；su 被拒、没装 su 都是 null
            if (!"OK".equals(hello)) {
                Logs.w(ctx, "inject", "root helper said: " + hello);
                p.destroy();
                return false;
            }
            synchronized (LOCK) {
                proc = p;
                out = p.getOutputStream();
                backend = "root";
            }
            new Thread(() -> drain(p, r), "injector-drain").start();
            Logs.w(ctx, "inject", "backend=root");
            return true;
        } catch (Exception e) {
            Logs.w(ctx, "inject", "root start failed: " + e);
            return false;
        }
    }

    /** 一直读助手输出，否则管道写满会把助手卡死；内容只当诊断日志。 */
    private static void drain(Process p, BufferedReader r) {
        try {
            String line;
            while ((line = r.readLine()) != null) Logs.w(ctx, "inject", line);
        } catch (Exception ignored) {
        } finally {
            synchronized (LOCK) {
                if (proc == p) {
                    proc = null;
                    out = null;
                    if ("root".equals(backend)) backend = "";
                }
            }
        }
    }

    /** Shizuku：bind user service，进程由 Shizuku 以 shell 身份拉起。 */
    private static void startShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                Logs.w(ctx, "inject", "shizuku not running");
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Logs.w(ctx, "inject", "shizuku permission not granted");
                Shizuku.requestPermission(0);
                return;
            }
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx, InjectorService.class))
                    .daemon(false).processNameSuffix("inject").debuggable(false).version(1);
            synchronized (LOCK) { serviceArgs = args; }
            Shizuku.bindUserService(args, CONN);
        } catch (Throwable e) {
            Logs.w(ctx, "inject", "shizuku start failed: " + e);
        }
    }

    private static final ServiceConnection CONN = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            synchronized (LOCK) {
                binder = IInjector.Stub.asInterface(service);
                backend = "shizuku";
            }
            Logs.w(ctx, "inject", "backend=shizuku");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
                if ("shizuku".equals(backend)) backend = "";
            }
        }
    };

    /** 排一个触摸事件进队列；主线程只做入队，真正发事件在注入线程上。 */
    static void touch(int action, float x, float y) {
        synchronized (QUEUE) {
            if (action == MotionEvent.ACTION_MOVE) {
                moveX = x;
                moveY = y;
                hasMove = true;
            } else {
                // 按下/抬起之前攒着的 MOVE 作废，否则会排到抬起之后
                hasMove = false;
                EVENTS.add(new int[]{action, Math.round(x), Math.round(y)});
            }
            if (worker == null) {
                worker = new Thread(InjectorClient::loop, "inject-worker");
                worker.setDaemon(true);
                worker.start();
            }
            QUEUE.notifyAll();
        }
    }

    private static void loop() {
        while (true) {
            int action = MotionEvent.ACTION_MOVE, x = 0, y = 0;
            boolean have = false;
            synchronized (QUEUE) {
                if (!EVENTS.isEmpty()) {
                    int[] e = EVENTS.poll();
                    action = e[0];
                    x = e[1];
                    y = e[2];
                    have = true;
                } else if (hasMove) {
                    x = Math.round(moveX);
                    y = Math.round(moveY);
                    hasMove = false;
                    have = true;
                } else {
                    try {
                        QUEUE.wait();
                    } catch (InterruptedException ignored) {
                        // 继续等下一个事件
                    }
                }
            }
            if (have) send(action, x, y);
        }
    }

    private static void send(int action, int x, int y) {
        OutputStream o;
        IInjector b;
        synchronized (LOCK) {
            o = out;
            b = binder;
        }
        char op = action == MotionEvent.ACTION_DOWN ? 'D' : action == MotionEvent.ACTION_UP ? 'U' : 'M';
        if (o != null) {
            try {
                o.write((op + " " + x + " " + y + "\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
            } catch (Exception e) {
                close();
            }
        } else if (b != null) {
            try {
                b.touch(action, x, y);
            } catch (RemoteException e) {
                close();
            }
        }
    }

    /** 断开：root 助手跟着进程一起走，Shizuku 服务由它自己回收。 */
    static void close() {
        Process p;
        synchronized (LOCK) {
            p = proc;
            proc = null;
            out = null;
            backend = "";
        }
        if (p != null) p.destroy();
    }
}
