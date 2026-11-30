package com.vtp.touchpad;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 使用说明：设置页只留一行短提示，长解释都放这里，避免首页被大段文字塞满。
 */
public class HelpActivity extends Activity {

    private static final String[][] SECTIONS = {
            {"怎么用", "展开大屏后，拇指在屏幕右下角的触控区滑动，光标跟着走。\n"
                    + "轻点 = 在光标位置单击；按住不动 = 长按。\n"
                    + "要拖动内容（翻图、滚列表、拖滚动条）：按住约 0.2 秒再移动，注入的是一根真实手指，"
                    + "内容跟着光标走，松手才抬起（需要 Shizuku 或 root）。\n"
                    + "按住外圈满 3 秒（轻振一下）再拖 = 挪动触控板本身的位置。"},
            {"底部导航", "把光标移到屏幕最底部，按住往上滑，松手时：\n"
                    + "· 按住不到 0.9 秒 —— 回主页\n"
                    + "· 按住超过 0.9 秒 —— 打开最近任务\n"
                    + "原地按一下不会有动作（那一条是系统导航条）；光标滑到底也不会被锁住，往上一划就出来。\n"
                    + "有 Shizuku / root 时按下就把手指送进系统导航条，跟手动画由系统自己画；没有时用系统全局动作。"},
            {"三种注入方式", "无障碍服务（基础）：不用 root，用系统手势注入。单击、长按、甩动都可用，"
                    + "但按住拖动会被系统取消——真手指一碰屏幕，系统就撤销虚拟手势。\n\n"
                    + "Shizuku（推荐）：装好 Shizuku 并授权后，注入进程以 shell 身份运行，"
                    + "送进去的是真实触摸事件，按住拖动跟手，注入帧率可调。\n\n"
                    + "Root（高级）：su 授权后同样注入真实触摸，最稳；部分机型 su 会弹一次授权框。"},
            {"为什么必须要无障碍权限", "触控板要画在别的应用之上，单击也要送进别的应用，这两件事普通应用都做不到，"
                    + "只能借系统无障碍服务。不开启时触控板不会出现。"},
            {"后台保活", "澎湃 / MIUI 会在后台清掉服务。到应用信息页把「省电策略」改成「无限制」，"
                    + "再把「自启动」「后台弹出界面」都允许。"},
            {"找不到触控板", "按顺序检查：总开关是否打开；无障碍服务是否开启；"
                    + "「仅在展开大屏显示」打开时折叠态不会出现；"
                    + "通知栏、输入法、全屏视频弹出时它会自动让开。"},
            {"反馈问题", "设置页 →「运行日志」→「导出文件」，选目录保存，"
                    + "再到项目主页的 Issues 新建一条，把文件拖进输入框当附件上传。"},
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_help);
        // Android 15 起强制边到边，自己让出状态栏和导航条
        ScrollView scroll = findViewById(R.id.helpScroll);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });

        LinearLayout root = findViewById(R.id.helpContainer);
        float density = getResources().getDisplayMetrics().density;

        TextView head = new TextView(this);
        head.setText(R.string.help_title);
        head.setTextSize(24);
        head.setTextColor(getColor(R.color.vtp_text));
        head.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.leftMargin = dp(density, 6);
        hl.bottomMargin = dp(density, 12);
        root.addView(head, hl);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(density, 18), dp(density, 16), dp(density, 18), dp(density, 6));
        root.addView(card);

        for (String[] s : SECTIONS) {
            TextView title = new TextView(this);
            title.setText(s[0]);
            title.setTextSize(16);
            title.setTextColor(getColor(R.color.vtp_text));
            title.setTypeface(null, Typeface.BOLD);
            card.addView(title, lp(density, 0, 18));

            TextView body = new TextView(this);
            body.setText(s[1]);
            body.setTextSize(14);
            body.setLineSpacing(dp(density, 4), 1f);
            body.setTextColor(getColor(R.color.vtp_sub));
            card.addView(body, lp(density, 6, 6));
        }
    }

    private static LinearLayout.LayoutParams lp(float density, int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(density, top);
        p.bottomMargin = dp(density, bottom);
        return p;
    }

    private static int dp(float density, float v) {
        return Math.round(v * density);
    }
}
