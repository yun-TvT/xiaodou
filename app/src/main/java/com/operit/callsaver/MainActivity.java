package com.operit.callsaver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 说明页。版本号从 PackageManager 实时读取，不硬编码。
 * 打开目录走系统 DocumentsUI，不依赖 androidx，避免运行时崩溃。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.parseColor("#0E1621"));

        TextView title = new TextView(this);
        title.setText("小豆通话归档");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setGravity(Gravity.CENTER);
        root.addView(title, lp(-1, -2, 0, (int) (6 * d), d));

        TextView sub = new TextView(this);
        sub.setText(versionLine());
        sub.setTextColor(Color.parseColor("#7F8FA6"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub, lp(-1, -2, 0, (int) (20 * d), d));

        addBlock(root, "为什么需要它",
                "小豆的通话由云端线路发起，录音和转写都在服务端，"
                        + "本地只有一个卡片壳。过期后连服务端都不再返回。\n\n"
                        + "本模块在服务端数据返回的瞬间截下来落盘，过期也不影响。", d);

        addBlock(root, "怎么用",
                "1. LSPosed 里启用本模块\n"
                        + "2. 作用域勾选「小豆」（不是豆包）\n"
                        + "3. 强制停止小豆后重开\n"
                        + "4. 正常让小豆打电话\n\n"
                        + "通话结束自动归档，不需要点任何按钮。", d);

        addBlock(root, "存到哪",
                "/sdcard/Download/DoubaoCallSaver/\n"
                        + "　└ catp1_xxx/　一通电话一个目录\n"
                        + "　　　├ *.txt　转写 + 摘要\n"
                        + "　　　├ *.md　 Markdown\n"
                        + "　　　├ *.json　原始字段\n"
                        + "　　　└ recording.m4a　录音", d);

        addBlock(root, "v2 修了什么",
                "v1 三条通路全是死路，实测核对：\n\n"
                        + "· Keva 挂在接口上，方法是 ABSTRACT，"
                        + "Xposed 无法 hook → 改挂 KevaImpl\n"
                        + "· JS 桥列了 7 个类，6 个在 APK 里不存在 → 删除\n"
                        + "· org.json 由框架提供、APK 内无此类 → 改挂 Gson\n"
                        + "· 版本号原来是硬编码字符串 → 改为实时读取\n\n"
                        + "新增核心通路：MCPAppGatewayAdapter 的 callTool 出口。", d);

        addBlock(root, "怎么补录历史通话",
                "只有播放过一次的通话才留有缓存。\n"
                        + "想补某通：打开小豆 → 点进去 → 查看通话内容 → 点播放，\n"
                        + "播几秒即可，2.5 秒内自动归档。\n\n"
                        + "没播放过的通话，音频不会下发到手机，无法获取。", d);

        Button open = new Button(this);
        open.setText("打开归档目录");
        open.setAllCaps(false);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openDir();
            }
        });
        root.addView(open, lp(-1, -2, (int) (12 * d), (int) (4 * d), d));


        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    /** 用系统 DocumentsUI 打开目录，无第三方依赖。 */
    private void openDir() {
        CallUtil.root();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setClassName("com.android.documentsui",
                    "com.android.documentsui.files.FilesActivity");
            i.putExtra("android.provider.extra.INITIAL_URI",
                    "content://com.android.externalstorage.documents/document/primary%3ADownload%2FDoubaoCallSaver");
            startActivity(i);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setClassName("com.coloros.filemanager",
                    "com.oplus.filemanager.main.ui.MainActivity");
            startActivity(i);
            return;
        } catch (Throwable ignored) {
        }
        Toast.makeText(this, "目录：" + CallUtil.ROOT, Toast.LENGTH_LONG).show();
    }

    /** 版本号实时读，避免和 APK 版本脱节。 */
    private String versionLine() {
        String v = "?";
        long code = -1;
        try {
            android.content.pm.PackageInfo pi =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            v = pi.versionName;
            code = pi.getLongVersionCode();
        } catch (Throwable ignored) {
        }
        return "v" + v + " (" + code + ") · 全自动，零操作";
    }

    private void addBlock(LinearLayout parent, String head, String body, float d) {
        TextView h = new TextView(this);
        h.setText(head);
        h.setTextColor(Color.parseColor("#4FC3F7"));
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        parent.addView(h, lp(-1, -2, 0, (int) (6 * d), d));

        TextView t = new TextView(this);
        t.setText(body);
        t.setTextColor(Color.parseColor("#D0D8E0"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setLineSpacing(5 * d, 1f);
        parent.addView(t, lp(-1, -2, 0, (int) (22 * d), d));
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top, int bottom, float d) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }
}