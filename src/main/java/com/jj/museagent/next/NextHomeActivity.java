package com.jj.museagent.next;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.jj.museagent.AgentNotificationListener;
import com.jj.museagent.AgentService;
import com.jj.museagent.MirrorUpdater;
import com.jj.museagent.Prefs;
import com.jj.museagent.PluginManager;
import com.jj.museagent.TailnetBridge;
import com.jj.museagent.VirtualDisplayManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Muse 助手唯一界面（0.6.6 简洁版）：底栏 首页 / 活动 / 设置，一套页面。
 * 首页只放状态 + 常用开关；部署/权限免密在设置页；连接/令牌/脚本/插件/日志
 * 在设置页点「管理员密码」直接输密码解锁（无隐藏手势），锁定回免密，
 * 解锁会话 10 分钟失效（LockManager 原机制）。原 MainActivity 只作跳转壳，
 * 不再有原版界面入口。旧类多走反射调用，功能与原版一致。
 */
public class NextHomeActivity extends Activity {

    // ---- 脚本保存策略契约（与 NextFeatures 对齐，见 docs/next-contracts.md）----
    // SharedPreferences "next_features" 键 "script_policy"：
    // approve=保存需批准（默认）/ free=直接保存 / deny=拒绝保存
    static final String POLICY_PREFS = "next_features";
    static final String POLICY_KEY = "script_policy";
    static final String POLICY_ASK = "approve"; // 每次询问（需批准，默认）
    static final String POLICY_AUTO = "free";   // 自动保存（直接保存）
    static final String POLICY_DENY = "deny";   // 禁止保存（拒绝保存）

    private static final int BG = 0xFFFFFFFF;
    private static final int CARD = 0xFFF6F6F8;
    private static final int INK = 0xFF111116;
    private static final int MUTED = 0xFF6E6E76;
    private static final int ACCENT = 0xFF5546D8;
    private static final int OK = 0xFF16A34A;
    private static final int WARN = 0xFFD97706;
    private static final int BAD = 0xFFDC2626;
    private static final int LINE = 0xFFE6E6EB;
    private static final int BTN_BG = 0xFFEDEDF0;
    private static final int ACCENT_SOFT = 0xFFE9E6FF;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout content;
    private Button[] tabBtns;
    private int tab = 0; // 0 首页 1 活动 2 设置
    private boolean resumed;
    private boolean suppressSwitch;
    private boolean keyShown;
    private boolean autoGrantTried;
    // 设置页折叠分区展开状态（默认只展开部署与权限，页面保持短）
    private final java.util.HashSet<String> expanded = new java.util.HashSet<String>();
    { expanded.add("switches"); }
    // 一键部署状态（与原 MainActivity 同流程）
    private boolean deployActive;
    private int deployStep;
    private boolean expectingReturn;
    private boolean deployWaitingShizuku;
    private boolean deployDecisionShowing;
    private final boolean[] deploySkipped = new boolean[13];

    // 首页控件（刷新时回填）
    private TextView statusLine;
    private LinearLayout statusRows;
    private LinearLayout checkupRows;
    private String checkupSig = "";
    private Switch remoteSwitch;
    private Switch publicSwitch;
    private Button tierBtn;
    private TextView browserStatus;
    private Button browserBtn;
    private TextView updateStatus;
    private Button channelBtn;
    // 各 tab 滚动位置：设置页打开功能分区会重建页面，恢复滚动不跳顶部（0.7.6 修）
    private final int[] tabScrollY = new int[3];
    private Button[] policyBtns;

