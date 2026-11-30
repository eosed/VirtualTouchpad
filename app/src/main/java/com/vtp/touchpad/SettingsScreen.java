package com.vtp.touchpad;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * 设置页：按 Miuix 稿子搭的一列卡片。
 *
 * 这里只负责搭视图和读写 PadPrefs，需要跳转或弹窗的动作交回 MainActivity。
 * 没上 RecyclerView：整页是固定项，滚动容器 + 线性布局足够，也少一个依赖。
 */
final class SettingsScreen {

    private final MainActivity a;
    private final float density;
    /** refresh() 回填开关状态时会触发监听器，靠这个标记别把用户的操作又写回去。 */
    private boolean updating;

    private TextView tvStatus;
    private TextView stPermA11y;
    private TextView stA11y;
    private TextView stShizuku;
    private TextView stRoot;
    private TextView tvHidden;
    private TextView tvVersion;
    private Switch swMaster;
    private Switch swNav;
    private Switch swPress;
    private Switch swAuto;
    private Switch swUnfolded;
    private Switch swFullscreen;
    private Switch swRecents;
    private RadioButton rbA11y;
    private RadioButton rbShizuku;
    private RadioButton rbRoot;
    private SeekBar barCollapse;
    private SeekBar barHz;
    private final TextView[] segStyle = new TextView[3];

