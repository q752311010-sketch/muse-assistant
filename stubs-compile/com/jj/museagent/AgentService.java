// 编译期签名 stub：仅供 javac 对齐 classes.dex 真类签名，绝不进 classes2.dex。
// 签名抄自 jadx 反编译源码 museagent-src（0.6.4）。改真类签名时同步改这里。
package com.jj.museagent;
import android.content.Context;
public class AgentService {
    public static boolean isRunning() { throw new RuntimeException("stub"); }
    public static boolean isUserStopped(Context c) { throw new RuntimeException("stub"); }
    public static void start(Context c) { throw new RuntimeException("stub"); }
    public static void stop(Context c) { throw new RuntimeException("stub"); }
    public static void wakeLoop() { throw new RuntimeException("stub"); }
    public static void triggerHandshake(Context c, String s) { throw new RuntimeException("stub"); }
    public static void holdWakeLockBriefly(Context c, long ms) { throw new RuntimeException("stub"); }
    public static void acquireTaskWakeLock(Context c) { throw new RuntimeException("stub"); }
    public static void releaseTaskWakeLock() { throw new RuntimeException("stub"); }
}
