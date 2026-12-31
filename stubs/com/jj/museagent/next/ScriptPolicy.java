package com.jj.museagent.next;

import android.content.Context;

import org.json.JSONArray;

/**
 * 【占位 STUB，待替换】脚本保存策略三档 + 待批准队列。
 * 契约（docs/next-contracts.md）：
 *   getPolicy/setPolicy：与 NextFeatures 对齐，SharedPreferences "next_features"
 *     键 "script_policy"，值 approve（需批准，默认）/ free（直接保存）/ deny（拒绝保存）。
 *   listPending：JSONArray，每项 {id,title,script,source,ts}。
 *   approve/reject：处理后从队列移除，返回是否成功。
 * 本 stub 已按契约落盘（ScriptStore），界面可直接用；真实现需补：
 * 脚本预检（危险命令扫描）、批准后真正保存/安装、auto/deny 在下发入口的拦截。
 */
public final class ScriptPolicy {
    private ScriptPolicy() {}

    public static String getPolicy(Context ctx) {
        return ctx.getSharedPreferences("next_features", Context.MODE_PRIVATE)
                .getString("script_policy", "approve");
    }

    public static void setPolicy(Context ctx, String policy) {
        ctx.getSharedPreferences("next_features", Context.MODE_PRIVATE).edit()
                .putString("script_policy", policy).commit();
    }

    public static JSONArray listPending(Context ctx) {
        return ScriptStore.readPending(ctx);
    }

    public static boolean approve(Context ctx, String id) {
        return ScriptStore.decide(ctx, id, true);
    }

    public static boolean reject(Context ctx, String id) {
        return ScriptStore.decide(ctx, id, false);
    }
}