    SettingsScreen(MainActivity activity) {
        this.a = activity;
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    void build(LinearLayout root) {
        root.addView(cardMaster());
        section(root, "权限");
        root.addView(cardPermission());
        section(root, "注入方式");
        root.addView(cardInject());
        section(root, "手势");
        root.addView(cardGesture());
        section(root, "外观");
        root.addView(cardLook());
        section(root, "收起");
        root.addView(cardCollapse());
        section(root, "手感");
        root.addView(cardFeel());
        section(root, "显示与隐藏");
        root.addView(cardVisibility());
        section(root, "关于");
        root.addView(cardAbout());
        refresh();
    }

    // ------------------------------------------------------------------ 卡片

    private LinearLayout cardMaster() {
        LinearLayout card = card();
        swMaster = switchView();
        swMaster.setChecked(PadPrefs.enabled(a));
        swMaster.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setEnabled(a, checked);
            PadAccessibilityService.applyEnabled(a);
            if (checked && !PadAccessibilityService.serviceEnabled(a)) a.promptEnableAccessibility();
            refresh();
        });
        tvStatus = text("", 13, R.color.vtp_sub);
        LinearLayout title = titleBlock("虚拟触控板", null, null);
        title.addView(tvStatus);
        addRow(card, row(title, swMaster, () -> swMaster.toggle()));
        return card;
    }

    private LinearLayout cardPermission() {
        LinearLayout card = card();
        stPermA11y = text("", 14, R.color.vtp_sub);
        addRow(card, row(titleBlock("无障碍服务", "必需：画触控板、把单击送到其它应用", null),
                stPermA11y, a::openAccessibilitySettings));
        addRow(card, row(titleBlock("后台保活", "省电策略设为「无限制」，避免后台被系统清掉", null),
                valueArrow(), a::openAppInfoSettings));
        return card;
    }

    private LinearLayout cardInject() {
        LinearLayout card = card();
        rbA11y = radio();
        rbShizuku = radio();
        rbRoot = radio();
        stA11y = text("", 14, R.color.vtp_sub);
        stShizuku = text("", 14, R.color.vtp_sub);
        stRoot = text("", 14, R.color.vtp_sub);
        injectRow(card, "无障碍服务", "基础", a.getColor(R.color.vtp_sub), "系统手势注入，单击、长按可用", stA11y, rbA11y,
                PadPrefs.INJECT_A11Y);
        injectRow(card, "Shizuku", "推荐", a.getColor(R.color.vtp_accent), "免 root，真手指注入，按住拖动跟手", stShizuku, rbShizuku,
                PadPrefs.INJECT_SHIZUKU);
        injectRow(card, "Root", "高级", 0xFFFF9F0A, "已 root 的设备，注入最稳", stRoot, rbRoot,
                PadPrefs.INJECT_ROOT);
        return card;
    }

    private LinearLayout cardGesture() {
        LinearLayout card = card();
        swNav = switchView();
        swNav.setChecked(PadPrefs.navGestures(a));
        swNav.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setNavGestures(a, checked);
        });
        addRow(card, row(titleBlock("底部导航", "光标到底部后按住上滑：松手快＝回主页，按住久＝最近任务", null),
                swNav, () -> swNav.toggle()));

        swPress = switchView();
        swPress.setChecked(PadPrefs.pressDrag(a));
        swPress.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setPressDrag(a, checked);
            refresh();
        });
        addRow(card, row(titleBlock("按住拖动", "需要 Shizuku 或 root；没有时系统会取消按住", null),
                swPress, () -> swPress.toggle()));
        return card;
    }

    private LinearLayout cardLook() {
        LinearLayout card = card();
        segmented(card, "材质", new String[]{"磨砂玻璃", "拟物内凹", "摇杆帽"}, PadPrefs.style(a), pos -> {
            if (PadPrefs.style(a) == pos) return;
            PadPrefs.setStyle(a, pos);
            PadAccessibilityService.applyEnabled(a);
        });
        Slider size = slider(card, "大小", 100, 220, PadPrefs.sizeDp(a) - 100,
                p -> PadPrefs.setSizeDp(a, 100 + p),
                () -> PadAccessibilityService.applyEnabled(a),
                v -> v + " dp");
        size.bar.setContentDescription("触控板大小");
        Slider alpha = slider(card, "不透明度", 20, 90, PadPrefs.alphaPercent(a) - 20,
                p -> PadPrefs.setAlphaPercent(a, 20 + p),
                () -> PadAccessibilityService.applyEnabled(a),
                v -> v + "%");
        alpha.bar.setContentDescription("触控板不透明度");
        Slider cursor = slider(card, "光标大小", 10, 36, PadPrefs.cursorDp(a) - 10,
                p -> PadPrefs.setCursorDp(a, 10 + p),
                () -> PadAccessibilityService.applyEnabled(a),
                v -> v + " dp");
        cursor.bar.setContentDescription("光标大小");
        return card;
    }

    private LinearLayout cardCollapse() {
        LinearLayout card = card();
        swAuto = switchView();
        swAuto.setChecked(PadPrefs.autoCollapse(a));
        Slider wait = slider(card, "收边等待", 3, 60, PadPrefs.collapseSeconds(a) - 3,
                p -> PadPrefs.setCollapseSeconds(a, 3 + p),
                () -> PadAccessibilityService.applyEnabled(a),
                v -> v + " 秒");
        barCollapse = wait.bar;
        swAuto.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setAutoCollapse(a, checked);
            barCollapse.setEnabled(checked);
            if (!checked) PadAccessibilityService.expandPad(a);
            PadAccessibilityService.applyEnabled(a);
        });
        // 开关放在两个滑杆前面：先讲「闲下来收不收」，再讲收多快、收起来露多少
        LinearLayout switchRow = row(titleBlock("闲置自动收边", "停手一段时间后缩到屏幕边缘，只留一小条", null),
                swAuto, () -> swAuto.toggle());
        card.addView(switchRow, 0);

        Slider reveal = slider(card, "收起后露出", 10, 100, PadPrefs.edgeRevealPercent(a) - 10,
                p -> {
                    PadPrefs.setEdgeRevealPercent(a, 10 + p);
                    PadAccessibilityService.previewEdgeReveal(a);
                },
                null, v -> v + "%");
        reveal.bar.setContentDescription("收起后露出比例");
        return card;
    }

    private LinearLayout cardFeel() {
        LinearLayout card = card();
        Slider speed = slider(card, "光标速度", 0, 100, PadPrefs.speedProgress(a),
                p -> PadPrefs.setSpeedProgress(a, p), null,
                v -> "×" + String.format(Locale.US, "%.2f", 1.0f + v * 0.03f));
        speed.bar.setContentDescription("光标速度");
        Slider hz = slider(card, "注入帧率", 0, 18, (PadPrefs.injectHz(a) - 60) / 10,
                p -> PadPrefs.setInjectHz(a, 60 + p * 10), null, v -> (60 + v * 10) + " Hz");
        barHz = hz.bar;
        hz.bar.setContentDescription("注入帧率");
        return card;
    }

    private LinearLayout cardVisibility() {
        LinearLayout card = card();
        swUnfolded = switchView();
        swUnfolded.setChecked(PadPrefs.unfoldedOnly(a));
        swUnfolded.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setUnfoldedOnly(a, checked);
            PadAccessibilityService.applyEnabled(a);
            refresh();
        });
        addRow(card, row(titleBlock("仅在展开大屏显示", "折叠状态下不出现，展开后自动回来", null),
                swUnfolded, () -> swUnfolded.toggle()));

        swFullscreen = switchView();
        swFullscreen.setChecked(PadPrefs.hideInFullscreen(a));
        swFullscreen.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setHideInFullscreen(a, checked);
            PadAccessibilityService.applyEnabled(a);
        });
        addRow(card, row(titleBlock("全屏应用里隐藏", "看视频、玩游戏时自动让开", null),
                swFullscreen, () -> swFullscreen.toggle()));

        tvHidden = text("", 14, R.color.vtp_sub);
        addRow(card, row(titleBlock("不在这些应用里显示", null, null),
                arrowGroup(tvHidden), () -> {
                    a.chooseHiddenApps();
                    refresh();
                }));

        swRecents = switchView();
        swRecents.setChecked(PadPrefs.excludeRecents(a));
        swRecents.setOnCheckedChangeListener((v, checked) -> {
            if (updating) return;
            PadPrefs.setExcludeRecents(a, checked);
            a.applyExcludeFromRecents();
        });
        addRow(card, row(titleBlock("任务列表里隐藏", "最近任务里不出现设置页", null),
                swRecents, () -> swRecents.toggle()));
        return card;
    }

    private LinearLayout cardAbout() {
        LinearLayout card = card();
        tvVersion = text("", 14, R.color.vtp_sub);
        addRow(card, row(titleBlock("版本", null, null), arrowGroup(tvVersion), a::checkUpdate));
        addRow(card, row(titleBlock("使用说明", null, null),
                arrowGroup(null), () -> a.startActivity(new Intent(a, HelpActivity.class))));
        addRow(card, row(titleBlock("运行日志", "出问题时导出给开发者", null),
                arrowGroup(null), a::showLog));
        addRow(card, row(titleBlock("项目主页", null, null), arrowGroup(null),
                () -> a.openUrl(a.getString(R.string.github_url))));
        return card;
    }

    // ------------------------------------------------------------------ 刷新

    void refresh() {
        updating = true;
        boolean svc = PadAccessibilityService.serviceEnabled(a);
        boolean on = PadPrefs.enabled(a);
        swMaster.setChecked(on);
        tvStatus.setText(statusText(svc, on));

        stPermA11y.setText(svc ? "已开启 ›" : "需开启 ›");
        stPermA11y.setTextColor(a.getColor(svc ? R.color.vtp_accent : R.color.vtp_warn));
        stA11y.setText(svc ? "可用" : "需开启");
        stA11y.setTextColor(a.getColor(svc ? R.color.vtp_accent : R.color.vtp_warn));

        int mode = PadPrefs.injectMode(a);
        rbA11y.setChecked(mode == PadPrefs.INJECT_A11Y);
        rbShizuku.setChecked(mode == PadPrefs.INJECT_SHIZUKU);
        rbRoot.setChecked(mode == PadPrefs.INJECT_ROOT);
        String backend = InjectorClient.backend();
        boolean inj = InjectorClient.ready();
        stShizuku.setText("shizuku".equals(backend) ? "已连接" : "未连接");
        stShizuku.setTextColor(a.getColor("shizuku".equals(backend) ? R.color.vtp_accent : R.color.vtp_sub));
        stRoot.setText("root".equals(backend) ? "已连接" : "未连接");
        stRoot.setTextColor(a.getColor("root".equals(backend) ? R.color.vtp_accent : R.color.vtp_sub));

        swNav.setChecked(PadPrefs.navGestures(a));
        swPress.setChecked(PadPrefs.pressDrag(a));
        swAuto.setChecked(PadPrefs.autoCollapse(a));
        swUnfolded.setChecked(PadPrefs.unfoldedOnly(a));
        swFullscreen.setChecked(PadPrefs.hideInFullscreen(a));
        swRecents.setChecked(PadPrefs.excludeRecents(a));
        barCollapse.setEnabled(PadPrefs.autoCollapse(a));

        // 帧率只对直连注入有意义：没连上就置灰，免得用户以为调了没用
        barHz.setEnabled(inj);

        int hidden = PadPrefs.hiddenApps(a).size();
        tvHidden.setText(hidden == 0 ? "未选择" : hidden + " 个应用");
        tvVersion.setText("v" + a.versionName());
        updating = false;
    }

    private String statusText(boolean svc, boolean on) {
        if (!svc) return "无障碍服务未开启，先到下面「权限」里开启";
        if (!on) return "已就绪，但总开关是关的";
        if (PadPrefs.unfoldedOnly(a) && !a.isScreenLarge()) return "已就绪（折叠态不显示，展开后自动出现）";
        return "已就绪，触控板在屏幕右下角";
    }

    // ------------------------------------------------------------------ 注入方式

    private void injectRow(LinearLayout card, String title, String tag, int tagColor, String sub,
                           TextView status, RadioButton rb, int mode) {
        LinearLayout right = new LinearLayout(a);
        right.setOrientation(LinearLayout.HORIZONTAL);
        right.setGravity(Gravity.CENTER_VERTICAL);
        right.addView(status);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(8);
        right.addView(rb, p);
        addRow(card, row(titleBlock(title, sub, pill(tag, tagColor)), right, () -> selectMode(mode)));
    }

    /** 选注入方式：换后端要先把旧的注入进程断掉，再按需去要授权。 */
    private void selectMode(int mode) {
        if (PadPrefs.injectMode(a) != mode) {
            PadPrefs.setInjectMode(a, mode);
            // 换了后端重新试一次注入的导航手势：新后端可能就认了
            PadPrefs.setNavInjectOk(a, true);
            RootShell.clearCache();
            InjectorClient.reset(a);
        }
        refresh();
        if (mode == PadPrefs.INJECT_A11Y) return;
        InjectorClient.ensure(a);
        new Thread(() -> {
            // su / Shizuku 都要等用户点「允许」，最多等 12 秒再回填状态
            for (int i = 0; i < 120 && !InjectorClient.ready(); i++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            }
            a.runOnUiThread(this::refresh);
        }, "inject-wait").start();
    }

    // ------------------------------------------------------------------ 小组件

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private void section(LinearLayout root, String title) {
        TextView t = text(title, 13, R.color.vtp_sub);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(6);
        root.addView(t, lp);
    }

    private void addRow(LinearLayout card, View row) {
        if (card.getChildCount() > 0) {
            View line = new View(a);
            line.setBackgroundColor(a.getColor(R.color.vtp_divider));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
            lp.leftMargin = dp(16);
            lp.rightMargin = dp(16);
            card.addView(line, lp);
        }
        card.addView(row);
    }

    private LinearLayout row(LinearLayout titleBlock, View right, Runnable click) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.addView(titleBlock, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null) row.addView(right);
        if (click != null) {
            TypedValue tv = new TypedValue();
            if (a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                row.setBackgroundResource(tv.resourceId);
            }
            row.setOnClickListener(v -> click.run());
        }
        return row;
    }

    /** 标题 + 可选的小标签 + 可选副标题。 */
    private LinearLayout titleBlock(String title, String sub, TextView tag) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(title, 16, R.color.vtp_text));
        if (tag != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(8);
            head.addView(tag, lp);
        }
        col.addView(head);
        if (sub != null) col.addView(text(sub, 13, R.color.vtp_sub));
        return col;
    }

    /** 小标签：直接吃颜色值（调用方给 getColor 的结果），不查资源表。 */
    private TextView pill(String label, int color) {
        TextView t = new TextView(a);
        t.setText(label);
        t.setTextSize(11);
        t.setTextColor(color);
        GradientDrawable g = new GradientDrawable();
        g.setColor((color & 0x00FFFFFF) | 0x1A000000);
        g.setCornerRadius(dp(6));
        t.setBackground(g);
        t.setPadding(dp(6), dp(2), dp(6), dp(2));
        return t;
    }

    /** 右侧的「值 ›」，值可以留空。 */
    private LinearLayout arrowGroup(TextView value) {
        LinearLayout g = new LinearLayout(a);
        g.setOrientation(LinearLayout.HORIZONTAL);
        g.setGravity(Gravity.CENTER_VERTICAL);
        if (value != null) g.addView(value);
        TextView arrow = text("\u203A", 20, R.color.vtp_sub);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        g.addView(arrow, lp);
        return g;
    }

    private LinearLayout valueArrow() {
        return arrowGroup(null);
    }

    private RadioButton radio() {
        RadioButton rb = new RadioButton(a);
        rb.setClickable(false);
        rb.setFocusable(false);
        rb.setButtonTintList(ColorStateList.valueOf(a.getColor(R.color.vtp_accent)));
        return rb;
    }

    private void segmented(LinearLayout card, String title, String[] labels, int selected,
                           IntConsumer onPick) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(12), dp(16), dp(14));
        col.addView(text(title, 16, R.color.vtp_text));
        LinearLayout track = new LinearLayout(a);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackgroundResource(R.drawable.bg_seg_track);
        track.setPadding(dp(3), dp(3), dp(3), dp(3));
        for (int i = 0; i < labels.length; i++) {
            TextView t = text(labels[i], 14, R.color.vtp_sub);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(7), 0, dp(7));
            final int pos = i;
            t.setOnClickListener(v -> {
                paintSegment(pos);
                onPick.accept(pos);
            });
            track.addView(t, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            segStyle[i] = t;
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        col.addView(track, lp);
        addRow(card, col);
        paintSegment(selected);
    }

    private void paintSegment(int selected) {
        for (int i = 0; i < segStyle.length; i++) {
            TextView t = segStyle[i];
            boolean on = i == selected;
            t.setBackgroundResource(on ? R.drawable.bg_seg_thumb : 0);
            t.setTextColor(a.getColor(on ? R.color.vtp_text : R.color.vtp_sub));
            t.setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private static final class Slider {
        SeekBar bar;
        TextView value;
    }

    private Slider slider(LinearLayout card, String title, int min, int max, int progress,
                          IntConsumer onChange, Runnable onCommit, IntFunction<String> fmt) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(12), dp(16), dp(10));

        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(title, 16, R.color.vtp_text),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final Slider out = new Slider();
        out.value = text("", 14, R.color.vtp_sub);
        head.addView(out.value);
        col.addView(head);

        out.bar = new SeekBar(a);
        out.bar.setProgressTintList(ColorStateList.valueOf(a.getColor(R.color.vtp_accent)));
        out.bar.setThumbTintList(ColorStateList.valueOf(a.getColor(R.color.vtp_accent)));
        out.bar.setProgressBackgroundTintList(ColorStateList.valueOf(a.getColor(R.color.vtp_track)));
        out.bar.setMax(max - min);
        out.bar.setProgress(Math.max(0, Math.min(progress, max - min)));
        out.value.setText(fmt.apply(min + out.bar.getProgress()));
        out.bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                out.value.setText(fmt.apply(min + p));
                if (fromUser) onChange.accept(p);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                // 拖动中只存值，松手才重建窗口，避免连续重建闪烁
                if (onCommit != null) onCommit.run();
            }
        });
        col.addView(out.bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addRow(card, col);
        return out;
    }

    /** 开关统一用主色，别跟着系统主题跑成紫蓝色。 */
    private Switch switchView() {
        Switch s = new Switch(a);
        int accent = a.getColor(R.color.vtp_accent);
        s.setThumbTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, new int[]{}},
                new int[]{accent, a.getColor(R.color.vtp_card)}));
        s.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, new int[]{}},
                new int[]{withAlpha(accent, 0x4D), a.getColor(R.color.vtp_track)}));
        return s;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private TextView text(String s, int sizeSp, int colorRes) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(a.getColor(colorRes));
        return t;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }
}
