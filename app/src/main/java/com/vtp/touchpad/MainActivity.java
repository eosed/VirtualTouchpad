package com.vtp.touchpad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 设置页。界面全在 {@link SettingsScreen} 里搭，这里只放需要 Activity 才能做的事：
 * 跳系统页面、弹对话框、导出日志、检查更新。
 */
public class MainActivity extends Activity {

    private static final int REQ_SAVE_LOG = 1001;
    /** 另存为对话框开着的时候，本页可能被重新 resume；靠这个标记别把触控板提前放回来。 */
    private boolean savingLog;
    private SettingsScreen settings;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        applyInsets();
        settings = new SettingsScreen(this);
        settings.build(findViewById(R.id.container));
        // 打开设置页就重测一次：上次可能是用户还没点「允许」超时了，别让状态一直卡在未连接
        if (PadPrefs.injectMode(this) != PadPrefs.INJECT_A11Y) RootShell.clearCache();
        guideOnFirstLaunch();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从「另存为」回来就恢复触控板；对话框开着时的 resume 不算回来
        if (!savingLog) PadAccessibilityService.suspendPad(this, false);
        settings.refresh();
    }

    /**
     * Android 15 起窗口强制边到边，内容会钻到状态栏和导航条下面。
     * 自己按系统栏高度留出上下边距，第一张卡片和最后一行才不会被挡住。
     */
    private void applyInsets() {
        View scroll = findViewById(R.id.scroll);
        if (scroll == null) return;
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });
        scroll.requestApplyInsets();
    }

    void openAccessibilitySettings() {
        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }

    /** 首次打开引导：总开关默认开，但没给无障碍权限时先讲清为什么要给。 */
    private void guideOnFirstLaunch() {
        if (PadPrefs.guided(this)) {
            if (!PadAccessibilityService.serviceEnabled(this)) settings.refresh();
            return;
        }
        PadPrefs.setGuided(this, true);
        if (!PadAccessibilityService.serviceEnabled(this)) promptEnableAccessibility();
    }

    /** 明确告诉用户缺什么权限、去哪里开，并给出直达入口。 */
    void promptEnableAccessibility() {
        new AlertDialog.Builder(this)
                .setTitle("还需要开启无障碍权限")
                .setMessage("虚拟触控板要在其它应用之上绘制摇杆、并把单击注入到其它 App，"
                        + "必须借助系统无障碍服务。\n\n"
                        + "点「去开启」→ 在列表里找到「虚拟触控板」→ 打开开关，再回到这里即可。")
                .setPositiveButton("去开启", (d, w) -> openAccessibilitySettings())
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 运行日志：先展示最近一段，需要反馈时整份导出成文件（系统「另存为」，自己选目录）。 */
    void showLog() {
        final String all = Logs.read(this);
        if (all.isEmpty()) {
            Toast.makeText(this, "暂无日志，先用一会儿再来看", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] lines = all.split("\n");
        StringBuilder tail = new StringBuilder();
        int from = Math.max(0, lines.length - 300);
        if (from > 0) tail.append("（只显示最近 300 行，导出时包含全部 ").append(lines.length).append(" 行）\n");
        for (int i = from; i < lines.length; i++) tail.append(lines[i]).append('\n');
        new AlertDialog.Builder(this)
                .setTitle("运行日志")
                .setMessage(tail.toString())
                .setPositiveButton("导出文件", (d, w) -> startSaveLog())
                .setNeutralButton("清空", (d, w) -> {
                    Logs.clear(this);
                    Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 走系统「另存为」：用户自己选目录和文件名，导出的就是完整文件，反馈时直接当附件上传。 */
    private void startSaveLog() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE,
                "vtp-log-" + new SimpleDateFormat("MMdd-HHmm", Locale.US).format(new Date()) + ".txt");
        try {
            // 触控板画在屏幕右下角，会压住「另存为」对话框的「保存」按钮，导出期间先收起来
            savingLog = true;
            PadAccessibilityService.suspendPad(this, true);
            startActivityForResult(i, REQ_SAVE_LOG);
        } catch (Exception e) {
            savingLog = false;
            PadAccessibilityService.suspendPad(this, false);
            Toast.makeText(this, "系统里没有文件选择器，无法导出", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_SAVE_LOG) return;
        savingLog = false;
        PadAccessibilityService.suspendPad(this, false);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        final String body = "机型：" + Build.MODEL + " / Android " + Build.VERSION.RELEASE
                + " / " + getString(R.string.app_name) + " v" + versionName() + "\n\n" + Logs.read(this);
        new Thread(() -> {
            boolean ok;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                ok = os != null;
                if (os != null) os.write(body.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                ok = false;
            }
            final boolean done = ok;
            runOnUiThread(() -> Toast.makeText(this, done ? "日志已保存" : "保存失败，换个目录再试",
                    Toast.LENGTH_SHORT).show());
        }, "log-export").start();
    }

    /**
     * 拿名单前先确认「看得到别的应用」。Android 11 起默认只可见本进程，
     * MIUI / 澎湃还多一道「获取应用列表」隐私开关；任一没开，getInstalledApplications()
     * 都只剩自己，名单会是空的。缺权限就先带去授权，而不是让用户对着空列表发愣。
     * @return true 表示已能看到别的应用，可以往下选
     */
    private boolean ensureAppListAccess() {
        if (launchableCount() >= 3) return true;
        new AlertDialog.Builder(this)
                .setTitle("需要「获取应用列表」权限")
                .setMessage("要列出手机上装了哪些应用，系统必须允许本应用读取应用列表。\n\n"
                        + "澎湃 / MIUI：应用设置 → 应用管理 → 虚拟触控板 → 权限管理 → 获取应用列表，打开后再回来。")
                .setPositiveButton("去授权", (d, w) -> openAppListPermissionSettings())
                .setNegativeButton("稍后", null)
                .show();
        return false;
    }

    /** 能启动的应用数量；权限被挡时只剩自己。 */
    private int launchableCount() {
        android.content.pm.PackageManager pm = getPackageManager();
        int n = 0;
        for (android.content.pm.ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if (ai.packageName.equals(getPackageName())) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) != null) n++;
        }
        return n;
    }

    /** 「获取应用列表」在 MIUI / 澎湃的权限页里，没有公开 API，按已知组件名逐个试，都失败退应用信息页。 */
    private void openAppListPermissionSettings() {
        String[][] candidates = {
                {"com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity"},
                {"com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity"},
                {"com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorTabActivity"},
        };
        for (String[] c : candidates) {
            Intent i = new Intent();
            i.setComponent(new ComponentName(c[0], c[1]));
            i.putExtra("extra_pkgname", getPackageName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                if (getPackageManager().resolveActivity(i, 0) != null) {
                    startActivity(i);
                    return;
                }
            } catch (Exception ignored) {
                // 试下一个候选组件
            }
        }
        openAppInfoSettings();
    }

    /**
     * 勾选「在这些应用里不显示摇杆」。游戏、全屏视频没有统一的全屏信号，
     * 用用户名单是最可靠的判据；这几个应用里进入即隐藏，退出即恢复。
     */
    void chooseHiddenApps() {
        if (!ensureAppListAccess()) return;
        java.util.List<android.content.pm.ApplicationInfo> launchable = new java.util.ArrayList<>();
        android.content.pm.PackageManager pm = getPackageManager();
        java.util.List<android.content.pm.ApplicationInfo> all = pm.getInstalledApplications(0);
        for (android.content.pm.ApplicationInfo ai : all) {
            if (ai.packageName.equals(getPackageName())) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
            launchable.add(ai);
        }
        java.util.Collections.sort(launchable, (x, y) ->
                String.valueOf(x.loadLabel(pm)).compareTo(String.valueOf(y.loadLabel(pm))));

        CharSequence[] labels = new CharSequence[launchable.size()];
        for (int i = 0; i < launchable.size(); i++) labels[i] = launchable.get(i).loadLabel(pm);
        java.util.Set<String> hidden = PadPrefs.hiddenApps(this);
        boolean[] checked = new boolean[launchable.size()];
        for (int i = 0; i < launchable.size(); i++) checked[i] = hidden.contains(launchable.get(i).packageName);

        new AlertDialog.Builder(this)
                .setTitle("不在这些应用里显示摇杆")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("保存", (d, w) -> {
                    java.util.Set<String> sel = new java.util.LinkedHashSet<>();
                    for (int i = 0; i < launchable.size(); i++) {
                        if (checked[i]) sel.add(launchable.get(i).packageName);
                    }
                    PadPrefs.setHiddenApps(this, sel);
                    PadAccessibilityService.applyEnabled(this);
                    settings.refresh();
                    Toast.makeText(this, sel.isEmpty() ? "已清空隐藏名单"
                            : "已在 " + sel.size() + " 个应用里隐藏摇杆", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 查 GitHub 上有没有比当前版本更新的 Release，结果用对话框给结论。 */
    void checkUpdate() {
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show();
        UpdateChecker.check((rel, error) -> {
            if (error != null) {
                new AlertDialog.Builder(this)
                        .setTitle("检查更新失败")
                        .setMessage(error + "\n\n也可以到项目主页手动查看。")
                        .setPositiveButton("打开项目主页",
                                (d, w) -> openUrl(getString(R.string.github_url)))
                        .setNegativeButton("关闭", null)
                        .show();
                return;
            }
            String cur = versionName();
            if (UpdateChecker.isNewer(rel.tag, cur)) {
                new AlertDialog.Builder(this)
                        .setTitle("发现新版本 " + rel.tag)
                        .setMessage("当前版本 v" + cur + "，最新版本 " + rel.tag + "。\n\n"
                                + brief(rel.notes))
                        .setPositiveButton("去下载", (d, w) -> openUrl(rel.url))
                        .setNegativeButton("稍后", null)
                        .show();
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("已是最新版本")
                        .setMessage("当前版本 v" + cur + "，GitHub 上最新的正式版本是 "
                                + rel.tag + "。")
                        .setPositiveButton("知道了", null)
                        .show();
            }
        });
    }

    /** Release 说明可能很长，只留开头一段，完整内容到浏览器里看。 */
    private static String brief(String notes) {
        String s = notes == null ? "" : notes.trim();
        if (s.isEmpty()) return "这个版本没有写更新说明。";
        return s.length() > 600 ? s.substring(0, 600) + "…" : s;
    }

    void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    /** 从安装包读，不依赖 BuildConfig：AGP 8 默认不再生成它。 */
    String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "未知";
        }
    }

    /**
     * 让本应用从最近任务列表里消失。Activity 本身没有运行时开关，只能对本任务调用
     * ActivityManager.AppTask.setExcludeFromRecents；它只影响任务列表的展示，不会杀掉无障碍服务。
     */
    void applyExcludeFromRecents() {
        boolean exclude = PadPrefs.excludeRecents(this);
        try {
            android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
            int myTask = getTaskId();
            for (android.app.ActivityManager.AppTask t : am.getAppTasks()) {
                android.app.ActivityManager.RecentTaskInfo info = t.getTaskInfo();
                if (info != null && info.id == myTask) {
                    t.setExcludeFromRecents(exclude);
                    return;
                }
            }
        } catch (Exception ignored) { }
    }

    /**
     * 各家 ROM 的自启动页组件名不公开且逐年变化，靠猜组件名跳过去经常落空。
     * 直接进系统「应用信息」页，让用户在同一页里把省电策略改成「无限制」、顺手允许自启动。
     */
    void openAppInfoSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            Toast.makeText(this, "请手动到系统设置 → 应用管理 → 虚拟触控板 → 应用信息",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this,
                "在应用信息页里把「省电策略」改为「无限制」，再把「自启动」「后台弹出界面」都允许，"
                        + "后台就不会被系统清掉。",
                Toast.LENGTH_LONG).show();
    }

    /** 与 PadAccessibilityService 的展开态判据保持一致：短边 >= 600dp。 */
    boolean isScreenLarge() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        float density = getResources().getDisplayMetrics().density;
        return Math.min(w, h) / density >= 600f;
    }
}
