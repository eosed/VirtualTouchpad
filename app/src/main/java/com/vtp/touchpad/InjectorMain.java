package com.vtp.touchpad;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * root 后端的入口：由 su 起一个常驻 app_process，用 su 进程的 stdin/stdout 管道收事件。
 *
 * 启动方式（app 侧自动执行）：
 *   su -c "CLASSPATH=<apk> app_process /system/bin com.vtp.touchpad.InjectorMain"
 *
 * 为什么用管道而不是本地 socket：app 去连 root 进程开的 socket 会被 SELinux 拦下；
 * 管道是 su 继承过来的文件描述符，不经过任何权限检查。
 *
 * 协议（每行一条）：D x y 按下 / M x y 移动 / U x y 抬起。
 * 起来先往 stdout 打一行 OK，app 收到才认为后端可用。
 */
public final class InjectorMain {

    public static void main(String[] args) {
        System.out.println("OK");
        System.out.flush();
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            try {
                String line = r.readLine();
                if (line == null) return; // app 那边断了：本进程跟着退出
                if (line.length() < 2) continue;
                char op = line.charAt(0);
                String[] p = line.substring(1).trim().split(" ");
                int action = op == 'D' ? 0 : op == 'U' ? 1 : 2;
                InjectorCore.touch(action, Float.parseFloat(p[0]), Float.parseFloat(p[1]));
            } catch (Exception e) {
                // 单条命令坏了不能把整条管道带崩：记一行继续读
                System.out.println("ERR " + e);
                System.out.flush();
            }
        }
    }
}
