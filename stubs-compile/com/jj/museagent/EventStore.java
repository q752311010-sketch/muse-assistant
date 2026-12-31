// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
import android.content.Context;
import org.json.JSONObject;
public final class EventStore {
    public static synchronized void record(Context c, String type, JSONObject data) { throw new RuntimeException("stub"); }
    public static synchronized JSONObject query(Context c, String afterId, int limit) { throw new RuntimeException("stub"); }
    public static synchronized boolean clear(Context c) { throw new RuntimeException("stub"); }
}
