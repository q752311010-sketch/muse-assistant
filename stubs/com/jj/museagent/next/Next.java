package com.jj.museagent.next;

import android.content.Context;
import android.util.Log;

/**
 * 【占位 STUB，待替换】0.6.5 新功能总初始化入口。
 * MirrorUpdater.onCreate 调用 Next.init(this)。
 * 真实现应在此拉起：通知中枢、剪贴板/文件传输、控件树、脚本策略等子模块，
 * 且不得阻塞 Application.onCreate（重活开线程）、不得抛异常拖垮原服务。
 * 构建脚本仅在 src 中无同名类时才编译本 stub，并会在日志中明示。
 */
public final class Next {
    private Next() {}
    private static volatile boolean inited;

    public static void init(Context ctx) {
        if (inited) return;
        inited = true;
        try {
            ScriptStore.dir(ctx);
            Log.i("MuseNext", "Next.init (STUB) 0.6.5 管线验证版");
        } catch (Throwable e) {
            Log.i("MuseNext", "Next.init err " + e);
        }
    }
}
