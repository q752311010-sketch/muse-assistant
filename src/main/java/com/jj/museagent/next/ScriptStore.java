package com.jj.museagent.next;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 脚本待批准队列的本地存储（0.6.5 契约，见 docs/next-contracts.md）。
 * 待批准：files/next/script-pending.json，JSONArray，每项
 *   {id, title, name, script, source, ts}
 * 决定记录：files/next/script-decisions.jsonl，每行 {id, decision:"approved"|"rejected", ts}
 * 真 ScriptPolicy 实现可复用本类读写，也可自有存储，但 listPending/approve/reject
 * 对外语义须与此一致（批准后从待批准队列移除、拒绝直接丢弃）。
 */
public final class ScriptStore {
    private ScriptStore() {}

    public static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "next");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File pendingFile(Context ctx) {
        return new File(dir(ctx), "script-pending.json");
    }

    public static synchronized JSONArray readPending(Context ctx) {
        try {
            File f = pendingFile(ctx);
            if (!f.isFile()) return new JSONArray();
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0, n;
            while ((n = in.read(buf, off, buf.length - off)) > 0) off += n;
            in.close();
            String s = new String(buf, 0, off, StandardCharsets.UTF_8).trim();
            return s.length() == 0 ? new JSONArray() : new JSONArray(s);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static synchronized boolean writePending(Context ctx, JSONArray arr) {
        try {
            File tmp = new File(dir(ctx), "script-pending.json.tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
            out.close();
            return tmp.renameTo(pendingFile(ctx));
        } catch (Exception e) {
            return false;
        }
    }

    /** 入队一个待批准脚本，返回 id。 */
    public static synchronized String enqueue(Context ctx, String title, String script,
                                              String source) {
        try {
            JSONArray arr = readPending(ctx);
            String id = "s-" + System.currentTimeMillis() + "-"
                    + Integer.toHexString((int) (Math.random() * 0xFFFFFF));
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("title", title == null ? "未命名脚本" : title);
            item.put("script", script == null ? "" : script);
            item.put("source", source == null ? "" : source);
            item.put("ts", System.currentTimeMillis());
            arr.put(item);
            return writePending(ctx, arr) ? id : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 批准/拒绝：从队列移除并记录决定。找不到 id 返回 false。 */
    public static synchronized boolean decide(Context ctx, String id, boolean approve) {
        try {
            JSONArray arr = readPending(ctx);
            JSONArray kept = new JSONArray();
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null && id != null && id.equals(item.optString("id"))) {
                    found = true;
                } else if (item != null) {
                    kept.put(item);
                }
            }
            if (!found) return false;
            if (!writePending(ctx, kept)) return false;
            JSONObject rec = new JSONObject();
            rec.put("id", id);
            rec.put("decision", approve ? "approved" : "rejected");
            rec.put("ts", System.currentTimeMillis());
            FileOutputStream out = new FileOutputStream(
                    new File(dir(ctx), "script-decisions.jsonl"), true);
            out.write((rec.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