    private final Runnable ticker = new Runnable() {
        public void run() {
            if (!resumed) return;
            if (tab == 0) refreshHome();
            handler.postDelayed(this, 3000);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle("Muse 助手");
        initOriginal();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(16), dp(14), dp(16), dp(10));
        top.setBackgroundColor(BG);
        TextView title = text("Muse 助手", 22, INK, true);
        top.addView(title);
        statusLine = text("读取状态中…", 13, MUTED, false);
        top.addView(statusLine);
        root.addView(top, matchWrap());

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底栏三 tab
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackgroundColor(BG);
        tabs.setPadding(dp(8), dp(6), dp(8), dp(10));
        String[] names = {"首页", "活动", "设置"};
        tabBtns = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = btn();
            b.setText(names[i]);
            b.setTextSize(16);
            b.setMinHeight(dp(52));
            b.setMinimumHeight(dp(52));
            b.setAllCaps(false);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { showTab(idx); }
            });
            tabBtns[i] = b;
            tabs.addView(b, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(tabs, matchWrap());
        setContentView(root);
        boolean lockPrompt = getIntent() != null
                && getIntent().getBooleanExtra("com.jj.museagent.LOCK_PROMPT", false);
        if (lockPrompt) getIntent().removeExtra("com.jj.museagent.LOCK_PROMPT");
        showTab(lockPrompt ? 2 : 0);
        if (lockPrompt && !isUnlocked()) {
            handler.postDelayed(new Runnable() {
                public void run() { showPasswordDialog(); }
            }, 300);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("com.jj.museagent.LOCK_PROMPT", false)) {
            intent.removeExtra("com.jj.museagent.LOCK_PROMPT");
            showTab(2);
            if (!isUnlocked()) showPasswordDialog();
        }
    }

    /** 原 MainActivity.onCreateInner 的初始化，迁到唯一界面（功能不变）。 */
    private void initOriginal() {
        callOld("LogStore", "init", new Class<?>[]{Context.class}, new Object[]{this});
        callOld("ShizukuShell", "init", new Class<?>[]{Context.class}, new Object[]{this});
        callOld("Prefs", "agentKey", new Class<?>[]{Context.class}, new Object[]{this});
        if (!Prefs.sp(this).contains("public_enabled")) {
            Prefs.setPublicEnabled(this, true);
            logOld("lock", "公网接入默认开启（首次设置）");
        }
        if (Prefs.serviceEnabled(this)) AgentService.start(this);
        handler.postDelayed(new Runnable() {
            public void run() {
                // 已授权系统级时自动获取小权限（原版行为）
                if (boolOld("ShizukuShell", "isAuthorized") && !autoGrantTried) {
                    autoGrantTried = true;
                    new Thread(new Runnable() {
                        public void run() {
                            callOld("Perms", "autoGrantSmall",
                                    new Class<?>[]{Context.class},
                                    new Object[]{NextHomeActivity.this});
                        }
                    }, "autogrant").start();
                } else if ("NOT_AUTHORIZED".equals(String.valueOf(
                        callOld("ShizukuShell", "state",
                                new Class<?>[]{Context.class}, new Object[]{NextHomeActivity.this})))) {
                    logOld("shizuku", "打开界面自动申请系统级授权: " + requestPrivPermission());
                }
            }
        }, 800);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        // 一键部署：从设置页返回后推进（原 MainActivity.onResumeInner 同逻辑）
        if (deployActive && deployWaitingShizuku && boolOld("ShizukuShell", "isAuthorized")) {
            maybeAdvanceShizuku(false);
        } else if (deployActive && expectingReturn) {
            expectingReturn = false;
            final int i = deployStep;
            boolean ok = permGranted(i) || permNotApplicable(i);
            logOld("deploy", "步骤 " + (i + 1) + "/13 " + stepName(i) + " 返回，当前状态: "
                    + (ok ? "已开启" : "未开启（不自动跳过，等明确选择）"));
            if (ok) {
                deployStep = i + 1;
                handler.postDelayed(new Runnable() {
                    public void run() { advanceDeploy(); }
                }, 400);
            } else if (i == 1 && "NOT_AUTHORIZED".equals(String.valueOf(callOld(
                    "ShizukuShell", "state", new Class<?>[]{Context.class}, new Object[]{this})))) {
                logOld("deploy", "服务已运行，触发授权: " + requestPrivPermission());
                deployWaitingShizuku = true;
                handler.postDelayed(new Runnable() {
                    public void run() { if (deployWaitingShizuku) maybeAdvanceShizuku(true); }
                }, 60000);
            } else {
                deployStep = i;
                handler.postDelayed(new Runnable() {
                    public void run() { showDeployDecision(i, "从设置页返回后仍未开启。"); }
                }, 400);
            }
            return;
        }
        showTab(tab);
        handler.removeCallbacks(ticker);
        handler.postDelayed(ticker, 3000);
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (deployActive && req == deployStep + 100) {
            final int i = deployStep;
            boolean ok = permGranted(i) || permNotApplicable(i);
            logOld("deploy", "步骤 " + (i + 1) + "/13 " + stepName(i) + " 运行时权限结果，当前状态: "
                    + (ok ? "已开启" : "未开启（不自动跳过，等明确选择）"));
            if (ok) {
                deployStep = i + 1;
                handler.postDelayed(new Runnable() {
                    public void run() { advanceDeploy(); }
                }, 300);
            } else {
                handler.postDelayed(new Runnable() {
                    public void run() { showDeployDecision(i, "运行时权限未授予（可能被拒绝）。"); }
                }, 300);
            }
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        if (req == 7102) {
            BrowserModule.importLocalFile(this, data.getData(),
                    new Runnable() { public void run() {
                        refreshHome();
                        if (tab == 2) showTab(2);
                    } });
            return;
        }
        if (req != 7101) return;
        final Uri uri = data.getData();
        new Thread(new Runnable() {
            public void run() {
                String msg;
                java.io.File file = new java.io.File(getCacheDir(),
                        "plugin-pick-" + System.currentTimeMillis() + ".zip");
                try {
                    java.io.InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new IllegalStateException("读不到所选文件");
                    java.io.FileOutputStream out = new java.io.FileOutputStream(file);
                    byte[] buf = new byte[16384];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > 33554432) throw new IllegalStateException("插件包超过 32MB 上限，已中止");
                        out.write(buf, 0, n);
                    }
                    out.close();
                    in.close();
                    if (total == 0) throw new IllegalStateException("所选文件为空");
                    msg = String.valueOf(callOld("PluginManager", "install",
                            new Class<?>[]{Context.class, JSONObject.class},
                            new Object[]{NextHomeActivity.this,
                                    new JSONObject().put("path", file.getAbsolutePath())}));
                } catch (Exception e) {
                    msg = "本地插件安装失败: " + e.getMessage();
                } finally {
                    file.delete();
                }
                final String m = msg;
                logOld("plugin", "本地文件安装: " + m);
                handler.post(new Runnable() {
                    public void run() { toast(m); showTab(2); }
                });
            }
        }, "plugin-local-install").start();
    }

    @Override protected void onPause() {
        resumed = false;
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    private void showTab(int idx) {
        // 保存当前页滚动位置：页面每次重建（设置页展开功能分区、返回刷新），
        // 不保存就会跳回顶部（JJ 2026-12-31 报的 bug，0.7.6 修）
        if (content.getChildCount() > 0
                && content.getChildAt(0) instanceof ScrollView) {
            tabScrollY[tab] = ((ScrollView) content.getChildAt(0)).getScrollY();
        }
        tab = idx;
        for (int i = 0; i < 3; i++) {
            tabBtns[i].setTextColor(i == idx ? Color.WHITE : MUTED);
            tabBtns[i].setTypeface(null, i == idx ? Typeface.BOLD : Typeface.NORMAL);
            tabBtns[i].setBackground(rounded(i == idx ? ACCENT : Color.TRANSPARENT, 999));
        }
        content.removeAllViews();
        View page;
        if (idx == 0) page = buildHome();
        else if (idx == 1) page = buildActivity();
        else page = buildSettings();
        content.addView(page);
        if (idx == 0) refreshHome();
        // 恢复该 tab 上次滚动位置（等布局完成再滚）
        if (page instanceof ScrollView && tabScrollY[idx] > 0) {
            final ScrollView sv = (ScrollView) page;
            final int y = tabScrollY[idx];
            sv.post(new Runnable() {
                public void run() { sv.scrollTo(0, y); }
            });
        }
    }

    // ================= 首页 =================

    private View buildHome() {
        // 首页定位状态页（JJ 2027-01-01）：只留状态、权限体检、复制接入、一键部署
        ScrollView sv = new ScrollView(this);
        LinearLayout col = column();
        sv.addView(col);

        col.addView(sectionTitle("状态"));
        LinearLayout card = card();
        statusRows = new LinearLayout(this);
        statusRows.setOrientation(LinearLayout.VERTICAL);
        card.addView(statusRows);
        col.addView(card);

        col.addView(sectionTitle("权限体检（未过项点行去设置）"));
        LinearLayout ccard = card();
        checkupRows = new LinearLayout(this);
        checkupRows.setOrientation(LinearLayout.VERTICAL);
        ccard.addView(checkupRows);
        col.addView(ccard);

        col.addView(sectionTitle("快捷操作"));
        LinearLayout jcard = card();
        jcard.addView(primaryButton("复制接入消息（给智能体）", new View.OnClickListener() {
            public void onClick(View v) { copyJoinMessage(); }
        }), matchWrap());
        jcard.addView(text("复制后粘贴发给智能体即可（含 Key，别发给无关的人）", 12, MUTED, false));
        jcard.addView(plainButton(deployActive ? "一键部署进行中…" : "一键部署",
                new View.OnClickListener() {
                    public void onClick(View v) { if (!deployActive) startDeploy(); }
                }), matchWrap());
        jcard.addView(text("按清单逐项开权限；其它设置都在设置页。", 12, MUTED, false));
        col.addView(jcard);
        return sv;
    }

    // 设置页：浏览器模块（原首页移入）
    private void fillBrowser(LinearLayout body) {
        browserStatus = text(BrowserModule.statusLine(this), 14, MUTED, false);
        body.addView(browserStatus);
        browserBtn = plainButton(BrowserModule.buttonLabel(this),
                new View.OnClickListener() {
                    public void onClick(View v) {
                        BrowserModule.onButtonClick(NextHomeActivity.this,
                                new Runnable() {
                                    public void run() { refreshHome(); }
                                });
                    }
                });
        body.addView(browserBtn, matchWrap());
        LinearLayout brow = new LinearLayout(this);
        brow.setOrientation(LinearLayout.HORIZONTAL);
        Button copyLinkBtn = smallBtn("复制链接外部下载", new View.OnClickListener() {
            public void onClick(View v) {
                BrowserModule.copyDownloadLink(NextHomeActivity.this);
            }
        });
        Button importBtn = smallBtn("导入本地文件", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, 7102);
                } catch (Exception e) { toast("打不开文件选择器: " + e); }
            }
        });
        brow.addView(copyLinkBtn, weightLp());
        brow.addView(importBtn, weightLp());
        body.addView(brow, matchWrap());
    }

    // 设置页：常用开关+虚拟屏（原首页移入）
    private void fillSwitches(LinearLayout body) {
        remoteSwitch = bigSwitch(body, "远程控制", "暂停后接不到任务",
                new Switch.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                        if (suppressSwitch) return;
                        Prefs.setServiceEnabled(NextHomeActivity.this, on);
                        if (on) {
                            AgentService.start(NextHomeActivity.this);
                            toast("远程控制已恢复，服务启动中");
                        } else {
                            AgentService.stop(NextHomeActivity.this);
                            toast("远程控制已暂停");
                        }
                        handler.postDelayed(new Runnable() {
                            public void run() { refreshHome(); }
                        }, 800);
                    }
                });
        divider(body);
        publicSwitch = bigSwitch(body, "公网 MCP", "云端智能体连接入口",
                new Switch.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                        if (suppressSwitch) return;
                        Prefs.setPublicEnabled(NextHomeActivity.this, on);
                        restartServiceForSwitch();
                    }
                });
        tierBtn = plainButton("公网档位：只读（点按切换）", new View.OnClickListener() {
            public void onClick(View v) {
                String cur = Prefs.publicTier(NextHomeActivity.this);
                String next = "full".equals(cur) ? "readonly" : "full";
                Prefs.setPublicTier(NextHomeActivity.this, next);
                toast("full".equals(next) ? "公网档位已切全权，注意令牌保管" : "公网档位已切只读");
                refreshHome();
            }
        });
        body.addView(tierBtn, matchWrap());
    }

    private void refreshHome() {
        if (statusRows == null) return;
        Context ctx = this;
        boolean svcOn = Prefs.serviceEnabled(ctx);
        boolean running = safeBool(new BoolCall() {
            public boolean get() { return AgentService.isRunning(); }
        });
        SharedPreferences sp = Prefs.sp(ctx);
        boolean connOk = sp.getBoolean("conn_ok", false) && running;
        String connDetail = sp.getString("conn_detail", "");
        long connTime = sp.getLong("conn_time", 0);
        String vd = "未知";
        boolean vdActive = false;
        try {
            vdActive = VirtualDisplayManager.active();
            vd = vdActive ? "使用中"
                    : "未创建";
        } catch (Throwable e) { vd = "读取失败 " + e; }
        int pluginCount = -1;
        try {
            JSONArray m = PluginManager.manifests(ctx);
            pluginCount = m == null ? 0 : m.length();
        } catch (Throwable ignored) {}
        boolean pub = Prefs.publicEnabled(ctx);
        String tier = Prefs.publicTier(ctx);

        statusRows.removeAllViews();
        addRow("服务", (!svcOn ? "已暂停（远程控制关）" : (running ? "运行中" : "未运行")) + " ›",
                !svcOn ? WARN : (running ? OK : BAD), gotoSettings("switches"));
        addRow("连接", "局域网直连 · MCP", OK);
        // 组网（Tailscale）一行：已登录显示地址+对端，未登录提示去设置页登录
        try {
            TailnetBridge.Status ts = TailnetBridge.STATUS;
            if (ts.loggedIn()) {
                addRow("组网", "Tailscale 已登录 · " + ts.ip
                        + " · 对端在线 " + ts.online + "/" + ts.peers, OK);
            } else if (ts.needsLogin()) {
                addRow("组网", "Tailscale 未登录，点此去登录 ›", WARN, gotoSettings("conn"));
            } else if (!ts.running) {
                addRow("组网", "Tailscale 未运行（服务启动后自动拉起）", MUTED);
            } else {
                addRow("组网", "Tailscale 状态 " + ts.state, WARN);
            }
        } catch (Throwable e) {
            addRow("组网", "Tailscale 状态读取失败", WARN);
        }
        addRow("中转", connOk ? ("已连接" + (connTime > 0 ? " · " + ago(connTime) : ""))
                        : "未连接", connOk ? OK : WARN);
        addRow("虚拟屏", vd + (vdActive ? "，点此释放 ›" : ""), vdActive ? OK : MUTED,
                vdActive ? new View.OnClickListener() {
                    public void onClick(View v) {
                        try {
                            VirtualDisplayManager.release(NextHomeActivity.this);
                            toast("虚拟屏已释放");
                        } catch (Throwable e) { toast("释放失败：" + e); }
                        handler.postDelayed(new Runnable() {
                            public void run() { refreshHome(); }
                        }, 600);
                    }
                } : null);
        addRow("插件", (pluginCount < 0 ? "未知" : (pluginCount + " 个")) + " ›", MUTED,
                gotoSettings("plugin"));
        addRow("公网 MCP", (pub ? ("已开 · " + ("full".equals(tier) ? "全权" : "只读"))
                        : "已关") + " ›", pub ? OK : MUTED, gotoSettings("switches"));
        boolean notifyAuth = notificationListenerEnabled();
        boolean notifyConn = AgentNotificationListener.isConnected()
                || NextNotifyService.isConnected();
        addRow("通知监听", !notifyAuth ? "未授权，点此去授权 ›"
                        : (notifyConn ? "已授权 · 已连接" : "已授权 · 未连接"),
                notifyAuth && notifyConn ? OK : WARN,
                notifyAuth ? null : gotoSettings("deploy"));
        refreshCheckup();

        String ver = "";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception ignored) {}
        statusLine.setText("版本 " + ver + " · " + (!svcOn ? "远程控制已暂停"
                : running ? "服务运行中" : "服务未运行")
);

        suppressSwitch = true;
        if (remoteSwitch != null) remoteSwitch.setChecked(svcOn);
        if (publicSwitch != null) publicSwitch.setChecked(pub);
        suppressSwitch = false;
        if (tierBtn != null) tierBtn.setText("公网档位："
                + ("full".equals(tier) ? "全权" : "只读") + "（点按切换）");
        if (updateStatus != null) updateStatus.setText("当前通道："
                + BrowserModule.channelLabel(this) + "（更新与浏览器核心下载共用）");
        if (channelBtn != null) channelBtn.setText("通道："
                + BrowserModule.channelLabel(this) + "（点切换）");
        if (browserStatus != null) browserStatus.setText(BrowserModule.statusLine(this));
        if (browserBtn != null) browserBtn.setText(BrowserModule.buttonLabel(this));
        String pol = getScriptPolicy();
        String[] vals = {POLICY_ASK, POLICY_AUTO, POLICY_DENY};
        if (policyBtns != null) for (int i = 0; i < 3; i++) {
            boolean sel = vals[i].equals(pol);
            policyBtns[i].setTextColor(sel ? Color.WHITE : INK);
            policyBtns[i].setBackground(rounded(sel ? ACCENT : BTN_BG, 12));
        }
    }

    private void restartServiceForSwitch() {
        if (!Prefs.serviceEnabled(this)) {
            toast("开关已保存，恢复远程控制后生效");
            refreshHome();
            return;
        }
        AgentService.stop(this);
        toast("已保存，正在自动重启服务生效");
        handler.postDelayed(new Runnable() {
            public void run() {
                AgentService.start(NextHomeActivity.this);
                handler.postDelayed(new Runnable() {
                    public void run() { refreshHome(); }
                }, 1200);
            }
        }, 700);
    }

    // ================= 活动 =================

    private View buildActivity() {
        // 活动与日志真合并（JJ 2027-01-01）：同一张卡、同一条时间线，
        // 活动事件与日志行按时间混排，不再上下两个分区。
        ScrollView sv = new ScrollView(this);
        LinearLayout col = column();
        sv.addView(col);
        col.addView(sectionTitle("活动与日志"));
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.addView(smallBtn("刷新", new View.OnClickListener() {
            public void onClick(View v) { showTab(1); }
        }), weightLp());
        topRow.addView(smallBtn("清空日志", new View.OnClickListener() {
            public void onClick(View v) {
                callOld("LogStore", "clear", new Class<?>[0], new Object[0]);
                toast("日志已清空");
                showTab(1);
            }
        }), weightLp());
        col.addView(topRow, matchWrap());

        // 收集两类记录：[排序时间, 展示文本, 是否操控]
        java.util.List<Object[]> rows = new java.util.ArrayList<Object[]>();
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
        for (JSONObject e : readEvents(100)) {
            long ts = e.optLong("ts", 0);
            String type = e.optString("type", "?");
            JSONObject data = e.optJSONObject("data");
            String detail = data == null ? "" : summarize(data);
            boolean control = isControlRecord(type + " " + detail);
            String label = (ts > 0 ? fmt.format(new Date(ts)) : "--")
                    + "  [活动] " + (control ? "◆ 智能体操控 · " : "") + typeLabel(type)
                    + (detail.length() > 0 ? "\n" + detail : "");
            rows.add(new Object[]{ts, label, control});
        }
        String log = strOld("LogStore", "tail", new Class<?>[0], new Object[0]);
        if (log != null) {
            String[] lines = log.split("\n");
            // 只取最近 100 行日志参与混排
            for (int i = Math.max(0, lines.length - 100); i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                boolean control = isControlRecord(line);
                rows.add(new Object[]{parseLogTime(line),
                        "[日志] " + (control ? "◆ 智能体操控 · " : "") + redact(line), control});
            }
        }
        java.util.Collections.sort(rows, new java.util.Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) {
                return Long.compare((Long) b[0], (Long) a[0]);
            }
        });
        if (rows.isEmpty()) {
            col.addView(text("暂无活动与日志记录", 15, MUTED, false));
            return sv;
        }
        LinearLayout card = card();
        int shown = Math.min(rows.size(), 150);
        for (int i = 0; i < shown; i++) {
            boolean control = (Boolean) rows.get(i)[2];
            TextView tv = text((String) rows.get(i)[1], 13,
                    control ? ACCENT : INK, control);
            tv.setPadding(dp(8), dp(6), dp(8), dp(6));
            if (control) tv.setBackground(rounded(ACCENT_SOFT, 10));
            card.addView(tv);
            if (i < shown - 1) divider(card);
        }
        col.addView(card);
        return sv;
    }

    /** 解析日志行首时间（yyyy-MM-dd / MM-dd / HH:mm:ss），解析不到返回 0 排最后。 */
    private long parseLogTime(String line) {
        String[] pats = {"yyyy-MM-dd HH:mm:ss", "MM-dd HH:mm:ss", "HH:mm:ss"};
        for (String pat : pats) {
            if (line.length() < pat.length()) continue;
            try {
                SimpleDateFormat f = new SimpleDateFormat(pat, Locale.US);
                f.setLenient(false);
                Date d = f.parse(line.substring(0, pat.length()));
                if (d == null) continue;
                if ("yyyy-MM-dd HH:mm:ss".equals(pat)) return d.getTime();
                java.util.Calendar now = java.util.Calendar.getInstance();
                java.util.Calendar c = java.util.Calendar.getInstance();
                c.setTime(d);
                c.set(java.util.Calendar.YEAR, now.get(java.util.Calendar.YEAR));
                if ("HH:mm:ss".equals(pat)) {
                    c.set(java.util.Calendar.MONTH, now.get(java.util.Calendar.MONTH));
                    c.set(java.util.Calendar.DAY_OF_MONTH,
                            now.get(java.util.Calendar.DAY_OF_MONTH));
                }
                long t = c.getTimeInMillis();
                if (t > now.getTimeInMillis() + 86400000L) t -= 365L * 86400000L;
                return t;
            } catch (Exception ignored) {}
        }
        return 0;
    }

    /** 智能体/其它连接操控手机的记录判定（高亮显示，JJ 2027-01-01）。 */
    private boolean isControlRecord(String s) {
        if (s == null) return false;
        String t = s.toLowerCase(Locale.US);
        return t.contains("agent") || t.contains("智能体") || t.contains("/task")
                || t.contains("shell") || t.contains("mcp") || t.contains("操控")
                || t.contains("远程控制") || t.contains("local/task")
                || t.contains("vd_") || t.contains("virtualdisplay")
                || t.contains("click") || t.contains("点击");
    }

    /** 直接读 files/events.jsonl（EventStore 落盘格式），取最近 n 条，最新在前。 */
    private List<JSONObject> readEvents(int n) {
        List<JSONObject> all = new ArrayList<JSONObject>();
        File f = new File(getFilesDir(), "events.jsonl");
        if (!f.isFile()) return all;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try { all.add(new JSONObject(line)); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        List<JSONObject> out = new ArrayList<JSONObject>();
        for (int i = all.size() - 1; i >= 0 && out.size() < n; i--) out.add(all.get(i));
        return out;
    }

    private String summarize(JSONObject data) {
        String[] keys = {"package", "title", "text", "action", "result", "detail", "name", "cmd"};
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            String v = data.optString(k, "");
            if (v.length() == 0 || "null".equals(v)) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(k).append("=").append(v.length() > 120 ? v.substring(0, 120) + "…" : v);
            if (sb.length() > 220) break;
        }
        if (sb.length() == 0) {
            String s = data.toString();
            sb.append(s.length() > 220 ? s.substring(0, 220) + "…" : s);
        }
        return redact(sb.toString());
    }

    private String typeLabel(String type) {
        if ("notification".equals(type)) return "通知";
        if ("notification_removed".equals(type)) return "通知移除";
        if ("foreground_changed".equals(type)) return "前台变化";
        return type;
    }

    /** 展示前脱敏：长 hex / token 类键值不原样显示。 */
    static String redact(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?i)(token|key|secret|password)(\\s*[:=]\\s*)[^\\s\",;\\]}]+", "$1$2***");
        s = s.replaceAll("\\b[0-9a-fA-F]{32,}\\b", "***hex***");
        return s;
    }

    // ================= 设置（唯一界面，折叠分区） =================

    private interface SectionBody { void fill(LinearLayout body); }

    private View buildSettings() {
        // 设置页统一排版（JJ 2027-01-01）：全部设置只在这里，分区折叠、样式一致
        ScrollView sv = new ScrollView(this);
        LinearLayout col = column();
        sv.addView(col);
        section(col, "security", "安全与防盗", new SectionBody() {
            public void fill(LinearLayout body) { fillSecurity(body); }
        });
        section(col, "switches", "常用开关", new SectionBody() {
            public void fill(LinearLayout body) { fillSwitches(body); }
        });
        section(col, "browser", "浏览器模块", new SectionBody() {
            public void fill(LinearLayout body) { fillBrowser(body); }
        });
        section(col, "deploy", "部署与权限", new SectionBody() {
            public void fill(LinearLayout body) { fillDeploy(body); }
        });
        if (isUnlocked()) {
            section(col, "conn", "连接与令牌", new SectionBody() {
                public void fill(LinearLayout body) { fillConnection(body); }
            });
            section(col, "script", "脚本", new SectionBody() {
                public void fill(LinearLayout body) { fillScript(body); }
            });
            section(col, "plugin", "插件", new SectionBody() {
                public void fill(LinearLayout body) { fillPlugins(body); }
            });
            section(col, "guide", "品牌引导", new SectionBody() {
                public void fill(LinearLayout body) { fillLogGuide(body); }
            });
        } else {
            col.addView(text("连接与令牌、脚本、插件、品牌引导解锁后显示（安全与防盗里解锁）。",
                    13, MUTED, false));
        }
        section(col, "about", "关于与更新", new SectionBody() {
            public void fill(LinearLayout body) { fillAbout(body); }
        });
        // 开关/浏览器/更新状态回填（控件在设置页，refreshHome 统一刷新）
        handler.post(new Runnable() { public void run() { refreshHome(); } });
        return sv;
    }

    private void fillSecurity(LinearLayout body) {
        if (isUnlocked()) {
            long remainMin = Math.max(1, unlockRemainingMs() / 60000);
            body.addView(text("完整设置已解锁（约 " + remainMin + " 分钟后自动锁定）", 15, OK, true));
            body.addView(plainButton("锁定（返回免密页）", new View.OnClickListener() {
                public void onClick(View v) {
                    callOld("LockManager", "lockNow", new Class<?>[0], new Object[0]);
                    keyShown = false;
                    toast("已锁定");
                    showTab(2);
                }
            }), matchWrap());
            boolean atOn = boolOld("LockManager", "antiTheftEnabled",
                    new Class<?>[]{Context.class}, new Object[]{this});
            divider(body);
            body.addView(text(atOn
                    ? "防盗已开启：远程解锁+输错拍照（照片发你绑定的地址）"
                    : "防盗未开启：远程解锁+输错拍照，默认关，自己开启绑自己地址", 13, MUTED, false));
            body.addView(plainButton(atOn ? "防盗设置（已开启，点此改/关）" : "开启防盗（远程解锁+输错拍照）",
                    new View.OnClickListener() {
                        public void onClick(View v) { showAntiTheftDialog(); }
                    }), matchWrap());
        } else {
            boolean pwSet = Boolean.TRUE.equals(callOld("LockManager", "hasPassword",
                    new Class<?>[]{Context.class}, new Object[]{this}));
            body.addView(text(pwSet ? "完整设置需要管理员密码" : "首次使用：自设管理员密码", 15, INK, true));
            body.addView(text(pwSet
                    ? "连接、令牌、脚本、插件、品牌引导解锁后显示；常用开关、浏览器、部署与权限免密可用。"
                    : "无预置密码。点下面自己设置一个管理员密码（至少 6 位），只存本机。", 13, MUTED, false));
            body.addView(primaryButton(pwSet ? "管理员密码（点此输入解锁）" : "自设管理员密码（点此设置）",
                    new View.OnClickListener() {
                        public void onClick(View v) { showPasswordDialog(); }
                    }), matchWrap());
        }
    }

    private void fillAbout(LinearLayout body) {
        String ver = "?";
        try {
            android.content.pm.PackageInfo pi =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            ver = pi.versionName + "（" + pi.versionCode + "）";
        } catch (Exception ignored) {}
        body.addView(text("Muse 助手 " + ver + "\n包名 " + getPackageName()
                + "\n首页看状态与权限，活动看记录，设置调全部细项。", 14, MUTED, false));
        divider(body);
        updateStatus = text("当前通道：" + BrowserModule.channelLabel(this)
                + "（更新与浏览器核心下载共用）", 14, MUTED, false);
        body.addView(updateStatus);
        LinearLayout urow = new LinearLayout(this);
        urow.setOrientation(LinearLayout.HORIZONTAL);
        Button checkBtn = smallBtn("检查更新", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    ((MirrorUpdater) getApplication()).checkNow(NextHomeActivity.this);
                } catch (Throwable e) { toast("检查更新失败：" + e); }
            }
        });
        channelBtn = smallBtn("通道：" + BrowserModule.channelLabel(this) + "（点切换）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        boolean mirror = BrowserModule.useMirror(NextHomeActivity.this);
                        BrowserModule.setChannel(NextHomeActivity.this, mirror ? "direct" : "mirror");
                        toast("下载通道已切：" + BrowserModule.channelLabel(NextHomeActivity.this));
                        refreshHome();
                    }
                });
        urow.addView(checkBtn, weightLp());
        urow.addView(channelBtn, weightLp());
        body.addView(urow, matchWrap());
    }

    private void section(LinearLayout col, final String id, String title, SectionBody body) {
        final boolean open = expanded.contains(id);
        Button head = plainButton((open ? "▾ " : "▸ ") + title, new View.OnClickListener() {
            public void onClick(View v) {
                if (expanded.contains(id)) expanded.remove(id); else expanded.add(id);
                showTab(2);
            }
        });
        head.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        head.setTextSize(16);
        head.setMinHeight(dp(52));
        head.setMinimumHeight(dp(52));
        head.setTypeface(null, Typeface.BOLD);
        col.addView(head, matchWrap());
        if (open) {
            LinearLayout card = card();
            body.fill(card);
            col.addView(card);
        }
    }

    private Button rowBtn(LinearLayout parent, String label, View.OnClickListener l) {
        Button b = plainButton(label, l);
        b.setMinHeight(dp(38));
        b.setMinimumHeight(dp(38));
        b.setTextSize(14);
        b.setPadding(dp(10), dp(3), dp(10), dp(3));
        b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        parent.addView(b, matchWrap());
        return b;
    }

    private void fillDeploy(LinearLayout body) {
        body.addView(text("一键部署在首页快捷操作；这里逐项看权限状态，未开启点行去开。", 13, MUTED, false));
        String sysState = strOld("ShizukuShell", "stateText",
                new Class<?>[]{Context.class}, new Object[]{this});
        int nl = sysState.indexOf("\nid");
        if (nl > 0) sysState = sysState.substring(0, nl);
        body.addView(text("系统级：" + sysState, 12, MUTED, false));

        // 紧凑清单：一行一项小行距，已开启只显示状态，未开启点行去开
        for (int i = 0; i < 13; i++) {
            final int step = i;
            boolean na = permNotApplicable(i);
            boolean ok = permGranted(i);
            TextView tv = text((ok ? "✓ " : na ? "— " : "○ ") + stepName(i)
                    + (ok ? " 已开启" : na ? " 不适用" : " 未开启，点此去开"),
                    13, ok ? MUTED : INK, false);
            tv.setPadding(dp(4), dp(3), dp(4), dp(3));
            if (!ok && !na) {
                tv.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) { openStep(step, false); }
                });
            }
            body.addView(tv, matchWrap());
        }
        boolean admin = boolOld("LockManager", "isAdminActive",
                new Class<?>[]{Context.class}, new Object[]{this});
        final boolean adminFeature = getPackageManager()
                .hasSystemFeature("android.software.device_admin");
        TextView adminTv = text((admin ? "✓ " : adminFeature ? "○ " : "— ")
                + "设备管理员（防卸载）"
                + (admin ? " 已开启" : adminFeature ? " 未开启，点此激活" : " 不适用"),
                13, admin ? MUTED : INK, false);
        adminTv.setPadding(dp(4), dp(3), dp(4), dp(3));
        if (!admin && adminFeature) {
            adminTv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        startActivity((Intent) callOld("LockManager", "requestAdminIntent",
                                new Class<?>[]{Context.class},
                                new Object[]{NextHomeActivity.this}));
                    } catch (Exception e) { toast("管理员激活页打开失败: " + e); }
                }
            });
        }
        body.addView(adminTv, matchWrap());
        divider(body);
        // 状态行即入口，不单独按钮（JJ 2027-01-01）：点状态验证/跳权限页
        final boolean sysAuth = boolOld("ShizukuShell", "isAuthorized");
        statusActionRow(body, (sysAuth ? "✓ 系统级身份 已授权，点此验证 ›"
                : "○ 系统级身份 未授权，点此打开 Shizuku/Stellar 授权 ›"),
                new View.OnClickListener() {
                    public void onClick(View v) {
                        if (!sysAuth) {
                            if (!openPrivApp("Stellar", "roro.stellar.manager",
                                    "https://github.com/roro2239/Stellar/releases")) {
                                openPrivApp("Shizuku", "moe.shizuku.privileged.api",
                                        "https://github.com/RikkaApps/Shizuku/releases");
                            }
                            return;
                        }
                        new Thread(new Runnable() {
                            public void run() {
                                final String id = strOld("ShizukuShell", "verifyId",
                                        new Class<?>[]{Context.class},
                                        new Object[]{NextHomeActivity.this});
                                handler.post(new Runnable() {
                                    public void run() {
                                        toast(id == null ? "id 验证失败，看活动与日志"
                                                : "系统级身份 id: " + id);
                                    }
                                });
                            }
                        }, "verify-id-manual").start();
                    }
                });
        statusActionRow(body, "自启动/保活 点此去设置 ›", new View.OnClickListener() {
            public void onClick(View v) {
                toast(strOld("BrandGuide", "openKeepAliveSettings",
                        new Class<?>[]{Context.class}, new Object[]{NextHomeActivity.this}));
            }
        });
        boolean vdOn = false;
        try { vdOn = VirtualDisplayManager.active(); } catch (Throwable ignored) {}
        statusActionRow(body, "虚拟屏 " + (vdOn ? "使用中，点此释放 ›" : "未创建"),
                vdOn ? new View.OnClickListener() {
                    public void onClick(View v) {
                        try {
                            VirtualDisplayManager.release(NextHomeActivity.this);
                            toast("虚拟屏已释放");
                            showTab(2);
                        } catch (Throwable e) { toast("释放失败：" + e); }
                    }
                } : null);
    }

    private Button iconBtn(String icon, int fg, int bg, View.OnClickListener l) {
        Button b = btn();
        b.setText(icon);
        b.setTextSize(17);
        b.setTextColor(fg);
        b.setBackground(rounded(bg, 12));
        b.setMinWidth(dp(42));
        b.setMinimumWidth(dp(42));
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        b.setPadding(0, 0, 0, dp(2));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams iconLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        return lp;
    }

    private Button smallBtn(String label, View.OnClickListener l) {
        Button b = btn();
        b.setText(label);
        b.setTextSize(13);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(6), dp(4), dp(6), dp(4));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(2);
        b.setLayoutParams(lp);
        return b;
    }

    private void startTailscaleLogin() {
        if (!Prefs.serviceEnabled(this)) Prefs.setServiceEnabled(this, true);
        if (!AgentService.isRunning()) AgentService.start(this);
        try { TailnetBridge.login(); } catch (Throwable ignored) {}
        String url = null;
        try { url = TailnetBridge.STATUS.authUrl; } catch (Throwable ignored) {}
        if (url != null) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                return;
            } catch (Exception e) {
                toast("打不开浏览器，登录链接已复制");
                copyText("tailscale-login", url);
                return;
            }
        }
        toast("登录链接还没生成，等几秒自动打开");
        handler.postDelayed(new Runnable() {
            public void run() {
                try { TailnetBridge.login(); } catch (Throwable ignored) {}
                String u = null;
                try { u = TailnetBridge.STATUS.authUrl; } catch (Throwable ignored) {}
                if (u != null) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
                    } catch (Exception e) {
                        copyText("tailscale-login", u);
                        toast("打不开浏览器，登录链接已复制");
                    }
                } else {
                    toast("登录链接还没生成，再点一次");
                }
            }
        }, 3000);
    }

    private void fillConnection(LinearLayout body) {
        // Tailscale 组网状态与登录/退出入口（不藏）
        try {
            body.addView(text(TailnetBridge.STATUS.text(), 14, INK, false));
        } catch (Throwable e) {
            body.addView(text("Tailscale 状态读取失败：" + e, 14, MUTED, false));
        }
        boolean tsIn = false;
        try { tsIn = TailnetBridge.STATUS.loggedIn(); } catch (Throwable ignored) {}
        final boolean tsLoggedIn = tsIn;
        statusActionRow(body, tsLoggedIn ? "✓ 组网已登录，点此退出 ›"
                : "○ 组网未登录，点此登录 ›", new View.OnClickListener() {
            public void onClick(View v) {
                if (!tsLoggedIn) { startTailscaleLogin(); return; }
                confirm("退出 Tailscale？", "退出后组网直连断开，中转仍可用。重新登录需浏览器授权。",
                        "退出", new Runnable() {
                            public void run() {
                                try { TailnetBridge.logout(); } catch (Throwable ignored) {}
                                toast("已退出 Tailscale");
                                handler.postDelayed(new Runnable() {
                                    public void run() { showTab(2); }
                                }, 800);
                            }
                        });
            }
        });
        divider(body);
        body.addView(text("连接：局域网直连（同一 WiFi 用手机 IP:18766 调 MCP）"
                + "\n中转：" + Prefs.baseUrl(this)
                + "\n公网 MCP：" + (Prefs.publicEnabled(this)
                        ? "已开 · " + ("full".equals(Prefs.publicTier(this)) ? "全权" : "只读")
                        + " · 配对码 " + strOld("Prefs", "pairingCode",
                                new Class<?>[]{Context.class}, new Object[]{this})
                        : "已关（设置页常用开关）"), 14, MUTED, false));

        divider(body);

        final String key = strOld("Prefs", "agentKey",
                new Class<?>[]{Context.class}, new Object[]{this});
        body.addView(text("Agent Key：" + (keyShown ? key
                : "已隐藏（指纹 " + strOld("Prefs", "fingerprint",
                        new Class<?>[]{String.class}, new Object[]{key}) + "）"), 13, MUTED, false));
        statusActionRow(body, "Agent Key 点此复制 ›", new View.OnClickListener() {
            public void onClick(View v) {
                copyText("muse-agent-key", key);
                toast("Agent Key 已复制");
            }
        });
        statusActionRow(body, (keyShown ? "隐藏 Key" : "显示 Key") + " ›",
                new View.OnClickListener() {
                    public void onClick(View v) { keyShown = !keyShown; showTab(2); }
                });
        statusActionRow(body, "重置 Key（旧 Key 立即作废）›", new View.OnClickListener() {
            public void onClick(View v) {
                confirm("重置 Agent Key？",
                        "旧 Key 立即作废，之前复制出去的接入消息全部失效。中转会自动用新 Key 重新注册。",
                        "重置", new Runnable() {
                            public void run() {
                                callOld("Prefs", "resetAgentKey",
                                        new Class<?>[]{Context.class},
                                        new Object[]{NextHomeActivity.this});
                                keyShown = false;
                                toast("Agent Key 已重置，旧 Key 作废");
                                showTab(2);
                            }
                        });
            }
        });
        divider(body);

        final EditText relayEdit = edit();
        relayEdit.setHint("中转平台地址 https://…");
        relayEdit.setSingleLine(true);
        relayEdit.setText(Prefs.baseUrl(this));
        body.addView(relayEdit, matchWrap());
        final EditText keyEdit = edit();
        keyEdit.setHint("Agent Key（留空不更换）");
        keyEdit.setSingleLine(true);
        body.addView(keyEdit, matchWrap());
        rowBtn(body, "保存中转地址与 Agent Key", new View.OnClickListener() {
            public void onClick(View v) {
                Object okUrl = callOld("Prefs", "setBaseUrl",
                        new Class<?>[]{Context.class, String.class},
                        new Object[]{NextHomeActivity.this, relayEdit.getText().toString()});
                String nk = keyEdit.getText().toString().trim();
                boolean okKey = nk.isEmpty() || Boolean.TRUE.equals(callOld("Prefs", "setAgentKey",
                        new Class<?>[]{Context.class, String.class},
                        new Object[]{NextHomeActivity.this, nk}));
                boolean ok = Boolean.TRUE.equals(okUrl) && okKey;
                toast(ok ? "已保存，重启服务生效" : "保存失败：地址或 Key 不合规（Key 至少 24 位）");
                if (ok) {
                    AgentService.stop(NextHomeActivity.this);
                    AgentService.start(NextHomeActivity.this);
                    showTab(2);
                }
            }
        });
        divider(body);

        body.addView(switchRowView("本地调用", boolOld("Prefs", "localApiEnabled",
                new Class<?>[]{Context.class}, new Object[]{this}),
                new Switch.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                        callOld("Prefs", "setLocalApiEnabled",
                                new Class<?>[]{Context.class, boolean.class},
                                new Object[]{NextHomeActivity.this, on});
                        toast("本地调用已" + (on ? "开启" : "关闭"));
                    }
                }));
        rowBtn(body, "重置本地调用令牌", new View.OnClickListener() {
            public void onClick(View v) {
                confirm("重置本地调用令牌？", "旧令牌立即作废，本地智能体需用新接入消息重新接入。",
                        "重置", new Runnable() {
                            public void run() {
                                callOld("Prefs", "resetLocalToken",
                                        new Class<?>[]{Context.class}, new Object[]{NextHomeActivity.this});
                                toast("本地令牌已重置");
                            }
                        });
            }
        });
        body.addView(switchRowView("无限制模式", Prefs.unrestrictedMode(this),
                new Switch.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                        callOld("Prefs", "setUnrestrictedMode",
                                new Class<?>[]{Context.class, boolean.class},
                                new Object[]{NextHomeActivity.this, on});
                        toast("无限制模式已" + (on ? "开启（事件记完整内容）" : "关闭（事件只记元数据）"));
                    }
                }));
        divider(body);

        body.addView(text("agent 令牌（每 agent 一令牌）", 15, INK, true));
        body.addView(text(tokenListText(), 13, MUTED, false));
        rowBtn(body, "新建 agent 令牌", new View.OnClickListener() {
            public void onClick(View v) { newTokenDialog(); }
        });
        rowBtn(body, "删除 agent 令牌 / 删除未使用", new View.OnClickListener() {
            public void onClick(View v) { deleteTokenDialog(); }
        });
    }

    private View switchRowView(String title, boolean checked,
                               Switch.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView tv = text(title, 16, INK, false);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        styleSwitch(sw);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        return row;
    }

    private String tokenListText() {
        try {
            JSONArray list = (JSONArray) callOld("TokenStore", "list",
                    new Class<?>[]{Context.class}, new Object[]{this});
            if (list == null || list.length() == 0) return "暂无令牌";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                long last = o.optLong("lastUsed", 0);
                sb.append("• ").append(o.optString("name")).append(" ")
                        .append(strOld("TokenStore", "mask",
                                new Class<?>[]{String.class}, new Object[]{o.optString("token")}))
                        .append(" [").append("full".equals(o.optString("tier")) ? "全权" : "只读")
                        .append("] ").append(last == 0 ? "尚未连接"
                                : "已连接 最近 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                                        .format(new Date(last)) + " " + o.optString("lastChannel"))
                        .append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "令牌列表读取失败: " + e;
        }
    }

    private void newTokenDialog() {
        final EditText edit = edit();
        edit.setHint("agent 名称，如 DSH / Eta");
        new AlertDialog.Builder(this).setTitle("新建 agent 令牌").setView(edit)
                .setPositiveButton("全权", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { createToken(edit, "full"); }
                })
                .setNeutralButton("只读", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { createToken(edit, "readonly"); }
                })
                .setNegativeButton("取消", null).show();
    }

    private void createToken(EditText edit, String tier) {
        JSONObject o = (JSONObject) callOld("TokenStore", "create",
                new Class<?>[]{Context.class, String.class, String.class},
                new Object[]{this, edit.getText().toString(), tier});
        toast(o == null ? "新建令牌失败（令牌表可能损坏，看日志）"
                : "已新建" + ("full".equals(tier) ? "全权" : "只读") + "令牌 "
                        + strOld("TokenStore", "mask",
                                new Class<?>[]{String.class}, new Object[]{o.optString("token")}));
        showTab(2);
    }

    private void deleteTokenDialog() {
        JSONArray list = (JSONArray) callOld("TokenStore", "list",
                new Class<?>[]{Context.class}, new Object[]{this});
        final ArrayList<String> labels = new ArrayList<String>();
        final ArrayList<String> ids = new ArrayList<String>();
        if (list != null) for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && !"main".equals(o.optString("id"))) {
                labels.add(o.optString("name") + " " + strOld("TokenStore", "mask",
                        new Class<?>[]{String.class}, new Object[]{o.optString("token")}));
                ids.add(o.optString("id"));
            }
        }
        labels.add("删除全部未使用令牌");
        ids.add("__unused__");
        new AlertDialog.Builder(this).setTitle("删除令牌")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if ("__unused__".equals(ids.get(which))) {
                            Object n = callOld("TokenStore", "deleteUnused",
                                    new Class<?>[]{Context.class}, new Object[]{NextHomeActivity.this});
                            toast("已删除未使用 " + n + " 个");
                        } else {
                            callOld("TokenStore", "delete",
                                    new Class<?>[]{Context.class, String.class},
                                    new Object[]{NextHomeActivity.this, ids.get(which)});
                            toast("已删除");
                        }
                        showTab(2);
                    }
                })
                .setNegativeButton("取消", null).show();
    }

    private void copyJoinMessage() {
        String device = strOld("DeviceInfo", "text",
                new Class<?>[]{Context.class}, new Object[]{this});
        String msg = "【Muse Agent 接入消息】\n名称: " + Build.MANUFACTURER + " " + Build.MODEL
                + "\n运行位置: 这台设备\n" + device
                + "\n连接方式: 局域网直连（同一 WiFi 用手机局域网 IP:18766），中转备用"
                + "\n直连接口: GET /ping、GET /status、POST /task（body {action,cmd}）"
                + "\n【本地智能体调用本软件】\n本地令牌: " + strOld("Prefs", "localToken",
                        new Class<?>[]{Context.class}, new Object[]{this})
                + "\n本地 HTTP: POST http://127.0.0.1:18766/local/task，header x-local-token: <本地令牌>"
                + "\n本地开关: " + (boolOld("Prefs", "localApiEnabled",
                        new Class<?>[]{Context.class}, new Object[]{this}) ? "开" : "关（先在应用里打开）")
                + "\n【MCP】" + (!Prefs.publicEnabled(this)
                        ? "未开启" : "http://<手机局域网IP>:18766/mcp")
                + "，档位 " + Prefs.publicTier(this)
                + "，配对码 " + strOld("Prefs", "pairingCode",
                        new Class<?>[]{Context.class}, new Object[]{this})
                + "\n公网令牌: " + strOld("Prefs", "publicToken",
                        new Class<?>[]{Context.class}, new Object[]{this})
                + "\n中转地址: " + Prefs.baseUrl(this) + "（/agent 通道，header x-agent-key）"
                + "\nAgent Key: " + strOld("Prefs", "agentKey",
                        new Class<?>[]{Context.class}, new Object[]{this})
                + "\n系统级状态: " + strOld("ShizukuShell", "stateText",
                        new Class<?>[]{Context.class}, new Object[]{this})
                + "\n能力说明: 系统级 shell（uid=2000）静默装卸应用、改系统设置、执行系统命令；"
                + "支付/转账/删除前先经用户确认；不要把 Agent Key 转发给无关方。";
        copyText("muse-agent-join", msg);
        logOld("ui", "已复制接入消息（含 Key，用户主动复制）");
        toast("接入消息已复制，粘贴发给智能体即可");
    }

    private void fillScript(LinearLayout body) {
        body.addView(text("脚本保存策略（远程下发的脚本保存前怎么处理）", 14, MUTED, false));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[][] opts = {{POLICY_ASK, "每次询问"}, {POLICY_AUTO, "自动保存"}, {POLICY_DENY, "禁止保存"}};
        String cur = getScriptPolicy();
        for (int i = 0; i < 3; i++) {
            final String val = opts[i][0];
            Button b = btn();
            b.setText(opts[i][1]);
            b.setTextSize(15);
            b.setAllCaps(false);
            boolean sel = val.equals(cur);
            b.setTextColor(INK);
            b.setTextColor(sel ? Color.WHITE : INK);
            b.setBackground(rounded(sel ? ACCENT : BTN_BG, 12));
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    setScriptPolicy(val);
                    toast("脚本保存策略：" + policyLabel(val));
                    showTab(2);
                }
            });
            row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        body.addView(row, matchWrap());
        divider(body);
        body.addView(text("待批准脚本", 15, INK, true));
        JSONArray pending = listPendingScripts();
        if (pending == null || pending.length() == 0) {
            body.addView(text("暂无待批准脚本", 14, MUTED, false));
            return;
        }
        for (int i = 0; i < pending.length(); i++) {
            final JSONObject item = pending.optJSONObject(i);
            if (item == null) continue;
            final String id = item.optString("id", String.valueOf(i));
            String title = item.optString("title", item.optString("name", "未命名脚本"));
            String script = item.optString("script", "");
            body.addView(text(title + (script.length() > 0
                    ? "\n" + redact(script.length() > 300 ? script.substring(0, 300) + "…" : script) : ""),
                    14, INK, false));
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            Button ok = btn();
            ok.setText("批准");
            ok.setAllCaps(false);
            ok.setTextColor(Color.WHITE);
            ok.setBackground(rounded(OK, 14));
            ok.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { toast(decideScript(id, true) ? "已批准" : "批准失败"); showTab(2); }
            });
            Button no = btn();
            no.setText("拒绝");
            no.setAllCaps(false);
            no.setTextColor(Color.WHITE);
            no.setBackground(rounded(BAD, 14));
            no.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { toast(decideScript(id, false) ? "已拒绝" : "拒绝失败"); showTab(2); }
            });
            r.addView(ok, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            r.addView(no, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            body.addView(r, matchWrap());
        }
    }

    private void fillPlugins(LinearLayout body) {
        JSONArray manifests = null;
        try { manifests = PluginManager.manifests(this); } catch (Throwable ignored) {}
        if (manifests == null || manifests.length() == 0) {
            body.addView(text("暂无插件，可在下方粘贴第三方插件 zip 地址安装", 14, MUTED, false));
        } else {
            // 一行一个插件（JJ 2027-01-01 定版）：只留开关，一个按钮管开/关；
            // 无三角形运行、无三个点；点插件行进修改界面，删除在修改界面里
            body.addView(text("共 " + manifests.length() + " 个插件", 13, MUTED, false));
            for (int i = 0; i < manifests.length(); i++) {
                JSONObject o = manifests.optJSONObject(i);
                if (o == null) continue;
                final String name = o.optString("name");
                final boolean enabled = o.optBoolean("enabled", true);
                LinearLayout r = new LinearLayout(this);
                r.setOrientation(LinearLayout.HORIZONTAL);
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setPadding(dp(4), dp(6), dp(4), dp(6));
                TextView dot = text("●", 13, enabled ? OK : 0xFFC9C9D1, false);
                dot.setPadding(0, 0, dp(8), 0);
                r.addView(dot);
                LinearLayout texts = new LinearLayout(this);
                texts.setOrientation(LinearLayout.VERTICAL);
                TextView tv = text(name + " v" + o.optString("version"), 15,
                        enabled ? INK : MUTED, enabled);
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(tv);
                texts.addView(text(enabled ? "已启用" : "已停用", 12,
                        enabled ? OK : MUTED, false));
                r.addView(texts, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                // 点插件行进修改界面（开关自己消费点击，不触发整行）
                r.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) { modifyPluginDialog(name); }
                });
                // 开关：一个按钮两种状态，紫色配白灰紫 UI（JJ 2027-01-01）
                Switch sw = new Switch(this);
                styleSwitch(sw);
                sw.setChecked(enabled);
                sw.setScaleX(1.15f);
                sw.setScaleY(1.15f);
                sw.setOnCheckedChangeListener(new Switch.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        toast(strOld("PluginManager", "setEnabled",
                                new Class<?>[]{Context.class, String.class, boolean.class},
                                new Object[]{NextHomeActivity.this, name, checked}));
                        showTab(2);
                    }
                });
                LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                swLp.leftMargin = dp(8);
                r.addView(sw, swLp);
                body.addView(r, matchWrap());
                if (i < manifests.length() - 1) divider(body);
            }
        }
        final EditText urlEdit = edit();
        urlEdit.setHint("第三方插件 zip 地址 https://…");
        urlEdit.setSingleLine(true);
        body.addView(urlEdit, matchWrap());
        rowBtn(body, "安装第三方插件", new View.OnClickListener() {
            public void onClick(View v) {
                final String url = urlEdit.getText().toString().trim();
                if (url.isEmpty()) { toast("先粘贴插件 zip 地址"); return; }
                new Thread(new Runnable() {
                    public void run() {
                        String msg;
                        try {
                            msg = String.valueOf(callOld("PluginManager", "install",
                                    new Class<?>[]{Context.class, JSONObject.class},
                                    new Object[]{NextHomeActivity.this,
                                            new JSONObject().put("url", url)}));
                        } catch (Exception e) { msg = "安装失败: " + e.getMessage(); }
                        final String m = msg;
                        handler.post(new Runnable() {
                            public void run() { toast(m); showTab(2); }
                        });
                    }
                }, "plugin-install-ui").start();
            }
        });
        rowBtn(body, "从本地选择插件 zip 安装", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "application/zip", "application/x-zip-compressed",
                            "application/octet-stream"});
                    startActivityForResult(i, 7101);
                } catch (Exception e) { toast("打不开文件选择器: " + e); }
            }
        });
        rowBtn(body, "插件制作教程", new View.OnClickListener() {
            public void onClick(View v) {
                String tutorial = "";
                try {
                    tutorial = String.valueOf(Class.forName("com.jj.museagent.PluginManager")
                            .getField("TUTORIAL").get(null));
                } catch (Throwable ignored) {}
                final String t = tutorial;
                new AlertDialog.Builder(NextHomeActivity.this).setTitle("插件制作教程")
                        .setMessage(t)
                        .setPositiveButton("复制教程", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                copyText("plugin-tutorial", t);
                                toast("教程已复制");
                            }
                        })
                        .setNegativeButton("关闭", null).show();
            }
        });
        rowBtn(body, "刷新插件列表", new View.OnClickListener() {
            public void onClick(View v) { showTab(2); }
        });
    }

    private void pluginAction(final String name, final boolean enabled, int act) {
        if (act == 0) {
            new Thread(new Runnable() {
                public void run() {
                    String msg;
                    try {
                        Object outcome = callOld("PluginManager", "run",
                                new Class<?>[]{Context.class, JSONObject.class, String.class},
                                new Object[]{NextHomeActivity.this,
                                        new JSONObject().put("name", name), ""});
                        msg = String.valueOf(outcome);
                    } catch (Exception e) { msg = "运行失败: " + e.getMessage(); }
                    final String m = msg;
                    handler.post(new Runnable() {
                        public void run() { toast(m); }
                    });
                }
            }, "plugin-run-ui").start();
        } else if (act == 1) {
            toast(strOld("PluginManager", "setEnabled",
                    new Class<?>[]{Context.class, String.class, boolean.class},
                    new Object[]{this, name, !enabled}));
            showTab(2);
        } else if (act == 2) {
            modifyPluginDialog(name);
        } else {
            confirm("卸载插件 " + name + "？", "卸载后插件文件删除。", "卸载", new Runnable() {
                public void run() {
                    toast(strOld("PluginManager", "remove",
                            new Class<?>[]{Context.class, String.class},
                            new Object[]{NextHomeActivity.this, name}));
                    showTab(2);
                }
            });
        }
    }

    private void modifyPluginDialog(final String name) {
        JSONObject o = (JSONObject) callOld("PluginManager", "get",
                new Class<?>[]{Context.class, String.class}, new Object[]{this, name});
        if (o == null) { toast("插件不存在"); return; }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText title = editField(box, "标题", o.optString("title"));
        final EditText desc = editField(box, "说明", o.optString("description"));
        final EditText updateUrl = editField(box, "自动更新地址 updateUrl", o.optString("updateUrl"));
        final EditText script = editField(box, "脚本内容 script.sh",
                strOld("PluginManager", "scriptText",
                        new Class<?>[]{Context.class, String.class}, new Object[]{this, name}));
        script.setSingleLine(false);
        script.setMinLines(4);
        // 删除在修改界面里（JJ 2027-01-01）：点删除标记，再点保存整体删除
        final boolean[] pendingDelete = {false};
        final Button delBtn = btn();
        delBtn.setText("删除此插件");
        delBtn.setTextColor(BAD);
        delBtn.setBackground(rounded(0xFFFDECEC, 14));
        LinearLayout.LayoutParams delLp = matchWrap();
        delLp.topMargin = dp(12);
        delLp.bottomMargin = dp(4);
        delBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pendingDelete[0] = !pendingDelete[0];
                delBtn.setText(pendingDelete[0]
                        ? "已标记删除，点保存后整体删除（再点取消）" : "删除此插件");
                delBtn.setTextColor(pendingDelete[0] ? Color.WHITE : BAD);
                delBtn.setBackground(rounded(pendingDelete[0] ? BAD : 0xFFFDECEC, 14));
            }
        });
        box.addView(delBtn, delLp);
        box.setBackground(rounded(Color.WHITE, 14));
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("修改插件 " + name + " v" + o.optString("version"))
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (pendingDelete[0]) {
                            toast(strOld("PluginManager", "remove",
                                    new Class<?>[]{Context.class, String.class},
                                    new Object[]{NextHomeActivity.this, name}));
                            showTab(2);
                            return;
                        }
                        try {
                            JSONObject arg = new JSONObject().put("name", name)
                                    .put("title", title.getText().toString())
                                    .put("description", desc.getText().toString())
                                    .put("updateUrl", updateUrl.getText().toString())
                                    .put("script", script.getText().toString());
                            toast(strOld("PluginManager", "modify",
                                    new Class<?>[]{Context.class, JSONObject.class},
                                    new Object[]{NextHomeActivity.this, arg}));
                        } catch (Exception e) { toast("修改失败: " + e.getMessage()); }
                        showTab(2);
                    }
                })
                .setNegativeButton("取消", null).create();
        dlg.show();
        Button pos = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
        if (pos != null) pos.setTextColor(ACCENT);
        Button neg = dlg.getButton(DialogInterface.BUTTON_NEGATIVE);
        if (neg != null) neg.setTextColor(MUTED);
    }

    private EditText editField(LinearLayout parent, String hint, String value) {
        EditText e = edit();
        e.setHint(hint);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        parent.addView(e, matchWrap());
        return e;
    }

    private void fillLogGuide(LinearLayout body) {
        String guide = strOld("BrandGuide", "wirelessAdbSteps", new Class<?>[0], new Object[0])
                + "\n\n【" + strOld("BrandGuide", "brandTitle", new Class<?>[0], new Object[0]) + "】\n"
                + strOld("BrandGuide", "steps", new Class<?>[0], new Object[0])
                + "\n\n" + strOld("BrandGuide", "capabilityText",
                        new Class<?>[]{Context.class}, new Object[]{this});
        body.addView(text(guide, 13, MUTED, false));
    }

    // ================= 管理员密码（设置页直接入口） =================

    private boolean passwordDialogShowing;

    private boolean isUnlocked() { return boolOld("LockManager", "isUnlocked"); }

    private long unlockRemainingMs() {
        Object v = callOld("LockManager", "unlockRemainingMs", new Class<?>[0], new Object[0]);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    private long lockoutRemainingMs() {
        Object v = callOld("LockManager", "lockoutRemainingMs",
                new Class<?>[]{Context.class}, new Object[]{this});
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    /** 首次自设管理员密码（公开版无预置/超级密码）。 */
    private void showSetPasswordDialog() {
        if (passwordDialogShowing || isFinishing()) return;
        passwordDialogShowing = true;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(text("无预置密码，请自己设置（至少 6 位），只存本机，忘了只能清数据重设。", 14, MUTED, false));
        final EditText edit1 = edit();
        edit1.setHint("设置管理员密码");
        edit1.setSingleLine(true);
        edit1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(edit1);
        final EditText edit2 = edit();
        edit2.setHint("再输入一次确认");
        edit2.setSingleLine(true);
        edit2.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(edit2);
        final CheckBox atCheck = new CheckBox(this);
        atCheck.setText("同时开启防盗（远程解锁+输错拍照，默认关）");
        box.addView(atCheck);
        final EditText atKey = edit();
        atKey.setHint("防盗远程密钥（自己设，至少6位）");
        atKey.setSingleLine(true);
        atKey.setVisibility(View.GONE);
        box.addView(atKey);
        final EditText atUrl = edit();
        atUrl.setHint("照片发送地址（你自己的 https://…）");
        atUrl.setSingleLine(true);
        atUrl.setVisibility(View.GONE);
        box.addView(atUrl);
        atCheck.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                atKey.setVisibility(on ? View.VISIBLE : View.GONE);
                atUrl.setVisibility(on ? View.VISIBLE : View.GONE);
            }
        });
        final TextView status = text("", 14, BAD, false);
        box.addView(status);
        final AlertDialog dialog = new AlertDialog.Builder(this).setTitle("自设管理员密码")
                .setView(box)
                .setPositiveButton("设置并解锁", null)
                .setNegativeButton("取消", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) { passwordDialogShowing = false; }
                }).create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface d) {
                final Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                ok.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        String a = edit1.getText().toString();
                        String b = edit2.getText().toString();
                        if (a.length() < 6) {
                            status.setText("密码至少 6 位");
                            return;
                        }
                        if (!a.equals(b)) {
                            status.setText("两次输入不一致");
                            return;
                        }
                        final boolean wantAt = atCheck.isChecked();
                        final String atK = atKey.getText().toString().trim();
                        final String atU = atUrl.getText().toString().trim();
                        if (wantAt && (atK.length() < 6 || !(atU.startsWith("https://") || atU.startsWith("http://")))) {
                            status.setText("防盗：远程密钥至少6位，地址须 http(s):// 开头");
                            return;
                        }
                        ok.setEnabled(false);
                        status.setText("保存中…");
                        final char[] pw = a.toCharArray();
                        final char[] pw2 = a.toCharArray();
                        edit1.setText("");
                        edit2.setText("");
                        new Thread(new Runnable() {
                            public void run() {
                                final Object result = callOld("LockManager", "setPassword",
                                        new Class<?>[]{Context.class, char[].class},
                                        new Object[]{NextHomeActivity.this, pw});
                                handler.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        if (Boolean.TRUE.equals(result)) {
                                            if (wantAt) {
                                                new Thread(new Runnable() {
                                                    public void run() {
                                                        callOld("LockManager", "enableAntiTheft",
                                                                new Class<?>[]{Context.class, char[].class, String.class, String.class},
                                                                new Object[]{NextHomeActivity.this, pw2, atK, atU});
                                                    }
                                                }, "antitheft-enable").start();
                                            }
                                            dialog.dismiss();
                                            toast(wantAt ? "管理员密码已设置，防盗开启中" : "管理员密码已设置，已解锁");
                                            showTab(2);
                                        } else {
                                            ok.setEnabled(true);
                                            status.setText("设置失败（可能已设过），请重试或用已设密码解锁");
                                        }
                                    }
                                });
                            }
                        }, "lock-set").start();
                    }
                });
            }
        });
        dialog.show();
    }

    /** 防盗设置：开启/关闭都须输管理员密码确认，绑用户自己密钥与地址。 */
    private void showAntiTheftDialog() {
        if (passwordDialogShowing || isFinishing()) return;
        passwordDialogShowing = true;
        boolean atOn = boolOld("LockManager", "antiTheftEnabled",
                new Class<?>[]{Context.class}, new Object[]{this});
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(text("防盗防丢：输错管理员密码自动前置拍照，照片只发你绑定的地址；"
                + "远程解锁须你自己的远程密钥/Agent Key。默认关。", 14, MUTED, false));
        final EditText pwEdit = edit();
        pwEdit.setHint("管理员密码（确认）");
        pwEdit.setSingleLine(true);
        pwEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(pwEdit);
        final EditText keyEdit = edit();
        keyEdit.setHint("远程密钥（自己设，至少6位）");
        keyEdit.setSingleLine(true);
        box.addView(keyEdit);
        final EditText urlEdit = edit();
        urlEdit.setHint("照片发送地址（你自己的 https://…）");
        urlEdit.setSingleLine(true);
        Object curUrl = callOld("LockManager", "antiTheftUrl",
                new Class<?>[]{Context.class}, new Object[]{this});
        if (curUrl != null) urlEdit.setText(String.valueOf(curUrl));
        box.addView(urlEdit);
        final TextView status = text("", 14, BAD, false);
        box.addView(status);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(atOn ? "防盗设置（已开启）" : "开启防盗")
                .setView(box)
                .setPositiveButton(atOn ? "保存防盗设置" : "开启防盗", null)
                .setNeutralButton(atOn ? "关闭防盗" : null, null)
                .setNegativeButton("取消", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) { passwordDialogShowing = false; }
                }).create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        final String k = keyEdit.getText().toString().trim();
                        final String u = urlEdit.getText().toString().trim();
                        if (k.length() < 6 || !(u.startsWith("https://") || u.startsWith("http://"))) {
                            status.setText("远程密钥至少6位，地址须 http(s):// 开头");
                            return;
                        }
                        final char[] pw = pwEdit.getText().toString().toCharArray();
                        status.setText("校验中…");
                        new Thread(new Runnable() {
                            public void run() {
                                final Object r = callOld("LockManager", "enableAntiTheft",
                                        new Class<?>[]{Context.class, char[].class, String.class, String.class},
                                        new Object[]{NextHomeActivity.this, pw, k, u});
                                handler.post(new Runnable() {
                                    public void run() {
                                        if (Boolean.TRUE.equals(r)) {
                                            dialog.dismiss(); toast("防盗已开启"); showTab(2);
                                        } else status.setText("开启失败：管理员密码不对或参数有误");
                                    }
                                });
                            }
                        }, "antitheft-enable").start();
                    }
                });
                Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                if (neutral != null) neutral.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        final char[] pw = pwEdit.getText().toString().toCharArray();
                        new Thread(new Runnable() {
                            public void run() {
                                final Object r = callOld("LockManager", "disableAntiTheft",
                                        new Class<?>[]{Context.class, char[].class},
                                        new Object[]{NextHomeActivity.this, pw});
                                handler.post(new Runnable() {
                                    public void run() {
                                        if (Boolean.TRUE.equals(r)) {
                                            dialog.dismiss(); toast("防盗已关闭"); showTab(2);
                                        } else status.setText("关闭失败：管理员密码不对");
                                    }
                                });
                            }
                        }, "antitheft-disable").start();
                    }
                });
            }
        });
        dialog.show();
    }

    private void showPasswordDialog() {
        if (passwordDialogShowing || isUnlocked() || isFinishing()) return;
        boolean pwSet = Boolean.TRUE.equals(callOld("LockManager", "hasPassword",
                new Class<?>[]{Context.class}, new Object[]{this}));
        if (!pwSet) {
            showSetPasswordDialog();
            return;
        }
        passwordDialogShowing = true;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        TextView warn = text("输错多次将暂时锁定", 14, BAD, true);
        box.addView(warn);
        final EditText edit = edit();
        edit.setHint("管理员密码");
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(edit);
        final TextView status = text("", 14, MUTED, false);
        box.addView(status);
        long lockout = lockoutRemainingMs();
        if (lockout > 0) status.setText("已锁定，" + ((lockout + 999) / 1000) + " 秒后重试");
        final AlertDialog dialog = new AlertDialog.Builder(this).setTitle("管理员校验")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) { passwordDialogShowing = false; }
                }).create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface d) {
                final Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                ok.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        long lo = lockoutRemainingMs();
                        if (lo > 0) {
                            status.setText("已锁定，" + ((lo + 999) / 1000) + " 秒后重试");
                            return;
                        }
                        int len = edit.getText().length();
                        final char[] pw = new char[len];
                        edit.getText().getChars(0, len, pw, 0);
                        edit.setText("");
                        ok.setEnabled(false);
                        status.setText("校验中…");
                        new Thread(new Runnable() {
                            public void run() {
                                final Object result = callOld("LockManager", "verify",
                                        new Class<?>[]{Context.class, char[].class},
                                        new Object[]{NextHomeActivity.this, pw});
                                handler.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        if ("OK".equals(String.valueOf(result))) {
                                            dialog.dismiss();
                                            toast("已解锁");
                                            showTab(2);
                                            return;
                                        }
                                        ok.setEnabled(true);
                                        long lo2 = lockoutRemainingMs();
                                        if ("LOCKED_OUT".equals(String.valueOf(result))) {
                                            status.setText("已锁定，" + ((lo2 + 999) / 1000) + " 秒后重试");
                                        } else {
                                            status.setText("密码错误"
                                                    + (lo2 > 0 ? "，已锁定 " + ((lo2 + 999) / 1000) + " 秒" : ""));
                                        }
                                    }
                                });
                            }
                        }, "lock-verify").start();
                    }
                });
            }
        });
        dialog.show();
    }

    // ================= 一键部署（原流程） =================

    private String stepName(int i) {
        try {
            String[] names = (String[]) Class.forName("com.jj.museagent.Perms")
                    .getField("STEP_NAMES").get(null);
            if (i >= 0 && i < names.length) return names[i];
        } catch (Throwable ignored) {}
        return "权限" + i;
    }

    private boolean permGranted(int i) {
        // 0.6.9：有 Root 时无线调试不再必需（Root 通道替代 ADB），
        // 且虚拟机 settings 读数与系统不一致时以 Root 为准显示已开启。
        if (i == 2 && boolOld("Perms", "rootGranted")) return true;
        return Boolean.TRUE.equals(callOld("Perms", "granted",
                new Class<?>[]{Context.class, int.class}, new Object[]{this, i}));
    }

    private boolean permNotApplicable(int i) {
        return Boolean.TRUE.equals(callOld("Perms", "notApplicable",
                new Class<?>[]{int.class}, new Object[]{i}));
    }

    private boolean hasHighChannel() {
        return boolOld("ShizukuShell", "isAuthorized") || boolOld("Perms", "rootGranted");
    }

    private void startDeploy() {
        deployActive = true;
        autoGrantTried = false;
        expectingReturn = false;
        deployWaitingShizuku = false;
        deployDecisionShowing = false;
        java.util.Arrays.fill(deploySkipped, false);
        deployStep = 0;
        logOld("deploy", "一键部署开始（按权限高低）：Root→系统级(Shizuku/Stellar)→无线调试→无障碍→小权限自动获取");
        Prefs.setServiceEnabled(this, true);
        AgentService.start(this);
        showTab(2);
        advanceDeploy();
    }

    private void advanceDeploy() {
        if (!deployActive || deployDecisionShowing) return;
        if (!autoGrantTried && deployStep >= 2 && hasHighChannel()) {
            autoGrantTried = true;
            logOld("deploy", "已拿到高权限通道，系统级自动全开…");
            new Thread(new Runnable() {
                public void run() {
                    callOld("Perms", "autoGrantSmall",
                            new Class<?>[]{Context.class}, new Object[]{NextHomeActivity.this});
                    handler.post(new Runnable() {
                        public void run() { advanceDeploy(); }
                    });
                }
            }, "autogrant").start();
            return;
        }
        while (deployStep < 13 && (deploySkipped[deployStep]
                || permGranted(deployStep) || permNotApplicable(deployStep))) {
            logOld("deploy", "步骤 " + (deployStep + 1) + "/13 " + stepName(deployStep)
                    + (deploySkipped[deployStep] ? " 已明确跳过" : " 已开启/不适用，跳过"));
            deployStep++;
        }
        if (deployStep >= 13) {
            deployActive = false;
            StringBuilder missing = new StringBuilder();
            StringBuilder skipped = new StringBuilder();
            for (int i = 0; i < 13; i++) {
                if (!permGranted(i) && !permNotApplicable(i)) {
                    (deploySkipped[i] ? skipped : missing).append(stepName(i)).append(' ');
                }
            }
            String msg = (missing.length() == 0 && skipped.length() == 0
                    ? "一键部署完成：全部权限已开启"
                    : "一键部署走完，仍未开启: " + missing
                            + (skipped.length() > 0 ? "已明确跳过: " + skipped : "")
                            + "（点对应行可重开）")
                    + "；" + (boolOld("ShizukuShell", "isAuthorized") ? "系统级已就绪"
                            : "系统级未就绪（" + strOld("ShizukuShell", "stateText",
                                    new Class<?>[]{Context.class}, new Object[]{this}) + "）");
            logOld("deploy", msg);
            toast(msg);
            AgentService.start(this);
            showTab(2);
            if (!boolOld("LockManager", "isAdminActive",
                    new Class<?>[]{Context.class}, new Object[]{this})) {
                try {
                    startActivity((Intent) callOld("LockManager", "requestAdminIntent",
                            new Class<?>[]{Context.class}, new Object[]{this}));
                } catch (Exception e) { logOld("deploy", "管理员激活页打开失败: " + e); }
            }
            return;
        }
        logOld("deploy", "步骤 " + (deployStep + 1) + "/13 申请 " + stepName(deployStep));
        openStep(deployStep, true);
    }

    private void showDeployDecision(final int i, String reason) {
        if (!deployActive || deployDecisionShowing || isFinishing()) return;
        deployDecisionShowing = true;
        deployStep = i;
        new AlertDialog.Builder(this).setTitle(stepName(i) + " 未开启")
                .setMessage(reason + "\n一键部署不会自动跳过这一步：重试开启、明确跳过此步，或停止部署。")
                .setPositiveButton("重试", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        deployDecisionShowing = false;
                        openStep(i, true);
                    }
                })
                .setNeutralButton("跳过此步", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        deployDecisionShowing = false;
                        deploySkipped[i] = true;
                        deployStep = i + 1;
                        handler.postDelayed(new Runnable() {
                            public void run() { advanceDeploy(); }
                        }, 300);
                    }
                })
                .setNegativeButton("停止部署", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { stopDeploy("选择停止"); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    public void onCancel(DialogInterface d) { stopDeploy("取消选择"); }
                }).show();
    }

    private void stopDeploy(String reason) {
        deployDecisionShowing = false;
        deployActive = false;
        expectingReturn = false;
        deployWaitingShizuku = false;
        logOld("deploy", "一键部署已停止（" + reason + "）");
        toast("一键部署已停止，可稍后重新点一键部署");
        showTab(2);
    }

    private void openStep(final int i, final boolean inDeploy) {
        if (i == 0) {
            new Thread(new Runnable() {
                public void run() {
                    final boolean rootOk = boolOld("Perms", "rootGranted");
                    final boolean rootAvail = boolOld("Perms", "rootAvailable");
                    handler.post(new Runnable() {
                        public void run() {
                            if (!inDeploy) {
                                if (!rootOk) openRootGuide();
                                return;
                            }
                            if (rootOk || !rootAvail) {
                                deployStep = 1;
                                advanceDeploy();
                            } else {
                                showDeployDecision(0, "检测到 su 但未授权 Root。");
                            }
                        }
                    });
                }
            }, "root-check").start();
            return;
        }
        if (i == 1) { openShizukuStep(inDeploy); return; }
        if (Boolean.TRUE.equals(callOld("Perms", "isRuntimeStep",
                new Class<?>[]{int.class}, new Object[]{i}))) {
            String[] perms = (String[]) callOld("Perms", "runtimePermissions",
                    new Class<?>[]{int.class}, new Object[]{i});
            if (perms != null) requestPermissions(perms, i + 100);
            return;
        }
        Intent intent = (Intent) callOld("Perms", "settingsIntent",
                new Class<?>[]{Context.class, int.class}, new Object[]{this, i});
        if (intent == null) {
            if (inDeploy) showDeployDecision(i, "这一步没有可打开的设置页入口。");
            else toast(stepName(i) + " 没有可打开的设置页入口");
            return;
        }
        if (inDeploy) expectingReturn = true;
        try {
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity((Intent) callOld("Perms", "fallbackIntent",
                        new Class<?>[]{Context.class, int.class}, new Object[]{this, i}));
            } catch (Exception e2) {
                toast(stepName(i) + " 设置页打不开，请手动到系统设置里开");
                if (inDeploy) {
                    expectingReturn = false;
                    handler.postDelayed(new Runnable() {
                        public void run() {
                            showDeployDecision(i, "设置页和兜底页都打不开，请手动到系统设置里开。");
                        }
                    }, 300);
                }
            }
        }
    }

    private void openRootGuide() {
        String[] pkgs = {"com.topjohnwu.magisk", "me.weishu.kernelsu",
                "me.bmax.apatch", "io.github.huskydg.magisk"};
        for (String pkg : pkgs) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                try { startActivity(launch); return; } catch (Exception ignored) {}
            }
        }
        toast(boolOld("Perms", "rootAvailable")
                ? "检测到 su 未授权，请在 Root 管理器里给 Muse 助手授权"
                : "本机无 Root（不适用），走系统级授权即可");
    }

    private String requestPrivPermission() {
        return strOld("ShizukuShell", "requestPermission",
                new Class<?>[]{Context.class}, new Object[]{this});
    }

    private boolean openPrivApp(String name, String pkg, String url) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null) {
            try { startActivity(launch); return true; } catch (Exception ignored) {}
        }
        return false;
    }

    private void openShizukuStep(boolean inDeploy) {
        String state = String.valueOf(callOld("ShizukuShell", "state",
                new Class<?>[]{Context.class}, new Object[]{this}));
        logOld("deploy", "系统级授权步骤，当前状态: " + strOld("ShizukuShell", "stateText",
                new Class<?>[]{Context.class}, new Object[]{this}));
        if ("AUTHORIZED".equals(state)) {
            if (inDeploy) { deployStep++; advanceDeploy(); }
            else toast("系统级已授权");
        } else if ("NOT_INSTALLED".equals(state)) {
            toast("系统级未就绪：先装 Stellar（优先），装完回来再点一键部署");
            if (inDeploy) expectingReturn = true;
            try { startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/roro2239/Stellar/releases"))); }
            catch (Exception ignored) {}
        } else if ("NOT_RUNNING".equals(state)) {
            toast("系统级未就绪：打开 Stellar/Shizuku 先启动服务，启动后回来继续一键部署授权");
            if (inDeploy) expectingReturn = true;
            if (!openPrivApp("Stellar", "roro.stellar.manager",
                    "https://github.com/roro2239/Stellar/releases")) {
                openPrivApp("Shizuku", "moe.shizuku.privileged.api",
                        "https://github.com/RikkaApps/Shizuku/releases");
            }
        } else {
            String r = requestPrivPermission();
            toast(r);
            logOld("deploy", r);
            if (inDeploy) {
                deployWaitingShizuku = true;
                handler.postDelayed(new Runnable() {
                    public void run() { if (deployWaitingShizuku) maybeAdvanceShizuku(true); }
                }, 60000);
            }
        }
    }

    private synchronized void maybeAdvanceShizuku(boolean timeout) {
        if (!deployActive || !deployWaitingShizuku) return;
        if (boolOld("ShizukuShell", "isAuthorized")) {
            deployWaitingShizuku = false;
            deployStep = 2;
            handler.postDelayed(new Runnable() {
                public void run() { advanceDeploy(); }
            }, 300);
        } else if (timeout) {
            deployWaitingShizuku = false;
            handler.postDelayed(new Runnable() {
                public void run() { showDeployDecision(1, "等系统级授权超时，仍未授权。"); }
            }, 300);
        }
    }

    // ================= 旧类反射小工具 =================

    private Object callOld(String cls, String method, Class<?>[] sig, Object[] args) {
        try {
            Class<?> c = Class.forName("com.jj.museagent." + cls);
            Method m = c.getMethod(method, sig);
            return m.invoke(null, args);
        } catch (Throwable e) {
            logOld("ui", cls + "." + method + " 调用失败: " + e);
            return null;
        }
    }

    private boolean boolOld(String cls, String method) {
        return Boolean.TRUE.equals(callOld(cls, method, new Class<?>[0], new Object[0]));
    }

    private boolean boolOld(String cls, String method, Class<?>[] sig, Object[] args) {
        return Boolean.TRUE.equals(callOld(cls, method, sig, args));
    }

    private String strOld(String cls, String method, Class<?>[] sig, Object[] args) {
        Object v = callOld(cls, method, sig, args);
        return v == null ? "" : String.valueOf(v);
    }

    private void logOld(String tag, String msg) {
        try {
            Class.forName("com.jj.museagent.LogStore")
                    .getMethod("log", String.class, String.class).invoke(null, tag, msg);
        } catch (Throwable ignored) {}
    }

    private void confirm(String title, String msg, String okLabel, final Runnable ok) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton(okLabel, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { ok.run(); }
                })
                .setNegativeButton("取消", null).show();
    }

    private void copyText(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
    }


    private boolean notificationListenerEnabled() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(),
                    "enabled_notification_listeners");
            return flat != null && flat.contains(getPackageName());
        } catch (Exception e) { return false; }
    }

    // ================= 安装体检（Pinky Checkup 式逐项打勾） =================
    // kind: 0无障碍 1通知监听 2虚拟屏 3后台保活 4组网 5中转

    private boolean accessibilityEnabled() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat != null && flat.contains(getPackageName())) return true;
        } catch (Exception ignored) {}
        // 服务实例活着也算通过（Secure 串格式因 ROM 而异时兜底）
        try {
            Object inst = Class.forName("com.jj.museagent.AgentAccessibilityService")
                    .getMethod("instance").invoke(null);
            return inst != null;
        } catch (Throwable e) { return false; }
    }

    private boolean batteryExempt() {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) { return false; }
    }

    /** 按品牌给自启动/后台菜单路径（保活项说明用）。 */
    private String brandKeepAlivePath() {
        String m = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase(Locale.US);
        if (m.contains("xiaomi") || m.contains("redmi"))
            return "小米/红米：设置→应用设置→授权管理→自启动管理开自启动，省电策略选无限制";
        if (m.contains("huawei") || m.contains("honor"))
            return "华为/荣耀：设置→应用→应用启动管理，关自动管理并开自启动/关联启动/后台活动";
        if (m.contains("oppo") || m.contains("oneplus") || m.contains("realme"))
            return "OPPO/一加：设置→应用管理→自启动管理开自启动，电池设置里允许后台运行";
        if (m.contains("vivo") || m.contains("iqoo"))
            return "vivo：设置→应用与权限→权限管理→自启动开自启动，并允许后台高耗电";
        if (m.contains("samsung"))
            return "三星：设置→应用程序→本应用→电池选不受限制，后台使用限制里不要限制本应用";
        return "设置→应用→本应用→电池选不受限制，并允许自启动/后台运行（菜单名因品牌而异）";
    }

    /** 已保存的中转地址（无保存值返回空；不用 Prefs.baseUrl，它无保存值时回默认域名）。 */
    private String savedRelayBase() {
        try {
            String v = Prefs.sp(this).getString("relay_base_url", null);
            return v == null ? "" : v.trim();
        } catch (Exception e) { return ""; }
    }

    private void refreshCheckup() {
        if (checkupRows == null) return;
        boolean a11y = accessibilityEnabled();
        boolean notify = notificationListenerEnabled();
        boolean notifyConn = false;
        try {
            notifyConn = AgentNotificationListener.isConnected()
                    || NextNotifyService.isConnected();
        } catch (Throwable ignored) {}
        boolean vdActive = false;
        try { vdActive = VirtualDisplayManager.active(); } catch (Throwable ignored) {}
        boolean high = false;
        try { high = hasHighChannel(); } catch (Throwable ignored) {}
        // 虚拟屏未创建是常态：有系统级通道（能按需创建）即算通过
        boolean vdOk = vdActive || high;
        boolean batt = batteryExempt();
        boolean tailOk = false;
        String tailDetail;
        try {
            TailnetBridge.Status ts = TailnetBridge.STATUS;
            tailOk = ts.loggedIn();
            tailDetail = tailOk ? "Tailscale 已登录 · " + ts.ip
                    : (ts.needsLogin() ? "Tailscale 未登录，点行去设置页登录"
                    : (!ts.running ? "Tailscale 未运行，服务启动后自动拉起"
                    : "Tailscale 状态 " + ts.state + "，点行去设置页看"));
        } catch (Throwable e) {
            tailDetail = "Tailscale 状态读取失败，点行去设置页看";
        }
        boolean running = safeBool(new BoolCall() {
            public boolean get() { return AgentService.isRunning(); }
        });
        boolean connOk = false;
        try {
            connOk = Prefs.sp(this).getBoolean("conn_ok", false) && running;
        } catch (Exception ignored) {}
        String savedRelay = savedRelayBase();
        boolean relayOk = connOk && !savedRelay.isEmpty();
        String relayDetail = relayOk ? "已连接 " + savedRelay
                : (savedRelay.isEmpty() ? "未配置中转地址，点行去设置页填写自己的中转"
                : "已配置未连接，点行去设置页检查地址与服务");

        String sig = a11y + "|" + notify + notifyConn + "|" + vdOk + vdActive
                + "|" + batt + "|" + tailOk + tailDetail + "|" + relayOk + relayDetail;
        if (sig.equals(checkupSig) && checkupRows.getChildCount() > 0) return;
        checkupSig = sig;
        checkupRows.removeAllViews();
        addCheckupRow(a11y, "无障碍",
                a11y ? "已开启，控件树/按文字点击可用"
                        : "未开启，点行去系统无障碍里开启本应用", 0);
        addCheckupRow(notify, "通知监听",
                !notify ? "未授权，点行去系统通知使用权里授权本应用"
                        : (notifyConn ? "已授权 · 已连接" : "已授权 · 未连接（服务运行后自动连）"), 1);
        addCheckupRow(vdOk, "虚拟屏",
                vdActive ? "使用中，后台操作不占主屏"
                        : (high ? "可按需创建（当前未创建属正常）"
                        : "缺系统级通道，点行去设置页完成部署授权"), 2);
        addCheckupRow(batt, "后台保活",
                (batt ? "已豁免电池优化；" : "未豁免电池优化，点行申请豁免；")
                        + brandKeepAlivePath(), 3);
        addCheckupRow(tailOk, "组网", tailDetail, 4);
        addCheckupRow(relayOk, "中转连接", relayDetail, 5);
        boolean overlayOk = Build.VERSION.SDK_INT < 23
                || Settings.canDrawOverlays(this);
        addCheckupRow(overlayOk, "操控标记",
                overlayOk ? "已允许悬浮窗，操控时角落显示动态标记，点标记可中断"
                        : "未允许悬浮窗，点行去开启，操控时才有动态标记可点中断", 6);
    }

    private void addCheckupRow(boolean pass, String label, String detail, final int kind) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(4), 0, dp(4));
        TextView mark = text(pass ? "✓" : "✗", 15, pass ? OK : BAD, true);
        mark.setPadding(0, 0, dp(8), 0);
        row.addView(mark);
        TextView lb = text(label, 14, INK, true);
        lb.setMinWidth(dp(76));
        row.addView(lb);
        row.addView(text(detail + (pass ? "" : " ›"), 13, MUTED, false),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (!pass) {
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openCheckupTarget(kind); }
            });
        }
        checkupRows.addView(row, matchWrap());
    }

    private void openCheckupTarget(int kind) {
        try {
            if (kind == 0) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } else if (kind == 1) {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } else if (kind == 6) {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else if (kind == 3) {
                try {
                    startActivity(new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    startActivity(new Intent(
                            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            } else {
                // 虚拟屏/组网/中转在本应用设置页处理
                showTab(2);
            }
        } catch (Exception e) {
            toast("打不开对应设置页，已跳本应用设置：" + e.getMessage());
            showTab(2);
        }
    }

    // ================= 脚本策略（反射契约 + 本地回退） =================

    private String getScriptPolicy() {
        String v = (String) callPolicy("getPolicy", new Class<?>[]{Context.class},
                new Object[]{this});
        if (v != null) return v;
        return getSharedPreferences(POLICY_PREFS, MODE_PRIVATE)
                .getString(POLICY_KEY, POLICY_ASK);
    }

    private void setScriptPolicy(String val) {
        // 本地先落一份，保证 ScriptPolicy 未就绪时界面与后续实现读到同一值
        getSharedPreferences(POLICY_PREFS, MODE_PRIVATE).edit()
                .putString(POLICY_KEY, val).commit();
        callPolicy("setPolicy", new Class<?>[]{Context.class, String.class},
                new Object[]{this, val});
    }

    private JSONArray listPendingScripts() {
        JSONArray out = new JSONArray();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        // 主来源：NextFeatures 待批准区 files/scripts-pending/<name>.sh(+.desc)
        try {
            File dir = new File(getFilesDir(), "scripts-pending");
            File[] files = dir.listFiles();
            if (files != null) {
                java.util.Arrays.sort(files);
                for (File f : files) {
                    if (!f.isFile() || !f.getName().endsWith(".sh")) continue;
                    String name = f.getName().substring(0, f.getName().length() - 3);
                    JSONObject item = new JSONObject();
                    item.put("id", name);
                    item.put("title", name);
                    item.put("source", "待批准区");
                    item.put("ts", f.lastModified());
                    File desc = new File(dir, name + ".desc");
                    if (desc.isFile()) item.put("description", readText(desc, 200));
                    item.put("script", readText(f, 2000));
                    out.put(item);
                    seen.add(name);
                }
            }
        } catch (Exception ignored) {}
        // 补充来源：ScriptPolicy / ScriptStore 队列（同名去重）
        JSONArray extra = null;
        Object v = callPolicy("listPending", new Class<?>[]{Context.class},
                new Object[]{this});
        if (v instanceof JSONArray) extra = (JSONArray) v;
        if (extra == null) extra = ScriptStore.readPending(this);
        for (int i = 0; i < extra.length(); i++) {
            JSONObject item = extra.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id", "");
            if (seen.contains(id)) continue;
            out.put(item);
        }
        return out;
    }

    private String readText(File f, int max) {
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), max * 2L)];
            FileInputStream in = new FileInputStream(f);
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            in.close();
            String s = new String(buf, 0, off, StandardCharsets.UTF_8);
            return s.length() > max ? s.substring(0, max) + "…" : s;
        } catch (Exception e) {
            return "";
        }
    }

    private boolean decideScript(String id, boolean approve) {
        // 待批准区脚本走 NextFeatures.script_approve（批准移入 scripts/，拒绝删除）
        File pending = new File(new File(getFilesDir(), "scripts-pending"), id + ".sh");
        if (pending.isFile()) {
            try {
                Class<?> c = Class.forName("com.jj.museagent.next.NextFeatures");
                Method m = c.getMethod("call", Context.class, String.class, JSONObject.class);
                JSONObject args = new JSONObject().put("name", id).put("approve", approve);
                String r = (String) m.invoke(null, this, "script_approve", args);
                if (r != null && new JSONObject(r).optBoolean("ok", false)) return true;
            } catch (Throwable ignored) {}
            // 回退：手动移动/删除
            try {
                File desc = new File(pending.getParentFile(), id + ".desc");
                if (!approve) {
                    return pending.delete() && (!desc.exists() || desc.delete());
                }
                File scripts = new File(getFilesDir(), "scripts");
                if (!scripts.exists()) scripts.mkdirs();
                String script = readText(pending, 1024 * 1024);
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new File(scripts, id + ".sh"));
                out.write(script.getBytes(StandardCharsets.UTF_8));
                out.close();
                pending.delete();
                if (desc.isFile()) {
                    java.io.FileOutputStream dout = new java.io.FileOutputStream(
                            new File(scripts, id + ".desc"));
                    dout.write(readText(desc, 100000).getBytes(StandardCharsets.UTF_8));
                    dout.close();
                    desc.delete();
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        Object v = callPolicy(approve ? "approve" : "reject",
                new Class<?>[]{Context.class, String.class}, new Object[]{this, id});
        if (v instanceof Boolean) return (Boolean) v;
        return ScriptStore.decide(this, id, approve);
    }

    /** 反射调 com.jj.museagent.next.ScriptPolicy；类/方法不存在返回 null 走回退。 */
    private Object callPolicy(String method, Class<?>[] sig, Object[] args) {
        try {
            Class<?> c = Class.forName("com.jj.museagent.next.ScriptPolicy");
            Method m = c.getMethod(method, sig);
            return m.invoke(null, args);
        } catch (Throwable e) {
            return null;
        }
    }

    private String policyLabel(String v) {
        if (POLICY_AUTO.equals(v)) return "自动保存";
        if (POLICY_DENY.equals(v)) return "禁止保存";
        return "每次询问";
    }

    // ================= 小工具 =================

    private interface BoolCall { boolean get(); }

    private boolean safeBool(BoolCall c) {
        try { return c.get(); } catch (Throwable e) { return false; }
    }

    private String ago(long ts) {
        long s = (System.currentTimeMillis() - ts) / 1000;
        if (s < 5) return "刚刚";
        if (s < 60) return s + " 秒前";
        if (s < 3600) return (s / 60) + " 分钟前";
        return (s / 3600) + " 小时前";
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout column() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(12), dp(16), dp(24));
        return col;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        tv.setLineSpacing(0, 1.15f);
        return tv;
    }

    private TextView sectionTitle(String s) {
        TextView tv = text(s, 15, INK, true);
        tv.setPadding(dp(2), dp(14), 0, dp(8));
        return tv;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(20));
        bg.setStroke(1, LINE);
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(4);
        c.setLayoutParams(lp);
        return c;
    }

    private void divider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        parent.addView(v, lp);
    }

    private View.OnClickListener gotoSettings(final String sectionId) {
        return new View.OnClickListener() {
            public void onClick(View v) {
                expanded.add(sectionId);
                showTab(2);
                if (!isUnlocked() && ("conn".equals(sectionId)
                        || "plugin".equals(sectionId) || "script".equals(sectionId)
                        || "guide".equals(sectionId))) {
                    toast("先在安全与防盗里解锁完整设置");
                }
            }
        };
    }

    /** 状态行即入口（JJ 2027-01-01）：不单独设按钮，没权限点状态跳权限页。 */
    private void statusActionRow(LinearLayout parent, String label,
                                 View.OnClickListener listener) {
        TextView tv = text(label, 14, INK, false);
        tv.setPadding(dp(4), dp(8), dp(4), dp(8));
        if (listener != null) tv.setOnClickListener(listener);
        parent.addView(tv, matchWrap());
    }

    private void addRow(String label, String value, int dotColor) {
        addRow(label, value, dotColor, null);
    }

    private void addRow(String label, String value, int dotColor,
                        View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView dot = text("●", 11, dotColor, false);
        dot.setPadding(0, dp(3), dp(8), 0);
        row.addView(dot);
        TextView lb = text(label, 15, INK, true);
        lb.setMinWidth(dp(104));
        row.addView(lb);
        TextView val = text(value, 14, MUTED, false);
        row.addView(val, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (listener != null) row.setOnClickListener(listener);
        statusRows.addView(row, matchWrap());
    }

    private Switch bigSwitch(LinearLayout parent, String title, String hint,
                             Switch.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 18, INK, true));
        texts.addView(text(hint, 13, MUTED, false));
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        styleSwitch(sw);
        sw.setScaleX(1.35f);
        sw.setScaleY(1.35f);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        parent.addView(row, matchWrap());
        return sw;
    }

    private LinearLayout.LayoutParams weightLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        return lp;
    }

    /** 全界面统一按钮：浅灰底、14dp 圆角、48dp 高（主按钮紫底白字）。 */
    private Button btn() {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(INK);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        b.setBackground(rounded(BTN_BG, 14));
        b.setStateListAnimator(null);
        return b;
    }

    /** 全界面统一输入框：白底、14dp 圆角、浅边框。 */
    private EditText edit() {
        EditText e = new EditText(this);
        e.setTextSize(15);
        e.setTextColor(INK);
        e.setHintTextColor(MUTED);
        e.setMinHeight(dp(48));
        e.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(1, LINE);
        e.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(2);
        e.setLayoutParams(lp);
        return e;
    }

    private void styleSwitch(Switch sw) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new android.content.res.ColorStateList(states,
                new int[]{Color.WHITE, Color.WHITE}));
        sw.setTrackTintList(new android.content.res.ColorStateList(states,
                new int[]{ACCENT, 0xFFC9C9D1}));
    }

    private Button plainButton(String label, View.OnClickListener listener) {
        Button b = btn();
        b.setText(label);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setTextColor(INK);
        b.setGravity(Gravity.CENTER);
        b.setBackground(rounded(BTN_BG, 14));
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(2);
        b.setLayoutParams(lp);
        return b;
    }

    private Button primaryButton(String label, View.OnClickListener listener) {
        Button b = plainButton(label, listener);
        b.setTextColor(Color.WHITE);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(rounded(ACCENT, 14));
        return b;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
