package com.jj.musebrowser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Window;
import android.view.WindowManager;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.ValueCallback;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/** 浏览器前台：照谷歌浏览器安卓版截图布局（JJ 2027-01-01 20:07 规格）。
 *  深色整条底栏：主页 / 地址胶囊（网站控件图标）/ 标签数方框 / ⋮。
 *  菜单：右侧深色 sheet，顶部 5 圆钮（后退 前进 星 下载 刷新）+ 图标列表。
 *  语言页 / Cookie sheet 照截图版式。保留扫码、油猴、Cookie 复制导入、密码。 */
public final class MainActivity extends Activity {
    private static final int BAR = 0xFF211D1A;
    private static final int SHEET = 0xFF3D3630;
    private static final int PILL = 0xFF4A423C;
    private static final int CIRCLE = 0xFF2B2622;
    private static final int INK = 0xFFF5EFE9;
    private static final int SUB = 0xFFCFC6BE;
    private static final int LINE = 0xFF5A514A;
    private static final int ACCENT = 0xFF8B5CF6;
    private static final String HOME = "https://www.bing.com";

    private EditText addr;
    private TextView tabCount;
    private View progressBar;
    private FrameLayout root;
    private View barView;
    private View dotView;
    private FrameLayout holder;
    private FrameLayout.LayoutParams holderLp;
    private View overlay;
    private boolean incognito = false;
    private int currentTab = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String injectedForUrl = "";
    private final Runnable poll = new Runnable() {
        public void run() {
            int p = Engine.fgProgress();
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) progressBar.getLayoutParams();
            int w = getWindow().getDecorView().getWidth();
            lp.width = p >= 100 ? 0 : Math.max(dp(24), w * p / 100);
            progressBar.setLayoutParams(lp);
            String url = Engine.lastUrl();
            if (!addr.hasFocus() && !url.isEmpty()
                    && !displayUrl(url).equals(addr.getText().toString())) {
                addr.setText(displayUrl(url));
            }
            if (!url.isEmpty()) syncCurrentTab(url);
            tabCount.setText(String.valueOf(Math.max(1, Store.tabs(MainActivity.this).size())));
            if (p >= 100 && !url.isEmpty() && !url.equals(injectedForUrl)) {
                injectedForUrl = url;
                injectScripts(url);
            }
            handler.postDelayed(this, 600);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 状态栏透明：网页延伸到状态栏下（图标仍显示，不隐藏状态栏）
        try {
            Window win = getWindow();
            win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            win.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            win.setStatusBarColor(Color.TRANSPARENT);
            win.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Throwable ignored) {}
        root = new FrameLayout(this);
        root.setBackgroundColor(BAR);

        holder = new FrameLayout(this);
        holderLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        // 展开底栏时底部留空不挡网页；收起小圆点时 margin=0 网页全屏（JJ 2027-01-01）
        holderLp.bottomMargin = dp(64);
        root.addView(holder, holderLp);

        progressBar = new View(this);
        progressBar.setBackgroundColor(ACCENT);
        root.addView(progressBar, new FrameLayout.LayoutParams(0, dp(2),
                Gravity.TOP | Gravity.LEFT));

        // 状态栏下渐变遮罩：透明状态栏时保证白色图标在浅色网页上也看得清
        View scrim = new View(this);
        GradientDrawable scrimBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x66000000, 0x00000000});
        scrim.setBackground(scrimBg);
        scrim.setClickable(false);
        root.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(36), Gravity.TOP));

        // ---- 谷歌式深色底栏：主页 / 地址胶囊 / 标签数 / ⋮
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(BAR);
        bar.setPadding(dp(4), dp(8), dp(4), dp(8));

        bar.addView(barBtn("home", new View.OnClickListener() {
            public void onClick(View v) { loadUrl(HOME); }
        }));

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(rounded(PILL, 24));
        pill.setPadding(dp(12), 0, dp(8), 0);
        IconView tune = new IconView(this, "tune");
        tune.setLayoutParams(new LinearLayout.LayoutParams(dp(28), dp(28)));
        tune.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showSiteControls(); }
        });
        pill.addView(tune);

        addr = new EditText(this);
        addr.setSingleLine(true);
        addr.setTextSize(15);
        addr.setTextColor(INK);
        addr.setHintTextColor(SUB);
        addr.setHint("搜索或输入网址");
        addr.setImeOptions(EditorInfo.IME_ACTION_GO);
        addr.setBackgroundColor(Color.TRANSPARENT);
        addr.setPadding(0, dp(10), 0, dp(10));
        String start = getIntent() == null ? null : getIntent().getStringExtra("url");
        if ((start == null || start.isEmpty()) && getIntent() != null
                && getIntent().getData() != null) {
            start = String.valueOf(getIntent().getData());
        }
        if (start == null || start.isEmpty() || "null".equals(start)) start = Engine.lastUrl();
        if (start == null || start.isEmpty() || "null".equals(start)) start = HOME;
        addr.setText(displayUrl(start));
        addr.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                loadFromAddr();
                return true;
            }
        });
        addr.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean has) {
                if (has) { addr.setText(Engine.lastUrl()); addr.selectAll(); }
                else addr.setText(displayUrl(Engine.lastUrl()));
            }
        });
        pill.addView(addr, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(pill, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        tabCount = new TextView(this);
        tabCount.setText("1");
        tabCount.setTextSize(13);
        tabCount.setTextColor(INK);
        tabCount.setGravity(Gravity.CENTER);
        GradientDrawable box = new GradientDrawable();
        box.setColor(Color.TRANSPARENT);
        box.setCornerRadius(dp(6));
        box.setStroke(dp(2), INK);
        tabCount.setBackground(box);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(dp(26), dp(26));
        tcLp.leftMargin = dp(10); tcLp.rightMargin = dp(4);
        tabCount.setLayoutParams(tcLp);
        tabCount.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showTabs(); }
        });
        bar.addView(tabCount);

        bar.addView(barBtn("more", new View.OnClickListener() {
            public void onClick(View v) { showMenu(); }
        }));

        barView = bar;
        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(64), Gravity.BOTTOM));
        dotView = makeDot();
        root.addView(dotView);
        if ("1".equals(Store.getStr(this, "bar_collapsed", "0"))) setBarCollapsed(true);
        setContentView(root);
        ensureTab(start);

        try {
            FrameLayout container = Engine.openForeground(this, start);
            if (container.getParent() != null) {
                ((ViewGroup) container.getParent()).removeView(container);
            }
            // 比例修正：容器及内部 Surface 全部 MATCH_PARENT 撑满 holder，
            // 不留固定尺寸子视图造成黑边/拉伸；holder 高度变化时随之重排。
            for (int i = 0; i < container.getChildCount(); i++) {
                View child = container.getChildAt(i);
                ViewGroup.LayoutParams clp = child.getLayoutParams();
                if (clp == null) {
                    child.setLayoutParams(new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
                } else {
                    clp.width = FrameLayout.LayoutParams.MATCH_PARENT;
                    clp.height = FrameLayout.LayoutParams.MATCH_PARENT;
                    child.setLayoutParams(clp);
                }
            }
            holder.addView(container, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
        } catch (Throwable t) {
            Toast.makeText(this, "浏览器打开失败：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private FrameLayout barBtn(String kind, View.OnClickListener l) {
        FrameLayout b = new FrameLayout(this);
        IconView ic = new IconView(this, kind);
        b.addView(ic, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(48)));
        return b;
    }

    private String displayUrl(String url) {
        if (url == null) return "";
        return url.replaceFirst("^https://", "").replaceFirst("^http://", "");
    }

    private void loadUrl(String url) {
        injectedForUrl = "";
        Engine.fgLoad(url);
        addr.setText(displayUrl(url));
    }

    private void loadFromAddr() {
        String t = addr.getText().toString().trim();
        if (t.isEmpty()) return;
        if (!t.contains(".") && !t.contains("://")) {
            t = "https://www.bing.com/search?q=" + Uri.encode(t);
        }
        loadUrl(t);
        addr.clearFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        Engine.fgSetVisible(true);
        handler.removeCallbacks(poll);
        handler.post(poll);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(poll);
        Engine.fgFlushCookies();
        Engine.fgSetVisible(false);
        super.onPause();
    }

    @Override public void onBackPressed() {
        if (overlay != null) { closeOverlay(); return; }
        Engine.fgBack();
    }

    // ---------------------------------------------------------- 标签页

    private void ensureTab(String url) {
        List<String> tabs = Store.tabs(this);
        if (tabs.isEmpty()) {
            tabs.add(url + "\t");
            Store.writeTabs(this, tabs);
        }
        currentTab = Math.min(currentTab, tabs.size() - 1);
    }

    private void syncCurrentTab(String url) {
        List<String> tabs = Store.tabs(this);
        if (tabs.isEmpty()) return;
        if (currentTab >= tabs.size()) currentTab = tabs.size() - 1;
        String cur = tabs.get(currentTab).split("\t", 2)[0];
        if (!cur.equals(url)) {
            tabs.set(currentTab, url + "\t" + Engine.lastTitle());
            Store.writeTabs(this, tabs);
        }
    }

    private void newTab(String url, boolean incog) {
        List<String> tabs = Store.tabs(this);
        tabs.add(url + "\t" + (incog ? "无痕" : ""));
        Store.writeTabs(this, tabs);
        currentTab = tabs.size() - 1;
        incognito = incog;
        loadUrl(url);
        Toast.makeText(this, incog ? "无痕式标签页" : "新标签页", Toast.LENGTH_SHORT).show();
    }

    private void showTabs() {
        final List<String> tabs = Store.tabs(this);
        String[] items = new String[tabs.size() + 1];
        for (int i = 0; i < tabs.size(); i++) {
            String[] p = tabs.get(i).split("\t", 2);
            items[i] = (i == currentTab ? "● " : "○ ")
                    + (p.length > 1 && !p[1].isEmpty() ? p[1] + "\n" : "")
                    + displayUrl(p[0]);
        }
        items[tabs.size()] = "＋ 打开新的标签页";
        dlg().setTitle("标签页（长按关闭当前）")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == tabs.size()) { newTab(HOME, false); return; }
                        currentTab = which;
                        loadUrl(tabs.get(which).split("\t", 2)[0]);
                    }
                })
                .setNeutralButton("关闭当前标签", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        List<String> t = Store.tabs(MainActivity.this);
                        if (t.size() > 1) {
                            t.remove(currentTab);
                            Store.writeTabs(MainActivity.this, t);
                            currentTab = Math.max(0, currentTab - 1);
                            loadUrl(t.get(currentTab).split("\t", 2)[0]);
                        } else Toast.makeText(MainActivity.this, "只剩一个标签",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null).show();
    }

    // ---------------------------------------------------------- 谷歌式菜单 sheet

    private void closeOverlay() {
        if (overlay != null) { root.removeView(overlay); overlay = null; }
    }

    private FrameLayout dimOverlay() {
        closeOverlay();
        FrameLayout dim = new FrameLayout(this);
        dim.setBackgroundColor(0x66000000);
        dim.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); }
        });
        root.addView(dim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        overlay = dim;
        return dim;
    }

    private void showMenu() {
        FrameLayout dim = dimOverlay();
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SHEET);
        bg.setCornerRadii(new float[]{dp(24), dp(24), 0, 0, 0, 0, dp(24), dp(24)});
        sheet.setBackground(bg);
        sheet.setPadding(dp(14), dp(14), dp(14), dp(20));
        sheet.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { /* 点 sheet 内不关 */ }
        });

        // 顶部 5 圆钮：后退 前进 星 下载 刷新
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER);
        top.addView(circleBtn("back", new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); Engine.fgBack(); }
        }));
        top.addView(circleBtn("forward", new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); Engine.fgForward(); }
        }));
        top.addView(circleBtn(
                Store.isBookmarked(this, Engine.lastUrl()) ? "starfill" : "star",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        boolean added = Store.toggleBookmark(MainActivity.this,
                                Engine.lastUrl(), Engine.lastTitle());
                        Toast.makeText(MainActivity.this,
                                added ? "已加入书签" : "已取消书签",
                                Toast.LENGTH_SHORT).show();
                        closeOverlay();
                    }
                }));
        top.addView(circleBtn("download", new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); downloadPage(); }
        }));
        top.addView(circleBtn("refresh", new View.OnClickListener() {
            public void onClick(View v) {
                closeOverlay(); injectedForUrl = ""; Engine.fgReload();
            }
        }));
        sheet.addView(top);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(8), 0, 0);
        scroll.addView(list);
        sheet.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        addMenu(list, "tab", "打开新的标签页", new Runnable() {
            public void run() { newTab(HOME, false); } });
        addMenu(list, "incognito", "打开新的无痕式标签页", new Runnable() {
            public void run() { newTab(HOME, true); } });
        addMenu(list, "group", "添加到新标签页组", new Runnable() {
            public void run() { tabGroup(); } });
        addDivider(list);
        addMenu(list, "history", "历史记录", new Runnable() {
            public void run() { showHistory(); } });
        addMenu(list, "trash", "删除浏览数据", new Runnable() {
            public void run() { deleteData(); } });
        addMenu(list, "site", "网站控件", new Runnable() {
            public void run() { showSiteControls(); } });
        addDivider(list);
        addMenu(list, "download", "下载内容", new Runnable() {
            public void run() { showDownloads(); } });
        addMenu(list, "star", "书签", new Runnable() {
            public void run() { showBookmarks(); } });
        addMenu(list, "recent", "最近访问的标签页", new Runnable() {
            public void run() { showHistory(); } });
        addDivider(list);
        addMenu(list, "share", "分享…", new Runnable() {
            public void run() { share(); } });
        addMenu(list, "find", "在网页中查找", new Runnable() {
            public void run() { findInPage(); } });
        addMenu(list, "translate", "翻译…", new Runnable() {
            public void run() { translatePage(); } });
        addMenu(list, "reader", "显示阅读模式", new Runnable() {
            public void run() { readingMode(); } });
        addMenu(list, "shortcut", "安装并创建快捷方式", new Runnable() {
            public void run() { createShortcut(); } });
        addMenu(list, "desktop", "桌面版网站" + (Engine.fgIsDesktop() ? "　☑" : "　☐"),
                new Runnable() {
                    public void run() {
                        boolean desk = !Engine.fgIsDesktop();
                        Engine.fgSetDesktop(MainActivity.this, desk);
                        injectedForUrl = "";
                        Toast.makeText(MainActivity.this,
                                desk ? "桌面版网站开" : "桌面版网站关",
                                Toast.LENGTH_SHORT).show();
                    }
                });
        addDivider(list);
        addMenu(list, "download", "嗅探音视频 / 图片下载", new Runnable() {
            public void run() { sniffMedia(); } });
        addMenu(list, "copy", "复制选中文字（自由复制）", new Runnable() {
            public void run() { copySelection(); } });
        addMenu(list, "scan", "扫码（摄像头 / 相册）", new Runnable() {
            public void run() { openScan(); } });
        addMenu(list, "plugin", "插件 / 油猴脚本", new Runnable() {
            public void run() { showScripts(); } });
        addMenu(list, "cookie", "Cookie（复制 / 导入）", new Runnable() {
            public void run() { showCookies(); } });
        addMenu(list, "key", "密码（保存 / 填充 / 管理）", new Runnable() {
            public void run() { showPasswords(); } });
        addMenu(list, "language", "语言", new Runnable() {
            public void run() { showLanguage(); } });
        addMenu(list, "settings", "设置", new Runnable() {
            public void run() { showLanguage(); } });
        addMenu(list, "collapse", "收起底栏（透明小圆点）", new Runnable() {
            public void run() { setBarCollapsed(true); } });

        int w = getWindow().getDecorView().getWidth();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                (int) (w * 0.78f), FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.RIGHT);
        lp.topMargin = dp(36); lp.bottomMargin = dp(8); lp.rightMargin = dp(6);
        dim.addView(sheet, lp);
    }

    private FrameLayout circleBtn(String kind, View.OnClickListener l) {
        FrameLayout b = new FrameLayout(this);
        b.setBackground(rounded(CIRCLE, 24));
        b.addView(new IconView(this, kind),
                new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        lp.leftMargin = dp(5); lp.rightMargin = dp(5);
        b.setLayoutParams(lp);
        return b;
    }

    private void addMenu(LinearLayout list, String icon, String label,
            final Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(13), dp(6), dp(13));
        IconView ic = new IconView(this, icon);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        icLp.leftMargin = dp(8); icLp.rightMargin = dp(16);
        ic.setLayoutParams(icLp);
        row.addView(ic);
        TextView tx = new TextView(this);
        tx.setText(label);
        tx.setTextSize(16);
        tx.setTextColor(INK);
        row.addView(tx);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); action.run(); }
        });
        list.addView(row);
    }

    private void addDivider(LinearLayout list) {
        View d = new View(this);
        d.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(6); lp.bottomMargin = dp(6);
        lp.leftMargin = dp(10); lp.rightMargin = dp(10);
        list.addView(d, lp);
    }

    // ---------------------------------------------------------- 菜单功能

    private void tabGroup() {
        LinearLayout form = formLayout();
        final EditText name = field(form, "标签页组名称", "我的组", false);
        dlg().setTitle("添加到新标签页组").setView(scroll(form))
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Store.putStr(MainActivity.this, "tab_group",
                                name.getText().toString());
                        Toast.makeText(MainActivity.this,
                                "已加入组：" + name.getText(), Toast.LENGTH_SHORT).show();
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void deleteData() {
        dlg().setTitle("删除浏览数据")
                .setItems(new String[]{"历史记录", "Cookie 和网站数据",
                        "缓存的图片和文件", "全部删除"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                if (w == 0 || w == 3) Engine.fgClearHistory(MainActivity.this);
                                if (w == 1 || w == 3) clearCookies();
                                if (w == 2 || w == 3) {
                                    Engine.fgEval("(function(){try{localStorage.clear();"
                                            + "sessionStorage.clear();}catch(e){}return 1;})()");
                                }
                                Toast.makeText(MainActivity.this, "已删除",
                                        Toast.LENGTH_SHORT).show();
                            }
                        }).show();
    }

    private void downloadPage() {
        Engine.fgEval("(function(){return document.documentElement.outerHTML.slice(0,2000000);})()",
                new ValueCallback<String>() {
                    public void onReceiveValue(String v) {
                        try {
                            File dir = new File(getExternalFilesDir(null), "Downloads");
                            dir.mkdirs();
                            String name = host().replaceAll("[^A-Za-z0-9.-]", "_")
                                    + "-" + System.currentTimeMillis() + ".html";
                            FileOutputStream fos = new FileOutputStream(new File(dir, name));
                            fos.write((v == null ? "" : v).getBytes("UTF-8"));
                            fos.close();
                            Toast.makeText(MainActivity.this,
                                    "已下载：" + name, Toast.LENGTH_LONG).show();
                        } catch (Throwable t) {
                            Toast.makeText(MainActivity.this,
                                    "下载失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                });
    }

    private void showDownloads() {
        File dir = new File(getExternalFilesDir(null), "Downloads");
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            Toast.makeText(this, "暂无下载内容", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[files.length];
        for (int i = 0; i < files.length; i++)
            items[i] = files[i].getName() + "（" + (files[i].length() / 1024) + " KB）";
        dlg().setTitle("下载内容").setItems(items, null)
                .setNegativeButton("关闭", null).show();
    }

    private void showBookmarks() {
        final List<String> list = Store.bookmarks(this);
        if (list.isEmpty()) {
            Toast.makeText(this, "暂无书签，菜单顶部点 ☆ 添加", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            String[] p = list.get(i).split("\t", 2);
            items[i] = (p.length > 1 && !p[1].isEmpty() ? p[1] + "\n" : "")
                    + displayUrl(p[0]);
        }
        dlg().setTitle("书签")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        loadUrl(list.get(w).split("\t", 2)[0]);
                    }
                }).setNegativeButton("关闭", null).show();
    }

    private void share() {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, Engine.lastTitle());
        i.putExtra(Intent.EXTRA_TEXT, Engine.lastUrl());
        startActivity(Intent.createChooser(i, "分享…"));
    }

    private void findInPage() {
        LinearLayout form = formLayout();
        final EditText q = field(form, "在网页中查找", "", false);
        dlg().setTitle("在网页中查找").setView(scroll(form))
                .setPositiveButton("查找", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String js = "(function(){var t=" + JSONObject.quote(
                                q.getText().toString()) + ";"
                                + "var n=(document.body.innerText.split(t).length-1);"
                                + "window.find(t);return n;})()";
                        Engine.fgEval(js, new ValueCallback<String>() {
                            public void onReceiveValue(String v) {
                                Toast.makeText(MainActivity.this,
                                        "找到 " + v + " 处", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void translatePage() {
        String tl = Store.getStr(this, "translate_to", "zh-CN");
        String url = "https://translate.google.com/translate?sl=auto&tl=" + tl
                + "&u=" + Uri.encode(Engine.lastUrl());
        loadUrl(url);
    }

    private void readingMode() {
        String js = "(function(){if(document.getElementById('muse-reader'))"
                + "{document.getElementById('muse-reader').remove();return 'off';}"
                + "var t=document.body.innerText;"
                + "var d=document.createElement('div');d.id='muse-reader';"
                + "d.style.cssText='position:fixed;inset:0;overflow:auto;background:#fff;"
                + "color:#202124;padding:24px;font-size:18px;line-height:1.8;z-index:999999;"
                + "white-space:pre-wrap';d.textContent=t;"
                + "d.onclick=function(){d.remove();};document.body.appendChild(d);"
                + "return 'on';})()";
        Engine.fgEval(js);
        Toast.makeText(this, "阅读模式（点页面退出）", Toast.LENGTH_SHORT).show();
    }

    private void createShortcut() {
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm != null && sm.isRequestPinShortcutSupported()) {
                Intent i = new Intent(this, MainActivity.class);
                i.setAction(Intent.ACTION_VIEW);
                i.putExtra("url", Engine.lastUrl());
                ShortcutInfo info = new ShortcutInfo.Builder(this,
                        "site-" + host().hashCode())
                        .setShortLabel(host())
                        .setIcon(Icon.createWithResource(this,
                                android.R.drawable.ic_dialog_info))
                        .setIntent(i).build();
                sm.requestPinShortcut(info, null);
            } else {
                copyText(Engine.lastUrl());
                Toast.makeText(this, "不支持快捷方式，链接已复制",
                        Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "创建失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------- 网站控件 / Cookie sheet

    private void showSiteControls() {
        FrameLayout dim = dimOverlay();
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SHEET);
        bg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        sheet.setBackground(bg);
        sheet.setPadding(dp(20), dp(16), dp(20), dp(28));
        sheet.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { }
        });

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView site = new TextView(this);
        site.setText(host());
        site.setTextSize(19);
        site.setTextColor(INK);
        IconView siteIc = new IconView(this, "language");
        LinearLayout.LayoutParams siteIcLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        siteIcLp.rightMargin = dp(10);
        head.addView(siteIc, siteIcLp);
        head.addView(site, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        IconView x = new IconView(this, "close");
        x.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
        x.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); }
        });
        head.addView(x);
        sheet.addView(head);

        TextView title = new TextView(this);
        title.setText("Cookie 和网站数据");
        title.setTextSize(19);
        title.setTextColor(INK);
        title.setPadding(0, dp(22), 0, dp(14));
        sheet.addView(title);

        TextView desc = new TextView(this);
        desc.setText("网站会使用 Cookie 和其他数据来记住您，以便帮您登录或向您展示"
                + "个性化广告等。如需管理所有网站的 Cookie，请前往设置。");
        desc.setTextSize(15);
        desc.setTextColor(SUB);
        desc.setLineSpacing(0, 1.4f);
        sheet.addView(desc);

        LinearLayout foot = new LinearLayout(this);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        foot.setPadding(0, dp(26), 0, 0);
        final TextView size = new TextView(this);
        size.setText("已存储 … 数据");
        size.setTextSize(16);
        size.setTextColor(INK);
        IconView dbIc = new IconView(this, "database");
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        dbLp.rightMargin = dp(12);
        foot.addView(dbIc, dbLp);
        foot.addView(size, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        IconView trash = new IconView(this, "trash");
        trash.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
        trash.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                clearCookies();
                closeOverlay();
            }
        });
        foot.addView(trash);
        sheet.addView(foot);

        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(18), 0, 0);
        actions.addView(sheetBtn("查看 / 复制", new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); viewCookies(); }
        }));
        actions.addView(sheetBtn("导入 Cookie", new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); importCookies(); }
        }));
        sheet.addView(actions);

        Engine.fgEval("(function(){var n=document.cookie.length;"
                + "try{for(var i=0;i<localStorage.length;i++){"
                + "var k=localStorage.key(i);n+=k.length+(localStorage.getItem(k)||'').length;}}"
                + "catch(e){}return n;})()",
                new ValueCallback<String>() {
                    public void onReceiveValue(String v) {
                        try {
                            double kb = Double.parseDouble(v) / 1024.0;
                            size.setText("已存储 "
                                    + String.format("%.2f MB", kb / 1024.0) + " 数据");
                        } catch (Throwable ignored) {
                            size.setText("已存储未知数据");
                        }
                    }
                });

        dim.addView(sheet, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    }

    private TextView sheetBtn(String label, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTextColor(INK);
        b.setGravity(Gravity.CENTER);
        b.setBackground(rounded(PILL, 20));
        b.setPadding(dp(16), dp(9), dp(16), dp(9));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    // ---------------------------------------------------------- 语言页（照截图）

    private void showLanguage() {
        FrameLayout dim = dimOverlay();
        dim.setBackgroundColor(0xFF2B2622);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(14), dp(10), dp(14), dp(14));
        page.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { }
        });

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = new TextView(this);
        back.setText("←"); back.setTextSize(22); back.setTextColor(INK);
        back.setPadding(dp(6), dp(8), dp(18), dp(8));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { closeOverlay(); }
        });
        head.addView(back);
        TextView title = new TextView(this);
        title.setText("语言"); title.setTextSize(21); title.setTextColor(INK);
        head.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView help = new TextView(this);
        help.setText("?"); help.setTextSize(18); help.setTextColor(INK);
        head.addView(help);
        page.addView(head);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        page.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        final String[][] langs = {
                {"中文（简体中文）", "", "zh-CN"},
                {"中文（繁体中文）", "中文（繁體中文）", "zh-TW"},
                {"英语", "English", "en"},
                {"英语（美国）", "English (United States)", "en-US"},
                {"日语", "日本語", "ja"},
                {"韩语", "한국어", "ko"},
                {"俄语", "Русский", "ru"},
        };
        LinearLayout card = cardLayout();
        String cur = Store.getStr(this, "translate_to", "zh-CN");
        for (int i = 0; i < langs.length; i++) {
            final String[] lang = langs[i];
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(18), dp(14), dp(10), dp(14));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView main = new TextView(this);
            main.setText(lang[0] + (lang[2].equals(cur) ? "　✓" : ""));
            main.setTextSize(16); main.setTextColor(INK);
            texts.addView(main);
            if (!lang[1].isEmpty()) {
                TextView sub = new TextView(this);
                sub.setText(lang[1]); sub.setTextSize(14); sub.setTextColor(SUB);
                texts.addView(sub);
            }
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView dots = new TextView(this);
            dots.setText("⋮"); dots.setTextSize(18); dots.setTextColor(INK);
            row.addView(dots);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    Store.putStr(MainActivity.this, "translate_to", lang[2]);
                    Toast.makeText(MainActivity.this,
                            "翻译成：" + lang[0], Toast.LENGTH_SHORT).show();
                    closeOverlay(); showLanguage();
                }
            });
            card.addView(row);
            if (i < langs.length - 1) card.addView(thinLine());
        }
        card.addView(thinLine());
        TextView add = new TextView(this);
        add.setText("＋　　添加语言");
        add.setTextSize(16); add.setTextColor(0xFFE8DCC8);
        add.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.addView(add);
        list.addView(card);

        list.addView(sectionLabel("翻译设置"));
        LinearLayout card2 = cardLayout();
        LinearLayout row2 = new LinearLayout(this);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(dp(18), dp(16), dp(18), dp(16));
        TextView t2 = new TextView(this);
        t2.setText("询问是否要在其他语言的网页上显示\nGoogle 翻译");
        t2.setTextSize(15); t2.setTextColor(INK);
        t2.setLineSpacing(0, 1.35f);
        row2.addView(t2, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(Store.getBool(this, "ask_translate", true));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton
                .OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean c) {
                Store.putBool(MainActivity.this, "ask_translate", c);
            }
        });
        row2.addView(sw);
        card2.addView(row2);
        list.addView(card2);

        list.addView(sectionLabel("高级"));
        LinearLayout card3 = cardLayout();
        card3.addView(langRow("翻译成所选语言", langName(cur)));
        card3.addView(thinLine());
        card3.addView(langRow("自动翻译以下语言", "日语, 英语"));
        card3.addView(thinLine());
        card3.addView(langRow("不询问是否翻译这些语言",
                "中文, 中文（简体中文）, 中文（繁体中文）"));
        list.addView(card3);

        dim.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private String langName(String code) {
        if ("zh-TW".equals(code)) return "中文（繁体中文）";
        if ("en".equals(code) || "en-US".equals(code)) return "英语";
        if ("ja".equals(code)) return "日语";
        if ("ko".equals(code)) return "韩语";
        if ("ru".equals(code)) return "俄语";
        return "中文（简体中文）";
    }

    private LinearLayout cardLayout() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(SHEET, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        c.setLayoutParams(lp);
        return c;
    }

    private View thinLine() {
        View d = new View(this);
        d.setBackgroundColor(LINE);
        d.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        return d;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(SUB);
        t.setPadding(dp(4), dp(22), 0, dp(2));
        return t;
    }

    private LinearLayout langRow(String main, String sub) {
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(18), dp(14), dp(18), dp(14));
        TextView a = new TextView(this);
        a.setText(main); a.setTextSize(16); a.setTextColor(INK);
        texts.addView(a);
        TextView b = new TextView(this);
        b.setText(sub); b.setTextSize(14); b.setTextColor(SUB);
        texts.addView(b);
        return texts;
    }

    // ---------------------------------------------------------- 历史 / 扫码 / 油猴 / Cookie / 密码

    private AlertDialog.Builder dlg() {
        return new AlertDialog.Builder(this,
                android.R.style.Theme_Material_Dialog_Alert);
    }

    private void showHistory() {
        final List<String> lines = Engine.historyLines(this);
        if (lines.isEmpty()) {
            Toast.makeText(this, "暂无历史记录", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] items = new String[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            String[] parts = lines.get(i).split("\t", 2);
            items[i] = (parts.length > 1 && !parts[1].isEmpty()
                    ? parts[1] + "\n" : "") + displayUrl(parts[0]);
        }
        dlg().setTitle("历史记录")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        loadUrl(lines.get(which).split("\t", 2)[0]);
                    }
                })
                .setNeutralButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        Engine.fgClearHistory(MainActivity.this);
                        Toast.makeText(MainActivity.this, "历史已清空",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null).show();
    }

    private void openScan() {
        startActivityForResult(new Intent(this, ScanActivity.class), 10);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 10 || res != RESULT_OK || data == null) return;
        String text = data.getStringExtra("scan_result");
        if (text == null || text.isEmpty()) return;
        if (text.startsWith("http://") || text.startsWith("https://")) {
            loadUrl(text);
            Toast.makeText(this, "已打开扫码链接", Toast.LENGTH_SHORT).show();
        } else {
            copyText(text);
            dlg().setTitle("扫码结果（已复制）").setMessage(text)
                    .setPositiveButton("好", null).show();
        }
    }

    /** 文字自由复制：解除 user-select 禁选、长按菜单、copy/selectstart 拦截。 */
    private void injectFreeCopy() {
        Engine.fgEval("(function(){try{"
            + "var st=document.getElementById('muse-free-copy');"
            + "if(!st){st=document.createElement('style');st.id='muse-free-copy';"
            + "st.textContent='*{-webkit-user-select:text!important;user-select:text!important;"
            + "-webkit-touch-callout:default!important}';"
            + "(document.head||document.documentElement).appendChild(st);}"
            + "document.oncopy=null;document.oncut=null;document.oncontextmenu=null;"
            + "document.onselectstart=null;"
            + "if(!window.__museFreeCopy){window.__museFreeCopy=1;"
            + "['copy','cut','contextmenu','selectstart'].forEach(function(t){"
            + "document.addEventListener(t,function(e){e.stopPropagation();},true);});}"
            + "}catch(e){}return 1;})()");
    }

    private void copySelection() {
        injectFreeCopy();
        Engine.fgEval("(function(){var s=window.getSelection?String(window.getSelection()):'';"
            + "return s;})()", new ValueCallback<String>() {
            public void onReceiveValue(String v) {
                if (v != null && !v.trim().isEmpty()) {
                    copyText(v);
                    Toast.makeText(MainActivity.this,
                            "已复制 " + v.length() + " 字", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "先长按选中文字，再点复制；禁选已解除",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    /** 嗅探当前页音视频/图片：video/audio/img/source/链接 + performance 资源记录。 */
    private void sniffMedia() {
        String js = "(function(){var out=[],seen={};"
            + "function add(u,t){if(!u)return;try{u=new URL(u,location.href).href;}catch(e){return;}"
            + "if(!/^https?:/.test(u)||seen[u])return;seen[u]=1;out.push({url:u,type:t});}"
            + "document.querySelectorAll('video,audio').forEach(function(e){"
            + "add(e.currentSrc||e.src,e.tagName.toLowerCase());"
            + "e.querySelectorAll('source').forEach(function(s){add(s.src,e.tagName.toLowerCase());});});"
            + "document.querySelectorAll('img').forEach(function(e){add(e.currentSrc||e.src,'image');});"
            + "document.querySelectorAll('a[href]').forEach(function(e){"
            + "if(/\\.(mp4|webm|mov|m4v|mp3|m4a|aac|ogg|wav|flac|m3u8|jpg|jpeg|png|webp|gif|avif)(\\?|#|$)/i.test(e.href))add(e.href,'link');});"
            + "try{performance.getEntriesByType('resource').forEach(function(r){"
            + "if(/\\.(mp4|webm|mov|m4v|mp3|m4a|aac|ogg|wav|flac|m3u8|jpg|jpeg|png|webp|gif|avif)(\\?|#|$)/i.test(r.name))add(r.name,'resource');});}catch(e){}"
            + "return JSON.stringify(out.slice(0,200));})()";
        Engine.fgEval(js, new ValueCallback<String>() {
            public void onReceiveValue(String v) {
                try {
                    JSONArray arr = new JSONArray(v == null ? "[]" : v);
                    if (arr.length() == 0) {
                        Toast.makeText(MainActivity.this,
                                "没嗅探到音视频/图片，先播放或滚动加载再试",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    final String[] urls = new String[arr.length()];
                    String[] items = new String[arr.length()];
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        urls[i] = o.optString("url");
                        String name = urls[i];
                        int q = name.indexOf('?'); if (q > 0) name = name.substring(0, q);
                        int sl = name.lastIndexOf('/');
                        if (sl >= 0 && sl < name.length() - 1) name = name.substring(sl + 1);
                        try { name = java.net.URLDecoder.decode(name, "UTF-8"); }
                        catch (Throwable ignored) {}
                        if (name.length() > 48) name = name.substring(0, 48) + "…";
                        items[i] = o.optString("type") + " · " + name
                                + (urls[i].contains(".m3u8") ? "（流媒体清单）" : "");
                    }
                    dlg().setTitle("嗅探到 " + arr.length() + " 个，点选下载")
                        .setItems(items, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, final int w) {
                                dlg().setTitle("媒体文件")
                                    .setItems(new String[]{"下载", "复制链接", "打开"},
                                        new DialogInterface.OnClickListener() {
                                            public void onClick(DialogInterface dd, int a) {
                                                if (a == 0) {
                                                    Engine.fgStartDownload(urls[w]);
                                                    Toast.makeText(MainActivity.this,
                                                            "开始下载，完成后提示",
                                                            Toast.LENGTH_SHORT).show();
                                                } else if (a == 1) {
                                                    copyText(urls[w]);
                                                    Toast.makeText(MainActivity.this,
                                                            "链接已复制", Toast.LENGTH_SHORT).show();
                                                } else loadUrl(urls[w]);
                                            }
                                        }).show();
                            }
                        }).setNegativeButton("关闭", null).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this,
                            "嗅探失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void injectScripts(String url) {
        injectFreeCopy();
        for (Store.Script s : Store.scripts(this)) {
            if (!Store.matches(s, url)) continue;
            String js = "(function(){try{var unsafeWindow=window;"
                    + "var GM_addStyle=function(css){var st=document.createElement('style');"
                    + "st.textContent=css;document.head.appendChild(st);};"
                    + "var GM_log=function(m){console.log('[油猴]',m);};"
                    + s.code
                    + "}catch(e){console.log('[油猴错误]',e);}})()";
            Engine.fgEval(js);
        }
    }

    private void showScripts() {
        final List<Store.Script> list = Store.scripts(this);
        String[] items = new String[list.size() + 1];
        items[0] = "＋ 新建脚本（粘贴油猴代码）";
        for (int i = 0; i < list.size(); i++) {
            Store.Script s = list.get(i);
            items[i + 1] = (s.enabled ? "开 · " : "关 · ") + s.name
                    + "（" + s.match + "）";
        }
        dlg().setTitle("插件 / 油猴脚本")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) editScript(null, -1);
                        else scriptActions(list, which - 1);
                    }
                }).setNegativeButton("关闭", null).show();
    }

    private void scriptActions(final List<Store.Script> list, final int index) {
        final Store.Script s = list.get(index);
        dlg().setTitle(s.name)
                .setItems(new String[]{s.enabled ? "停用" : "启用", "编辑", "删除"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                if (which == 0) {
                                    s.enabled = !s.enabled;
                                    Store.writeScripts(MainActivity.this, list);
                                    injectedForUrl = "";
                                    Toast.makeText(MainActivity.this,
                                            s.enabled ? "已启用，刷新生效" : "已停用",
                                            Toast.LENGTH_SHORT).show();
                                } else if (which == 1) editScript(s, index);
                                else {
                                    list.remove(index);
                                    Store.writeScripts(MainActivity.this, list);
                                    Toast.makeText(MainActivity.this, "已删除",
                                            Toast.LENGTH_SHORT).show();
                                }
                            }
                        }).show();
    }

    private void editScript(final Store.Script existing, final int index) {
        LinearLayout form = formLayout();
        final EditText name = field(form, "名称", existing == null ? "" : existing.name, false);
        final EditText match = field(form, "匹配（* 全部，或网址包含的字）",
                existing == null ? "*" : existing.match, false);
        final EditText code = field(form, "油猴代码",
                existing == null ? "// GM_addStyle('body{font-size:18px}');" : existing.code,
                false);
        code.setMinLines(6);
        code.setGravity(Gravity.TOP);
        dlg().setTitle(existing == null ? "新建脚本" : "编辑脚本")
                .setView(scroll(form))
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        List<Store.Script> list = Store.scripts(MainActivity.this);
                        Store.Script s = existing == null ? new Store.Script() : list.get(index);
                        s.name = name.getText().toString().trim();
                        if (s.name.isEmpty()) s.name = "未命名脚本";
                        s.match = match.getText().toString().trim();
                        if (s.match.isEmpty()) s.match = "*";
                        s.code = stripUserScriptHeader(code.getText().toString());
                        s.enabled = true;
                        if (existing == null) list.add(0, s);
                        Store.writeScripts(MainActivity.this, list);
                        injectedForUrl = "";
                        Toast.makeText(MainActivity.this, "脚本已保存，刷新生效",
                                Toast.LENGTH_SHORT).show();
                    }
                }).setNegativeButton("取消", null).show();
    }

    private String stripUserScriptHeader(String code) {
        int end = code.indexOf("==/UserScript==");
        if (end >= 0) {
            int nl = code.indexOf('\n', end);
            if (nl >= 0) return code.substring(nl + 1);
        }
        return code;
    }

    private void showCookies() {
        dlg().setTitle("Cookie · " + host())
                .setItems(new String[]{"查看 / 复制当前 Cookie", "导入 Cookie",
                        "清除当前站 Cookie"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                if (which == 0) viewCookies();
                                else if (which == 1) importCookies();
                                else clearCookies();
                            }
                        }).show();
    }

    private void viewCookies() {
        Engine.fgGetCookies(Engine.lastUrl(), new ValueCallback<String>() {
            public void onReceiveValue(String v) {
                final String cookie = v == null ? "" : v;
                dlg().setTitle("当前 Cookie（完整，含 HttpOnly）")
                        .setMessage(cookie.isEmpty()
                                ? "无"
                                : cookie)
                        .setPositiveButton("复制", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                copyText(cookie);
                                Toast.makeText(MainActivity.this, "Cookie 已复制",
                                        Toast.LENGTH_SHORT).show();
                            }
                        }).setNegativeButton("关闭", null).show();
            }
        });
    }

    private void importCookies() {
        LinearLayout form = formLayout();
        final EditText input = field(form, "粘贴 name=value; name2=value2", "", false);
        input.setMinLines(4);
        input.setGravity(Gravity.TOP);
        dlg().setTitle("导入 Cookie 到 " + host()).setView(scroll(form))
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        int n = 0;
                        for (String pair : input.getText().toString().split(";")) {
                            int eq = pair.indexOf('=');
                            if (eq <= 0) continue;
                            String name = pair.substring(0, eq).trim();
                            String value = pair.substring(eq + 1).trim();
                            if (name.isEmpty()) continue;
                            Engine.fgSetCookie(Engine.lastUrl(), name, value);
                            n++;
                        }
                        Toast.makeText(MainActivity.this,
                                n > 0 ? "已导入 " + n + " 条，刷新生效" : "没识别到 Cookie",
                                Toast.LENGTH_SHORT).show();
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void clearCookies() {
        Engine.fgEval("(function(){var ks=document.cookie.split(';');"
                + "for(var i=0;i<ks.length;i++){var n=ks[i].split('=')[0].trim();"
                + "if(n)document.cookie=n+'=;expires=Thu, 01 Jan 1970 00:00:00 GMT;path=/';}"
                + "try{localStorage.clear();sessionStorage.clear();}catch(e){}"
                + "return ks.length;})()",
                new ValueCallback<String>() {
                    public void onReceiveValue(String v) {
                        Engine.fgFlushCookies();
                        Toast.makeText(MainActivity.this,
                                "Cookie 和网站数据已清除", Toast.LENGTH_SHORT).show();
                    }
                });
    }

    private void showPasswords() {
        dlg().setTitle("密码 · " + host())
                .setItems(new String[]{"保存当前页填好的账号密码", "填充已存密码",
                        "手动添加", "管理已存密码"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                if (which == 0) capturePassword();
                                else if (which == 1) fillPassword();
                                else if (which == 2) addPassword();
                                else managePasswords();
                            }
                        }).show();
    }

    private String host() {
        try {
            String h = Uri.parse(Engine.lastUrl()).getHost();
            return h == null ? "" : h;
        } catch (Throwable t) { return ""; }
    }

    private void capturePassword() {
        String js = "(function(){var p=document.querySelector('input[type=password]');"
                + "var u='';var ins=document.querySelectorAll('input');"
                + "for(var i=0;i<ins.length;i++){var t=(ins[i].type||'').toLowerCase();"
                + "if((t==='text'||t==='email'||t==='tel'||t==='number')"
                + "&&ins[i].value){u=ins[i].value;}}"
                + "return JSON.stringify({user:u,pass:p?p.value:''});})()";
        Engine.fgEval(js, new ValueCallback<String>() {
            public void onReceiveValue(String v) {
                try {
                    JSONObject o = new JSONObject(v);
                    String pass = o.optString("pass");
                    if (pass.isEmpty()) {
                        Toast.makeText(MainActivity.this,
                                "当前页没填密码，先填好再保存", Toast.LENGTH_LONG).show();
                        return;
                    }
                    Store.saveCredential(MainActivity.this, host(),
                            o.optString("user"), pass);
                    Toast.makeText(MainActivity.this,
                            "密码已加密保存（" + host() + "）", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "保存失败：" + t.getMessage(),
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void fillPassword() {
        Store.Credential c = Store.credentialForHost(this, host());
        if (c == null) {
            Toast.makeText(this, "这个站还没存密码", Toast.LENGTH_SHORT).show();
            return;
        }
        String js = "(function(){function set(el,v){if(!el)return;"
                + "var s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,"
                + "'value').set;s.call(el,v);"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));}"
                + "var p=document.querySelector('input[type=password]');set(p,"
                + JSONObject.quote(c.pass) + ");"
                + "var ins=document.querySelectorAll('input');"
                + "for(var i=0;i<ins.length;i++){var t=(ins[i].type||'').toLowerCase();"
                + "if(t==='text'||t==='email'||t==='tel'||t==='number')"
                + "{set(ins[i]," + JSONObject.quote(c.user) + ");break;}}"
                + "return 'ok';})()";
        Engine.fgEval(js);
        Toast.makeText(this, "已填充，点登录即可", Toast.LENGTH_SHORT).show();
    }

    private void addPassword() {
        LinearLayout form = formLayout();
        final EditText site = field(form, "网站域名", host(), false);
        final EditText user = field(form, "账号", "", false);
        final EditText pass = field(form, "密码", "", true);
        dlg().setTitle("手动添加密码").setView(scroll(form))
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        try {
                            Store.saveCredential(MainActivity.this,
                                    site.getText().toString().trim(),
                                    user.getText().toString().trim(),
                                    pass.getText().toString());
                            Toast.makeText(MainActivity.this, "密码已加密保存",
                                    Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) {
                            Toast.makeText(MainActivity.this,
                                    "保存失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void managePasswords() {
        final List<Store.Credential> list = Store.credentials(this);
        if (list.isEmpty()) {
            Toast.makeText(this, "还没存密码", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++)
            items[i] = list.get(i).host + " · " + list.get(i).user;
        dlg().setTitle("已存密码")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, final int which) {
                        dlg().setTitle(list.get(which).host)
                                .setItems(new String[]{"复制账号", "复制密码", "删除"},
                                        new DialogInterface.OnClickListener() {
                                            public void onClick(DialogInterface dd, int w) {
                                                if (w == 0) copyText(list.get(which).user);
                                                else if (w == 1) copyText(list.get(which).pass);
                                                else Store.deleteCredential(
                                                        MainActivity.this, which);
                                                Toast.makeText(MainActivity.this,
                                                        w == 2 ? "已删除" : "已复制",
                                                        Toast.LENGTH_SHORT).show();
                                            }
                                        }).show();
                    }
                }).setNegativeButton("关闭", null).show();
    }

    // ---------------------------------------------------------- 小工具

    private LinearLayout formLayout() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(4));
        return form;
    }

    private ScrollView scroll(View v) {
        ScrollView s = new ScrollView(this);
        s.addView(v);
        return s;
    }

    private EditText field(LinearLayout form, String hint, String value,
            boolean password) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextSize(12);
        label.setTextColor(SUB);
        label.setPadding(0, dp(10), 0, dp(2));
        form.addView(label);
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextSize(14);
        e.setTextColor(INK);
        e.setBackground(rounded(PILL, 10));
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        if (password) {
            e.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        form.addView(e);
        return e;
    }

    private void copyText(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("muse", text));
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------------------------------------------------- 小圆点 + 统一图标

    private View makeDot() {
        View dot = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x553D3630); // 透明
        bg.setStroke(dp(1), 0x99F5EFE9);
        dot.setBackground(bg);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(28), dp(28),
                Gravity.BOTTOM | Gravity.RIGHT);
        lp.rightMargin = dp(16);
        lp.bottomMargin = dp(16); // 全屏时悬浮右下角
        dot.setLayoutParams(lp);
        dot.setVisibility(View.GONE);
        dot.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY, startX, startY;
            boolean moved;
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY();
                        startX = v.getX(); startY = v.getY(); moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (Math.abs(dx) + Math.abs(dy) > dp(6)) moved = true;
                        if (moved) {
                            float nx = Math.max(0, Math.min(root.getWidth() - v.getWidth(), startX + dx));
                            float ny = Math.max(0, Math.min(root.getHeight() - v.getHeight(), startY + dy));
                            v.setX(nx); v.setY(ny);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!moved) setBarCollapsed(false);
                        else {
                            Store.putStr(MainActivity.this, "dot_x", String.valueOf(v.getX()));
                            Store.putStr(MainActivity.this, "dot_y", String.valueOf(v.getY()));
                        }
                        return true;
                    default: return true;
                }
            }
        });
        return dot;
    }

    private void setBarCollapsed(boolean collapsed) {
        if (barView == null || dotView == null) return;
        barView.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        dotView.setVisibility(collapsed ? View.VISIBLE : View.GONE);
        // 收起小圆点=网页全屏（底部 margin 0，无黑边）；展开底栏=底部留空 64dp 不挡网页。
        // 必须 setLayoutParams+requestLayout 触发 holder/Surface 按新高度重排，
        // 否则只改 margin 字段不生效、或 Surface 沿用旧高度被拉伸（比例不对）。
        if (holder != null && holderLp != null) {
            holderLp.bottomMargin = collapsed ? 0 : dp(64);
            holder.setLayoutParams(holderLp);
            holder.requestLayout();
            if (root != null) root.requestLayout();
            holder.post(new Runnable() {
                public void run() { Engine.fgInvalidate(); }
            });
        }
        Store.putStr(this, "bar_collapsed", collapsed ? "1" : "0");
        if (collapsed) {
            try {
                float x = Float.parseFloat(Store.getStr(this, "dot_x", "-1"));
                float y = Float.parseFloat(Store.getStr(this, "dot_y", "-1"));
                if (x >= 0 && y >= 0) { dotView.setX(x); dotView.setY(y); }
            } catch (Throwable ignored) {}
            Toast.makeText(this, "点小圆点展开底栏，可拖动", Toast.LENGTH_SHORT).show();
        }
    }

    /** 统一线条图标：同尺寸、同线宽、同颜色，不用 emoji/杂字形。 */
    private final class IconView extends View {
        private final String kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(Context ctx, String kind) {
            super(ctx);
            this.kind = kind;
            paint.setColor(INK);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            float u = Math.min(w, h) / 24f;
            paint.setStrokeWidth(Math.max(1.4f, 1.8f * u));
            Path p = new Path();
            // 坐标系 24x24
            java.util.function.BiConsumer<Float, Float> m = (x, y) -> p.moveTo(x * u, y * u);
            java.util.function.BiConsumer<Float, Float> l = (x, y) -> p.lineTo(x * u, y * u);
            switch (kind) {
                case "home": m.accept(4f,11f); l.accept(12f,4f); l.accept(20f,11f); m.accept(6f,10f); l.accept(6f,20f); l.accept(18f,20f); l.accept(18f,10f); break;
                case "more": fillDot(c,u,12,5); fillDot(c,u,12,12); fillDot(c,u,12,19); return;
                case "tune": case "site":
                    m.accept(4f,8f); l.accept(20f,8f); m.accept(4f,16f); l.accept(20f,16f);
                    c.drawCircle(9*u,8*u,2.2f*u,paint); c.drawCircle(15*u,16*u,2.2f*u,paint); break;
                case "back": m.accept(20f,12f); l.accept(5f,12f); m.accept(11f,6f); l.accept(5f,12f); l.accept(11f,18f); break;
                case "forward": m.accept(4f,12f); l.accept(19f,12f); m.accept(13f,6f); l.accept(19f,12f); l.accept(13f,18f); break;
                case "star": case "starfill": star(p,u); if ("starfill".equals(kind)) { paint.setStyle(Paint.Style.FILL); } break;
                case "download": m.accept(12f,4f); l.accept(12f,15f); m.accept(6f,10f); l.accept(12f,16f); l.accept(18f,10f); m.accept(5f,20f); l.accept(19f,20f); break;
                case "refresh": case "history":
                    c.drawArc(new RectF(5*u,5*u,19*u,19*u), -60, 300, false, paint);
                    m.accept(19f,4f); l.accept(19f,9f); l.accept(14f,9f);
                    if ("history".equals(kind)) { m.accept(12f,8f); l.accept(12f,12f); l.accept(15f,14f); } break;
                case "tab": rect(p,u,5,5,19,19); m.accept(12f,9f); l.accept(12f,15f); m.accept(9f,12f); l.accept(15f,12f); break;
                case "incognito": c.drawCircle(8*u,14*u,3.5f*u,paint); c.drawCircle(16*u,14*u,3.5f*u,paint); m.accept(11.5f,14f); l.accept(12.5f,14f); m.accept(4.5f,13f); l.accept(3f,9f); m.accept(19.5f,13f); l.accept(21f,9f); break;
                case "group": rect(p,u,4,4,11,11); rect(p,u,13,4,20,11); rect(p,u,4,13,11,20); rect(p,u,13,13,20,20); break;
                case "trash": m.accept(5f,7f); l.accept(19f,7f); m.accept(9f,7f); l.accept(9f,4f); l.accept(15f,4f); l.accept(15f,7f); m.accept(7f,7f); l.accept(8f,20f); l.accept(16f,20f); l.accept(17f,7f); m.accept(10f,11f); l.accept(10f,16f); m.accept(14f,11f); l.accept(14f,16f); break;
                case "bookmark": m.accept(7f,4f); l.accept(17f,4f); l.accept(17f,20f); l.accept(12f,16f); l.accept(7f,20f); p.close(); break;
                case "recent": case "desktop": rect(p,u,4,6,20,16); m.accept(9f,20f); l.accept(15f,20f); m.accept(12f,16f); l.accept(12f,20f); break;
                case "share": c.drawCircle(6*u,12*u,2.5f*u,paint); c.drawCircle(17*u,6*u,2.5f*u,paint); c.drawCircle(17*u,18*u,2.5f*u,paint); m.accept(8.2f,10.8f); l.accept(14.8f,7.2f); m.accept(8.2f,13.2f); l.accept(14.8f,16.8f); break;
                case "copy": rect(p,u,8,8,20,20); m.accept(16f,8f); l.accept(16f,4f); l.accept(4f,4f); l.accept(4f,16f); l.accept(8f,16f); break;
                case "find": c.drawCircle(10.5f*u,10.5f*u,6*u,paint); m.accept(15f,15f); l.accept(20f,20f); break;
                case "translate": rect(p,u,4,5,20,19); m.accept(8f,16f); l.accept(11f,9f); l.accept(14f,16f); m.accept(9.2f,13.5f); l.accept(12.8f,13.5f); break;
                case "reader": m.accept(5f,7f); l.accept(19f,7f); m.accept(5f,12f); l.accept(19f,12f); m.accept(5f,17f); l.accept(14f,17f); break;
                case "shortcut": m.accept(12f,4f); l.accept(12f,14f); m.accept(7f,9f); l.accept(12f,14f); l.accept(17f,9f); m.accept(6f,17f); l.accept(6f,20f); l.accept(18f,20f); l.accept(18f,17f); break;
                case "scan": m.accept(4f,8f); l.accept(4f,4f); l.accept(8f,4f); m.accept(16f,4f); l.accept(20f,4f); l.accept(20f,8f); m.accept(20f,16f); l.accept(20f,20f); l.accept(16f,20f); m.accept(8f,20f); l.accept(4f,20f); l.accept(4f,16f); m.accept(4f,12f); l.accept(20f,12f); break;
                case "plugin": rect(p,u,6,6,18,18); m.accept(10f,6f); l.accept(10f,3f); m.accept(14f,6f); l.accept(14f,3f); c.drawCircle(12*u,12*u,2f*u,paint); break;
                case "cookie": c.drawCircle(12*u,12*u,8*u,paint); fillDot(c,u,9,10); fillDot(c,u,14,9); fillDot(c,u,13,15); fillDot(c,u,9,15); return;
                case "key": c.drawCircle(8*u,14*u,4.5f*u,paint); m.accept(11.5f,10.5f); l.accept(20f,4f); m.accept(16f,7f); l.accept(19f,10f); break;
                case "language": c.drawCircle(12*u,12*u,8.5f*u,paint); m.accept(3.5f,12f); l.accept(20.5f,12f); c.drawArc(new RectF(8*u,3.5f*u,16*u,20.5f*u),0,360,false,paint); break;
                case "settings": c.drawCircle(12*u,12*u,3f*u,paint); for(int i=0;i<8;i++){double a=i*Math.PI/4; m.accept((float)(12+6*Math.cos(a)),(float)(12+6*Math.sin(a))); l.accept((float)(12+8.5*Math.cos(a)),(float)(12+8.5*Math.sin(a)));} break;
                case "collapse": c.drawCircle(12*u,12*u,3f*u,paint); c.drawCircle(12*u,12*u,8f*u,paint); break;
                case "close": m.accept(6f,6f); l.accept(18f,18f); m.accept(18f,6f); l.accept(6f,18f); break;
                case "database": c.drawOval(new RectF(5*u,4*u,19*u,9*u),paint); m.accept(5f,6.5f); l.accept(5f,17.5f); c.drawArc(new RectF(5*u,15*u,19*u,20*u),0,180,false,paint); m.accept(19f,6.5f); l.accept(19f,17.5f); c.drawArc(new RectF(5*u,9.5f*u,19*u,14.5f*u),0,180,false,paint); break;
                default: c.drawCircle(12*u,12*u,7*u,paint); break;
            }
            c.drawPath(p, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
        private void fillDot(Canvas c, float u, float x, float y) {
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(x*u, y*u, 1.7f*u, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
        private void rect(Path p, float u, float a, float b, float cc, float d) {
            p.addRoundRect(new RectF(a*u,b*u,cc*u,d*u), 2*u, 2*u, Path.Direction.CW);
        }
        private void star(Path p, float u) {
            for (int i = 0; i < 10; i++) {
                double a = -Math.PI/2 + i*Math.PI/5;
                float r = (i % 2 == 0) ? 8f : 3.4f;
                float x = (float)(12 + r*Math.cos(a))*u, y = (float)(12 + r*Math.sin(a))*u;
                if (i == 0) p.moveTo(x,y); else p.lineTo(x,y);
            }
            p.close();
        }
    }
}
