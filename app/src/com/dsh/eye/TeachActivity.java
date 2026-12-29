package com.dsh.eye;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 教具页：把 `assets/teach/<模板>.html` 装进一个全屏 WebView，题目数据现注入。
 *
 * ## 为什么这里破例用 WebView
 *
 * 整个 App 的规矩是"零依赖、原生画"（连 SVG 都是 {@link Svg} 自己光栅化的）。
 * 但教具要**拖、要点、要动**：一条能切的线、两个越走越近的点、一个能合上的开关。
 * 用 View 手写这些，一个模板至少八百行，每加一种题型再写八百行。
 *
 * 破例不违反那三条底层理由：
 *   - 内存：独立全屏页，不在 ListView 里嵌套，开关一次就销毁；
 *   - 依赖：HTML 全在 assets 里，不引 CDN、不引字体、不引图片，5 个模板加起来 90KB；
 *   - 权限：`setAllowFileAccess(false)` + `setBlockNetworkLoads(true)`，
 *     页面碰不到设备上的文件，也发不出任何请求。
 *
 * ## 一份模板，无限道题
 *
 * 真正被替换的只有 `<script>window.TEACH_DATA={...}</script>` 这一行。
 * 模板是资产，不随题目变——所以模型只要产出一个 JSON，不用每次重写 HTML。
 * 这条是这套东西能便宜跑起来的关键：改 JSON 几十 token，重写 HTML 几千。
 */
public class TeachActivity extends Activity {

    /** 模板名：bar / run / circuit / force / charge。 */
    public static final String EXTRA_TPL = "tpl";
    /** 这一道题的数据（JSON 字符串，整段就是模型给的参数）。 */
    public static final String EXTRA_DATA = "data";

    /** 纸白，和 HTML 里的 --paper 一致，避免加载瞬间闪黑。 */
    private static final int PAPER = 0xFFFBF8F2;

    /** 允许的模板。**白名单**：模型写错名字也不至于加载一个不存在的文件。 */
    private static final String[] TPLS = { "bar", "run", "circuit", "force", "charge" };

    private WebView web;

    /** 从别的地方打开教具页的唯一入口。 */
    static void open(Context ctx, String tpl, String dataJson) {
        Intent i = new Intent(ctx, TeachActivity.class);
        i.putExtra(EXTRA_TPL, tpl);
        if (dataJson != null) i.putExtra(EXTRA_DATA, dataJson);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    static boolean known(String tpl) {
        for (String t : TPLS) if (t.equals(tpl)) return true;
        return false;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        /* 教具是要"放在桌上给孩子戳"的：别让屏幕自己灭，也别让系统栏挡着。 */
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 21) {
            Window w = getWindow();
            /* ⚠️ 只调 setStatusBarColor 不生效：还得先告诉系统"这个窗口自己画系统栏底色"
               （Theme.NoTitleBar 不带这个 flag，实测状态栏会一直是黑的）。 */
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(PAPER);
            w.setNavigationBarColor(PAPER);
            int ui = Build.VERSION.SDK_INT >= 23 ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : 0;
            if (Build.VERSION.SDK_INT >= 26) ui |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            w.getDecorView().setSystemUiVisibility(ui);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(PAPER);

        web = new WebView(this);
        web.setBackgroundColor(PAPER);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);          // 教具的交互全在 JS 里
        s.setDomStorageEnabled(false);
        s.setAllowFileAccess(false);           // 页面不许碰设备文件
        s.setAllowContentAccess(false);
        s.setSupportZoom(false);               // 双指缩放会把版面撑坏
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);                    // 版面是按 100% 调的，别跟系统字号变
        if (Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            s.setBlockNetworkLoads(true);      // 纯本地资产，一个请求都不该发
        }

        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "GU");

        root.addView(web, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        String tpl = getIntent().getStringExtra(EXTRA_TPL);
        if (tpl == null || !known(tpl)) tpl = "bar";
        load(tpl, getIntent().getStringExtra(EXTRA_DATA));
    }

    /** 读模板 → 插一行数据 → 载入。 */
    private void load(String tpl, String dataJson) {
        String html;
        try {
            html = readAsset("teach/" + tpl + ".html");
        } catch (Throwable e) {
            web.loadDataWithBaseURL(null,
                "<body style='background:#FBF8F2;font:16px sans-serif;padding:24px;color:#221F1A'>"
                + "教具模板没找到：" + tpl + "</body>",
                "text/html", "utf-8", null);
            return;
        }

        if (dataJson != null && dataJson.length() > 0) {
            /* 插在 <body> 之后、主脚本之前 —— 主脚本启动时会读 window.TEACH_DATA。
               顺带把 "</" 转义掉：数据里万一出现闭合标签，会把脚本块提前截断（整页白屏）。 */
            String safe = dataJson.replace("</", "<\\/");
            html = html.replace("<body>",
                "<body><script>window.TEACH_DATA=" + safe + ";</script>");
        }

        web.loadDataWithBaseURL("file:///android_asset/teach/", html, "text/html", "utf-8", null);
    }

    private String readAsset(String name) throws Throwable {
        InputStream in = getAssets().open(name);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    /**
     * 页面 → 原生。只有一个方法，参数是一小段 JSON。
     * **只记日志，不执行任何动作** —— 网页内容永远不能让原生干活。
     */
    private class Bridge {
        @JavascriptInterface
        public void onEvent(String json) {
            EyeLog.w("teach", json == null ? "" : json);
        }
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        /* WebView 必须显式销毁：它是整个 App 里唯一一块会自己吃内存的东西。 */
        if (web != null) {
            try {
                web.loadUrl("about:blank");
                web.removeJavascriptInterface("GU");
                web.destroy();
            } catch (Throwable ignore) {
            }
            web = null;
        }
        super.onDestroy();
    }
}
