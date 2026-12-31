// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
import android.content.Context;
public final class LogStore {
    public static synchronized void init(Context c) { throw new RuntimeException("stub"); }
    public static synchronized void log(String tag, String msg) { throw new RuntimeException("stub"); }
    public static synchronized String tail() { throw new RuntimeException("stub"); }
}
