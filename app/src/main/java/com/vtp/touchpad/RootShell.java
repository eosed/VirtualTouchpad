package com.vtp.touchpad;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * 用 root 执行 input 命令，注入真实触摸事件。
 *
 * 无障碍的 dispatchGesture 注入的是「虚拟手势」：系统一检测到真实手指在动就把它取消（实测 53~390ms 收到
 * ACTION_CANCEL），所以「按住后拖动」根本做不出来。root 执行的 input 命令由 uid 0 直接进 InputDispatcher，
 * 和硬件触摸同一条通道，系统按真手势处理 —— 底边上滑停顿能进最近任务，松手回放的拖拽也能真的拖起来。
 *
 * 每条命令都要 fork 一次 su + input（200~400ms），所以只用在「手指已经抬起之后」的一次性手势上。
 */
final class RootShell {

    /** 检测结果缓存：null 未检测，TRUE 有 root，FALSE 没有。避免反复弹授权框。 */
    private static volatile Boolean ready;

    /** su 的两种方言：Magisk/KernelSU 用 `su -c <cmd>`，AOSP 自带的 su 只认 `su 0 <cmd...>`。 */
    private static volatile boolean aospSu;

    private RootShell() {}

    static String[] argv(String cmd) {
        return aospSu ? new String[]{"su", "0", "sh", "-c", cmd} : new String[]{"su", "-c", cmd};
    }

    /**
     * 后台线程调用：跑一次 su -c id 确认 root 可用。
     * Magisk 首次会弹授权框，用户点「允许」之前进程一直阻塞，所以给 20 秒——太短会把「正在等用户点允许」误判成没有 root。
     */
    static boolean check() {
        Boolean cached = ready;
        if (cached != null) return cached;
        String out = run(argv("id"));
        if (out != null && out.indexOf("uid=0") >= 0) {
            ready = true;
            return true;
        }
        // 只有明确报「不认 -c」才换 AOSP 形式重试，否则等于让用户连着点两次授权框
        if (out != null && out.indexOf("invalid uid/gid") >= 0) {
            aospSu = true;
            out = run(argv("id"));
            if (out != null && out.indexOf("uid=0") >= 0) {
                ready = true;
                return true;
            }
            aospSu = false;
        }
        ready = false;
        return false;
    }

    /** 跑一次 su，返回合并后的输出；起不来或超时返回 null。 */
    private static String run(String[] cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroy();
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (Exception ignored) {
            // 没有 su、被 SELinux 挡住、进程起不来，都按「不可用」处理
            return null;
        }
    }

    /** 设置页重新勾选时清缓存，下次 check() 重新检测。 */
    static void clearCache() { ready = null; }

    static boolean ready() { return Boolean.TRUE.equals(ready); }

    /**
     * 执行一条 input 命令。没检测到 root 就返回 false，调用方退回无障碍注入。
     * 子线程执行：su 与 input 都是新进程，主线程等不起。
     */
    static boolean exec(Context c, String cmd) {
        if (!ready()) return false;
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                Logs.w(app, "root", "run " + cmd);
                Process p = new ProcessBuilder(argv(cmd)).redirectErrorStream(true).start();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (!line.trim().isEmpty()) Logs.w(app, "root", line.trim());
                    }
                }
                p.waitFor();
            } catch (Exception e) {
                Logs.w(app, "root", "exec failed: " + e);
            }
        }, "root-inject").start();
        return true;
    }
}
